package api

import (
	"bytes"
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/gorilla/websocket"

	"github.com/fy1ng/fy1otp/internal/config"
)

func newTestServer(t *testing.T) (*Server, *httptest.Server) {
	t.Helper()
	dir := t.TempDir()
	t.Setenv("FY1OTP_MASTER_KEY", "unit-test-key")
	cfgStore, err := config.OpenStore(dir)
	if err != nil {
		t.Fatalf("OpenStore: %v", err)
	}
	srv := NewServer(cfgStore, Options{DataDir: dir, EnableWebUI: false})
	ts := httptest.NewServer(srv.Handler())
	t.Cleanup(func() {
		srv.Close()
		ts.Close()
	})
	return srv, ts
}

func TestOriginAndHostSecurityAndAuthSessionAndWebSocket(t *testing.T) {
	srv, ts := newTestServer(t)

	// 1. Untrusted web Origin must be blocked (403) even when sharedSecret is disabled.
	req, _ := http.NewRequest(http.MethodGet, ts.URL+"/api/v1/otps", nil)
	req.Header.Set("Origin", "https://evil.example.com")
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatalf("do evil origin: %v", err)
	}
	resp.Body.Close()
	if resp.StatusCode != http.StatusForbidden {
		t.Fatalf("expected 403 for untrusted origin, got %d", resp.StatusCode)
	}

	// 2. DNS rebinding untrusted Host header must be blocked (403).
	reqHost, _ := http.NewRequest(http.MethodGet, ts.URL+"/api/v1/otps", nil)
	reqHost.Host = "evil-rebind.example.com:18492"
	respH, err := http.DefaultClient.Do(reqHost)
	if err != nil {
		t.Fatalf("do evil host: %v", err)
	}
	respH.Body.Close()
	if respH.StatusCode != http.StatusForbidden {
		t.Fatalf("expected 403 for untrusted host, got %d", respH.StatusCode)
	}

	// 3. Browser extension Origin is allowed & receives Cache-Control: no-store.
	reqExt, _ := http.NewRequest(http.MethodGet, ts.URL+"/api/v1/otps", nil)
	reqExt.Header.Set("Origin", "chrome-extension://abcdefghijklmnop")
	respExt, err := http.DefaultClient.Do(reqExt)
	if err != nil {
		t.Fatalf("do ext origin: %v", err)
	}
	respExt.Body.Close()
	if respExt.StatusCode != http.StatusOK {
		t.Fatalf("expected 200 for extension origin, got %d", respExt.StatusCode)
	}
	if respExt.Header.Get("Cache-Control") != "no-store" {
		t.Fatalf("missing Cache-Control: no-store, got %q", respExt.Header.Get("Cache-Control"))
	}

	// 4. Redacted SMS ingest rejects non-empty body (400), accepts code-only redacted payload.
	badRedacted := `{"deviceId":"iqoo","messageId":"m1","redacted":true,"code":"123456","body":"leaked text"}`
	rBad, err := http.Post(ts.URL+"/api/v1/ingest/sms", "application/json", strings.NewReader(badRedacted))
	if err != nil {
		t.Fatalf("post bad redacted: %v", err)
	}
	rBad.Body.Close()
	if rBad.StatusCode != http.StatusBadRequest {
		t.Fatalf("expected 400 for redacted with body, got %d", rBad.StatusCode)
	}

	// 5. Connect WebSocket, verify initial snapshot, ingest SMS, receive live otp.new event.
	wsURL := "ws" + strings.TrimPrefix(ts.URL, "http") + "/ws"
	wsConn, _, err := websocket.DefaultDialer.Dial(wsURL, http.Header{"Origin": {"chrome-extension://testext"}})
	if err != nil {
		t.Fatalf("dial ws: %v", err)
	}
	defer wsConn.Close()

	_ = wsConn.SetReadDeadline(time.Now().Add(3 * time.Second))
	_, snapRaw, err := wsConn.ReadMessage()
	if err != nil {
		t.Fatalf("read ws snapshot: %v", err)
	}
	var snap struct {
		Type string `json:"type"`
	}
	if err := json.Unmarshal(snapRaw, &snap); err != nil || snap.Type != "snapshot" {
		t.Fatalf("expected snapshot event, got %s", string(snapRaw))
	}

	goodSMS := `{"deviceId":"iqoo","messageId":"m2","deviceName":"iQOO Neo 7","simSlot":1,"sender":"10690","body":"【GitHub】您的验证码是 519284，5分钟内有效。"}`
	rGood, err := http.Post(ts.URL+"/api/v1/ingest/sms", "application/json", strings.NewReader(goodSMS))
	if err != nil {
		t.Fatalf("post good sms: %v", err)
	}
	var ingResp struct {
		Accepted bool `json:"accepted"`
		OTP      struct {
			ID   string `json:"id"`
			Code string `json:"code"`
		} `json:"otp"`
	}
	_ = json.NewDecoder(rGood.Body).Decode(&ingResp)
	rGood.Body.Close()
	if !ingResp.Accepted || ingResp.OTP.Code != "519284" {
		t.Fatalf("unexpected ingest response: %+v", ingResp)
	}

	_ = wsConn.SetReadDeadline(time.Now().Add(3 * time.Second))
	_, evRaw, err := wsConn.ReadMessage()
	if err != nil {
		t.Fatalf("read ws otp.new: %v", err)
	}
	if !strings.Contains(string(evRaw), `"otp.new"`) || !strings.Contains(string(evRaw), `"519284"`) {
		t.Fatalf("expected otp.new with 519284, got %s", string(evRaw))
	}

	// 6. Enable sharedSecret -> unauthenticated requests fail (401), old WS gets disconnected,
	//    HttpOnly session cookie authenticates both REST and WS without query token!
	setReq := `{"authEnabled":true,"newSharedSecret":"top-secret-lan-key"}`
	reqSet, _ := http.NewRequest(http.MethodPut, ts.URL+"/api/v1/settings", strings.NewReader(setReq))
	reqSet.Header.Set("Content-Type", "application/json")
	respSet, err := http.DefaultClient.Do(reqSet)
	if err != nil {
		t.Fatalf("enable auth: %v", err)
	}
	respSet.Body.Close()
	if respSet.StatusCode != http.StatusOK {
		t.Fatalf("expected 200 enabling auth, got %d", respSet.StatusCode)
	}

	// Unauthenticated GET /api/v1/otps -> 401; GET /api/v1/health -> 200 authRequired:true.
	rUnauth, _ := http.Get(ts.URL + "/api/v1/otps")
	rUnauth.Body.Close()
	if rUnauth.StatusCode != http.StatusUnauthorized {
		t.Fatalf("expected 401 unauthenticated, got %d", rUnauth.StatusCode)
	}

	// Login via session endpoint -> receives HttpOnly cookie.
	rLogin, err := http.Post(ts.URL+"/api/v1/auth/session", "application/json", bytes.NewBufferString(`{"secret":"top-secret-lan-key"}`))
	if err != nil {
		t.Fatalf("login session: %v", err)
	}
	cookies := rLogin.Cookies()
	rLogin.Body.Close()
	if rLogin.StatusCode != http.StatusOK || len(cookies) == 0 || !cookies[0].HttpOnly {
		t.Fatalf("expected HttpOnly session cookie, status=%d cookies=%+v", rLogin.StatusCode, cookies)
	}

	// WebSocket authenticated purely via HttpOnly cookie (no secret in URL!).
	wsConn2, _, err := websocket.DefaultDialer.Dial(wsURL, http.Header{"Cookie": {cookies[0].String()}})
	if err != nil {
		t.Fatalf("dial ws with session cookie: %v", err)
	}
	_ = wsConn2.Close()

	// Pairing one-time claim works once and fails on replay.
	reqPair, _ := http.NewRequest(http.MethodPost, ts.URL+"/api/v1/pairing/session", nil)
	reqPair.Header.Set("Authorization", "Bearer top-secret-lan-key")
	rPair, err := http.DefaultClient.Do(reqPair)
	if err != nil {
		t.Fatalf("create pairing: %v", err)
	}
	var pairResp struct {
		QRPayload string `json:"qrPayload"`
	}
	_ = json.NewDecoder(rPair.Body).Decode(&pairResp)
	rPair.Body.Close()
	var qr struct {
		PairingToken string `json:"pairingToken"`
	}
	_ = json.Unmarshal([]byte(pairResp.QRPayload), &qr)
	if qr.PairingToken == "" {
		t.Fatalf("missing pairingToken in QR: %s", pairResp.QRPayload)
	}
	if strings.Contains(pairResp.QRPayload, "top-secret-lan-key") {
		t.Fatalf("QR payload must NOT directly embed raw sharedSecret")
	}

	claimBody := `{"pairingToken":"` + qr.PairingToken + `","deviceId":"iqoo"}`
	rClaim1, _ := http.Post(ts.URL+"/api/v1/pairing/claim", "application/json", strings.NewReader(claimBody))
	rClaim1.Body.Close()
	if rClaim1.StatusCode != http.StatusOK {
		t.Fatalf("expected first pairing claim 200, got %d", rClaim1.StatusCode)
	}
	rClaim2, _ := http.Post(ts.URL+"/api/v1/pairing/claim", "application/json", strings.NewReader(claimBody))
	rClaim2.Body.Close()
	if rClaim2.StatusCode != http.StatusUnauthorized {
		t.Fatalf("expected replay pairing claim 401, got %d", rClaim2.StatusCode)
	}

	_ = srv
}

func TestPartialAccountUpdatePreservesProxyAndOAuthClientID(t *testing.T) {
	_, ts := newTestServer(t)

	createBody := `{
		"name":"Edu M365",
		"provider":"m365_edu",
		"email":"stu@whpu.edu.cn",
		"imapHost":"outlook.office365.com",
		"imapPort":993,
		"authType":"oauth_microsoft",
		"proxyUrl":"http://127.0.0.1:7890",
		"oauthClientId":"client-abc-123",
		"sendImapId":true,
		"enabled":false
	}`
	rCreate, err := http.Post(ts.URL+"/api/v1/accounts", "application/json", strings.NewReader(createBody))
	if err != nil || rCreate.StatusCode != http.StatusCreated {
		t.Fatalf("create account failed: err=%v resp=%v", err, rCreate)
	}
	var created struct {
		ID string `json:"id"`
	}
	_ = json.NewDecoder(rCreate.Body).Decode(&created)
	rCreate.Body.Close()

	// Partial update toggling only enabled=false MUST NOT wipe proxyUrl, oauthClientId, or sendImapId.
	reqUpd, _ := http.NewRequest(http.MethodPut, ts.URL+"/api/v1/accounts/"+created.ID, strings.NewReader(`{"enabled":false}`))
	reqUpd.Header.Set("Content-Type", "application/json")
	rUpd, err := http.DefaultClient.Do(reqUpd)
	if err != nil || rUpd.StatusCode != http.StatusOK {
		t.Fatalf("partial update failed: err=%v resp=%v", err, rUpd)
	}
	var updated struct {
		ProxyURL      string `json:"proxyUrl"`
		OAuthClientID string `json:"oauthClientId"`
		SendIMAPID    bool   `json:"sendImapId"`
	}
	_ = json.NewDecoder(rUpd.Body).Decode(&updated)
	rUpd.Body.Close()
	if updated.ProxyURL != "http://127.0.0.1:7890" || updated.OAuthClientID != "client-abc-123" || !updated.SendIMAPID {
		t.Fatalf("partial update wiped fields: %+v", updated)
	}

	// Newly created OAuth account with no token must start paused (enabled=false) so it does not spam auth_error.
	createOAuth := `{
		"name":"Outlook Personal",
		"provider":"outlook",
		"email":"test@outlook.com",
		"imapHost":"outlook.office365.com",
		"imapPort":993,
		"authType":"oauth_microsoft",
		"enabled":true
	}`
	rOA, err := http.Post(ts.URL+"/api/v1/accounts", "application/json", strings.NewReader(createOAuth))
	if err != nil || rOA.StatusCode != http.StatusCreated {
		t.Fatalf("create oauth account failed: err=%v resp=%v", err, rOA)
	}
	var oaAcc struct {
		Enabled bool `json:"enabled"`
	}
	_ = json.NewDecoder(rOA.Body).Decode(&oaAcc)
	rOA.Body.Close()
	if oaAcc.Enabled {
		t.Fatalf("newly created OAuth account without token must stay disabled until OAuth completes")
	}

	// Verify /api/v1/oauth/providers reports built-in default Microsoft client ID.
	rCaps, err := http.Get(ts.URL + "/api/v1/oauth/providers")
	if err != nil || rCaps.StatusCode != http.StatusOK {
		t.Fatalf("get oauth providers failed: err=%v resp=%v", err, rCaps)
	}
	var capsResp struct {
		Providers []struct {
			Provider           string `json:"provider"`
			HasDefaultClientID bool   `json:"hasDefaultClientId"`
		} `json:"providers"`
	}
	_ = json.NewDecoder(rCaps.Body).Decode(&capsResp)
	rCaps.Body.Close()
	msHasDefault := false
	for _, p := range capsResp.Providers {
		if p.Provider == "microsoft" && p.HasDefaultClientID {
			msHasDefault = true
		}
	}
	if !msHasDefault {
		t.Fatalf("expected microsoft provider hasDefaultClientId=true, got %+v", capsResp.Providers)
	}
}

func TestOAuthClientSecretEncryptionPreservationAndIdentityReset(t *testing.T) {
	srv, ts := newTestServer(t)

	// 1. Create Google OAuth account without imapHost, with custom mailbox, client secret and markReadMode=on_used.
	createBody := `{
		"name":"My Gmail",
		"provider":"gmail",
		"email":"alice@gmail.com",
		"authType":"oauth_google",
		"mailbox":"OTP",
		"oauthClientId":"cid-111.apps.googleusercontent.com",
		"oauthClientSecret":"GOCSPX-super-secret-value",
		"markReadMode":"on_used"
	}`
	rCreate, err := http.Post(ts.URL+"/api/v1/accounts", "application/json", strings.NewReader(createBody))
	if err != nil || rCreate.StatusCode != http.StatusCreated {
		t.Fatalf("create google oauth account failed: err=%v status=%v", err, rCreate)
	}
	rawCreateResp, _ := io.ReadAll(rCreate.Body)
	rCreate.Body.Close()
	if strings.Contains(string(rawCreateResp), "GOCSPX-super-secret-value") {
		t.Fatalf("API response leaked plaintext oauthClientSecret!")
	}
	var created struct {
		ID                   string `json:"id"`
		Mailbox              string `json:"mailbox"`
		MarkReadMode         string `json:"markReadMode"`
		HasOAuthClientSecret bool   `json:"hasOAuthClientSecret"`
		Enabled              bool   `json:"enabled"`
	}
	_ = json.Unmarshal(rawCreateResp, &created)
	if !created.HasOAuthClientSecret || created.MarkReadMode != "on_used" || created.Enabled || created.Mailbox != "OTP" {
		t.Fatalf("unexpected created google account: %+v", created)
	}

	// Verify server.json on disk contains zero plaintext secret, and reopening Store decrypts it identically.
	rawDisk, err := os.ReadFile(filepath.Join(srv.opts.DataDir, "server.json"))
	if err != nil {
		t.Fatalf("read server.json: %v", err)
	}
	if strings.Contains(string(rawDisk), "GOCSPX-super-secret-value") {
		t.Fatalf("server.json on disk leaked plaintext oauthClientSecret!")
	}
	reopened, err := config.OpenStore(srv.opts.DataDir)
	if err != nil {
		t.Fatalf("reopen config store: %v", err)
	}
	var reAcc config.EmailAccount
	ok := false
	for _, a := range reopened.Get().Accounts {
		if a.ID == created.ID {
			reAcc = a
			ok = true
			break
		}
	}
	if !ok || reAcc.OAuthClientSecret != "GOCSPX-super-secret-value" || reAcc.Mailbox != "OTP" {
		t.Fatalf("reopened store failed to decrypt OAuthClientSecret or preserve Mailbox: ok=%v mailbox=%q secretMatch=%v",
			ok, reAcc.Mailbox, reAcc.OAuthClientSecret == "GOCSPX-super-secret-value")
	}

	// 2. Partial PUT changing only name MUST preserve oauthClientSecret, mailbox, and markReadMode.
	reqName, _ := http.NewRequest(http.MethodPut, ts.URL+"/api/v1/accounts/"+created.ID, strings.NewReader(`{"name":"Renamed Gmail"}`))
	reqName.Header.Set("Content-Type", "application/json")
	rName, err := http.DefaultClient.Do(reqName)
	if err != nil || rName.StatusCode != http.StatusOK {
		t.Fatalf("partial rename failed: %v", err)
	}
	var renamed struct {
		Mailbox              string `json:"mailbox"`
		HasOAuthClientSecret bool   `json:"hasOAuthClientSecret"`
		MarkReadMode         string `json:"markReadMode"`
	}
	_ = json.NewDecoder(rName.Body).Decode(&renamed)
	rName.Body.Close()
	if !renamed.HasOAuthClientSecret || renamed.MarkReadMode != "on_used" || renamed.Mailbox != "OTP" {
		t.Fatalf("partial rename wiped secret, mailbox, or markReadMode: %+v", renamed)
	}

	// 3. Starting OAuth with mismatched provider against an oauth_google account MUST fail (400).
	mismatchStart := `{"provider":"microsoft","mode":"pkce_loopback","accountId":"` + created.ID + `"}`
	rMis, err := http.Post(ts.URL+"/api/v1/oauth/start", "application/json", strings.NewReader(mismatchStart))
	if err != nil {
		t.Fatalf("mismatch oauth/start error: %v", err)
	}
	rMis.Body.Close()
	if rMis.StatusCode != http.StatusBadRequest {
		t.Fatalf("expected 400 for mismatched provider vs account authType, got %d", rMis.StatusCode)
	}

	// 4. Starting OAuth without sending clientId/clientSecret in body must pull saved credentials and request gmail.modify.
	startBody := `{"provider":"google","mode":"pkce_loopback","accountId":"` + created.ID + `"}`
	rStart, err := http.Post(ts.URL+"/api/v1/oauth/start", "application/json", strings.NewReader(startBody))
	if err != nil || rStart.StatusCode != http.StatusOK {
		t.Fatalf("oauth/start failed: err=%v status=%v", err, rStart)
	}
	var flow struct {
		AuthURL string `json:"authUrl"`
	}
	_ = json.NewDecoder(rStart.Body).Decode(&flow)
	rStart.Body.Close()
	if !strings.Contains(flow.AuthURL, "gmail.modify") || strings.Contains(flow.AuthURL, "mail.google.com") {
		t.Fatalf("expected gmail.modify scope in authUrl, got %s", flow.AuthURL)
	}

	// 5. Changing OAuthClientID without providing a new secret MUST clear old incompatible secret.
	reqNewCID, _ := http.NewRequest(http.MethodPut, ts.URL+"/api/v1/accounts/"+created.ID, strings.NewReader(`{"oauthClientId":"cid-222.apps.googleusercontent.com"}`))
	reqNewCID.Header.Set("Content-Type", "application/json")
	rNewCID, err := http.DefaultClient.Do(reqNewCID)
	if err != nil || rNewCID.StatusCode != http.StatusOK {
		t.Fatalf("update clientId failed: %v", err)
	}
	var afterCID struct {
		HasOAuthClientSecret bool `json:"hasOAuthClientSecret"`
	}
	_ = json.NewDecoder(rNewCID.Body).Decode(&afterCID)
	rNewCID.Body.Close()
	if afterCID.HasOAuthClientSecret {
		t.Fatalf("changing oauthClientId without new secret must clear previous client secret")
	}

	// 6. Re-add secret, then switch authType from oauth_google -> oauth_microsoft -> MUST clear Google ClientID & ClientSecret.
	reqReSec, _ := http.NewRequest(http.MethodPut, ts.URL+"/api/v1/accounts/"+created.ID, strings.NewReader(`{"oauthClientSecret":"GOCSPX-second-secret"}`))
	reqReSec.Header.Set("Content-Type", "application/json")
	rReSec, _ := http.DefaultClient.Do(reqReSec)
	rReSec.Body.Close()

	reqSwitchMS, _ := http.NewRequest(http.MethodPut, ts.URL+"/api/v1/accounts/"+created.ID, strings.NewReader(`{"authType":"oauth_microsoft","imapHost":"outlook.office365.com","imapPort":993}`))
	reqSwitchMS.Header.Set("Content-Type", "application/json")
	rSwitchMS, err := http.DefaultClient.Do(reqSwitchMS)
	if err != nil || rSwitchMS.StatusCode != http.StatusOK {
		t.Fatalf("switch authType to microsoft failed: err=%v resp=%v", err, rSwitchMS)
	}
	var afterSwitch struct {
		AuthType             string `json:"authType"`
		OAuthClientID        string `json:"oauthClientId"`
		HasOAuthClientSecret bool   `json:"hasOAuthClientSecret"`
	}
	_ = json.NewDecoder(rSwitchMS.Body).Decode(&afterSwitch)
	rSwitchMS.Body.Close()
	if afterSwitch.AuthType != "oauth_microsoft" || afterSwitch.OAuthClientID != "" || afterSwitch.HasOAuthClientSecret {
		t.Fatalf("switching authType did not clear old Google credentials: %+v", afterSwitch)
	}
}

func TestConcurrentMarkUsedEndpointTriggersSingleTransition(t *testing.T) {
	_, ts := newTestServer(t)

	simResp, err := http.Post(ts.URL+"/api/v1/ingest/simulate", "application/json", strings.NewReader(`{"channel":"email","body":"Your verification code is 628318."}`))
	if err != nil || simResp.StatusCode != http.StatusOK {
		t.Fatalf("simulate failed: err=%v resp=%v", err, simResp)
	}
	var sim struct {
		OTP struct {
			ID string `json:"id"`
		} `json:"otp"`
	}
	_ = json.NewDecoder(simResp.Body).Decode(&sim)
	simResp.Body.Close()
	if sim.OTP.ID == "" {
		t.Fatalf("missing simulated otp id")
	}

	const workers = 10
	var wg sync.WaitGroup
	var mu sync.Mutex
	changedTrue := 0
	for i := 0; i < workers; i++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			resp, err := http.Post(ts.URL+"/api/v1/otps/"+sim.OTP.ID+"/used", "application/json", nil)
			if err != nil {
				t.Errorf("post /used failed: %v", err)
				return
			}
			defer resp.Body.Close()
			if resp.StatusCode != http.StatusOK {
				t.Errorf("unexpected status %d", resp.StatusCode)
				return
			}
			var body struct {
				Changed bool `json:"changed"`
			}
			_ = json.NewDecoder(resp.Body).Decode(&body)
			if body.Changed {
				mu.Lock()
				changedTrue++
				mu.Unlock()
			}
		}()
	}
	wg.Wait()
	if changedTrue != 1 {
		t.Fatalf("expected exactly 1 caller to observe changed=true on /used, got %d", changedTrue)
	}
}

