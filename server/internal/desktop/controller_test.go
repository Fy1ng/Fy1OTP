package desktop

import (
	"context"
	"encoding/json"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"runtime"
	"strconv"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"github.com/gorilla/websocket"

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

func TestDesktopSamePortHotRebindPreservesCoreStateAtomicityAndEvictsNonLoopbackWS(t *testing.T) {
	t.Setenv("FY1OTP_MASTER_KEY", "desktop-hot-rebind-key")
	desktopDir := t.TempDir()
	localCfg, err := config.OpenStore(desktopDir)
	if err != nil {
		t.Fatalf("open local config: %v", err)
	}

	// Pick a free TCP port and start bound strictly to 127.0.0.1:<port>.
	probeLn, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("probe listen: %v", err)
	}
	port := probeLn.Addr().(*net.TCPAddr).Port
	_ = probeLn.Close()

	_, _ = localCfg.Update(func(c *config.ServerConfig) error {
		c.LANEnabled = false
		c.ListenAddr = fmt.Sprintf("127.0.0.1:%d", port)
		return nil
	})

	var elevateCalls atomic.Int32
	fwState := FirewallMissing
	ctrl, err := NewControllerWithOptions(desktopDir, nil, nil, ControllerOptions{
		InspectFirewall: func(tcpPort int) FirewallStatus {
			return fwState
		},
		ElevateFirewall: func(tcpPort int) (FirewallStatus, error) {
			elevateCalls.Add(1)
			fwState = FirewallOK
			return FirewallOK, nil
		},
	})
	if err != nil {
		t.Fatalf("NewControllerWithOptions: %v", err)
	}
	defer ctrl.Close()

	// Startup MUST NOT pop UAC on loopback (or even passively).
	if elevateCalls.Load() != 0 {
		t.Fatalf("startup must not trigger UAC elevation, got %d calls", elevateCalls.Load())
	}

	// 1. Seed an in-memory OTP and open an active loopback WebSocket on 127.0.0.1:<port>.
	rIng, err := http.Post(
		fmt.Sprintf("http://127.0.0.1:%d/api/v1/ingest/sms", port),
		"application/json",
		strings.NewReader(`{"deviceId":"p1","messageId":"m1","sender":"10690","body":"【GitHub】验证码 918273"}`),
	)
	if err != nil || rIng.StatusCode != http.StatusOK {
		t.Fatalf("seed OTP before rebind failed: err=%v resp=%v", err, rIng)
	}
	rIng.Body.Close()

	// Verify /api/v1/info reports lanEnabled=false and pairing QR only contains loopback while bound to 127.0.0.1.
	rInfo1, err := http.Get(ctrl.BridgeURL() + "/api/v1/info")
	if err != nil {
		t.Fatalf("get info1: %v", err)
	}
	var info1 struct {
		LANEnabled   bool     `json:"lanEnabled"`
		LANEndpoints []string `json:"lanEndpoints"`
	}
	_ = json.NewDecoder(rInfo1.Body).Decode(&info1)
	rInfo1.Body.Close()
	if info1.LANEnabled || len(info1.LANEndpoints) != 1 || !strings.HasPrefix(info1.LANEndpoints[0], "http://127.0.0.1:") {
		t.Fatalf("expected loopback-only info before enabling LAN, got %+v", info1)
	}

	loopWS, _, err := websocket.DefaultDialer.Dial(fmt.Sprintf("ws://127.0.0.1:%d/ws", port), nil)
	if err != nil {
		t.Fatalf("dial loopback ws: %v", err)
	}
	defer loopWS.Close()
	_ = loopWS.SetReadDeadline(time.Now().Add(2 * time.Second))
	if _, _, err := loopWS.ReadMessage(); err != nil {
		t.Fatalf("read initial loopback ws snapshot: %v", err)
	}

	// 2. Hot-rebind SAME port 127.0.0.1:<port> -> 0.0.0.0:<port> via PUT /api/v1/settings (sent directly over oldHTTP!).
	reqEnableLAN, _ := http.NewRequest(
		http.MethodPut,
		fmt.Sprintf("http://127.0.0.1:%d/api/v1/settings", port),
		strings.NewReader(`{"lanEnabled":true}`),
	)
	reqEnableLAN.Header.Set("Content-Type", "application/json")
	respEnable, err := http.DefaultClient.Do(reqEnableLAN)
	if err != nil || respEnable.StatusCode != http.StatusOK {
		t.Fatalf("same-port hot-rebind to 0.0.0.0:%d failed: err=%v resp=%v", port, err, respEnable)
	}
	respEnable.Body.Close()

	if elevateCalls.Load() != 1 {
		t.Fatalf("expected exactly 1 firewall elevation call when transitioning to LAN, got %d", elevateCalls.Load())
	}

	// Verify /api/v1/info now reports lanEnabled=true and OTP 918273 is STILL in memory!
	rInfo2, err := http.Get(fmt.Sprintf("http://127.0.0.1:%d/api/v1/info", port))
	if err != nil {
		t.Fatalf("get info after hot-rebind failed: %v", err)
	}
	var info2 struct {
		LANEnabled   bool     `json:"lanEnabled"`
		ListenAddr   string   `json:"listenAddr"`
		LANEndpoints []string `json:"lanEndpoints"`
	}
	_ = json.NewDecoder(rInfo2.Body).Decode(&info2)
	rInfo2.Body.Close()
	if !info2.LANEnabled {
		t.Fatalf("expected runtime lanEnabled=true after hot-rebind, got %+v", info2)
	}

	latest, ok, err := ctrl.LatestOTP(context.Background())
	if err != nil || !ok || latest.Code != "918273" {
		t.Fatalf("hot-rebind lost in-memory OTP! ok=%v err=%v latest=%+v", ok, err, latest)
	}

	// 3. Mixed PUT atomicity + firewall rule preservation test:
	//    Occupy another port, send mixed PUT changing listenAddr (LAN) + otpTtlSeconds=600 -> MUST fail BEFORE
	//    mutating cfgStore AND BEFORE calling ElevateFirewall on the occupied port!
	fwState = FirewallMissing
	busyLn, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("listen busy port: %v", err)
	}
	defer busyLn.Close()
	busyPort := busyLn.Addr().(*net.TCPAddr).Port

	reqMixedFail, _ := http.NewRequest(
		http.MethodPut,
		ctrl.BridgeURL()+"/api/v1/settings",
		strings.NewReader(fmt.Sprintf(`{"lanEnabled":true,"listenAddr":"0.0.0.0:%s","otpTtlSeconds":600}`, strconv.Itoa(busyPort))),
	)
	reqMixedFail.Header.Set("Content-Type", "application/json")
	respMixedFail, err := http.DefaultClient.Do(reqMixedFail)
	if err != nil {
		t.Fatalf("mixed fail PUT error: %v", err)
	}
	respMixedFail.Body.Close()
	if respMixedFail.StatusCode == http.StatusOK {
		t.Fatalf("expected mixed PUT to occupied port %d to fail", busyPort)
	}
	if elevateCalls.Load() != 1 {
		t.Fatalf("failed port bind MUST NOT overwrite firewall rules via ElevateFirewall, got %d calls", elevateCalls.Load())
	}

	// Contradictory lanEnabled=false + listenAddr=0.0.0.0:<port> MUST be rejected with 400!
	reqContra, _ := http.NewRequest(
		http.MethodPut,
		ctrl.BridgeURL()+"/api/v1/settings",
		strings.NewReader(fmt.Sprintf(`{"lanEnabled":false,"listenAddr":"0.0.0.0:%d"}`, port)),
	)
	reqContra.Header.Set("Content-Type", "application/json")
	respContra, err := http.DefaultClient.Do(reqContra)
	if err != nil {
		t.Fatalf("contradictory PUT error: %v", err)
	}
	respContra.Body.Close()
	if respContra.StatusCode != http.StatusBadRequest {
		t.Fatalf("expected 400 for contradictory lanEnabled=false + 0.0.0.0 listenAddr, got %d", respContra.StatusCode)
	}

	// Ephemeral port 0 (including contradictory lanEnabled=false + 0.0.0.0:0) MUST be rejected with 400!
	for _, zeroBody := range []string{
		`{"lanEnabled":false,"listenAddr":"0.0.0.0:0"}`,
		`{"listenAddr":"127.0.0.1:0"}`,
	} {
		reqZero, _ := http.NewRequest(
			http.MethodPut,
			ctrl.BridgeURL()+"/api/v1/settings",
			strings.NewReader(zeroBody),
		)
		reqZero.Header.Set("Content-Type", "application/json")
		respZero, zeroErr := http.DefaultClient.Do(reqZero)
		if zeroErr != nil {
			t.Fatalf("port 0 PUT error (%s): %v", zeroBody, zeroErr)
		}
		respZero.Body.Close()
		if respZero.StatusCode != http.StatusBadRequest {
			t.Fatalf("expected 400 for port 0 settings payload %s, got %d", zeroBody, respZero.StatusCode)
		}
	}
	if elevateCalls.Load() != 1 {
		t.Fatalf("rejected settings payloads MUST NOT invoke ElevateFirewall, got %d", elevateCalls.Load())
	}

	// Verify otpTtlSeconds was NOT partially committed to 600 and 0.0.0.0:<port> listener is still alive!
	rSetAfterFail, err := http.Get(fmt.Sprintf("http://127.0.0.1:%d/api/v1/settings", port))
	if err != nil {
		t.Fatalf("0.0.0.0:%d listener died after failed cross-port rebind: %v", port, err)
	}
	var setAfterFail struct {
		OTPTTLSeconds int  `json:"otpTtlSeconds"`
		LANEnabled    bool `json:"lanEnabled"`
	}
	_ = json.NewDecoder(rSetAfterFail.Body).Decode(&setAfterFail)
	rSetAfterFail.Body.Close()
	if setAfterFail.OTPTTLSeconds != 300 || !setAfterFail.LANEnabled {
		t.Fatalf("failed rebind partially mutated persisted settings: %+v", setAfterFail)
	}

	// 4. If host has a non-loopback LAN endpoint in info2.LANEndpoints, connect a non-loopback WS client and verify
	//    narrowing back to 127.0.0.1:<port> immediately evicts the LAN WS client while keeping loopback WS alive!
	var lanWS *websocket.Conn
	for _, ep := range info2.LANEndpoints {
		if !strings.Contains(ep, "127.0.0.1") && (strings.HasPrefix(ep, "http://192.168.") || strings.HasPrefix(ep, "http://10.") || strings.HasPrefix(ep, "http://172.")) {
			wsTarget := "ws" + strings.TrimPrefix(ep, "http") + "/ws"
			if c, _, dialErr := websocket.DefaultDialer.Dial(wsTarget, nil); dialErr == nil {
				lanWS = c
				defer lanWS.Close()
				_ = lanWS.SetReadDeadline(time.Now().Add(2 * time.Second))
				_, _, _ = lanWS.ReadMessage()
				break
			}
		}
	}

	// Narrow back using empty listenAddr string (regression test for UI clearing listenAddr while unchecking lanEnabled)!
	reqDisableLAN, _ := http.NewRequest(
		http.MethodPut,
		ctrl.BridgeURL()+"/api/v1/settings",
		strings.NewReader(`{"lanEnabled":false,"listenAddr":""}`),
	)
	reqDisableLAN.Header.Set("Content-Type", "application/json")
	respDisable, err := http.DefaultClient.Do(reqDisableLAN)
	if err != nil || respDisable.StatusCode != http.StatusOK {
		t.Fatalf("same-port hot-rebind back to 127.0.0.1:%d failed: err=%v resp=%v", port, err, respDisable)
	}
	respDisable.Body.Close()

	if lanWS != nil {
		_ = lanWS.SetReadDeadline(time.Now().Add(2 * time.Second))
		if _, _, closeErr := lanWS.ReadMessage(); closeErr == nil {
			t.Fatalf("expected non-loopback LAN WebSocket to be evicted immediately upon disabling LAN")
		}
	}

	// Loopback WS and in-memory OTP 918273 must still be alive on 127.0.0.1:<port>!
	if err := loopWS.WriteMessage(websocket.TextMessage, []byte(`{"type":"ping"}`)); err != nil {
		t.Fatalf("loopback WS write ping failed after narrowing to loopback: %v", err)
	}
	_ = loopWS.SetReadDeadline(time.Now().Add(2 * time.Second))
	if _, pongMsg, err := loopWS.ReadMessage(); err != nil || !strings.Contains(string(pongMsg), `"pong"`) {
		t.Fatalf("expected pong on surviving loopback WS, err=%v msg=%s", err, string(pongMsg))
	}
	latest2, ok2, err2 := ctrl.LatestOTP(context.Background())
	if err2 != nil || !ok2 || latest2.Code != "918273" {
		t.Fatalf("narrowing back to loopback lost in-memory OTP: ok=%v err=%v", ok2, err2)
	}
}

func TestDesktopRemoteModeBypassesGlobalProxyAndBlocksTokenRedirect(t *testing.T) {
	t.Setenv("FY1OTP_MASTER_KEY", "desktop-proxy-bypass-key")

	// Start a trap HTTP proxy and configure global HTTP_PROXY / ALL_PROXY env vars.
	var proxyHits atomic.Int32
	trapLn, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("listen trap proxy: %v", err)
	}
	trapSrv := &http.Server{
		Handler: http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			proxyHits.Add(1)
			http.Error(w, "hijacked by global proxy", http.StatusBadGateway)
		}),
	}
	go func() { _ = trapSrv.Serve(trapLn) }()
	defer func() {
		_ = trapSrv.Close()
		_ = trapLn.Close()
	}()

	trapURL := "http://" + trapLn.Addr().String()
	t.Setenv("HTTP_PROXY", trapURL)
	t.Setenv("HTTPS_PROXY", trapURL)
	t.Setenv("ALL_PROXY", trapURL)
	t.Setenv("NO_PROXY", "")

	// Start a fake remote server that redirects /api/v1/otps if ?redirect=1, otherwise verifies Bearer token.
	var leakedToEvil atomic.Int32
	evilTS := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Header.Get("Authorization") != "" {
			leakedToEvil.Add(1)
		}
		w.WriteHeader(http.StatusOK)
	}))
	defer evilTS.Close()

	var redirectMode atomic.Bool
	remoteTS := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if redirectMode.Load() {
			http.Redirect(w, r, evilTS.URL+"/steal", http.StatusFound)
			return
		}
		if r.Header.Get("Authorization") != "Bearer lan-token-123" {
			http.Error(w, `{"error":"unauthorized"}`, http.StatusUnauthorized)
			return
		}
		w.Header().Set("Content-Type", "application/json")
		_, _ = io.WriteString(w, `{"seq":1,"items":[{"id":"1","code":"445566","issuer":"Test"}]}`)
	}))
	defer remoteTS.Close()

	desktopDir := t.TempDir()
	ctrl, err := NewControllerWithOptions(desktopDir, nil, nil, ControllerOptions{SkipFirewallPrompt: true})
	if err != nil {
		t.Fatalf("NewController: %v", err)
	}
	defer ctrl.Close()

	// Use a direct no-proxy client for test calls to ctrl.BridgeURL() itself!
	directTestClient := &http.Client{Transport: &http.Transport{Proxy: nil}, Timeout: 4 * time.Second}

	reqSw, _ := http.NewRequest(
		http.MethodPut,
		ctrl.BridgeURL()+"/_desktop/prefs",
		strings.NewReader(`{"mode":"remote","remoteUrl":"`+remoteTS.URL+`","newRemoteToken":"lan-token-123"}`),
	)
	reqSw.Header.Set("Content-Type", "application/json")
	rSw, err := directTestClient.Do(reqSw)
	if err != nil || rSw.StatusCode != http.StatusOK {
		t.Fatalf("switch remote failed: err=%v resp=%v", err, rSw)
	}
	rSw.Body.Close()

	// 1. Both bridge reverse-proxy and LatestOTP MUST bypass HTTP_PROXY/ALL_PROXY (0 proxyHits!).
	rList, err := directTestClient.Get(ctrl.BridgeURL() + "/api/v1/otps")
	if err != nil || rList.StatusCode != http.StatusOK {
		t.Fatalf("bridge remote GET failed under global HTTP_PROXY: err=%v resp=%v", err, rList)
	}
	rList.Body.Close()

	entry, ok, err := ctrl.LatestOTP(context.Background())
	if err != nil || !ok || entry.Code != "445566" {
		t.Fatalf("LatestOTP failed under global HTTP_PROXY: ok=%v err=%v entry=%+v", ok, err, entry)
	}
	if proxyHits.Load() != 0 {
		t.Fatalf("expected 0 global proxy hits for local/private RemoteURL, got %d", proxyHits.Load())
	}

	// 2. If remote server responds with 302 redirect, both LatestOTP and bridge proxy MUST reject it and NEVER leak Bearer token!
	redirectMode.Store(true)
	if _, _, err := ctrl.LatestOTP(context.Background()); err == nil {
		t.Fatalf("expected LatestOTP to reject 302 redirect from remote server")
	}
	rRedir, err := directTestClient.Get(ctrl.BridgeURL() + "/api/v1/otps")
	if err != nil {
		t.Fatalf("bridge GET during redirect test failed: %v", err)
	}
	rRedir.Body.Close()
	if rRedir.StatusCode != http.StatusBadGateway {
		t.Fatalf("expected bridge to block 302 redirect with 502, got %d", rRedir.StatusCode)
	}
	if leakedToEvil.Load() != 0 {
		t.Fatalf("SECURITY VIOLATION: Bearer token leaked across redirect!")
	}
}

func TestWindowControlBridgeAndBootstrap(t *testing.T) {
	dir := t.TempDir()
	ctrl, err := NewControllerWithOptions(dir, nil, nil, ControllerOptions{SkipFirewallPrompt: true})
	if err != nil {
		t.Fatalf("NewController: %v", err)
	}
	defer ctrl.Close()

	client := &http.Client{Transport: &http.Transport{Proxy: nil}, Timeout: 4 * time.Second}

	// 1. Before SetWindowControls: customTitleBar must be false and actions return 501.
	resp, err := client.Get(ctrl.BridgeURL() + "/_desktop/bootstrap")
	if err != nil {
		t.Fatalf("bootstrap GET: %v", err)
	}
	var boot1 struct {
		CustomTitleBar  bool   `json:"customTitleBar"`
		WindowTitle     string `json:"windowTitle"`
		WindowMaximized bool   `json:"windowMaximized"`
	}
	if err := json.NewDecoder(resp.Body).Decode(&boot1); err != nil {
		resp.Body.Close()
		t.Fatalf("decode boot1: %v", err)
	}
	resp.Body.Close()
	if boot1.CustomTitleBar || boot1.WindowTitle != "Fy1OTP" || boot1.WindowMaximized {
		t.Fatalf("unexpected default bootstrap window state: %+v", boot1)
	}

	rUnwired, err := client.Post(ctrl.BridgeURL()+"/_desktop/window/minimize", "application/json", nil)
	if err != nil {
		t.Fatalf("unwired minimize POST: %v", err)
	}
	rUnwired.Body.Close()
	if rUnwired.StatusCode != http.StatusNotImplemented {
		t.Fatalf("expected 501 when window controls unwired, got %d", rUnwired.StatusCode)
	}

	// 2. Wire WindowControls and verify bootstrap + all 3 actions + X-Forwarded-For rejection.
	var minCalls, closeCalls int
	var maxState bool
	ctrl.SetWindowControls(WindowControls{
		Title:    "Fy1OTP [标题栏测试]",
		Minimize: func() { minCalls++ },
		ToggleMaximize: func() bool {
			maxState = !maxState
			return maxState
		},
		IsMaximized: func() bool { return maxState },
		Close:       func() { closeCalls++ },
	})

	resp2, err := client.Get(ctrl.BridgeURL() + "/_desktop/bootstrap")
	if err != nil {
		t.Fatalf("bootstrap2 GET: %v", err)
	}
	var boot2 struct {
		Platform             string `json:"platform"`
		CustomTitleBar       bool   `json:"customTitleBar"`
		CustomToastSupported bool   `json:"customToastSupported"`
		WindowTitle          string `json:"windowTitle"`
		WindowMaximized      bool   `json:"windowMaximized"`
	}
	if err := json.NewDecoder(resp2.Body).Decode(&boot2); err != nil {
		resp2.Body.Close()
		t.Fatalf("decode boot2: %v", err)
	}
	resp2.Body.Close()
	wantCustomBar := SupportsCustomTitleBar(runtime.GOOS)
	wantCustomToast := SupportsCustomToast(runtime.GOOS)
	if boot2.Platform != runtime.GOOS ||
		boot2.CustomTitleBar != wantCustomBar ||
		boot2.CustomToastSupported != wantCustomToast ||
		boot2.WindowTitle != "Fy1OTP [标题栏测试]" ||
		boot2.WindowMaximized {
		t.Fatalf("unexpected wired bootstrap window state: %+v (want platform=%s customTitleBar=%v customToast=%v)",
			boot2, runtime.GOOS, wantCustomBar, wantCustomToast)
	}

	// Spoofed forwarded header must be rejected with 403.
	spoofReq, _ := http.NewRequest(http.MethodPost, ctrl.BridgeURL()+"/_desktop/window/close", nil)
	spoofReq.Header.Set("X-Forwarded-For", "10.0.0.5")
	rSpoof, err := client.Do(spoofReq)
	if err != nil {
		t.Fatalf("spoof close: %v", err)
	}
	rSpoof.Body.Close()
	if rSpoof.StatusCode != http.StatusForbidden || closeCalls != 0 {
		t.Fatalf("expected 403 & 0 closeCalls on forwarded request, got %d (%d)", rSpoof.StatusCode, closeCalls)
	}

	// Valid minimize, toggle-maximize (true -> false), close.
	rMin, err := client.Post(ctrl.BridgeURL()+"/_desktop/window/minimize", "application/json", nil)
	if err != nil || rMin.StatusCode != http.StatusOK {
		t.Fatalf("minimize failed: err=%v resp=%v", err, rMin)
	}
	rMin.Body.Close()
	if minCalls != 1 {
		t.Fatalf("expected 1 minimize call, got %d", minCalls)
	}

	for _, wantMax := range []bool{true, false} {
		rMax, err := client.Post(ctrl.BridgeURL()+"/_desktop/window/toggle-maximize", "application/json", nil)
		if err != nil || rMax.StatusCode != http.StatusOK {
			t.Fatalf("toggle-maximize failed: err=%v resp=%v", err, rMax)
		}
		var body struct {
			Maximized bool `json:"maximized"`
		}
		_ = json.NewDecoder(rMax.Body).Decode(&body)
		rMax.Body.Close()
		if body.Maximized != wantMax {
			t.Fatalf("toggle-maximize returned %v, want %v", body.Maximized, wantMax)
		}
	}

	rClose, err := client.Post(ctrl.BridgeURL()+"/_desktop/window/close", "application/json", nil)
	if err != nil || rClose.StatusCode != http.StatusOK {
		t.Fatalf("close failed: err=%v resp=%v", err, rClose)
	}
	rClose.Body.Close()
	if closeCalls != 1 {
		t.Fatalf("expected 1 close call, got %d", closeCalls)
	}
}
