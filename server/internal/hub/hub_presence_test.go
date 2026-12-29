package hub

import (
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"github.com/gorilla/websocket"
)

func dialTestWSClient(t *testing.T, h *Hub, isLoopback, isExtensionOrigin bool) (*websocket.Conn, func()) {
	t.Helper()
	upgrader := websocket.Upgrader{
		CheckOrigin: func(r *http.Request) bool { return true },
	}
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		conn, err := upgrader.Upgrade(w, r, nil)
		if err != nil {
			return
		}
		h.RegisterAndSnapshotWithMeta(conn, isLoopback, isExtensionOrigin, nil, func(seq uint64) any {
			return map[string]any{"seq": seq}
		})
	}))
	wsURL := "ws" + strings.TrimPrefix(srv.URL, "http")
	conn, _, err := websocket.DefaultDialer.Dial(wsURL, nil)
	if err != nil {
		srv.Close()
		t.Fatalf("dial ws: %v", err)
	}
	// Drain initial snapshot frame.
	_ = conn.SetReadDeadline(time.Now().Add(2 * time.Second))
	if _, _, err := conn.ReadMessage(); err != nil {
		conn.Close()
		srv.Close()
		t.Fatalf("read snapshot: %v", err)
	}
	return conn, func() {
		_ = conn.Close()
		srv.Close()
	}
}

func waitForCondition(t *testing.T, timeout time.Duration, cond func() bool) {
	t.Helper()
	deadline := time.Now().Add(timeout)
	for time.Now().Before(deadline) {
		if cond() {
			return
		}
		time.Sleep(15 * time.Millisecond)
	}
	t.Fatalf("condition not met within %v", timeout)
}

func TestLoopbackBrowserExtensionPresenceIsolationAndTTL(t *testing.T) {
	h := New()
	defer h.Close()

	// 1. LAN extension client MUST NOT suppress local desktop notifications.
	lanConn, lanCleanup := dialTestWSClient(t, h, false, true)
	defer lanCleanup()
	if err := lanConn.WriteJSON(map[string]any{
		"type":                 "client.presence",
		"clientType":           "browser_extension",
		"browserFamily":        "chrome",
		"browserFocused":       true,
		"activeTabHasOtpField": true,
	}); err != nil {
		t.Fatalf("write lan presence: %v", err)
	}
	time.Sleep(60 * time.Millisecond)
	if h.HasLoopbackBrowserOtpFocus(time.Now().UTC(), 50*time.Second, "chrome") {
		t.Fatalf("LAN extension client must never suppress host desktop notifications")
	}

	// 2. Loopback non-extension origin (e.g. web page or script) MUST NOT suppress.
	webConn, webCleanup := dialTestWSClient(t, h, true, false)
	defer webCleanup()
	if err := webConn.WriteJSON(map[string]any{
		"type":                 "client.presence",
		"clientType":           "browser_extension",
		"browserFamily":        "chrome",
		"browserFocused":       true,
		"activeTabHasOtpField": true,
	}); err != nil {
		t.Fatalf("write web presence: %v", err)
	}
	time.Sleep(60 * time.Millisecond)
	if h.HasLoopbackBrowserOtpFocus(time.Now().UTC(), 50*time.Second, "chrome") {
		t.Fatalf("non-extension loopback client must never suppress notifications")
	}

	// 3. Verified loopback browser-extension client works and does NOT bump global seq.
	seqBefore := h.Seq()
	extConn, extCleanup := dialTestWSClient(t, h, true, true)
	if err := extConn.WriteJSON(map[string]any{
		"type":                 "client.presence",
		"clientType":           "browser_extension",
		"browserFamily":        "chrome",
		"browserFocused":       true,
		"activeTabHasOtpField": true,
	}); err != nil {
		extCleanup()
		t.Fatalf("write ext presence: %v", err)
	}

	waitForCondition(t, 2*time.Second, func() bool {
		return h.HasLoopbackBrowserOtpFocus(time.Now().UTC(), 50*time.Second, "chrome")
	})

	if h.Seq() != seqBefore {
		extCleanup()
		t.Fatalf("client.presence must not increment global hub seq (got %d, want %d)", h.Seq(), seqBefore)
	}

	// Cross-browser family mismatch (Edge is OS foreground while Chrome reported focused) MUST NOT suppress.
	if h.HasLoopbackBrowserOtpFocus(time.Now().UTC(), 50*time.Second, "edge") {
		extCleanup()
		t.Fatalf("mismatched browser family must not suppress notifications")
	}

	// Expired TTL MUST NOT suppress.
	if h.HasLoopbackBrowserOtpFocus(time.Now().UTC().Add(51*time.Second), 50*time.Second, "chrome") {
		extCleanup()
		t.Fatalf("expired presence TTL must not suppress notifications")
	}

	// Disconnect immediately clears presence.
	extCleanup()
	waitForCondition(t, 2*time.Second, func() bool {
		return !h.HasLoopbackBrowserOtpFocus(time.Now().UTC(), 50*time.Second, "chrome")
	})
}

func TestSubscribeLocalDeliversOrderedEvents(t *testing.T) {
	h := New()
	defer h.Close()

	ch, cancel := h.SubscribeLocal()
	defer cancel()

	s1 := h.Broadcast(Event{Type: "otp.new", Data: "a"})
	s2 := h.Broadcast(Event{Type: "otp.used", Data: "a"})

	ev1 := <-ch
	ev2 := <-ch
	if ev1.Seq != s1 || ev1.Type != "otp.new" || ev2.Seq != s2 || ev2.Type != "otp.used" {
		t.Fatalf("unexpected local event sequence: %+v then %+v", ev1, ev2)
	}
}
