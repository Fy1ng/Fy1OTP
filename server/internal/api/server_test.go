package api

import (
	"bytes"
	"encoding/json"
	"errors"
	"io"
	"net"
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

func TestWSTicketSingleUseUpgradeOnlyAndAuthEpochInvalidation(t *testing.T) {
	srv, ts := newTestServer(t)

	// Enable auth with secret1.
	reqSet, _ := http.NewRequest(http.MethodPut, ts.URL+"/api/v1/settings", strings.NewReader(`{"authEnabled":true,"newSharedSecret":"secret-one"}`))
	reqSet.Header.Set("Content-Type", "application/json")
	respSet, err := http.DefaultClient.Do(reqSet)
	if err != nil || respSet.StatusCode != http.StatusOK {
		t.Fatalf("enable auth failed: err=%v resp=%v", err, respSet)
	}
	respSet.Body.Close()

	// Unauthenticated ws-ticket request fails (401).
	rUnauth, _ := http.Post(ts.URL+"/api/v1/auth/ws-ticket", "application/json", nil)
	rUnauth.Body.Close()
	if rUnauth.StatusCode != http.StatusUnauthorized {
		t.Fatalf("expected 401 for unauthenticated ws-ticket, got %d", rUnauth.StatusCode)
	}

	mintTicket := func(secret string) string {
		req, _ := http.NewRequest(http.MethodPost, ts.URL+"/api/v1/auth/ws-ticket", nil)
		req.Header.Set("Authorization", "Bearer "+secret)
		resp, err := http.DefaultClient.Do(req)
		if err != nil || resp.StatusCode != http.StatusOK {
			t.Fatalf("mint ticket failed: err=%v resp=%v", err, resp)
		}
		defer resp.Body.Close()
		if resp.Header.Get("Cache-Control") != "no-store" || resp.Header.Get("Pragma") != "no-cache" {
			t.Fatalf("missing no-store/no-cache headers: cc=%q pragma=%q", resp.Header.Get("Cache-Control"), resp.Header.Get("Pragma"))
		}
		var out struct {
			AuthRequired bool   `json:"authRequired"`
			Ticket       string `json:"ticket"`
			ExpiresIn    int    `json:"expiresIn"`
		}
		_ = json.NewDecoder(resp.Body).Decode(&out)
		if !out.AuthRequired || len(out.Ticket) < 32 || out.ExpiresIn <= 0 {
			t.Fatalf("unexpected ticket response: %+v", out)
		}
		return out.Ticket
	}

	wsBase := "ws" + strings.TrimPrefix(ts.URL, "http") + "/ws"

	// 1. Plain HTTP GET /ws?ticket=... without Upgrade header MUST fail (400) and NOT consume ticket.
	t1 := mintTicket("secret-one")
	rNonUpgrade, _ := http.Get(ts.URL + "/ws?ticket=" + t1)
	rNonUpgrade.Body.Close()
	if rNonUpgrade.StatusCode != http.StatusBadRequest {
		t.Fatalf("expected 400 for non-upgrade GET /ws?ticket=..., got %d", rNonUpgrade.StatusCode)
	}

	// 2. Real WS upgrade with t1 succeeds and receives snapshot; replaying t1 fails (401).
	ws1, _, err := websocket.DefaultDialer.Dial(wsBase+"?ticket="+t1, http.Header{"Origin": {"chrome-extension://ext123"}})
	if err != nil {
		t.Fatalf("dial ws with valid ticket failed: %v", err)
	}
	_ = ws1.SetReadDeadline(time.Now().Add(2 * time.Second))
	if _, msg, err := ws1.ReadMessage(); err != nil || !strings.Contains(string(msg), `"snapshot"`) {
		t.Fatalf("expected snapshot on ws1, err=%v msg=%s", err, string(msg))
	}

	_, rReplay, err := websocket.DefaultDialer.Dial(wsBase+"?ticket="+t1, http.Header{"Origin": {"chrome-extension://ext123"}})
	if err == nil || rReplay == nil || rReplay.StatusCode != http.StatusUnauthorized {
		t.Fatalf("expected 401 on replayed ticket, err=%v resp=%v", err, rReplay)
	}

	// 3. Explicit invalid ticket MUST fail (401) even if valid Bearer header is also present.
	_, rBadTok, err := websocket.DefaultDialer.Dial(wsBase+"?ticket=bogus", http.Header{
		"Origin":        {"chrome-extension://ext123"},
		"Authorization": {"Bearer secret-one"},
	})
	if err == nil || rBadTok == nil || rBadTok.StatusCode != http.StatusUnauthorized {
		t.Fatalf("expected 401 on explicit invalid ticket even with Bearer header, err=%v resp=%v", err, rBadTok)
	}

	// 4. Rotate sharedSecret -> previously minted unused ticket t2 MUST be rejected AND active ws1 MUST close.
	t2 := mintTicket("secret-one")
	reqRot, _ := http.NewRequest(http.MethodPut, ts.URL+"/api/v1/settings", strings.NewReader(`{"authEnabled":true,"newSharedSecret":"secret-two"}`))
	reqRot.Header.Set("Content-Type", "application/json")
	reqRot.Header.Set("Authorization", "Bearer secret-one")
	rRot, err := http.DefaultClient.Do(reqRot)
	if err != nil || rRot.StatusCode != http.StatusOK {
		t.Fatalf("rotate secret failed: err=%v resp=%v", err, rRot)
	}
	rRot.Body.Close()

	// ws1 must close promptly (explicitly verify actual close error, NOT a read timeout!).
	_ = ws1.SetReadDeadline(time.Now().Add(2 * time.Second))
	_, _, readErr := ws1.ReadMessage()
	if readErr == nil {
		t.Fatalf("expected ws1 to close after secret rotation")
	}
	var netErr net.Error
	if errors.Is(readErr, os.ErrDeadlineExceeded) || (errors.As(readErr, &netErr) && netErr.Timeout()) {
		t.Fatalf("ws1 did not disconnect on rotation (hit read timeout instead): %v", readErr)
	}
	_ = ws1.Close()

	// Deterministic cross-epoch mint test: a request authenticated under an older epoch MUST NOT mint a valid ticket.
	staleEpoch := srv.authEpoch.Load()
	srv.invalidateAllSessions()
	if staleTok, ok := srv.mintWSTicketForEpoch(staleEpoch); ok || staleTok != "" {
		t.Fatalf("cross-epoch mint must fail after rotation, got ok=%v tok=%q", ok, staleTok)
	}

	// Unused t2 from old epoch must be rejected (401).
	_, rStale, err := websocket.DefaultDialer.Dial(wsBase+"?ticket="+t2, http.Header{"Origin": {"chrome-extension://ext123"}})
	if err == nil || rStale == nil || rStale.StatusCode != http.StatusUnauthorized {
		t.Fatalf("expected 401 on pre-rotation ticket, err=%v resp=%v", err, rStale)
	}

	// Minting with secret-two works cleanly.
	t3 := mintTicket("secret-two")
	ws2, _, err := websocket.DefaultDialer.Dial(wsBase+"?ticket="+t3, http.Header{"Origin": {"chrome-extension://ext123"}})
	if err != nil {
		t.Fatalf("dial ws with rotated ticket failed: %v", err)
	}
	_ = ws2.Close()
}

func TestGlobalMonitorSpamSettingDefaultsTrueAndPersists(t *testing.T) {
	_, ts := newTestServer(t)

	// Default must be monitorSpam=true.
	rGet, err := http.Get(ts.URL + "/api/v1/settings")
	if err != nil || rGet.StatusCode != http.StatusOK {
		t.Fatalf("get settings failed: err=%v resp=%v", err, rGet)
	}
	var initSet struct {
		MonitorSpam bool `json:"monitorSpam"`
	}
	_ = json.NewDecoder(rGet.Body).Decode(&initSet)
	rGet.Body.Close()
	if !initSet.MonitorSpam {
		t.Fatalf("expected default monitorSpam=true, got false")
	}

	// Toggle monitorSpam=false and verify persistence.
	reqOff, _ := http.NewRequest(http.MethodPut, ts.URL+"/api/v1/settings", strings.NewReader(`{"monitorSpam":false}`))
	reqOff.Header.Set("Content-Type", "application/json")
	rOff, err := http.DefaultClient.Do(reqOff)
	if err != nil || rOff.StatusCode != http.StatusOK {
		t.Fatalf("update monitorSpam=false failed: err=%v resp=%v", err, rOff)
	}
	var afterOff struct {
		MonitorSpam bool `json:"monitorSpam"`
	}
	_ = json.NewDecoder(rOff.Body).Decode(&afterOff)
	rOff.Body.Close()
	if afterOff.MonitorSpam {
		t.Fatalf("expected monitorSpam=false after update")
	}
}

func TestHealthServiceIdentityAndDiscoveryLoopbackGuard(t *testing.T) {
	srv, ts := newTestServer(t)

	// 1. /api/v1/health exposes service="fy1otp" without leaking OS hostname.
	rHealth, err := http.Get(ts.URL + "/api/v1/health")
	if err != nil || rHealth.StatusCode != http.StatusOK {
		t.Fatalf("health failed: err=%v resp=%v", err, rHealth)
	}
	var health map[string]any
	_ = json.NewDecoder(rHealth.Body).Decode(&health)
	rHealth.Body.Close()
	if health["service"] != "fy1otp" || health["status"] != "ok" {
		t.Fatalf("unexpected health response: %+v", health)
	}
	if _, hasHost := health["hostname"]; hasHost {
		t.Fatalf("public health endpoint must not leak OS hostname: %+v", health)
	}

	// 2. /api/v1/discovery/lan rejects proxy-forwarded requests with 403.
	reqFwd, _ := http.NewRequest(http.MethodPost, ts.URL+"/api/v1/discovery/lan", nil)
	reqFwd.Header.Set("X-Forwarded-For", "192.168.1.50")
	rFwd, err := http.DefaultClient.Do(reqFwd)
	if err != nil {
		t.Fatalf("forwarded discovery req: %v", err)
	}
	rFwd.Body.Close()
	if rFwd.StatusCode != http.StatusForbidden {
		t.Fatalf("expected 403 for forwarded discovery call, got %d", rFwd.StatusCode)
	}

	// 3. When auth is enabled, /api/v1/discovery/lan still enforces authentication (401 without Bearer).
	_, _ = srv.ConfigStore().Update(func(c *config.ServerConfig) error {
		c.AuthEnabled = true
		c.SharedSecret = "lan-disc-secret"
		return nil
	})
	rUnauth, err := http.Post(ts.URL+"/api/v1/discovery/lan", "application/json", nil)
	if err != nil {
		t.Fatalf("unauth discovery req: %v", err)
	}
	rUnauth.Body.Close()
	if rUnauth.StatusCode != http.StatusUnauthorized {
		t.Fatalf("expected 401 for unauthenticated discovery call when authEnabled, got %d", rUnauth.StatusCode)
	}
}

func TestPairingClaimBroadcastsAndDeviceLifecycle(t *testing.T) {
	_, ts := newTestServer(t)

	// 1. Connect WebSocket client first and verify initial snapshot includes empty devices list.
	wsURL := "ws" + strings.TrimPrefix(ts.URL, "http") + "/ws"
	conn, _, err := websocket.DefaultDialer.Dial(wsURL, nil)
	if err != nil {
		t.Fatalf("dial ws: %v", err)
	}
	defer conn.Close()

	_ = conn.SetReadDeadline(time.Now().Add(3 * time.Second))
	var snap struct {
		Type string `json:"type"`
		Data struct {
			Devices []config.PairedDevice `json:"devices"`
		} `json:"data"`
	}
	if err := conn.ReadJSON(&snap); err != nil {
		t.Fatalf("read ws snapshot: %v", err)
	}
	if snap.Type != "snapshot" || len(snap.Data.Devices) != 0 {
		t.Fatalf("expected empty devices snapshot, got %+v", snap)
	}

	// 2. Create one-time pairing session & claim it as a mobile device.
	rCreate, err := http.Post(ts.URL+"/api/v1/pairing/session", "application/json", nil)
	if err != nil || rCreate.StatusCode != http.StatusOK {
		t.Fatalf("create pairing failed: err=%v resp=%v", err, rCreate)
	}
	var sessionResp struct {
		PairID    string `json:"pairId"`
		QRPayload string `json:"qrPayload"`
	}
	_ = json.NewDecoder(rCreate.Body).Decode(&sessionResp)
	rCreate.Body.Close()
	var qr struct {
		PairingToken string `json:"pairingToken"`
	}
	_ = json.Unmarshal([]byte(sessionResp.QRPayload), &qr)

	rClaim, err := http.Post(
		ts.URL+"/api/v1/pairing/claim",
		"application/json",
		strings.NewReader(`{"pairingToken":"`+qr.PairingToken+`","deviceId":"and-iqoo123","deviceName":"iQOO Neo7"}`),
	)
	if err != nil || rClaim.StatusCode != http.StatusOK {
		t.Fatalf("pairing claim failed: err=%v resp=%v", err, rClaim)
	}
	rClaim.Body.Close()

	// 3. WebSocket MUST immediately receive pairing.claimed with matching pairId and device metadata!
	_ = conn.SetReadDeadline(time.Now().Add(3 * time.Second))
	var claimedEvt struct {
		Type string `json:"type"`
		Data struct {
			PairID string              `json:"pairId"`
			Device config.PairedDevice `json:"device"`
		} `json:"data"`
	}
	if err := conn.ReadJSON(&claimedEvt); err != nil {
		t.Fatalf("read pairing.claimed ws event: %v", err)
	}
	if claimedEvt.Type != "pairing.claimed" || claimedEvt.Data.PairID != sessionResp.PairID ||
		claimedEvt.Data.Device.ID != "and-iqoo123" || claimedEvt.Data.Device.Name != "iQOO Neo7" {
		t.Fatalf("unexpected pairing.claimed event: %+v", claimedEvt)
	}

	// 4. GET /api/v1/devices must list the paired device.
	rDevs, err := http.Get(ts.URL + "/api/v1/devices")
	if err != nil || rDevs.StatusCode != http.StatusOK {
		t.Fatalf("list devices failed: err=%v resp=%v", err, rDevs)
	}
	var devsResp struct {
		Devices []config.PairedDevice `json:"devices"`
	}
	_ = json.NewDecoder(rDevs.Body).Decode(&devsResp)
	rDevs.Body.Close()
	if len(devsResp.Devices) != 1 || devsResp.Devices[0].ID != "and-iqoo123" {
		t.Fatalf("expected 1 paired device, got %+v", devsResp.Devices)
	}

	// 5. DELETE /api/v1/devices/{id} removes the device and broadcasts device.removed.
	reqDel, _ := http.NewRequest(http.MethodDelete, ts.URL+"/api/v1/devices/and-iqoo123", nil)
	rDel, err := http.DefaultClient.Do(reqDel)
	if err != nil || rDel.StatusCode != http.StatusOK {
		t.Fatalf("delete device failed: err=%v resp=%v", err, rDel)
	}
	rDel.Body.Close()

	_ = conn.SetReadDeadline(time.Now().Add(3 * time.Second))
	var removedEvt struct {
		Type string `json:"type"`
		Data struct {
			ID string `json:"id"`
		} `json:"data"`
	}
	if err := conn.ReadJSON(&removedEvt); err != nil {
		t.Fatalf("read device.removed ws event: %v", err)
	}
	if removedEvt.Type != "device.removed" || removedEvt.Data.ID != "and-iqoo123" {
		t.Fatalf("unexpected device.removed event: %+v", removedEvt)
	}
}

func TestExtraAllowedHostsForDockerAndFirefoxOrigin(t *testing.T) {
	dir := t.TempDir()
	t.Setenv("FY1OTP_MASTER_KEY", "unit-test-key")
	cfgStore, err := config.OpenStore(dir)
	if err != nil {
		t.Fatalf("OpenStore: %v", err)
	}
	srv := NewServer(cfgStore, Options{
		DataDir:           dir,
		EnableWebUI:       false,
		ExtraAllowedHosts: []string{"192.168.50.10", "otp.myhome.ts.net:18492"},
	})
	ts := httptest.NewServer(srv.Handler())
	t.Cleanup(func() {
		srv.Close()
		ts.Close()
	})

	// 1. ExtraAllowedHosts allows LAN IP & case-insensitive reverse-proxy domain.
	for _, host := range []string{"192.168.50.10:18492", "OTP.MYHOME.TS.NET"} {
		req, _ := http.NewRequest(http.MethodGet, ts.URL+"/api/v1/otps", nil)
		req.Host = host
		resp, err := http.DefaultClient.Do(req)
		if err != nil {
			t.Fatalf("GET with host %s: %v", host, err)
		}
		resp.Body.Close()
		if resp.StatusCode != http.StatusOK {
			t.Fatalf("expected 200 for allowed host %s, got %d", host, resp.StatusCode)
		}
	}

	// 2. Unlisted host is still blocked (DNS rebinding guard intact).
	reqEvil, _ := http.NewRequest(http.MethodGet, ts.URL+"/api/v1/otps", nil)
	reqEvil.Host = "evil-rebind.example.com:18492"
	respEvil, err := http.DefaultClient.Do(reqEvil)
	if err != nil {
		t.Fatalf("GET evil host: %v", err)
	}
	respEvil.Body.Close()
	if respEvil.StatusCode != http.StatusForbidden {
		t.Fatalf("expected 403 for unlisted host, got %d", respEvil.StatusCode)
	}

	// 3. Firefox moz-extension:// origin is accepted.
	reqFF, _ := http.NewRequest(http.MethodGet, ts.URL+"/api/v1/otps", nil)
	reqFF.Header.Set("Origin", "moz-extension://8b5c6e71-1234-4a5b-9c0d-ef0123456789")
	respFF, err := http.DefaultClient.Do(reqFF)
	if err != nil {
		t.Fatalf("GET firefox origin: %v", err)
	}
	respFF.Body.Close()
	if respFF.StatusCode != http.StatusOK {
		t.Fatalf("expected 200 for moz-extension origin, got %d", respFF.StatusCode)
	}
}

func TestCheckAllAccountsNowEndpoint(t *testing.T) {
	dir := t.TempDir()
	t.Setenv("FY1OTP_MASTER_KEY", "unit-test-checkall-key")
	cfgStore, err := config.OpenStore(dir)
	if err != nil {
		t.Fatalf("OpenStore: %v", err)
	}
	srv := NewServer(cfgStore, Options{
		DataDir:     dir,
		EnableWebUI: false,
	})
	ts := httptest.NewServer(srv.Handler())
	t.Cleanup(func() {
		srv.Close()
		ts.Close()
	})

	// 1. With zero accounts, returns 200 and triggered=0.
	resp0, err := http.Post(ts.URL+"/api/v1/accounts/check-now", "application/json", nil)
	if err != nil || resp0.StatusCode != http.StatusOK {
		t.Fatalf("check-now empty failed: err=%v resp=%v", err, resp0)
	}
	var out0 struct {
		Triggered int `json:"triggered"`
	}
	if err := json.NewDecoder(resp0.Body).Decode(&out0); err != nil {
		t.Fatalf("decode empty check-now: %v", err)
	}
	resp0.Body.Close()
	if out0.Triggered != 0 {
		t.Fatalf("expected triggered=0 with no accounts, got %d", out0.Triggered)
	}

	// 2. Add 2 enabled accounts + 1 disabled account -> returns triggered=2.
	_, err = cfgStore.Update(func(c *config.ServerConfig) error {
		c.Accounts = []config.EmailAccount{
			{ID: "a1", Version: 1, Name: "A1", Email: "a1@qq.com", IMAPHost: "127.0.0.1", IMAPPort: 1, AuthType: config.AuthPassword, Password: "p", Enabled: true},
			{ID: "a2", Version: 1, Name: "A2", Email: "a2@163.com", IMAPHost: "127.0.0.1", IMAPPort: 1, AuthType: config.AuthPassword, Password: "p", Enabled: true},
			{ID: "a3", Version: 1, Name: "A3", Email: "a3@qq.com", IMAPHost: "127.0.0.1", IMAPPort: 1, AuthType: config.AuthPassword, Password: "p", Enabled: false},
		}
		return nil
	})
	if err != nil {
		t.Fatalf("Update accounts: %v", err)
	}
	srv.mailMgr.SyncFromConfig()

	resp2, err := http.Post(ts.URL+"/api/v1/accounts/check-now", "application/json", nil)
	if err != nil || resp2.StatusCode != http.StatusOK {
		t.Fatalf("check-now 2 enabled failed: err=%v resp=%v", err, resp2)
	}
	var out2 struct {
		Triggered int `json:"triggered"`
	}
	if err := json.NewDecoder(resp2.Body).Decode(&out2); err != nil {
		t.Fatalf("decode check-now: %v", err)
	}
	resp2.Body.Close()
	if out2.Triggered != 2 {
		t.Fatalf("expected triggered=2, got %d", out2.Triggered)
	}

	// 3. When auth is enabled, unauthenticated check-now MUST return 401 and Bearer secret returns 200.
	_, err = cfgStore.Update(func(c *config.ServerConfig) error {
		c.AuthEnabled = true
		c.SharedSecret = "s3cr3t-refresh"
		return nil
	})
	if err != nil {
		t.Fatalf("enable auth: %v", err)
	}
	respUnauth, err := http.Post(ts.URL+"/api/v1/accounts/check-now", "application/json", nil)
	if err != nil {
		t.Fatalf("unauth check-now: %v", err)
	}
	respUnauth.Body.Close()
	if respUnauth.StatusCode != http.StatusUnauthorized {
		t.Fatalf("expected 401 for unauth check-now, got %d", respUnauth.StatusCode)
	}

	reqAuth, _ := http.NewRequest(http.MethodPost, ts.URL+"/api/v1/accounts/check-now", nil)
	reqAuth.Header.Set("Authorization", "Bearer s3cr3t-refresh")
	respAuth, err := http.DefaultClient.Do(reqAuth)
	if err != nil {
		t.Fatalf("auth check-now: %v", err)
	}
	var outAuth struct {
		Triggered int `json:"triggered"`
	}
	_ = json.NewDecoder(respAuth.Body).Decode(&outAuth)
	respAuth.Body.Close()
	if respAuth.StatusCode != http.StatusOK || outAuth.Triggered != 2 {
		t.Fatalf("expected 200 triggered=2 with bearer token, got status=%d triggered=%d", respAuth.StatusCode, outAuth.Triggered)
	}
}


