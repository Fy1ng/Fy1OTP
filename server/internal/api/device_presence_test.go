package api

import (
	"encoding/json"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/gorilla/websocket"
)

func TestDevicePresenceHeartbeatPausedExpiryAndUnpaired(t *testing.T) {
	srv, ts := newTestServer(t)
	srv.mu.Lock()
	srv.deviceOnlineTTL = 120 * time.Millisecond
	srv.deviceSleepingTTL = 350 * time.Millisecond
	srv.mu.Unlock()

	wsURL := "ws" + strings.TrimPrefix(ts.URL, "http") + "/ws"
	conn, _, err := websocket.DefaultDialer.Dial(wsURL, nil)
	if err != nil {
		t.Fatalf("dial ws: %v", err)
	}
	defer conn.Close()

	// Drain initial snapshot.
	_ = conn.SetReadDeadline(time.Now().Add(3 * time.Second))
	var initSnap map[string]any
	if err := conn.ReadJSON(&initSnap); err != nil {
		t.Fatalf("read snapshot: %v", err)
	}

	// 1. Validation: missing deviceId or invalid status must return 400.
	rBad, err := http.Post(ts.URL+"/api/v1/devices/heartbeat", "application/json", strings.NewReader(`{"deviceId":"","status":"online"}`))
	if err != nil || rBad.StatusCode != http.StatusBadRequest {
		t.Fatalf("expected 400 for empty deviceId, got err=%v resp=%v", err, rBad)
	}
	rBad.Body.Close()

	rBadStatus, err := http.Post(ts.URL+"/api/v1/devices/heartbeat", "application/json", strings.NewReader(`{"deviceId":"dev-1","status":"sleeping"}`))
	if err != nil || rBadStatus.StatusCode != http.StatusBadRequest {
		t.Fatalf("expected 400 for invalid status, got err=%v resp=%v", err, rBadStatus)
	}
	rBadStatus.Body.Close()

	// 2. Paused heartbeat from an unknown device must NOT resurrect/create a record.
	rGhost, err := http.Post(ts.URL+"/api/v1/devices/heartbeat", "application/json", strings.NewReader(`{"deviceId":"ghost-dev","deviceName":"Ghost","status":"paused"}`))
	if err != nil || rGhost.StatusCode != http.StatusOK {
		t.Fatalf("ghost paused heartbeat failed: err=%v resp=%v", err, rGhost)
	}
	rGhost.Body.Close()

	rList0, _ := http.Get(ts.URL + "/api/v1/devices")
	var list0 struct {
		Devices []PairedDeviceView `json:"devices"`
	}
	_ = json.NewDecoder(rList0.Body).Decode(&list0)
	rList0.Body.Close()
	if len(list0.Devices) != 0 {
		t.Fatalf("expected 0 devices after unknown paused heartbeat, got %+v", list0.Devices)
	}

	// 3. Online heartbeat registers device and broadcasts device.updated with status="online".
	rOnline, err := http.Post(
		ts.URL+"/api/v1/devices/heartbeat",
		"application/json",
		strings.NewReader(`{"deviceId":"and-vivo1","deviceName":"vivo X200","status":"online"}`),
	)
	if err != nil || rOnline.StatusCode != http.StatusOK {
		t.Fatalf("online heartbeat failed: err=%v resp=%v", err, rOnline)
	}
	rOnline.Body.Close()

	_ = conn.SetReadDeadline(time.Now().Add(3 * time.Second))
	var evtOnline struct {
		Type string           `json:"type"`
		Data PairedDeviceView `json:"data"`
	}
	if err := conn.ReadJSON(&evtOnline); err != nil {
		t.Fatalf("read online device.updated: %v", err)
	}
	if evtOnline.Type != "device.updated" || evtOnline.Data.ID != "and-vivo1" || evtOnline.Data.Status != "online" {
		t.Fatalf("unexpected online event: %+v", evtOnline)
	}

	// Verify routine steady-state heartbeat does NOT touch server.json on disk!
	cfgPath := filepath.Join(srv.opts.DataDir, "server.json")
	statBefore, err := os.Stat(cfgPath)
	if err != nil {
		t.Fatalf("stat server.json: %v", err)
	}
	time.Sleep(25 * time.Millisecond)
	rSteady, err := http.Post(
		ts.URL+"/api/v1/devices/heartbeat",
		"application/json",
		strings.NewReader(`{"deviceId":"and-vivo1","deviceName":"vivo X200","status":"online"}`),
	)
	if err != nil || rSteady.StatusCode != http.StatusOK {
		t.Fatalf("steady heartbeat failed: err=%v resp=%v", err, rSteady)
	}
	rSteady.Body.Close()
	statAfter, err := os.Stat(cfgPath)
	if err != nil {
		t.Fatalf("stat server.json after steady heartbeat: %v", err)
	}
	if !statAfter.ModTime().Equal(statBefore.ModTime()) {
		t.Fatalf("expected zero disk writes on steady heartbeat, but server.json modtime changed (%v -> %v)", statBefore.ModTime(), statAfter.ModTime())
	}

	// 4a. Sweeping after onlineTTL elapses transitions online -> sleeping and broadcasts device.updated.
	srv.sweepExpiredDevicePresence(time.Now().UTC().Add(200 * time.Millisecond))

	_ = conn.SetReadDeadline(time.Now().Add(3 * time.Second))
	var evtSleeping struct {
		Type string           `json:"type"`
		Data PairedDeviceView `json:"data"`
	}
	if err := conn.ReadJSON(&evtSleeping); err != nil {
		t.Fatalf("read sleeping device.updated: %v", err)
	}
	if evtSleeping.Type != "device.updated" || evtSleeping.Data.ID != "and-vivo1" || evtSleeping.Data.Status != "sleeping" {
		t.Fatalf("unexpected sleeping event: %+v", evtSleeping)
	}

	// 4b. Sweeping after sleepingTTL elapses transitions sleeping -> offline and broadcasts device.updated.
	srv.sweepExpiredDevicePresence(time.Now().UTC().Add(500 * time.Millisecond))

	_ = conn.SetReadDeadline(time.Now().Add(3 * time.Second))
	var evtOffline struct {
		Type string           `json:"type"`
		Data PairedDeviceView `json:"data"`
	}
	if err := conn.ReadJSON(&evtOffline); err != nil {
		t.Fatalf("read offline device.updated: %v", err)
	}
	if evtOffline.Type != "device.updated" || evtOffline.Data.ID != "and-vivo1" || evtOffline.Data.Status != "offline" {
		t.Fatalf("unexpected offline event: %+v", evtOffline)
	}

	// 5. Paused heartbeat immediately transitions to status="paused" and broadcasts device.updated.
	rPaused, err := http.Post(
		ts.URL+"/api/v1/devices/heartbeat",
		"application/json",
		strings.NewReader(`{"deviceId":"and-vivo1","deviceName":"vivo X200 Pro","status":"paused"}`),
	)
	if err != nil || rPaused.StatusCode != http.StatusOK {
		t.Fatalf("paused heartbeat failed: err=%v resp=%v", err, rPaused)
	}
	rPaused.Body.Close()

	_ = conn.SetReadDeadline(time.Now().Add(3 * time.Second))
	var evtPaused struct {
		Type string           `json:"type"`
		Data PairedDeviceView `json:"data"`
	}
	if err := conn.ReadJSON(&evtPaused); err != nil {
		t.Fatalf("read paused device.updated: %v", err)
	}
	if evtPaused.Type != "device.updated" || evtPaused.Data.Status != "paused" || evtPaused.Data.Name != "vivo X200 Pro" {
		t.Fatalf("unexpected paused event: %+v", evtPaused)
	}

	// 6. Unpaired heartbeat removes the device immediately and broadcasts device.removed.
	rUnpair, err := http.Post(
		ts.URL+"/api/v1/devices/heartbeat",
		"application/json",
		strings.NewReader(`{"deviceId":"and-vivo1","deviceName":"vivo X200 Pro","status":"unpaired"}`),
	)
	if err != nil || rUnpair.StatusCode != http.StatusOK {
		t.Fatalf("unpaired heartbeat failed: err=%v resp=%v", err, rUnpair)
	}
	rUnpair.Body.Close()

	_ = conn.SetReadDeadline(time.Now().Add(3 * time.Second))
	var evtRemoved struct {
		Type string `json:"type"`
		Data struct {
			ID string `json:"id"`
		} `json:"data"`
	}
	if err := conn.ReadJSON(&evtRemoved); err != nil {
		t.Fatalf("read device.removed: %v", err)
	}
	if evtRemoved.Type != "device.removed" || evtRemoved.Data.ID != "and-vivo1" {
		t.Fatalf("unexpected removed event: %+v", evtRemoved)
	}

	rListEnd, _ := http.Get(ts.URL + "/api/v1/devices")
	var listEnd struct {
		Devices []PairedDeviceView `json:"devices"`
	}
	_ = json.NewDecoder(rListEnd.Body).Decode(&listEnd)
	rListEnd.Body.Close()
	if len(listEnd.Devices) != 0 {
		t.Fatalf("expected 0 devices after unpair, got %+v", listEnd.Devices)
	}
}

func TestWebSocketDeviceActivityGuardsPausedDeletedAndBrowserOrigin(t *testing.T) {
	srv, ts := newTestServer(t)
	srv.mu.Lock()
	srv.deviceOnlineTTL = 120 * time.Millisecond
	srv.deviceSleepingTTL = 10 * time.Second
	srv.mu.Unlock()

	// Seed paired device and transition it into sleeping.
	rOnline, err := http.Post(
		ts.URL+"/api/v1/devices/heartbeat",
		"application/json",
		strings.NewReader(`{"deviceId":"and-ws1","deviceName":"vivo WS","status":"online"}`),
	)
	if err != nil || rOnline.StatusCode != http.StatusOK {
		t.Fatalf("seed device failed: err=%v resp=%v", err, rOnline)
	}
	rOnline.Body.Close()
	srv.mu.Lock()
	srv.devicePresence["and-ws1"].LastHeartbeatAt = time.Now().UTC().Add(-200 * time.Millisecond)
	srv.mu.Unlock()
	srv.sweepExpiredDevicePresence(time.Now().UTC())

	getStatus := func() (string, int) {
		r, err := http.Get(ts.URL + "/api/v1/devices")
		if err != nil {
			t.Fatalf("get devices: %v", err)
		}
		defer r.Body.Close()
		var list struct {
			Devices []PairedDeviceView `json:"devices"`
		}
		_ = json.NewDecoder(r.Body).Decode(&list)
		for _, d := range list.Devices {
			if d.ID == "and-ws1" {
				return d.Status, len(list.Devices)
			}
		}
		return "", len(list.Devices)
	}
	if st, _ := getStatus(); st != "sleeping" {
		t.Fatalf("expected sleeping before WS wake, got %q", st)
	}

	// 1. Browser WS with Origin header must NOT spoof device online activity.
	wsURL := "ws" + strings.TrimPrefix(ts.URL, "http") + "/ws"
	browserHdr := http.Header{}
	browserHdr.Set("Origin", ts.URL)
	browserHdr.Set("X-Fy1OTP-Device-Id", "and-ws1")
	browserHdr.Set("X-Fy1OTP-Sms-Monitoring", "1")
	bConn, _, err := websocket.DefaultDialer.Dial(wsURL, browserHdr)
	if err != nil {
		t.Fatalf("dial browser ws: %v", err)
	}
	defer bConn.Close()
	_ = bConn.SetReadDeadline(time.Now().Add(2 * time.Second))
	var tmp map[string]any
	_ = bConn.ReadJSON(&tmp)
	_ = bConn.WriteJSON(map[string]any{"type": "ping", "smsMonitoring": true})
	_ = bConn.ReadJSON(&tmp)
	if st, _ := getStatus(); st != "sleeping" {
		t.Fatalf("browser WS with Origin spoofed device status to %q, want sleeping", st)
	}

	// 2. Native Android WS (empty Origin) wakes sleeping -> online on handshake and ping.
	nativeHdr := http.Header{}
	nativeHdr.Set("X-Fy1OTP-Device-Id", "and-ws1")
	nativeHdr.Set("X-Fy1OTP-Sms-Monitoring", "1")
	nConn, _, err := websocket.DefaultDialer.Dial(wsURL, nativeHdr)
	if err != nil {
		t.Fatalf("dial native ws: %v", err)
	}
	defer nConn.Close()
	_ = nConn.SetReadDeadline(time.Now().Add(2 * time.Second))
	_ = nConn.ReadJSON(&tmp)
	if st, _ := getStatus(); st != "online" {
		t.Fatalf("expected native WS handshake to wake sleeping -> online, got %q", st)
	}

	// Transition to paused; subsequent WS ping (even with smsMonitoring:true) must NEVER overwrite paused!
	rPause, _ := http.Post(
		ts.URL+"/api/v1/devices/heartbeat",
		"application/json",
		strings.NewReader(`{"deviceId":"and-ws1","deviceName":"vivo WS","status":"paused"}`),
	)
	rPause.Body.Close()
	_ = nConn.WriteJSON(map[string]any{"type": "ping", "smsMonitoring": true})
	_ = nConn.SetReadDeadline(time.Now().Add(2 * time.Second))
	for i := 0; i < 3; i++ {
		_ = nConn.ReadJSON(&tmp)
		if tmp["type"] == "pong" {
			break
		}
	}
	if st, _ := getStatus(); st != "paused" {
		t.Fatalf("WS ping must never override paused status, got %q", st)
	}

	// 3. Deleting the device prevents any subsequent WS ping from resurrecting it.
	delReq, _ := http.NewRequest(http.MethodDelete, ts.URL+"/api/v1/devices/and-ws1", nil)
	delResp, err := http.DefaultClient.Do(delReq)
	if err != nil || delResp.StatusCode != http.StatusOK {
		t.Fatalf("delete device failed: err=%v resp=%v", err, delResp)
	}
	delResp.Body.Close()
	_ = nConn.WriteJSON(map[string]any{"type": "ping", "smsMonitoring": true})
	_ = nConn.SetReadDeadline(time.Now().Add(2 * time.Second))
	for i := 0; i < 3; i++ {
		_ = nConn.ReadJSON(&tmp)
		if tmp["type"] == "pong" {
			break
		}
	}
	if st, count := getStatus(); count != 0 || st != "" {
		t.Fatalf("deleted device was resurrected by WS ping: count=%d status=%q", count, st)
	}
}
