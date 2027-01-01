package api

import (
	"crypto/aes"
	"crypto/cipher"
	"crypto/rand"
	"crypto/sha256"
	"crypto/subtle"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"strings"
	"time"

	"github.com/fy1ng/fy1otp/internal/config"
	"github.com/fy1ng/fy1otp/internal/hub"
)

const (
	accountSyncProtocolVersion = 1
	accountSyncKind            = "account_sync"
	accountSyncAADPrefix       = "fy1otp:account-sync:v1:"
	accountSyncTTL             = 90 * time.Second
	accountSyncMaxAccounts     = 50
	accountSyncMaxFailedClaims = 5
	accountSyncMaxActiveSlots  = 4
)

type accountSyncSession struct {
	SyncID         string
	ClaimTokenHash [32]byte
	Nonce          []byte
	Ciphertext     []byte
	ExpiresAt      time.Time
	FailedAttempts int
}

func (sess *accountSyncSession) zero() {
	if sess == nil {
		return
	}
	for i := range sess.ClaimTokenHash {
		sess.ClaimTokenHash[i] = 0
	}
	zeroBytes(sess.Nonce)
	zeroBytes(sess.Ciphertext)
	sess.Nonce = nil
	sess.Ciphertext = nil
}

func zeroBytes(b []byte) {
	for i := range b {
		b[i] = 0
	}
}

type syncedEmailAccountPayload struct {
	SourceAccountID string `json:"sourceAccountId"`
	Provider        string `json:"provider"`
	Name            string `json:"name"`
	Email           string `json:"email"`
	IMAPHost        string `json:"imapHost"`
	IMAPPort        int    `json:"imapPort"`
	UseTLS          bool   `json:"useTls"`
	AuthType        string `json:"authType"`
	Password        string `json:"password,omitempty"`
	OAuthClientID   string `json:"oauthClientId,omitempty"`
	Mailbox         string `json:"mailbox"`
	SendIMAPID      bool   `json:"sendImapId"`
	MarkReadOnCopy  bool   `json:"markReadOnCopy"`
	Enabled         bool   `json:"enabled"`
}

type accountSyncPlaintextBundle struct {
	Version    int                         `json:"v"`
	ExportedAt string                      `json:"exportedAt"`
	Accounts   []syncedEmailAccountPayload `json:"accounts"`
}

func normalizeSyncProviderID(raw string) string {
	switch strings.ToLower(strings.TrimSpace(raw)) {
	case "126", "yeah":
		return "163"
	case "139", "189":
		return "carrier"
	case "tencent_exmail":
		return "exmail_qq"
	case "qiye163", "netease_qiye", "163_qiye", "netease_exmail":
		return "qiye_163"
	case "qq", "163", "gmail", "outlook", "icloud", "yahoo",
		"m365_edu", "aliyun", "exmail_qq", "qiye_163", "feishu", "sina", "carrier", "custom":
		return strings.ToLower(strings.TrimSpace(raw))
	default:
		return "custom"
	}
}

func hasReachableNonLoopbackEndpoint(endpoints []string) bool {
	for _, ep := range endpoints {
		u, err := url.Parse(strings.TrimSpace(ep))
		if err != nil {
			continue
		}
		h := strings.Trim(u.Hostname(), "[]")
		if h == "" || isLoopbackHost(h) {
			continue
		}
		return true
	}
	return false
}

// requireSyncControlAuth strictly guards credential-export control endpoints:
// 1. Always blocks browser extensions (even though CORS allows extension origins for OTP fill).
// 2. When AuthEnabled is true, requires full server authentication (Bearer / token / session cookie).
// 3. When AuthEnabled is false, requires a strict loopback TCP peer (RemoteAddr, never X-Forwarded-For)
//    so unauthenticated LAN peers can never mint a decrypted credential bundle.
func (s *Server) requireSyncControlAuth(r *http.Request) (int, string) {
	if origin := strings.TrimSpace(r.Header.Get("Origin")); origin != "" && isExtensionOrigin(origin) {
		return http.StatusForbidden, "浏览器扩展禁止发起邮箱凭据同步"
	}

	cfg := s.cfgStore.Get()
	if cfg.AuthEnabled && cfg.SharedSecret != "" {
		if !s.checkRequestAuth(r, cfg.SharedSecret) {
			return http.StatusUnauthorized, "authentication required"
		}
		return 0, ""
	}

	if !isLoopbackRemoteAddr(r.RemoteAddr) {
		return http.StatusForbidden, "为保护邮箱凭据安全，非本机浏览器发起同步前请先在设置中开启「访问密钥」，或在本机桌面端操作"
	}
	return 0, ""
}

func (s *Server) handleCreateAccountSync(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("Cache-Control", "no-store")
	w.Header().Set("Pragma", "no-cache")

	if code, msg := s.requireSyncControlAuth(r); code != 0 {
		writeError(w, code, msg)
		return
	}

	var req struct {
		AccountIDs []string `json:"accountIds"`
	}
	if err := decodeJSON(r, &req); err != nil {
		writeError(w, http.StatusBadRequest, err.Error())
		return
	}
	if len(req.AccountIDs) == 0 {
		writeError(w, http.StatusBadRequest, "请至少选择 1 个要同步的邮箱账号")
		return
	}
	if len(req.AccountIDs) > accountSyncMaxAccounts {
		writeError(w, http.StatusBadRequest, fmt.Sprintf("单次最多同步 %d 个邮箱账号", accountSyncMaxAccounts))
		return
	}

	cfg := s.cfgStore.Get()
	listen, unbound := s.effectiveListenState(cfg)
	if unbound {
		writeError(w, http.StatusServiceUnavailable, "本地监听端口未就绪，请在设置中检查监听端口配置")
		return
	}
	endpoints := s.lanEndpoints(listen, false)
	if len(endpoints) == 0 {
		writeError(w, http.StatusServiceUnavailable, "当前无可用的监听地址，请检查网络状态")
		return
	}
	if !s.opts.AllowLoopbackSyncEndpoints && !hasReachableNonLoopbackEndpoint(endpoints) {
		// Allow non-loopback reverse-proxy / Tailscale Host header if explicitly accessed via trusted host.
		reqHost := strings.TrimSpace(r.Host)
		if reqHost != "" && !isLoopbackHost(stripPort(reqHost)) && s.isAllowedHost(reqHost) {
			scheme := "http"
			if r.TLS != nil || strings.EqualFold(strings.TrimSpace(r.Header.Get("X-Forwarded-Proto")), "https") {
				scheme = "https"
			}
			endpoints = []string{fmt.Sprintf("%s://%s", scheme, reqHost)}
		} else {
			writeError(w, http.StatusBadRequest, "当前仅监听本机回环地址，手机无法访问；请先在「设置」中开启「允许局域网接入」后再生成同步二维码")
			return
		}
	}

	accByID := make(map[string]config.EmailAccount, len(cfg.Accounts))
	for _, a := range cfg.Accounts {
		accByID[a.ID] = a
	}

	seen := make(map[string]struct{}, len(req.AccountIDs))
	exported := make([]syncedEmailAccountPayload, 0, len(req.AccountIDs))
	passwordCount := 0
	oauthMicrosoftCount := 0
	oauthGoogleCount := 0

	for _, rawID := range req.AccountIDs {
		id := strings.TrimSpace(rawID)
		if id == "" {
			continue
		}
		if _, dup := seen[id]; dup {
			continue
		}
		seen[id] = struct{}{}

		acc, ok := accByID[id]
		if !ok {
			writeError(w, http.StatusBadRequest, "所选邮箱账号不存在或已被删除，请刷新列表后重试")
			return
		}

		authType := acc.AuthType
		if authType == "" {
			authType = config.AuthPassword
		}
		mailbox := strings.TrimSpace(acc.Mailbox)
		if mailbox == "" {
			mailbox = "INBOX"
		}
		item := syncedEmailAccountPayload{
			SourceAccountID: acc.ID,
			Provider:        normalizeSyncProviderID(acc.Provider),
			Name:            strings.TrimSpace(acc.Name),
			Email:           strings.TrimSpace(acc.Email),
			IMAPHost:        strings.TrimSpace(acc.IMAPHost),
			IMAPPort:        acc.IMAPPort,
			UseTLS:          acc.UseTLS,
			AuthType:        string(authType),
			Mailbox:         mailbox,
			SendIMAPID:      acc.SendIMAPID,
			MarkReadOnCopy:  config.NormalizeMarkReadMode(acc.MarkReadMode) != config.MarkReadOff,
			Enabled:         acc.Enabled,
		}
		// Strictly filter credentials per auth type; NEVER export proxyUrl, oauthClientSecret, or OAuth tokens.
		switch authType {
		case config.AuthPassword:
			item.Password = acc.Password
			passwordCount++
		case config.AuthOAuthMicrosoft:
			item.OAuthClientID = strings.TrimSpace(acc.OAuthClientID)
			oauthMicrosoftCount++
		case config.AuthOAuthGoogle:
			oauthGoogleCount++
		default:
			item.AuthType = string(config.AuthPassword)
			item.Password = acc.Password
			passwordCount++
		}
		exported = append(exported, item)
	}

	if len(exported) == 0 {
		writeError(w, http.StatusBadRequest, "请至少选择 1 个有效的邮箱账号")
		return
	}

	now := time.Now().UTC()
	syncID := "sync_" + randomToken(8)
	claimToken := randomToken(32)
	claimHash := sha256.Sum256([]byte(claimToken))

	aesKey := make([]byte, 32)
	if _, err := io.ReadFull(rand.Reader, aesKey); err != nil {
		writeError(w, http.StatusInternalServerError, "生成一次性加密密钥失败")
		return
	}
	defer zeroBytes(aesKey)

	nonce := make([]byte, 12)
	if _, err := io.ReadFull(rand.Reader, nonce); err != nil {
		writeError(w, http.StatusInternalServerError, "生成加密随机数失败")
		return
	}

	plaintext, err := json.Marshal(accountSyncPlaintextBundle{
		Version:    accountSyncProtocolVersion,
		ExportedAt: now.Format(time.RFC3339),
		Accounts:   exported,
	})
	if err != nil {
		writeError(w, http.StatusInternalServerError, "打包同步数据失败")
		return
	}
	defer zeroBytes(plaintext)

	block, err := aes.NewCipher(aesKey)
	if err != nil {
		writeError(w, http.StatusInternalServerError, "初始化加密器失败")
		return
	}
	gcm, err := cipher.NewGCM(block)
	if err != nil {
		writeError(w, http.StatusInternalServerError, "初始化认证加密失败")
		return
	}
	aad := []byte(accountSyncAADPrefix + syncID)
	ciphertext := gcm.Seal(nil, nonce, plaintext, aad)

	expiresAt := now.Add(accountSyncTTL)
	sess := &accountSyncSession{
		SyncID:         syncID,
		ClaimTokenHash: claimHash,
		Nonce:          nonce,
		Ciphertext:     ciphertext,
		ExpiresAt:      expiresAt,
	}

	s.mu.Lock()
	if s.accountSyncs == nil {
		s.accountSyncs = make(map[string]*accountSyncSession)
	}
	// Evict expired sessions first, then oldest if at capacity, so concurrent refreshes
	// never clobber a newer session and cancelling a stale syncId only removes that exact session.
	for id, existing := range s.accountSyncs {
		if now.After(existing.ExpiresAt) {
			existing.zero()
			delete(s.accountSyncs, id)
		}
	}
	for len(s.accountSyncs) >= accountSyncMaxActiveSlots {
		var oldestID string
		var oldestExp time.Time
		for id, existing := range s.accountSyncs {
			if oldestID == "" || existing.ExpiresAt.Before(oldestExp) {
				oldestID = id
				oldestExp = existing.ExpiresAt
			}
		}
		if oldestID == "" {
			break
		}
		s.accountSyncs[oldestID].zero()
		delete(s.accountSyncs, oldestID)
	}
	s.accountSyncs[syncID] = sess
	s.mu.Unlock()

	keyB64 := base64.RawURLEncoding.EncodeToString(aesKey)
	qrPayloadBytes, _ := json.Marshal(map[string]any{
		"v":          accountSyncProtocolVersion,
		"kind":       accountSyncKind,
		"syncId":     syncID,
		"endpoints":  endpoints,
		"claimToken": claimToken,
		"key":        keyB64,
	})

	writeJSON(w, http.StatusOK, map[string]any{
		"syncId":              syncID,
		"endpoints":           endpoints,
		"expiresAt":           expiresAt,
		"ttlSeconds":          int(accountSyncTTL.Seconds()),
		"accountCount":        len(exported),
		"passwordCount":       passwordCount,
		"oauthMicrosoftCount": oauthMicrosoftCount,
		"oauthGoogleCount":    oauthGoogleCount,
		"qrPayload":           string(qrPayloadBytes),
	})
}

func (s *Server) handleCancelAccountSync(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("Cache-Control", "no-store")
	w.Header().Set("Pragma", "no-cache")

	if code, msg := s.requireSyncControlAuth(r); code != 0 {
		writeError(w, code, msg)
		return
	}

	syncID := strings.TrimSpace(r.PathValue("syncId"))
	cancelled := false
	s.mu.Lock()
	if syncID != "" {
		if sess, ok := s.accountSyncs[syncID]; ok {
			sess.zero()
			delete(s.accountSyncs, syncID)
			cancelled = true
		}
	}
	s.mu.Unlock()

	writeJSON(w, http.StatusOK, map[string]any{
		"cancelled": cancelled,
	})
}

func (s *Server) handleClaimAccountSync(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("Cache-Control", "no-store")
	w.Header().Set("Pragma", "no-cache")

	var req struct {
		SyncID     string `json:"syncId"`
		ClaimToken string `json:"claimToken"`
		DeviceID   string `json:"deviceId"`
		DeviceName string `json:"deviceName"`
	}
	if err := decodeJSON(r, &req); err != nil {
		writeError(w, http.StatusBadRequest, err.Error())
		return
	}

	syncID := strings.TrimSpace(req.SyncID)
	claimToken := strings.TrimSpace(req.ClaimToken)
	if syncID == "" || claimToken == "" {
		writeError(w, http.StatusBadRequest, "同步参数不完整")
		return
	}

	candHash := sha256.Sum256([]byte(claimToken))
	now := time.Now().UTC()

	var (
		nonceB64      string
		ciphertextB64 string
	)

	s.mu.Lock()
	sess, ok := s.accountSyncs[syncID]
	if !ok || sess == nil {
		s.mu.Unlock()
		writeError(w, http.StatusUnauthorized, "同步码无效、已使用或已过期")
		return
	}
	if now.After(sess.ExpiresAt) {
		sess.zero()
		delete(s.accountSyncs, syncID)
		s.mu.Unlock()
		writeError(w, http.StatusUnauthorized, "同步码已过期，请在电脑端重新生成")
		return
	}

	idMatch := subtle.ConstantTimeCompare([]byte(syncID), []byte(sess.SyncID)) == 1
	tokMatch := subtle.ConstantTimeCompare(candHash[:], sess.ClaimTokenHash[:]) == 1
	if !idMatch || !tokMatch {
		sess.FailedAttempts++
		burned := sess.FailedAttempts >= accountSyncMaxFailedClaims
		if burned {
			sess.zero()
			delete(s.accountSyncs, syncID)
		}
		s.mu.Unlock()
		if burned {
			writeError(w, http.StatusUnauthorized, "同步码校验失败次数过多，已自动作废，请在电脑端重新生成")
			return
		}
		writeError(w, http.StatusUnauthorized, "同步码校验失败，请重新扫码")
		return
	}

	// Single-use atomic consumption: encode response copies, then immediately zero and burn the session.
	nonceB64 = base64.RawURLEncoding.EncodeToString(sess.Nonce)
	ciphertextB64 = base64.RawURLEncoding.EncodeToString(sess.Ciphertext)
	sess.zero()
	delete(s.accountSyncs, syncID)
	s.mu.Unlock()

	devName := strings.TrimSpace(req.DeviceName)
	if len(devName) > 64 {
		devName = devName[:64]
	}
	if devName == "" {
		devName = "Android 手机"
	}

	s.hub.Publish(func() (hub.Event, bool) {
		return hub.Event{
			Type: "account_sync.claimed",
			Data: map[string]any{
				"syncId":     syncID,
				"deviceName": devName,
				"claimedAt":  now.Format(time.RFC3339),
			},
		}, true
	})

	writeJSON(w, http.StatusOK, map[string]any{
		"v":          accountSyncProtocolVersion,
		"syncId":     syncID,
		"alg":        "A256GCM",
		"nonce":      nonceB64,
		"ciphertext": ciphertextB64,
	})
}
