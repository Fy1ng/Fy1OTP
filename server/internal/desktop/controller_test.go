package desktop

import (
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"

	"github.com/fy1ng/fy1otp/internal/api"
	"github.com/fy1ng/fy1otp/internal/config"
)

func TestDesktopLocalAndRemoteModeIsolation(t *testing.T) {
	t.Setenv("FY1OTP_MASTER_KEY", "desktop-test-key")

	// Start a separate real remote headless server requiring auth.
	remoteDir := t.TempDir()
	remoteCfg, err := config.OpenStore(remoteDir)
	if err != nil {
		t.Fatalf("open remote config: %v", err)
	}
	_, err = remoteCfg.Update(func(c *config.ServerConfig) error {
		c.AuthEnabled = true
		c.SharedSecret = "remote-secret-xyz"
		return nil
	})
	if err != nil {
		t.Fatalf("update remote config: %v", err)
	}
	remoteCore := api.NewServer(remoteCfg, api.Options{DataDir: remoteDir})
	remoteTS := httptest.NewServer(remoteCore.Handler())
	defer func() {
		remoteCore.Close()
		remoteTS.Close()
	}()

	// Ingest an OTP into the remote server.
	reqIng, _ := http.NewRequest(http.MethodPost, remoteTS.URL+"/api/v1/ingest/sms",
		strings.NewReader(`{"deviceId":"d1","messageId":"rm1","sender":"10690","body":"【Steam】验证码 774411"}`))
	reqIng.Header.Set("Authorization", "Bearer remote-secret-xyz")
	reqIng.Header.Set("Content-Type", "application/json")
	rIng, err := http.DefaultClient.Do(reqIng)
	if err != nil || rIng.StatusCode != http.StatusOK {
		t.Fatalf("seed remote OTP failed: err=%v resp=%v", err, rIng)
	}
	rIng.Body.Close()

	// Create desktop controller in its own local dir (defaults to local mode, using an ephemeral server listen port).
	desktopDir := t.TempDir()
	localCfg, err := config.OpenStore(desktopDir)
	if err != nil {
		t.Fatalf("open local config: %v", err)
	}
	_, _ = localCfg.Update(func(c *config.ServerConfig) error {
		c.ListenAddr = "127.0.0.1:0"
		return nil
	})

	ctrl, err := NewController(desktopDir, nil, nil)
	if err != nil {
		t.Fatalf("NewController: %v", err)
	}
	defer ctrl.Close()

	// Switch to remote mode with remoteToken stored in desktop.json (never exposed in bootstrap!).
	switchBody := `{"mode":"remote","remoteUrl":"` + remoteTS.URL + `","newRemoteToken":"remote-secret-xyz"}`
	reqSw, _ := http.NewRequest(http.MethodPut, ctrl.BridgeURL()+"/_desktop/prefs", strings.NewReader(switchBody))
	reqSw.Header.Set("Content-Type", "application/json")
	respSw, err := http.DefaultClient.Do(reqSw)
	if err != nil {
		t.Fatalf("switch remote: %v", err)
	}
	var boot map[string]any
	_ = json.NewDecoder(respSw.Body).Decode(&boot)
	respSw.Body.Close()
	if respSw.StatusCode != http.StatusOK {
		t.Fatalf("switch remote status=%d body=%+v", respSw.StatusCode, boot)
	}
	// Verify local server was stopped in remote mode.
	if boot["localListen"] != "" {
		t.Fatalf("local server must be stopped in remote mode, got localListen=%v", boot["localListen"])
	}

	// Query OTPs through desktop bridge -> must proxy to remote with server-side Bearer token!
	respList, err := http.Get(ctrl.BridgeURL() + "/api/v1/otps")
	if err != nil {
		t.Fatalf("get otps via bridge: %v", err)
	}
	var listResp struct {
		Items []struct {
			Code string `json:"code"`
		} `json:"items"`
	}
	_ = json.NewDecoder(respList.Body).Decode(&listResp)
	respList.Body.Close()
	if respList.StatusCode != http.StatusOK || len(listResp.Items) != 1 || listResp.Items[0].Code != "774411" {
		t.Fatalf("expected proxied remote OTP 774411, status=%d items=%+v", respList.StatusCode, listResp.Items)
	}

	// Verify tray LatestOTP works in remote mode.
	latest, ok, err := ctrl.LatestOTP(context.Background())
	if err != nil || !ok || latest.Code != "774411" {
		t.Fatalf("LatestOTP in remote mode failed: ok=%v err=%v code=%q", ok, err, latest.Code)
	}

	// Stop remote server -> desktop bridge MUST return 502 honestly (never silently fall back to local).
	remoteTS.Close()
	respDown, err := http.Get(ctrl.BridgeURL() + "/api/v1/otps")
	if err != nil {
		t.Fatalf("get otps while remote down: %v", err)
	}
	respDown.Body.Close()
	if respDown.StatusCode != http.StatusBadGateway {
		t.Fatalf("expected honest 502 when remote is offline, got %d", respDown.StatusCode)
	}

	// Verify OAuth PKCE redirectUri generated through desktop Local bridge preserves actual bridge port (B02).
	reqBackLocal, _ := http.NewRequest(http.MethodPut, ctrl.BridgeURL()+"/_desktop/prefs", strings.NewReader(`{"mode":"local"}`))
	reqBackLocal.Header.Set("Content-Type", "application/json")
	rBack, err := http.DefaultClient.Do(reqBackLocal)
	if err != nil || rBack.StatusCode != http.StatusOK {
		t.Fatalf("switch back to local failed: err=%v resp=%v", err, rBack)
	}
	rBack.Body.Close()

	rOA, err := http.Post(ctrl.BridgeURL()+"/api/v1/oauth/start", "application/json",
		strings.NewReader(`{"provider":"google","mode":"pkce_loopback","clientId":"test-client-id"}`))
	if err != nil || rOA.StatusCode != http.StatusOK {
		t.Fatalf("oauth start via desktop bridge failed: err=%v resp=%v", err, rOA)
	}
	var oaResp struct {
		AuthURL string `json:"authUrl"`
	}
	_ = json.NewDecoder(rOA.Body).Decode(&oaResp)
	rOA.Body.Close()
	wantPort := strings.TrimPrefix(ctrl.BridgeURL(), "http://")
	if !strings.Contains(oaResp.AuthURL, strings.ReplaceAll(wantPort, ":", "%3A")) {
		t.Fatalf("expected OAuth redirect_uri to include actual bridge host:port %s, got %s", wantPort, oaResp.AuthURL)
	}
}

func TestDesktopRemoteOriginChangeClearsTokenAndDiscoverSecurity(t *testing.T) {
	t.Setenv("FY1OTP_MASTER_KEY", "desktop-test-key-2")
	desktopDir := t.TempDir()
	localCfg, err := config.OpenStore(desktopDir)
	if err != nil {
		t.Fatalf("open local config: %v", err)
	}
	_, _ = localCfg.Update(func(c *config.ServerConfig) error {
		c.ListenAddr = "127.0.0.1:0"
		return nil
	})

	ctrl, err := NewController(desktopDir, nil, nil)
	if err != nil {
		t.Fatalf("NewController: %v", err)
	}
	defer ctrl.Close()

	// 1. Plaintext HTTP to a public hostname MUST be rejected.
	reqBadPub, _ := http.NewRequest(http.MethodPut, ctrl.BridgeURL()+"/_desktop/prefs",
		strings.NewReader(`{"mode":"remote","remoteUrl":"http://otp.example.com:18492"}`))
	reqBadPub.Header.Set("Content-Type", "application/json")
	rBadPub, err := http.DefaultClient.Do(reqBadPub)
	if err != nil {
		t.Fatalf("bad public url request: %v", err)
	}
	rBadPub.Body.Close()
	if rBadPub.StatusCode != http.StatusBadRequest {
		t.Fatalf("expected 400 for plaintext public remoteUrl, got %d", rBadPub.StatusCode)
	}

	// 2. Configure remote host A with a secret token.
	reqA, _ := http.NewRequest(http.MethodPut, ctrl.BridgeURL()+"/_desktop/prefs",
		strings.NewReader(`{"mode":"remote","remoteUrl":"http://192.168.1.10:18492","newRemoteToken":"secret-host-a"}`))
	reqA.Header.Set("Content-Type", "application/json")
	rA, err := http.DefaultClient.Do(reqA)
	if err != nil || rA.StatusCode != http.StatusOK {
		t.Fatalf("set remote host A failed: err=%v resp=%v", err, rA)
	}
	rA.Body.Close()
	if ctrl.Prefs().RemoteToken != "secret-host-a" {
		t.Fatalf("expected saved remote token for host A")
	}

	// 3. Switch remoteUrl to host B without providing a new token -> MUST automatically wipe host A's token!
	reqB, _ := http.NewRequest(http.MethodPut, ctrl.BridgeURL()+"/_desktop/prefs",
		strings.NewReader(`{"mode":"remote","remoteUrl":"http://192.168.1.20:18492"}`))
	reqB.Header.Set("Content-Type", "application/json")
	rB, err := http.DefaultClient.Do(reqB)
	if err != nil || rB.StatusCode != http.StatusOK {
		t.Fatalf("switch to host B failed: err=%v resp=%v", err, rB)
	}
	rB.Body.Close()
	if ctrl.Prefs().RemoteToken != "" {
		t.Fatalf("expected old remote token to be cleared on origin change, got %q", ctrl.Prefs().RemoteToken)
	}

	// 4. /_desktop/discover rejects X-Forwarded-For with 403 and works on direct loopback.
	reqFwd, _ := http.NewRequest(http.MethodPost, ctrl.BridgeURL()+"/_desktop/discover", nil)
	reqFwd.Header.Set("X-Forwarded-For", "192.168.1.99")
	rFwd, err := http.DefaultClient.Do(reqFwd)
	if err != nil {
		t.Fatalf("forwarded discover req: %v", err)
	}
	rFwd.Body.Close()
	if rFwd.StatusCode != http.StatusForbidden {
		t.Fatalf("expected 403 when X-Forwarded-For is set on /_desktop/discover, got %d", rFwd.StatusCode)
	}
}

func TestDesktopLANListenerDiscoveryLifecycleAcrossModeSwitches(t *testing.T) {
	t.Setenv("FY1OTP_MASTER_KEY", "desktop-test-key-3")
	desktopDir := t.TempDir()
	localCfg, err := config.OpenStore(desktopDir)
	if err != nil {
		t.Fatalf("open local config: %v", err)
	}
	_, _ = localCfg.Update(func(c *config.ServerConfig) error {
		c.LANEnabled = true
		c.ListenAddr = "0.0.0.0:0"
		return nil
	})

	ctrl, err := NewController(desktopDir, nil, nil)
	if err != nil {
		t.Fatalf("NewController: %v", err)
	}
	defer ctrl.Close()

	// 1. In local LAN mode, localCore is active with a real bound address.
	ctrl.mu.Lock()
	firstListen := ctrl.localListen
	ctrl.mu.Unlock()
	if firstListen == "" {
		t.Fatalf("expected local LAN listener to bind on startup")
	}

	// 2. Switch to remote mode -> stops localCore and its UDP discovery responder cleanly.
	reqRem, _ := http.NewRequest(http.MethodPut, ctrl.BridgeURL()+"/_desktop/prefs",
		strings.NewReader(`{"mode":"remote","remoteUrl":"http://192.168.1.10:18492"}`))
	reqRem.Header.Set("Content-Type", "application/json")
	rRem, err := http.DefaultClient.Do(reqRem)
	if err != nil || rRem.StatusCode != http.StatusOK {
		t.Fatalf("switch to remote failed: err=%v resp=%v", err, rRem)
	}
	rRem.Body.Close()

	ctrl.mu.Lock()
	remCore := ctrl.localCore
	ctrl.mu.Unlock()
	if remCore != nil {
		t.Fatalf("expected localCore (and UDP responder) stopped in remote mode")
	}

	// 3. Switch back to local mode -> cleanly rebinds HTTP + UDP discovery responder without port leak.
	reqLoc, _ := http.NewRequest(http.MethodPut, ctrl.BridgeURL()+"/_desktop/prefs",
		strings.NewReader(`{"mode":"local"}`))
	reqLoc.Header.Set("Content-Type", "application/json")
	rLoc, err := http.DefaultClient.Do(reqLoc)
	if err != nil || rLoc.StatusCode != http.StatusOK {
		t.Fatalf("switch back to local failed: err=%v resp=%v", err, rLoc)
	}
	rLoc.Body.Close()

	ctrl.mu.Lock()
	secondListen := ctrl.localListen
	ctrl.mu.Unlock()
	if secondListen == "" {
		t.Fatalf("expected local LAN listener to rebind cleanly after switching back from remote")
	}
}
