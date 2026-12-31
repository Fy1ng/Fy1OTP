package mail

import (
	"bytes"
	"context"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/mail"
	"net/url"
	"strconv"
	"strings"
	"time"

	"github.com/fy1ng/fy1otp/internal/config"
	"github.com/fy1ng/fy1otp/internal/netutil"
	"github.com/fy1ng/fy1otp/internal/oauth"
	"github.com/fy1ng/fy1otp/internal/otp"
)

// Package-level defaults (overridable in unit tests with local httptest servers).
var (
	gmailAPIBaseURL   = "https://gmail.googleapis.com/gmail/v1"
	gmailPollInterval = 4 * time.Second
)

var (
	errGmailResponseTooLarge = errors.New("Gmail API response exceeds size limit")
)

const (
	gmailMaxHistoryPages   = 10
	gmailMaxResponseBytes  = 4 * 1024 * 1024
	gmailMaxSeenMsgIDCache = 512
	gmailScopeWarnText     = "当前 Gmail 授权范围不足以标记已读 (需要 gmail.modify 权限), 请点击重新授权"
)

type gmailCursorState struct {
	lastHistoryID          string
	pendingStartID         string
	pendingPageToken       string
	pendingLatestHistoryID string
	targetLabelID          string
	targetLabelResolvedFor string
	seen                   map[string]struct{}
	seenOrder              []string
	initialized            bool
	scopeWarned            bool
}

func (c *gmailCursorState) clearPending() {
	c.pendingStartID = ""
	c.pendingPageToken = ""
	c.pendingLatestHistoryID = ""
}

func (c *gmailCursorState) isSeen(id string) bool {
	if c.seen == nil {
		return false
	}
	_, ok := c.seen[id]
	return ok
}

func (c *gmailCursorState) markProcessed(id string) {
	if id == "" {
		return
	}
	if c.seen == nil {
		c.seen = make(map[string]struct{})
	}
	if _, exists := c.seen[id]; exists {
		return
	}
	c.seen[id] = struct{}{}
	c.seenOrder = append(c.seenOrder, id)
	if len(c.seenOrder) > gmailMaxSeenMsgIDCache {
		prune := len(c.seenOrder) / 2
		for _, old := range c.seenOrder[:prune] {
			delete(c.seen, old)
		}
		c.seenOrder = append([]string(nil), c.seenOrder[prune:]...)
	}
}

type gmailAPIError struct {
	StatusCode int
	Reason     string
	Message    string
}

func (e *gmailAPIError) Error() string {
	if e.Reason != "" {
		return fmt.Sprintf("Gmail API error (%d %s): %s", e.StatusCode, e.Reason, e.Message)
	}
	return fmt.Sprintf("Gmail API error (%d): %s", e.StatusCode, e.Message)
}

func (e *gmailAPIError) isInsufficientScope() bool {
	if e == nil || e.StatusCode != http.StatusForbidden {
		return false
	}
	r := strings.ToLower(e.Reason + " " + e.Message)
	return strings.Contains(r, "insufficientpermissions") ||
		strings.Contains(r, "insufficient authentication scopes") ||
		strings.Contains(r, "access_token_scope_insufficient")
}

type gmailProfileResp struct {
	EmailAddress  string `json:"emailAddress"`
	MessagesTotal int64  `json:"messagesTotal"`
	HistoryID     string `json:"historyId"`
}

type gmailLabelsListResp struct {
	Labels []struct {
		ID   string `json:"id"`
		Name string `json:"name"`
		Type string `json:"type"`
	} `json:"labels"`
}

type gmailListMessagesResp struct {
	Messages []struct {
		ID string `json:"id"`
	} `json:"messages"`
}

type gmailHistoryResp struct {
	History       []gmailHistoryRecord `json:"history"`
	NextPageToken string               `json:"nextPageToken"`
	HistoryID     string               `json:"historyId"`
}

type gmailHistoryRecord struct {
	ID            string `json:"id"`
	MessagesAdded []struct {
		Message struct {
			ID       string   `json:"id"`
			LabelIDs []string `json:"labelIds"`
		} `json:"message"`
	} `json:"messagesAdded"`
	LabelsAdded []struct {
		Message struct {
			ID       string   `json:"id"`
			LabelIDs []string `json:"labelIds"`
		} `json:"message"`
		LabelIDs []string `json:"labelIds"`
	} `json:"labelsAdded"`
}

type gmailMessageResp struct {
	ID           string            `json:"id"`
	LabelIDs     []string          `json:"labelIds"`
	InternalDate string            `json:"internalDate"` // Unix milliseconds as decimal string
	Payload      *gmailMessagePart `json:"payload"`
}

type gmailMessagePart struct {
	MimeType string `json:"mimeType"`
	Filename string `json:"filename"`
	Headers  []struct {
		Name  string `json:"name"`
		Value string `json:"value"`
	} `json:"headers"`
	Body struct {
		AttachmentID string `json:"attachmentId"`
		Size         int    `json:"size"`
		Data         string `json:"data"`
	} `json:"body"`
	Parts []*gmailMessagePart `json:"parts"`
}

func newGmailHTTPClient(proxyURL string, timeout time.Duration) (*http.Client, error) {
	return netutil.NewUpstreamHTTPSClient(proxyURL, timeout)
}

func parseGmailError(statusCode int, body []byte) *gmailAPIError {
	var parsed struct {
		Error struct {
			Message string `json:"message"`
			Status  string `json:"status"`
			Errors  []struct {
				Reason  string `json:"reason"`
				Message string `json:"message"`
			} `json:"errors"`
		} `json:"error"`
	}
	gErr := &gmailAPIError{StatusCode: statusCode}
	if json.Unmarshal(body, &parsed) == nil && parsed.Error.Message != "" {
		gErr.Message = parsed.Error.Message
		if len(parsed.Error.Errors) > 0 && parsed.Error.Errors[0].Reason != "" {
			gErr.Reason = parsed.Error.Errors[0].Reason
		} else {
			gErr.Reason = parsed.Error.Status
		}
	} else {
		gErr.Message = strings.TrimSpace(string(body))
	}
	return gErr
}

func (w *Worker) gmailDoJSON(ctx context.Context, httpClient *http.Client, method, pathWithQuery string, reqBody any, out any) (bool, error) {
	tok, isAuthErr, err := w.ensureAccessToken(ctx, false)
	if err != nil {
		return isAuthErr, err
	}

	for attempt := 0; attempt < 2; attempt++ {
		var bodyReader io.Reader
		if reqBody != nil {
			b, err := json.Marshal(reqBody)
			if err != nil {
				return false, err
			}
			bodyReader = bytes.NewReader(b)
		}
		req, err := http.NewRequestWithContext(ctx, method, gmailAPIBaseURL+pathWithQuery, bodyReader)
		if err != nil {
			return false, err
		}
		req.Header.Set("Authorization", "Bearer "+tok)
		if reqBody != nil {
			req.Header.Set("Content-Type", "application/json")
		}

		resp, err := httpClient.Do(req)
		if err != nil {
			return false, err
		}
		raw, readErr := io.ReadAll(io.LimitReader(resp.Body, gmailMaxResponseBytes+1))
		resp.Body.Close()
		if readErr != nil {
			return false, readErr
		}

		if resp.StatusCode == http.StatusUnauthorized && attempt == 0 {
			// Force singleflight refresh once on HTTP 401.
			tok, isAuthErr, err = w.ensureAccessToken(ctx, true)
			if err != nil {
				return isAuthErr, err
			}
			continue
		}

		if resp.StatusCode < 200 || resp.StatusCode >= 300 {
			errBody := raw
			if len(errBody) > 64*1024 {
				errBody = errBody[:64*1024]
			}
			gErr := parseGmailError(resp.StatusCode, errBody)
			return resp.StatusCode == http.StatusUnauthorized, gErr
		}

		if int64(len(raw)) > gmailMaxResponseBytes {
			return false, errGmailResponseTooLarge
		}

		if out != nil && len(raw) > 0 {
			if err := json.Unmarshal(raw, out); err != nil {
				return false, fmt.Errorf("decode Gmail API response: %w", err)
			}
		}
		return false, nil
	}
	return true, errors.New("Gmail API unauthorized after token refresh")
}

func (w *Worker) gmailTargetLabelID() string {
	if strings.TrimSpace(w.gmailCursor.targetLabelID) != "" {
		return w.gmailCursor.targetLabelID
	}
	return "INBOX"
}

func (w *Worker) resolveGmailTargetLabel(ctx context.Context, httpClient *http.Client) (bool, error) {
	mb := w.effectiveMailbox()
	if strings.EqualFold(mb, "INBOX") {
		w.gmailCursor.targetLabelID = "INBOX"
		w.gmailCursor.targetLabelResolvedFor = mb
		return false, nil
	}
	if w.gmailCursor.targetLabelID != "" && w.gmailCursor.targetLabelResolvedFor == mb {
		return false, nil
	}
	var labelsResp gmailLabelsListResp
	isAuth, err := w.gmailDoJSON(ctx, httpClient, http.MethodGet, "/users/me/labels", nil, &labelsResp)
	if err != nil {
		return isAuth, err
	}
	resolved, ok := matchGmailLabelID(labelsResp, mb)
	if !ok {
		return false, fmt.Errorf("Gmail 中未找到监听标签 %q, 请检查邮箱「监听文件夹」配置", mb)
	}
	w.gmailCursor.targetLabelID = resolved
	w.gmailCursor.targetLabelResolvedFor = mb
	return false, nil
}

func matchGmailLabelID(resp gmailLabelsListResp, mailbox string) (string, bool) {
	target := strings.TrimSpace(mailbox)
	if target == "" || strings.EqualFold(target, "INBOX") {
		return "INBOX", true
	}
	for _, l := range resp.Labels {
		if l.ID == target || l.Name == target {
			return l.ID, true
		}
	}
	for _, l := range resp.Labels {
		if strings.EqualFold(l.Name, target) || strings.EqualFold(l.ID, target) {
			return l.ID, true
		}
	}
	return "", false
}

func (w *Worker) runGmailSession(ctx context.Context) (bool, error) {
	httpClient, err := newGmailHTTPClient(w.effectiveProxy(), 20*time.Second)
	if err != nil {
		return false, err
	}

	// Step 1: Verify authorized Gmail identity and capture baseline historyId (H0).
	var profile gmailProfileResp
	isAuth, err := w.gmailDoJSON(ctx, httpClient, http.MethodGet, "/users/me/profile", nil, &profile)
	if err != nil {
		return isAuth, err
	}
	if w.account.Email != "" && profile.EmailAddress != "" &&
		!strings.EqualFold(strings.TrimSpace(profile.EmailAddress), strings.TrimSpace(w.account.Email)) {
		return true, fmt.Errorf("已授权的 Gmail (%s) 与配置的邮箱 (%s) 不一致, 请使用对应账号重新授权", profile.EmailAddress, w.account.Email)
	}
	if strings.TrimSpace(profile.HistoryID) == "" {
		return false, errors.New("Gmail profile response missing historyId")
	}

	// Step 1.5: Resolve target Gmail label (zero extra API call for default INBOX).
	if isAuth, err := w.resolveGmailTargetLabel(ctx, httpClient); err != nil {
		return isAuth, err
	}

	// Step 2: Bounded startup catch-up on initial connect (or if uninitialized).
	if !w.gmailCursor.initialized {
		if isAuth, err := w.gmailCatchupInbox(ctx, httpClient, true); err != nil {
			return isAuth, err
		}
		w.gmailCursor.lastHistoryID = profile.HistoryID
		w.gmailCursor.clearPending()
		w.gmailCursor.initialized = true
	}

	statusErr := ""
	if w.gmailCursor.scopeWarned {
		statusErr = gmailScopeWarnText
	}
	w.markSessionHealthy()
	w.mgr.setStatus(w.account.ID, StatePolling, "gmail_api", statusErr)
	w.mgr.markSynced(w.account.ID)

	ticker := time.NewTicker(gmailPollInterval)
	defer ticker.Stop()

	for {
		w.drainGmailMarkRead(ctx, httpClient)

		select {
		case <-ctx.Done():
			return false, ctx.Err()
		case <-w.wakeCh:
			w.drainGmailMarkRead(ctx, httpClient)
			if isAuth, err := w.syncGmailHistory(ctx, httpClient); err != nil {
				return isAuth, err
			}
		case <-ticker.C:
			w.drainGmailMarkRead(ctx, httpClient)
			if isAuth, err := w.syncGmailHistory(ctx, httpClient); err != nil {
				return isAuth, err
			}
		}
	}
}

func (w *Worker) gmailCatchupInbox(ctx context.Context, httpClient *http.Client, isStartup bool) (bool, error) {
	targetLabel := w.gmailTargetLabelID()
	targetIncludeSpamTrash := strings.EqualFold(targetLabel, "SPAM") || strings.EqualFold(targetLabel, "TRASH")
	if isAuth, err := w.gmailCatchupLabel(ctx, httpClient, targetLabel, targetIncludeSpamTrash, isStartup); err != nil {
		return isAuth, err
	}
	// When global spam monitoring is enabled, also catch up recent SPAM messages (requires includeSpamTrash=true).
	if w.mgr.monitorSpam() && !strings.EqualFold(targetLabel, "SPAM") {
		if isAuth, err := w.gmailCatchupLabel(ctx, httpClient, "SPAM", true, isStartup); err != nil {
			return isAuth, err
		}
	}
	return false, nil
}

func (w *Worker) gmailCatchupLabel(ctx context.Context, httpClient *http.Client, labelID string, includeSpamTrash bool, isStartup bool) (bool, error) {
	var listResp gmailListMessagesResp
	q := fmt.Sprintf("/users/me/messages?labelIds=%s&maxResults=%d", url.QueryEscape(labelID), maxStartupCatchupMsgs)
	if includeSpamTrash {
		q += "&includeSpamTrash=true"
	}
	if isAuth, err := w.gmailDoJSON(ctx, httpClient, http.MethodGet, q, nil, &listResp); err != nil {
		return isAuth, err
	}
	// Process oldest-to-newest among the bounded catchup set.
	for i := len(listResp.Messages) - 1; i >= 0; i-- {
		if ctx.Err() != nil {
			return false, ctx.Err()
		}
		msgID := listResp.Messages[i].ID
		if msgID == "" || w.gmailCursor.isSeen(msgID) {
			continue
		}
		if isAuth, err := w.fetchAndProcessGmailMsg(ctx, httpClient, msgID, isStartup); err != nil {
			return isAuth, err
		}
	}
	return false, nil
}

func (w *Worker) syncGmailHistory(ctx context.Context, httpClient *http.Client) (bool, error) {
	targetLabel := w.gmailTargetLabelID()
	monitorSpam := w.mgr.monitorSpam()

	startID := w.gmailCursor.lastHistoryID
	pageToken := ""
	latestHistoryID := startID
	if w.gmailCursor.pendingStartID != "" && w.gmailCursor.pendingPageToken != "" {
		startID = w.gmailCursor.pendingStartID
		pageToken = w.gmailCursor.pendingPageToken
		latestHistoryID = w.gmailCursor.pendingLatestHistoryID
		if historyIDGreater(w.gmailCursor.lastHistoryID, latestHistoryID) {
			latestHistoryID = w.gmailCursor.lastHistoryID
		}
	}
	if startID == "" {
		return w.rebaselineGmailHistory(ctx, httpClient)
	}

	candidateSet := make(map[string]struct{})
	var candidateOrder []string
	addCandidate := func(id string) {
		if id == "" || w.gmailCursor.isSeen(id) {
			return
		}
		if _, exists := candidateSet[id]; exists {
			return
		}
		candidateSet[id] = struct{}{}
		candidateOrder = append(candidateOrder, id)
	}

	matchesMonitoredLabel := func(labels []string) bool {
		if hasString(labels, targetLabel) {
			return true
		}
		return monitorSpam && hasString(labels, "SPAM")
	}

	nextPageToken := ""
	completedAllPages := false

	// Paginate up to gmailMaxHistoryPages using the SAME original startHistoryId.
	// Never advance lastHistoryID until nextPageToken is exhausted AND all candidates succeed.
	// When monitorSpam is enabled, omit labelId so a single history.list call captures BOTH targetLabel and SPAM.
	for page := 0; page < gmailMaxHistoryPages; page++ {
		params := url.Values{}
		params.Set("startHistoryId", startID)
		if !monitorSpam || strings.EqualFold(targetLabel, "SPAM") {
			params.Set("labelId", targetLabel)
		}
		params.Add("historyTypes", "messageAdded")
		params.Add("historyTypes", "labelAdded")
		params.Set("maxResults", "100")
		if pageToken != "" {
			params.Set("pageToken", pageToken)
		}

		var hResp gmailHistoryResp
		isAuth, err := w.gmailDoJSON(ctx, httpClient, http.MethodGet, "/users/me/history?"+params.Encode(), nil, &hResp)
		if err != nil {
			var gErr *gmailAPIError
			if errors.As(err, &gErr) && gErr.StatusCode == http.StatusNotFound {
				// startHistoryId expired or invalid -> safely re-baseline via profile + bounded catch-up.
				w.gmailCursor.clearPending()
				return w.rebaselineGmailHistory(ctx, httpClient)
			}
			return isAuth, err
		}

		if historyIDGreater(hResp.HistoryID, latestHistoryID) {
			latestHistoryID = hResp.HistoryID
		}

		for _, rec := range hResp.History {
			for _, ma := range rec.MessagesAdded {
				if len(ma.Message.LabelIDs) == 0 || matchesMonitoredLabel(ma.Message.LabelIDs) {
					addCandidate(ma.Message.ID)
				}
			}
			for _, la := range rec.LabelsAdded {
				if matchesMonitoredLabel(la.LabelIDs) {
					addCandidate(la.Message.ID)
				}
			}
		}

		nextPageToken = hResp.NextPageToken
		if nextPageToken == "" {
			completedAllPages = true
			break
		}
		pageToken = nextPageToken
	}

	// Fetch and process every candidate BEFORE advancing lastHistoryID or saving pendingPageToken
	// so transient failures retry cleanly without skipping pages or messages.
	for _, msgID := range candidateOrder {
		if ctx.Err() != nil {
			return false, ctx.Err()
		}
		if isAuth, err := w.fetchAndProcessGmailMsg(ctx, httpClient, msgID, false); err != nil {
			return isAuth, err
		}
	}

	if completedAllPages {
		w.gmailCursor.clearPending()
		if historyIDGreater(latestHistoryID, w.gmailCursor.lastHistoryID) {
			w.gmailCursor.lastHistoryID = latestHistoryID
		}
	} else {
		// More history pages remain: preserve lastHistoryID and resume from nextPageToken on next cycle.
		w.gmailCursor.pendingStartID = startID
		w.gmailCursor.pendingPageToken = nextPageToken
		w.gmailCursor.pendingLatestHistoryID = latestHistoryID
	}
	w.mgr.markSynced(w.account.ID)
	return false, nil
}

func (w *Worker) rebaselineGmailHistory(ctx context.Context, httpClient *http.Client) (bool, error) {
	w.gmailCursor.clearPending()
	var profile gmailProfileResp
	if isAuth, err := w.gmailDoJSON(ctx, httpClient, http.MethodGet, "/users/me/profile", nil, &profile); err != nil {
		return isAuth, err
	}
	if isAuth, err := w.gmailCatchupInbox(ctx, httpClient, false); err != nil {
		return isAuth, err
	}
	if profile.HistoryID != "" {
		w.gmailCursor.lastHistoryID = profile.HistoryID
	}
	w.gmailCursor.initialized = true
	w.mgr.markSynced(w.account.ID)
	return false, nil
}

func (w *Worker) fetchAndProcessGmailMsg(ctx context.Context, httpClient *http.Client, msgID string, isStartup bool) (bool, error) {
	var msg gmailMessageResp
	path := fmt.Sprintf("/users/me/messages/%s?format=full", url.PathEscape(msgID))
	isAuth, err := w.gmailDoJSON(ctx, httpClient, http.MethodGet, path, nil, &msg)
	if err != nil {
		var gErr *gmailAPIError
		if errors.As(err, &gErr) && gErr.StatusCode == http.StatusNotFound {
			// Single message disappeared/deleted -> skip without resetting mailbox cursor.
			w.gmailCursor.markProcessed(msgID)
			return false, nil
		}
		if errors.Is(err, errGmailResponseTooLarge) {
			// Oversized message JSON (>4 MiB) -> skip deterministically so sync never wedges.
			w.gmailCursor.markProcessed(msgID)
			return false, nil
		}
		return isAuth, err
	}

	targetLabel := w.gmailTargetLabelID()
	monitorSpam := w.mgr.monitorSpam()
	inTarget := hasString(msg.LabelIDs, targetLabel)
	hasSpamLabel := hasString(msg.LabelIDs, "SPAM")
	monitoredViaSpam := monitorSpam && hasSpamLabel

	// Only process messages currently in targetLabel (or SPAM when global monitorSpam is enabled)
	// and never drafts/trash (unless explicitly targeted).
	// Intentionally do NOT markProcessed here so if a monitored label is later added via labelsAdded,
	// the message can still be fetched and extracted cleanly.
	if (!inTarget && !monitoredViaSpam) ||
		(!strings.EqualFold(targetLabel, "DRAFT") && hasString(msg.LabelIDs, "DRAFT")) ||
		(!strings.EqualFold(targetLabel, "TRASH") && hasString(msg.LabelIDs, "TRASH")) ||
		(!monitorSpam && !strings.EqualFold(targetLabel, "SPAM") && hasSpamLabel) {
		return false, nil
	}
	// Source classification is strictly based on whether the message carries Gmail's SPAM label,
	// even if it also carries a custom target label or the user directly targeted SPAM.
	isSpam := hasSpamLabel

	now := time.Now()
	ttl := w.mgr.otpStore.TTL()
	// On startup keep the tight catchup cap; during live delta sync allow up to MaxParsedTTLSeconds
	// before body extraction so long-validity OTP emails (e.g. 30 min) are not dropped before TTL parsing.
	catchupWindow := time.Duration(otp.MaxParsedTTLSeconds) * time.Second
	if isStartup {
		catchupWindow = ttl
		if catchupWindow > maxStartupCatchupDur {
			catchupWindow = maxStartupCatchupDur
		}
	}

	var internalDate time.Time
	if ms, err := strconv.ParseInt(strings.TrimSpace(msg.InternalDate), 10, 64); err == nil && ms > 0 {
		internalDate = time.UnixMilli(ms).UTC()
		if now.Sub(internalDate) > catchupWindow {
			w.gmailCursor.markProcessed(msgID)
			return false, nil
		}
	}

	fromAddr, fromName, subject, textBody, htmlBody := parseGmailFullMessage(msg.Payload)
	res := otp.Extract(otp.ExtractInput{
		Channel:    "email",
		Sender:     fromAddr,
		SenderName: fromName,
		Subject:    subject,
		TextBody:   textBody,
		HTMLBody:   htmlBody,
	})
	if !res.Found {
		w.gmailCursor.markProcessed(msgID)
		return false, nil
	}

	ageSec := 0
	var srcTime *time.Time
	if !internalDate.IsZero() {
		t := internalDate.UTC()
		srcTime = &t
		if d := time.Since(internalDate); d > 0 {
			ageSec = int(d.Seconds())
		}
	}

	label := w.account.Name
	if label == "" {
		label = w.account.Email
	}
	if isSpam {
		label = label + " · 垃圾箱"
	}
	dedupeKey := fmt.Sprintf("gmail:%s:%s", w.account.ID, msgID)
	var mailRef *otp.MailRef
	if res.AutoMarkEligible {
		mbName := w.effectiveMailbox()
		if isSpam {
			mbName = "SPAM"
		}
		mailRef = &otp.MailRef{
			AccountID:      w.account.ID,
			AccountVersion: w.account.Version,
			Transport:      "gmail_rest",
			Mailbox:        mbName,
			GmailMsgID:     msgID,
		}
	}

	addRes := w.mgr.onOTPIngested(otp.IngestRequest{
		DedupeKey:       dedupeKey,
		Code:            res.Code,
		Channel:         "email",
		SourceLabel:     label,
		Issuer:          res.Issuer,
		DomainHints:     res.DomainHints,
		Sender:          fromAddr,
		Snippet:         res.Snippet,
		Redacted:        false,
		FromSpam:        isSpam,
		SourceTimestamp: srcTime,
		AgeSeconds:      ageSec,
		TTLSeconds:      res.TTLSeconds,
		MailRef:         mailRef,
	})

	// Mark processed locally before best-effort mark-read so modify failure never rolls back OTP or blocks cursor.
	w.gmailCursor.markProcessed(msgID)

	if addRes.Accepted && !addRes.Duplicate && res.AutoMarkEligible &&
		config.NormalizeMarkReadMode(w.account.MarkReadMode) == config.MarkReadOnExtract &&
		hasString(msg.LabelIDs, "UNREAD") {
		w.markGmailMsgRead(ctx, httpClient, msgID)
	}
	return false, nil
}

func (w *Worker) drainGmailMarkRead(ctx context.Context, httpClient *http.Client) {
	for {
		select {
		case ref := <-w.markReadCh:
			if ref.AccountID != w.account.ID || ref.AccountVersion != w.account.Version || ref.Transport != "gmail_rest" {
				continue
			}
			if config.NormalizeMarkReadMode(w.account.MarkReadMode) != config.MarkReadOnUsed {
				continue
			}
			if ref.GmailMsgID == "" {
				continue
			}
			w.markGmailMsgRead(ctx, httpClient, ref.GmailMsgID)
		default:
			return
		}
	}
}

func (w *Worker) markGmailMsgRead(ctx context.Context, httpClient *http.Client, msgID string) {
	if msgID == "" || config.NormalizeMarkReadMode(w.account.MarkReadMode) == config.MarkReadOff {
		return
	}
	modCtx, cancel := context.WithTimeout(ctx, 10*time.Second)
	defer cancel()

	path := fmt.Sprintf("/users/me/messages/%s/modify", url.PathEscape(msgID))
	payload := map[string][]string{"removeLabelIds": {"UNREAD"}}
	_, err := w.gmailDoJSON(modCtx, httpClient, http.MethodPost, path, payload, nil)
	if err != nil {
		var gErr *gmailAPIError
		if errors.As(err, &gErr) && gErr.isInsufficientScope() && !w.gmailCursor.scopeWarned {
			w.gmailCursor.scopeWarned = true
			w.mgr.setStatus(w.account.ID, StatePolling, "gmail_api", gmailScopeWarnText)
		}
		return
	}
	if w.gmailCursor.scopeWarned {
		w.gmailCursor.scopeWarned = false
		w.mgr.setStatus(w.account.ID, StatePolling, "gmail_api", "")
	}
}

func testGmailConnection(ctx context.Context, acc config.EmailAccount, proxyURL string, oauthMgr *oauth.Manager, cfgStore *config.Store) (string, error) {
	tok := acc.AccessToken
	if (tok == "" || acc.TokenExpiry <= time.Now().Unix()+60) && acc.RefreshToken != "" && oauthMgr != nil {
		refreshed, err := oauthMgr.RefreshSingleflight(ctx, acc.ID, acc.Version, oauth.ProviderGoogle, acc.OAuthClientID, acc.OAuthClientSecret, acc.RefreshToken, proxyURL)
		if err != nil {
			return "", fmt.Errorf("Google OAuth 令牌刷新失败: %w", err)
		}
		tok = refreshed.AccessToken
		if cfgStore != nil && acc.ID != "" {
			committed, err := cfgStore.UpdateAccountTokens(acc.ID, acc.Version, refreshed.AccessToken, refreshed.RefreshToken, refreshed.ExpiresAt, false)
			if err != nil {
				return "", err
			}
			if !committed {
				return "", errors.New("账号在测试期间已被修改, 请重试")
			}
		}
	}
	if tok == "" {
		return "", errors.New("账号尚未完成 Google OAuth 授权, 请先点击授权按钮")
	}

	httpClient, err := newGmailHTTPClient(proxyURL, 15*time.Second)
	if err != nil {
		return "", err
	}

	var profile gmailProfileResp
	for attempt := 0; attempt < 2; attempt++ {
		req, err := http.NewRequestWithContext(ctx, http.MethodGet, gmailAPIBaseURL+"/users/me/profile", nil)
		if err != nil {
			return "", err
		}
		req.Header.Set("Authorization", "Bearer "+tok)
		resp, err := httpClient.Do(req)
		if err != nil {
			return "", fmt.Errorf("连接 Gmail REST API 失败: %w", err)
		}
		raw, _ := io.ReadAll(io.LimitReader(resp.Body, 256*1024))
		resp.Body.Close()

		if resp.StatusCode == http.StatusUnauthorized && attempt == 0 && acc.RefreshToken != "" && oauthMgr != nil {
			refreshed, err := oauthMgr.RefreshSingleflight(ctx, acc.ID, acc.Version, oauth.ProviderGoogle, acc.OAuthClientID, acc.OAuthClientSecret, acc.RefreshToken, proxyURL)
			if err != nil {
				return "", fmt.Errorf("Google OAuth 令牌刷新失败: %w", err)
			}
			tok = refreshed.AccessToken
			if cfgStore != nil && acc.ID != "" {
				_, _ = cfgStore.UpdateAccountTokens(acc.ID, acc.Version, refreshed.AccessToken, refreshed.RefreshToken, refreshed.ExpiresAt, false)
			}
			continue
		}
		if resp.StatusCode != http.StatusOK {
			return "", parseGmailError(resp.StatusCode, raw)
		}
		if err := json.Unmarshal(raw, &profile); err != nil {
			return "", fmt.Errorf("解析 Gmail 响应失败: %w", err)
		}
		break
	}

	if acc.Email != "" && profile.EmailAddress != "" &&
		!strings.EqualFold(strings.TrimSpace(profile.EmailAddress), strings.TrimSpace(acc.Email)) {
		return "", fmt.Errorf("授权的 Gmail (%s) 与配置的邮箱 (%s) 不一致, 请重新授权", profile.EmailAddress, acc.Email)
	}

	// Verify non-INBOX custom label exists when configured.
	mb := strings.TrimSpace(acc.Mailbox)
	if mb != "" && !strings.EqualFold(mb, "INBOX") {
		req, err := http.NewRequestWithContext(ctx, http.MethodGet, gmailAPIBaseURL+"/users/me/labels", nil)
		if err != nil {
			return "", err
		}
		req.Header.Set("Authorization", "Bearer "+tok)
		resp, err := httpClient.Do(req)
		if err != nil {
			return "", fmt.Errorf("查询 Gmail 标签列表失败: %w", err)
		}
		raw, _ := io.ReadAll(io.LimitReader(resp.Body, 512*1024))
		resp.Body.Close()
		if resp.StatusCode != http.StatusOK {
			return "", parseGmailError(resp.StatusCode, raw)
		}
		var labelsResp gmailLabelsListResp
		if err := json.Unmarshal(raw, &labelsResp); err != nil {
			return "", fmt.Errorf("解析 Gmail 标签列表失败: %w", err)
		}
		if _, ok := matchGmailLabelID(labelsResp, mb); !ok {
			return "", fmt.Errorf("Gmail 中未找到监听标签 %q, 请检查邮箱「监听文件夹」配置", mb)
		}
	}

	modeText := "仅只读监测"
	switch config.NormalizeMarkReadMode(acc.MarkReadMode) {
	case config.MarkReadOnExtract:
		modeText = "提取验证码后自动标已读"
	case config.MarkReadOnUsed:
		modeText = "使用验证码后标已读"
	}
	return fmt.Sprintf("连接成功 (Gmail REST API 4s 轮询 · %s, 邮箱 %s, 共 %d 封邮件)", modeText, profile.EmailAddress, profile.MessagesTotal), nil
}

func parseGmailFullMessage(part *gmailMessagePart) (fromAddr, fromName, subject, textBody, htmlBody string) {
	if part == nil {
		return
	}
	for _, h := range part.Headers {
		switch strings.ToLower(strings.TrimSpace(h.Name)) {
		case "subject":
			if subject == "" {
				subject = strings.TrimSpace(h.Value)
			}
		case "from":
			if fromAddr == "" {
				rawFrom := strings.TrimSpace(h.Value)
				if parsed, err := mail.ParseAddress(rawFrom); err == nil {
					fromAddr = parsed.Address
					fromName = parsed.Name
				} else {
					fromAddr = rawFrom
				}
			}
		}
	}

	var textBuf, htmlBuf strings.Builder
	collectGmailParts(part, &textBuf, &htmlBuf, 0)
	textBody = textBuf.String()
	htmlBody = htmlBuf.String()
	return
}

func collectGmailParts(p *gmailMessagePart, textBuf, htmlBuf *strings.Builder, depth int) {
	if p == nil || depth > 12 {
		return
	}
	// Skip explicit attachments or remote attachment blobs.
	if p.Body.AttachmentID != "" || strings.TrimSpace(p.Filename) != "" {
		return
	}
	for _, h := range p.Headers {
		if strings.EqualFold(h.Name, "Content-Disposition") &&
			strings.HasPrefix(strings.ToLower(strings.TrimSpace(h.Value)), "attachment") {
			return
		}
	}

	mt := strings.ToLower(strings.TrimSpace(p.MimeType))
	if len(p.Parts) > 0 {
		for _, child := range p.Parts {
			collectGmailParts(child, textBuf, htmlBuf, depth+1)
		}
		return
	}

	if p.Body.Data == "" {
		return
	}
	if mt != "text/plain" && mt != "text/html" && mt != "" {
		return
	}

	decoded, err := decodeGmailBase64URL(p.Body.Data)
	if err != nil || len(decoded) == 0 {
		return
	}
	if len(decoded) > MaxPartBytes {
		decoded = decoded[:MaxPartBytes]
	}
	content := string(decoded)

	if mt == "text/html" {
		if htmlBuf.Len() < MaxPartBytes {
			if htmlBuf.Len() > 0 {
				htmlBuf.WriteByte('\n')
			}
			htmlBuf.WriteString(content)
		}
		return
	}
	if textBuf.Len() < MaxPartBytes {
		if textBuf.Len() > 0 {
			textBuf.WriteByte('\n')
		}
		textBuf.WriteString(content)
	}
}

func decodeGmailBase64URL(raw string) ([]byte, error) {
	cleaned := strings.TrimSpace(strings.ReplaceAll(strings.ReplaceAll(raw, "\r", ""), "\n", ""))
	if cleaned == "" {
		return nil, nil
	}
	// Gmail uses URL-safe base64, sometimes with or without '=' padding.
	if out, err := base64.RawURLEncoding.DecodeString(strings.TrimRight(cleaned, "=")); err == nil {
		return out, nil
	}
	return base64.URLEncoding.DecodeString(cleaned)
}

func historyIDGreater(a, b string) bool {
	a = strings.TrimSpace(a)
	b = strings.TrimSpace(b)
	if a == "" {
		return false
	}
	if b == "" {
		return true
	}
	ua, errA := strconv.ParseUint(a, 10, 64)
	ub, errB := strconv.ParseUint(b, 10, 64)
	if errA != nil {
		return false
	}
	if errB != nil {
		return true
	}
	return ua > ub
}

func hasString(list []string, target string) bool {
	for _, s := range list {
		if strings.EqualFold(strings.TrimSpace(s), target) {
			return true
		}
	}
	return false
}
