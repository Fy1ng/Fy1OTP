package api

import (
	"bytes"
	"crypto/aes"
	"crypto/cipher"
	"encoding/base64"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"github.com/fy1ng/fy1otp/internal/config"
)

func newTestSyncServer(t *testing.T, authEnabled bool, allowLoopbackEndpoints bool) (*Server, *config.Store) {
	t.Helper()
	t.Setenv("FY1OTP_MASTER_KEY", "unit-test-key")
	store, err := config.OpenStore(t.TempDir())
	if err != nil {
		t.Fatalf("open store: %v", err)
	}
	if _, err := store.Update(func(c *config.ServerConfig) error {
		c.LANEnabled = true
		c.ListenAddr = "0.0.0.0:18492"
		c.AuthEnabled = authEnabled
		if authEnabled {
			c.SharedSecret = "super-secret-bearer-token-999"
		}
		c.Accounts = []config.EmailAccount{
			{
				ID:           "acc_qq",
				Version:      1,
				Name:         "QQ 主邮",
				Provider:     "qq",
				Email:        "alice@qq.com",
				IMAPHost:     "imap.qq.com",
				IMAPPort:     993,
				UseTLS:       true,
				AuthType:     config.AuthPassword,
				Password:     "qq-app-password-16",
				ProxyURL:     "http://127.0.0.1:7890",
				Mailbox:      "INBOX",
				MarkReadMode: config.MarkReadOnUsed,
				Enabled:      true,
			},
			{
				ID:            "acc_ms",
				Version:       2,
				Name:          "Outlook 个人",
				Provider:      "outlook",
				Email:         "alice@outlook.com",
				IMAPHost:      "outlook.office365.com",
				IMAPPort:      993,
				UseTLS:        true,
				AuthType:      config.AuthOAuthMicrosoft,
				OAuthClientID: "custom-ms-client-id",
				AccessToken:   "ms-access-secret-must-not-sync",
				RefreshToken:  "ms-refresh-secret-must-not-sync",
				ProxyURL:      "http://127.0.0.1:7890",
				Mailbox:       "INBOX",
				MarkReadMode:  config.MarkReadOff,
				Enabled:       true,
			},
			{
				ID:                "acc_gmail_oauth",
				Version:           1,
				Name:              "Gmail OAuth",
				Provider:          "gmail",
				Email:             "alice@gmail.com",
				IMAPHost:          "imap.gmail.com",
				IMAPPort:          993,
				UseTLS:            true,
				AuthType:          config.AuthOAuthGoogle,
				OAuthClientID:     "google-desktop-cid",
				OAuthClientSecret: "google-desktop-csec-must-not-sync",
				AccessToken:       "google-access-secret-must-not-sync",
				RefreshToken:      "google-refresh-secret-must-not-sync",
				Mailbox:           "INBOX",
				Enabled:           true,
			},
		}
		return nil
	}); err != nil {
		t.Fatalf("seed config: %v", err)
	}

	effAddr := "0.0.0.0:18492"
	if !allowLoopbackEndpoints {
		effAddr = "127.0.0.1:18492"
	}
	srv := NewServer(store, Options{
		EffectiveListenAddr:        effAddr,
		AllowLoopbackSyncEndpoints: allowLoopbackEndpoints,
	})
	t.Cleanup(func() { srv.Close() })
	return srv, store
}

func TestAccountSyncEndToEndCryptoRedactionAndSingleUse(t *testing.T) {
	srv, _ := newTestSyncServer(t, false, true)
	handler := srv.Handler()

	// 1. Create sync session from loopback (AuthEnabled=false -> allowed on loopback)
	createBody := `{"accountIds":["acc_qq","acc_ms","acc_gmail_oauth"]}`
	req := httptest.NewRequest(http.MethodPost, "http://127.0.0.1:18492/api/v1/accounts/sync/session", strings.NewReader(createBody))
	req.RemoteAddr = "127.0.0.1:54321"
	rec := httptest.NewRecorder()
	handler.ServeHTTP(rec, req)
	if rec.Code != http.StatusOK {
		t.Fatalf("expected 200 creating sync session, got %d: %s", rec.Code, rec.Body.String())
	}
	if got := rec.Header().Get("Cache-Control"); got != "no-store" {
		t.Fatalf("expected Cache-Control=no-store, got %q", got)
	}

	var createResp struct {
		SyncID              string   `json:"syncId"`
		Endpoints           []string `json:"endpoints"`
		TTLSeconds          int      `json:"ttlSeconds"`
		AccountCount        int      `json:"accountCount"`
		PasswordCount       int      `json:"passwordCount"`
		OAuthMicrosoftCount int      `json:"oauthMicrosoftCount"`
		OAuthGoogleCount    int      `json:"oauthGoogleCount"`
		QRPayload           string   `json:"qrPayload"`
	}
	if err := json.Unmarshal(rec.Body.Bytes(), &createResp); err != nil {
		t.Fatalf("decode create response: %v", err)
	}
	if createResp.AccountCount != 3 || createResp.PasswordCount != 1 || createResp.OAuthMicrosoftCount != 1 || createResp.OAuthGoogleCount != 1 {
		t.Fatalf("unexpected counts: %+v", createResp)
	}

	var qr struct {
		V          int      `json:"v"`
		Kind       string   `json:"kind"`
		SyncID     string   `json:"syncId"`
		Endpoints  []string `json:"endpoints"`
		ClaimToken string   `json:"claimToken"`
		Key        string   `json:"key"`
	}
	if err := json.Unmarshal([]byte(createResp.QRPayload), &qr); err != nil {
		t.Fatalf("decode qrPayload: %v", err)
	}
	if qr.V != 1 || qr.Kind != "account_sync" || qr.SyncID != createResp.SyncID || len(qr.ClaimToken) != 64 {
		t.Fatalf("unexpected qrPayload fields: %+v", qr)
	}

	// 2. Claim from non-loopback LAN peer without Bearer auth
	claimPayload, _ := json.Marshal(map[string]any{
		"syncId":     qr.SyncID,
		"claimToken": qr.ClaimToken,
		"deviceId":   "dev-phone-1",
		"deviceName": "vivo X200",
	})
	claimReq := httptest.NewRequest(http.MethodPost, "http://127.0.0.1:18492/api/v1/accounts/sync/claim", bytes.NewReader(claimPayload))
	claimReq.RemoteAddr = "192.168.1.50:48821"
	claimRec := httptest.NewRecorder()
	handler.ServeHTTP(claimRec, claimReq)
	if claimRec.Code != http.StatusOK {
		t.Fatalf("expected 200 claiming sync bundle, got %d: %s", claimRec.Code, claimRec.Body.String())
	}
	// Ciphertext response MUST NEVER leak plaintext secrets or AES key!
	rawClaimResp := claimRec.Body.String()
	for _, forbidden := range []string{"qq-app-password-16", "ms-access-secret", "ms-refresh-secret", "google-desktop-csec", "127.0.0.1:7890", qr.Key} {
		if strings.Contains(rawClaimResp, forbidden) {
			t.Fatalf("claim response leaked forbidden secret %q", forbidden)
		}
	}

	var claimResp struct {
		V          int    `json:"v"`
		SyncID     string `json:"syncId"`
		Alg        string `json:"alg"`
		Nonce      string `json:"nonce"`
		Ciphertext string `json:"ciphertext"`
	}
	if err := json.Unmarshal(claimRec.Body.Bytes(), &claimResp); err != nil {
		t.Fatalf("decode claimResp: %v", err)
	}
	if claimResp.Alg != "A256GCM" || claimResp.SyncID != qr.SyncID {
		t.Fatalf("unexpected claimResp header: %+v", claimResp)
	}

	// 3. Decrypt using AES-256-GCM + AAD from QR key
	keyBytes, err := base64.RawURLEncoding.DecodeString(qr.Key)
	if err != nil || len(keyBytes) != 32 {
		t.Fatalf("invalid aes key: len=%d err=%v", len(keyBytes), err)
	}
	nonceBytes, err := base64.RawURLEncoding.DecodeString(claimResp.Nonce)
	if err != nil || len(nonceBytes) != 12 {
		t.Fatalf("invalid nonce: len=%d err=%v", len(nonceBytes), err)
	}
	ctBytes, err := base64.RawURLEncoding.DecodeString(claimResp.Ciphertext)
	if err != nil {
		t.Fatalf("decode ciphertext: %v", err)
	}
	block, _ := aes.NewCipher(keyBytes)
	gcm, _ := cipher.NewGCM(block)
	plain, err := gcm.Open(nil, nonceBytes, ctBytes, []byte(accountSyncAADPrefix+qr.SyncID))
	if err != nil {
		t.Fatalf("AES-GCM decrypt failed: %v", err)
	}

	// Ensure forbidden PC-only secrets were stripped BEFORE encryption
	plainStr := string(plain)
	for _, forbidden := range []string{"ms-access-secret", "ms-refresh-secret", "google-desktop-csec", "google-access-secret", "google-refresh-secret", "127.0.0.1:7890"} {
		if strings.Contains(plainStr, forbidden) {
			t.Fatalf("decrypted sync payload leaked forbidden PC-only secret %q", forbidden)
		}
	}

	var bundle accountSyncPlaintextBundle
	if err := json.Unmarshal(plain, &bundle); err != nil {
		t.Fatalf("decode bundle: %v", err)
	}
	if bundle.Version != 1 || len(bundle.Accounts) != 3 {
		t.Fatalf("unexpected bundle: %+v", bundle)
	}
	if bundle.Accounts[0].Email != "alice@qq.com" || bundle.Accounts[0].Password != "qq-app-password-16" || !bundle.Accounts[0].MarkReadOnCopy {
		t.Fatalf("unexpected QQ synced account: %+v", bundle.Accounts[0])
	}
	if bundle.Accounts[1].Email != "alice@outlook.com" || bundle.Accounts[1].AuthType != "oauth_microsoft" || bundle.Accounts[1].OAuthClientID != "custom-ms-client-id" || bundle.Accounts[1].Password != "" {
		t.Fatalf("unexpected Outlook synced account: %+v", bundle.Accounts[1])
	}
	if bundle.Accounts[2].Email != "alice@gmail.com" || bundle.Accounts[2].AuthType != "oauth_google" || bundle.Accounts[2].Password != "" || bundle.Accounts[2].OAuthClientID != "" {
		t.Fatalf("unexpected Gmail OAuth synced account: %+v", bundle.Accounts[2])
	}

	// 4. Single-use burn: 2nd claim MUST fail with 401
	claimReq2 := httptest.NewRequest(http.MethodPost, "http://127.0.0.1:18492/api/v1/accounts/sync/claim", bytes.NewReader(claimPayload))
	claimReq2.RemoteAddr = "192.168.1.50:48822"
	claimRec2 := httptest.NewRecorder()
	handler.ServeHTTP(claimRec2, claimReq2)
	if claimRec2.Code != http.StatusUnauthorized {
		t.Fatalf("expected 401 on replay claim, got %d", claimRec2.Code)
	}
}

func TestAccountSyncSecurityGatesAndLifecycle(t *testing.T) {
	// 1. AuthEnabled=false MUST reject non-loopback RemoteAddr (even with spoofed X-Forwarded-For!) and extension Origins
	srvNoAuth, _ := newTestSyncServer(t, false, true)
	hNoAuth := srvNoAuth.Handler()

	lanReq := httptest.NewRequest(http.MethodPost, "http://127.0.0.1:18492/api/v1/accounts/sync/session", strings.NewReader(`{"accountIds":["acc_qq"]}`))
	lanReq.RemoteAddr = "192.168.1.77:55555"
	lanReq.Header.Set("X-Forwarded-For", "127.0.0.1")
	lanRec := httptest.NewRecorder()
	hNoAuth.ServeHTTP(lanRec, lanReq)
	if lanRec.Code != http.StatusForbidden {
		t.Fatalf("expected 403 for unauthenticated LAN create, got %d: %s", lanRec.Code, lanRec.Body.String())
	}

	extReq := httptest.NewRequest(http.MethodPost, "http://127.0.0.1:18492/api/v1/accounts/sync/session", strings.NewReader(`{"accountIds":["acc_qq"]}`))
	extReq.RemoteAddr = "127.0.0.1:55556"
	extReq.Header.Set("Origin", "chrome-extension://abcdefghijklmnop")
	extRec := httptest.NewRecorder()
	hNoAuth.ServeHTTP(extRec, extReq)
	if extRec.Code != http.StatusForbidden {
		t.Fatalf("expected 403 for browser extension origin, got %d: %s", extRec.Code, extRec.Body.String())
	}

	// 2. AuthEnabled=true rejects unauthenticated loopback (401) and allows authenticated remote Bearer (200)
	srvAuth, _ := newTestSyncServer(t, true, true)
	hAuth := srvAuth.Handler()

	unauthReq := httptest.NewRequest(http.MethodPost, "http://127.0.0.1:18492/api/v1/accounts/sync/session", strings.NewReader(`{"accountIds":["acc_qq"]}`))
	unauthReq.RemoteAddr = "127.0.0.1:55557"
	unauthRec := httptest.NewRecorder()
	hAuth.ServeHTTP(unauthRec, unauthReq)
	if unauthRec.Code != http.StatusUnauthorized {
		t.Fatalf("expected 401 when AuthEnabled=true without token, got %d", unauthRec.Code)
	}

	authReq := httptest.NewRequest(http.MethodPost, "http://127.0.0.1:18492/api/v1/accounts/sync/session", strings.NewReader(`{"accountIds":["acc_qq"]}`))
	authReq.RemoteAddr = "192.168.1.88:55558"
	authReq.Header.Set("Authorization", "Bearer super-secret-bearer-token-999")
	authRec := httptest.NewRecorder()
	hAuth.ServeHTTP(authRec, authReq)
	if authRec.Code != http.StatusOK {
		t.Fatalf("expected 200 for authenticated Bearer create, got %d: %s", authRec.Code, authRec.Body.String())
	}
	var created struct {
		SyncID    string `json:"syncId"`
		QRPayload string `json:"qrPayload"`
	}
	_ = json.Unmarshal(authRec.Body.Bytes(), &created)
	var qr struct {
		ClaimToken string `json:"claimToken"`
	}
	_ = json.Unmarshal([]byte(created.QRPayload), &qr)

	// 3. 5 bad claim attempts burn the session permanently
	for i := 0; i < accountSyncMaxFailedClaims; i++ {
		badReq := httptest.NewRequest(http.MethodPost, "http://127.0.0.1:18492/api/v1/accounts/sync/claim",
			strings.NewReader(`{"syncId":"`+created.SyncID+`","claimToken":"wrong-token"}`))
		badRec := httptest.NewRecorder()
		hAuth.ServeHTTP(badRec, badReq)
		if badRec.Code != http.StatusUnauthorized {
			t.Fatalf("attempt %d expected 401, got %d", i+1, badRec.Code)
		}
	}
	// Now even the real token MUST fail because session was burned!
	goodAfterBurn := httptest.NewRequest(http.MethodPost, "http://127.0.0.1:18492/api/v1/accounts/sync/claim",
		strings.NewReader(`{"syncId":"`+created.SyncID+`","claimToken":"`+qr.ClaimToken+`"}`))
	goodAfterBurnRec := httptest.NewRecorder()
	hAuth.ServeHTTP(goodAfterBurnRec, goodAfterBurn)
	if goodAfterBurnRec.Code != http.StatusUnauthorized {
		t.Fatalf("expected 401 after burn threshold, got %d", goodAfterBurnRec.Code)
	}

	// 4. Loopback-only listener (without LAN) rejects creating unusable QR code with 400
	srvLoopbackOnly, _ := newTestSyncServer(t, false, false)
	lbReq := httptest.NewRequest(http.MethodPost, "http://127.0.0.1:18492/api/v1/accounts/sync/session", strings.NewReader(`{"accountIds":["acc_qq"]}`))
	lbReq.RemoteAddr = "127.0.0.1:55559"
	lbRec := httptest.NewRecorder()
	srvLoopbackOnly.Handler().ServeHTTP(lbRec, lbReq)
	if lbRec.Code != http.StatusBadRequest {
		t.Fatalf("expected 400 when only loopback endpoint is available, got %d: %s", lbRec.Code, lbRec.Body.String())
	}

	// 5. Explicit cancel + expiry cleanup
	srvCancel, _ := newTestSyncServer(t, false, true)
	hCancel := srvCancel.Handler()
	cReq := httptest.NewRequest(http.MethodPost, "http://127.0.0.1:18492/api/v1/accounts/sync/session", strings.NewReader(`{"accountIds":["acc_qq"]}`))
	cReq.RemoteAddr = "127.0.0.1:55560"
	cRec := httptest.NewRecorder()
	hCancel.ServeHTTP(cRec, cReq)
	var cResp struct {
		SyncID    string `json:"syncId"`
		QRPayload string `json:"qrPayload"`
	}
	_ = json.Unmarshal(cRec.Body.Bytes(), &cResp)

	delReq := httptest.NewRequest(http.MethodDelete, "http://127.0.0.1:18492/api/v1/accounts/sync/session/"+cResp.SyncID, nil)
	delReq.RemoteAddr = "127.0.0.1:55561"
	delRec := httptest.NewRecorder()
	hCancel.ServeHTTP(delRec, delReq)
	if delRec.Code != http.StatusOK || !strings.Contains(delRec.Body.String(), `"cancelled":true`) {
		t.Fatalf("expected cancelled=true, got %d: %s", delRec.Code, delRec.Body.String())
	}

	// Expiry check
	cReq2 := httptest.NewRequest(http.MethodPost, "http://127.0.0.1:18492/api/v1/accounts/sync/session", strings.NewReader(`{"accountIds":["acc_qq"]}`))
	cReq2.RemoteAddr = "127.0.0.1:55562"
	cRec2 := httptest.NewRecorder()
	hCancel.ServeHTTP(cRec2, cReq2)
	var cResp2 struct {
		SyncID    string `json:"syncId"`
		QRPayload string `json:"qrPayload"`
	}
	_ = json.Unmarshal(cRec2.Body.Bytes(), &cResp2)
	var qr2 struct {
		ClaimToken string `json:"claimToken"`
	}
	_ = json.Unmarshal([]byte(cResp2.QRPayload), &qr2)
	srvCancel.mu.Lock()
	if sess := srvCancel.accountSyncs[cResp2.SyncID]; sess != nil {
		sess.ExpiresAt = time.Now().UTC().Add(-1 * time.Second)
	}
	srvCancel.mu.Unlock()

	expReq := httptest.NewRequest(http.MethodPost, "http://127.0.0.1:18492/api/v1/accounts/sync/claim",
		strings.NewReader(`{"syncId":"`+cResp2.SyncID+`","claimToken":"`+qr2.ClaimToken+`"}`))
	expRec := httptest.NewRecorder()
	hCancel.ServeHTTP(expRec, expReq)
	if expRec.Code != http.StatusUnauthorized {
		t.Fatalf("expected 401 for expired sync session, got %d", expRec.Code)
	}

	// 6. Out-of-order concurrent generation: cancelling stale session A must NEVER invalidate active session B
	mkSession := func(body string) (string, string) {
		r := httptest.NewRequest(http.MethodPost, "http://127.0.0.1:18492/api/v1/accounts/sync/session", strings.NewReader(body))
		r.RemoteAddr = "127.0.0.1:55563"
		w := httptest.NewRecorder()
		hCancel.ServeHTTP(w, r)
		if w.Code != http.StatusOK {
			t.Fatalf("create concurrent session failed: %d %s", w.Code, w.Body.String())
		}
		var out struct {
			SyncID    string `json:"syncId"`
			QRPayload string `json:"qrPayload"`
		}
		_ = json.Unmarshal(w.Body.Bytes(), &out)
		var q struct {
			ClaimToken string `json:"claimToken"`
		}
		_ = json.Unmarshal([]byte(out.QRPayload), &q)
		return out.SyncID, q.ClaimToken
	}
	syncB, tokB := mkSession(`{"accountIds":["acc_ms"]}`)
	syncALate, _ := mkSession(`{"accountIds":["acc_qq"]}`)
	// Late stale request A cancels syncALate — syncB MUST remain valid and claimable!
	cancelLate := httptest.NewRequest(http.MethodDelete, "http://127.0.0.1:18492/api/v1/accounts/sync/session/"+syncALate, nil)
	cancelLate.RemoteAddr = "127.0.0.1:55564"
	cancelLateRec := httptest.NewRecorder()
	hCancel.ServeHTTP(cancelLateRec, cancelLate)
	if cancelLateRec.Code != http.StatusOK {
		t.Fatalf("expected 200 cancelling stale syncALate, got %d", cancelLateRec.Code)
	}
	claimB := httptest.NewRequest(http.MethodPost, "http://127.0.0.1:18492/api/v1/accounts/sync/claim",
		strings.NewReader(`{"syncId":"`+syncB+`","claimToken":"`+tokB+`"}`))
	claimBRec := httptest.NewRecorder()
	hCancel.ServeHTTP(claimBRec, claimB)
	if claimBRec.Code != http.StatusOK {
		t.Fatalf("expected session B to remain claimable after cancelling late session A, got %d: %s", claimBRec.Code, claimBRec.Body.String())
	}
}

func TestNormalizeSyncProviderIDIncludesNetEaseEnterprise(t *testing.T) {
	cases := map[string]string{
		"qiye_163":       "qiye_163",
		"QIYE_163":       "qiye_163",
		"qiye163":        "qiye_163",
		"netease_qiye":   "qiye_163",
		"163_qiye":       "qiye_163",
		"netease_exmail": "qiye_163",
		"tencent_exmail": "exmail_qq",
		"unknown_xyz":    "custom",
	}
	for input, want := range cases {
		if got := normalizeSyncProviderID(input); got != want {
			t.Fatalf("normalizeSyncProviderID(%q) = %q, want %q", input, got, want)
		}
	}
}
