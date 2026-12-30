package otp

import (
	"crypto/rand"
	"encoding/hex"
	"sort"
	"strings"
	"sync"
	"time"
)

const (
	DefaultTTLSeconds = 300
	MinTTLSeconds     = 60
	MaxTTLSeconds     = 900
	MaxItems          = 100
)

// MailRef identifies the exact source email of an in-memory OTP for generation-safe mark-read.
// Strictly memory-only and never serialized to JSON.
type MailRef struct {
	AccountID      string
	AccountVersion uint64
	Transport      string // "imap" | "gmail_rest"
	Mailbox        string
	UIDValidity    uint32
	IMAPUID        uint32
	GmailMsgID     string
}

// Entry represents one active OTP in memory (never written to disk).
type Entry struct {
	ID              string     `json:"id"`
	DedupeKey       string     `json:"dedupeKey"`
	Code            string     `json:"code"`
	Channel         string     `json:"channel"`     // "sms" | "email"
	SourceLabel     string     `json:"sourceLabel"` // e.g. "iQOO Neo 7 (SIM1)" or "Gmail"
	SourceDeviceID  string     `json:"sourceDeviceId,omitempty"`
	Issuer          string     `json:"issuer"`
	DomainHints     []string   `json:"domainHints"`
	Sender          string     `json:"sender"`
	Snippet         string     `json:"snippet"`
	Redacted        bool       `json:"redacted"`
	Simulated       bool       `json:"simulated"`
	FromSpam        bool       `json:"fromSpam,omitempty"`
	SourceTimestamp *time.Time `json:"sourceTimestamp,omitempty"`
	ReceivedAt      time.Time  `json:"receivedAt"`
	ExpiresAt       time.Time  `json:"expiresAt"`
	UsedAt          *time.Time `json:"usedAt"`
	MatchConfidence string     `json:"matchConfidence,omitempty"` // "high" | "medium" | "none"
	MatchScore      int        `json:"matchScore,omitempty"`
	MailRef         *MailRef   `json:"-"`
	effectiveTTL    time.Duration
}

// IngestRequest is the normalized input to Store.Add.
type IngestRequest struct {
	DedupeKey       string
	Code            string
	Channel         string
	SourceLabel     string
	SourceDeviceID  string
	Issuer          string
	DomainHints     []string
	Sender          string
	Snippet         string
	Redacted        bool
	Simulated       bool
	FromSpam        bool
	SourceTimestamp *time.Time
	AgeSeconds      int // monotonic age reported by device or mail server date delta
	TTLSeconds      int // optional per-OTP validity parsed from SMS/email body (0 -> use Store default TTL)
	MailRef         *MailRef
}

// AddResult describes the outcome of Store.Add.
type AddResult struct {
	Entry     Entry
	Seq       uint64
	Accepted  bool
	Duplicate bool
	Upgraded  bool // true when a duplicate short-window SMS enriched an existing entry in place
	Reason    string
}

type tombstone struct {
	entryID   string
	expiresAt time.Time
}

// Store holds in-memory OTPs with bounded capacity, strict TTL, dedupe tombstones,
// and monotonic mutation sequence numbers.
type Store struct {
	mu         sync.Mutex
	now        func() time.Time
	ttl        time.Duration
	maxItems   int
	seq        uint64
	items      []Entry
	tombstones map[string]tombstone
	stopCh     chan struct{}
	stopOnce   sync.Once
}

// NewStore creates a new in-memory OTP store and starts its background reaper.
func NewStore(ttlSeconds int, clock func() time.Time) *Store {
	if clock == nil {
		clock = time.Now
	}
	ttl := clampTTL(ttlSeconds)
	s := &Store{
		now:        clock,
		ttl:        ttl,
		maxItems:   MaxItems,
		items:      make([]Entry, 0, 16),
		tombstones: make(map[string]tombstone),
		stopCh:     make(chan struct{}),
	}
	go s.reaperLoop()
	return s
}

func clampTTL(sec int) time.Duration {
	if sec <= 0 {
		sec = DefaultTTLSeconds
	}
	if sec < MinTTLSeconds {
		sec = MinTTLSeconds
	}
	if sec > MaxTTLSeconds {
		sec = MaxTTLSeconds
	}
	return time.Duration(sec) * time.Second
}

// SetTTLSeconds updates the default TTL for newly ingested OTPs.
func (s *Store) SetTTLSeconds(sec int) {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.ttl = clampTTL(sec)
}

// TTL returns the current TTL duration.
func (s *Store) TTL() time.Duration {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.ttl
}

// Close stops the reaper and wipes all in-memory OTP records.
func (s *Store) Close() {
	s.stopOnce.Do(func() {
		close(s.stopCh)
	})
	s.mu.Lock()
	defer s.mu.Unlock()
	clear(s.items)
	s.items = nil
	clear(s.tombstones)
}

func (s *Store) reaperLoop() {
	ticker := time.NewTicker(15 * time.Second)
	defer ticker.Stop()
	for {
		select {
		case <-s.stopCh:
			return
		case <-ticker.C:
			s.mu.Lock()
			s.evictLocked(s.now())
			s.mu.Unlock()
		}
	}
}

func (s *Store) evictLocked(now time.Time) {
	kept := s.items[:0]
	for _, it := range s.items {
		if now.Before(it.ExpiresAt) {
			kept = append(kept, it)
		}
	}
	// Zero out evicted tail references so GC reclaims OTP strings promptly.
	for i := len(kept); i < len(s.items); i++ {
		s.items[i] = Entry{}
	}
	s.items = kept

	for k, tb := range s.tombstones {
		if !now.Before(tb.expiresAt) {
			delete(s.tombstones, k)
		}
	}
}

// Add ingests a new OTP idempotently, applying server-side TTL and tombstone deduplication.
func (s *Store) Add(req IngestRequest) AddResult {
	s.mu.Lock()
	defer s.mu.Unlock()

	now := s.now().UTC()
	s.evictLocked(now)

	// Resolve per-OTP effective TTL: honor explicitly parsed validity when present, else server default TTL.
	effectiveTTL := s.ttl
	if parsedSec, ok := ClampParsedTTL(req.TTLSeconds); ok {
		effectiveTTL = time.Duration(parsedSec) * time.Second
	}

	// Clamp monotonic age to prevent skewed clocks from extending TTL.
	age := time.Duration(req.AgeSeconds) * time.Second
	if age < 0 {
		age = 0
	}
	if age >= effectiveTTL {
		return AddResult{Accepted: false, Reason: "expired", Seq: s.seq}
	}

	tbDur := effectiveTTL
	if tbDur < 10*time.Minute {
		tbDur = 10 * time.Minute
	}
	candidateExpiresAt := now.Add(effectiveTTL - age)

	if req.DedupeKey != "" {
		if tb, exists := s.tombstones[req.DedupeKey]; exists && now.Before(tb.expiresAt) {
			// Return existing active item if still alive; otherwise acknowledge duplicate without resurrecting deleted/cleared entry.
			for _, it := range s.items {
				if it.ID == tb.entryID {
					return AddResult{Entry: cloneEntry(it), Seq: s.seq, Accepted: true, Duplicate: true}
				}
			}
			return AddResult{Seq: s.seq, Accepted: true, Duplicate: true, Reason: "previously_deleted"}
		}
	}

	// Short-window semantic merge applies to SMS/simulated pushes (e.g. dual-SIM, retry without messageId,
	// or notification-fallback followed by full SMS broadcast), NOT to real email messages which carry
	// exact mailbox/UID/messageID identity and independent MailRef.
	if req.Channel != "email" || req.Simulated {
		cleanCode := strings.TrimSpace(req.Code)
		cleanIssuer := strings.TrimSpace(req.Issuer)
		cleanSource := strings.TrimSpace(req.SourceLabel)
		cleanSourceDeviceID := strings.TrimSpace(req.SourceDeviceID)
		for i := range s.items {
			it := &s.items[i]
			if it.Code == cleanCode && it.Channel == req.Channel &&
				it.Simulated == req.Simulated &&
				now.Sub(it.ReceivedAt) <= 30*time.Second &&
				issuersCompatibleForMerge(it.Issuer, cleanIssuer) {
				tbExp := now.Add(tbDur)
				if it.ExpiresAt.After(tbExp) {
					tbExp = it.ExpiresAt
				}
				if req.DedupeKey != "" {
					s.tombstones[req.DedupeKey] = tombstone{
						entryID:   it.ID,
						expiresAt: tbExp,
					}
				}
				if it.DedupeKey != "" {
					if prev, ok := s.tombstones[it.DedupeKey]; !ok || tbExp.After(prev.expiresAt) {
						s.tombstones[it.DedupeKey] = tombstone{
							entryID:   it.ID,
							expiresAt: tbExp,
						}
					}
				}
				// NEVER merge/upgrade an already-used entry (prevents re-broadcasting used OTPs as otp.new).
				if it.UsedAt != nil {
					return AddResult{
						Entry:     cloneEntry(*it),
						Seq:       s.seq,
						Accepted:  true,
						Duplicate: true,
						Upgraded:  false,
						Reason:    "already_used",
					}
				}
				upgraded := false
				if effectiveTTL > it.effectiveTTL && candidateExpiresAt.After(it.ExpiresAt) {
					it.effectiveTTL = effectiveTTL
					it.ExpiresAt = candidateExpiresAt
					upgraded = true
				}
				if !isRichBrandIssuer(it.Issuer) && isRichBrandIssuer(cleanIssuer) {
					it.Issuer = cleanIssuer
					upgraded = true
				}
				if (!strings.Contains(it.SourceLabel, "(SIM") && strings.Contains(cleanSource, "(SIM")) ||
					(it.SourceLabel == "" && cleanSource != "") {
					it.SourceLabel = cleanSource
					upgraded = true
				}
				if it.SourceDeviceID == "" && cleanSourceDeviceID != "" {
					it.SourceDeviceID = cleanSourceDeviceID
					upgraded = true
				}
				if len(req.DomainHints) > 0 {
					mergedHints, hintsChanged := mergeUniqueStrings(it.DomainHints, req.DomainHints)
					if hintsChanged {
						it.DomainHints = mergedHints
						upgraded = true
					}
				}
				if !it.Redacted && !req.Redacted && len(req.Snippet) > len(it.Snippet) {
					it.Snippet = req.Snippet
					upgraded = true
				}

				if upgraded {
					s.seq++
				}
				return AddResult{
					Entry:     cloneEntry(*it),
					Seq:       s.seq,
					Accepted:  true,
					Duplicate: true,
					Upgraded:  upgraded,
				}
			}
		}
	}

	expiresAt := candidateExpiresAt
	snippet := req.Snippet
	if req.Redacted {
		snippet = ""
	}

	var mailRefCopy *MailRef
	if req.MailRef != nil {
		mr := *req.MailRef
		mailRefCopy = &mr
	}

	s.seq++
	entry := Entry{
		ID:              newID(),
		DedupeKey:       req.DedupeKey,
		Code:            strings.TrimSpace(req.Code),
		Channel:         req.Channel,
		SourceLabel:     req.SourceLabel,
		SourceDeviceID:  strings.TrimSpace(req.SourceDeviceID),
		Issuer:          strings.TrimSpace(req.Issuer),
		DomainHints:     append([]string(nil), req.DomainHints...),
		Sender:          strings.TrimSpace(req.Sender),
		Snippet:         snippet,
		Redacted:        req.Redacted,
		Simulated:       req.Simulated,
		FromSpam:        req.FromSpam,
		SourceTimestamp: req.SourceTimestamp,
		ReceivedAt:      now,
		ExpiresAt:       expiresAt,
		UsedAt:          nil,
		MailRef:         mailRefCopy,
		effectiveTTL:    effectiveTTL,
	}

	s.items = append(s.items, entry)
	if len(s.items) > s.maxItems {
		s.items[0] = Entry{}
		s.items = s.items[1:]
	}

	if req.DedupeKey != "" {
		s.tombstones[req.DedupeKey] = tombstone{
			entryID:   entry.ID,
			expiresAt: now.Add(tbDur),
		}
	}

	return AddResult{
		Entry:    cloneEntry(entry),
		Seq:      s.seq,
		Accepted: true,
	}
}

// List returns active (non-expired) OTPs annotated & sorted for the optional page domain.
func (s *Store) List(domain string, includeUsed bool) ([]Entry, uint64) {
	s.mu.Lock()
	defer s.mu.Unlock()

	now := s.now().UTC()
	s.evictLocked(now)

	normDomain := NormalizeDomain(domain)
	rootDomain := RootDomain(normDomain)

	out := make([]Entry, 0, len(s.items))
	for _, it := range s.items {
		if !includeUsed && it.UsedAt != nil {
			continue
		}
		cp := cloneEntry(it)
		if normDomain != "" {
			cp.MatchScore, cp.MatchConfidence = scoreDomainMatch(cp, normDomain, rootDomain)
		}
		out = append(out, cp)
	}

	sort.Slice(out, func(i, j int) bool {
		if out[i].MatchScore != out[j].MatchScore {
			return out[i].MatchScore > out[j].MatchScore
		}
		return out[i].ReceivedAt.After(out[j].ReceivedAt)
	})
	return out, s.seq
}

// Latest returns the most recently received unused active OTP if any.
func (s *Store) Latest() (Entry, bool) {
	items, _ := s.List("", false)
	if len(items) == 0 {
		return Entry{}, false
	}
	return items[0], true
}

// Get returns a single active (non-expired) OTP by exact ID if present.
func (s *Store) Get(id string) (Entry, bool) {
	if strings.TrimSpace(id) == "" {
		return Entry{}, false
	}
	s.mu.Lock()
	defer s.mu.Unlock()

	now := s.now().UTC()
	s.evictLocked(now)

	for i := range s.items {
		if s.items[i].ID == id {
			return cloneEntry(s.items[i]), true
		}
	}
	return Entry{}, false
}

// MarkUsed atomically marks an OTP as used. Only the first call transitions usedAt
// and returns changed=true, preventing concurrent browser tabs from double-submitting.
func (s *Store) MarkUsed(id string) (entry Entry, seq uint64, changed bool, found bool) {
	s.mu.Lock()
	defer s.mu.Unlock()

	now := s.now().UTC()
	s.evictLocked(now)

	for i := range s.items {
		if s.items[i].ID == id {
			if s.items[i].UsedAt == nil {
				t := now
				s.items[i].UsedAt = &t
				s.seq++
				return cloneEntry(s.items[i]), s.seq, true, true
			}
			return cloneEntry(s.items[i]), s.seq, false, true
		}
	}
	return Entry{}, s.seq, false, false
}

// Delete removes one OTP from active memory while keeping its dedupe tombstone alive.
func (s *Store) Delete(id string) (seq uint64, deleted bool) {
	s.mu.Lock()
	defer s.mu.Unlock()

	now := s.now().UTC()
	s.evictLocked(now)

	for i := range s.items {
		if s.items[i].ID == id {
			copy(s.items[i:], s.items[i+1:])
			s.items[len(s.items)-1] = Entry{}
			s.items = s.items[:len(s.items)-1]
			s.seq++
			return s.seq, true
		}
	}
	return s.seq, false
}

// Clear wipes all active OTPs while preserving dedupe tombstones until expiry.
func (s *Store) Clear() uint64 {
	s.mu.Lock()
	defer s.mu.Unlock()

	for i := range s.items {
		s.items[i] = Entry{}
	}
	s.items = s.items[:0]
	s.seq++
	return s.seq
}

// Seq returns the current monotonic mutation sequence number.
func (s *Store) Seq() uint64 {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.seq
}

func scoreDomainMatch(e Entry, normDomain, rootDomain string) (int, string) {
	for _, h := range e.DomainHints {
		nh := NormalizeDomain(h)
		if nh == "" {
			continue
		}
		if nh == normDomain {
			return 100, "high"
		}
		if rootDomain != "" && RootDomain(nh) == rootDomain {
			return 90, "high"
		}
	}
	// Check issuer token against root domain label (e.g., issuer "Cloudflare" vs "cloudflare.com").
	if e.Issuer != "" && rootDomain != "" {
		issuerLow := strings.ToLower(strings.TrimSpace(e.Issuer))
		brand := strings.Split(rootDomain, ".")[0]
		if len(brand) >= 3 && (issuerLow == brand || strings.Contains(issuerLow, brand)) {
			return 75, "high"
		}
		if len(issuerLow) >= 3 && strings.Contains(rootDomain, issuerLow) {
			return 60, "medium"
		}
	}
	return 0, "none"
}

func cloneEntry(e Entry) Entry {
	cp := e
	if e.DomainHints != nil {
		cp.DomainHints = append([]string(nil), e.DomainHints...)
	}
	if e.SourceTimestamp != nil {
		t := *e.SourceTimestamp
		cp.SourceTimestamp = &t
	}
	if e.UsedAt != nil {
		t := *e.UsedAt
		cp.UsedAt = &t
	}
	if e.MailRef != nil {
		mr := *e.MailRef
		cp.MailRef = &mr
	}
	return cp
}

func newID() string {
	var b [10]byte
	_, _ = rand.Read(b[:])
	return "otp_" + hex.EncodeToString(b[:])
}

var genericSMSIssuerPlaceholders = map[string]bool{
	"信息": true, "短信": true, "短消息": true, "验证消息": true, "验证码": true,
	"服务信息": true, "服务通知": true, "系统信息": true, "通知信息": true, "手机短信": true,
	"messages": true, "messaging": true, "sms": true, "message": true, "verification": true,
}

func isRichBrandIssuer(raw string) bool {
	s := strings.TrimSpace(raw)
	if s == "" {
		return false
	}
	if genericSMSIssuerPlaceholders[strings.ToLower(s)] {
		return false
	}
	digitsOnly := true
	for _, r := range s {
		if (r >= '0' && r <= '9') || r == '+' || r == '-' || r == ' ' {
			continue
		}
		digitsOnly = false
		break
	}
	return !digitsOnly
}

func issuersCompatibleForMerge(existing, incoming string) bool {
	a := strings.ToLower(strings.TrimSpace(existing))
	b := strings.ToLower(strings.TrimSpace(incoming))
	if a == b {
		return true
	}
	if !isRichBrandIssuer(existing) || !isRichBrandIssuer(incoming) {
		return true
	}
	return strings.Contains(a, b) || strings.Contains(b, a)
}

func mergeUniqueStrings(existing, incoming []string) ([]string, bool) {
	seen := make(map[string]bool, len(existing)+len(incoming))
	out := make([]string, 0, len(existing)+len(incoming))
	for _, s := range existing {
		low := strings.ToLower(strings.TrimSpace(s))
		if low != "" && !seen[low] {
			seen[low] = true
			out = append(out, s)
		}
	}
	changed := false
	for _, s := range incoming {
		low := strings.ToLower(strings.TrimSpace(s))
		if low != "" && !seen[low] {
			seen[low] = true
			out = append(out, s)
			changed = true
		}
	}
	return out, changed
}
