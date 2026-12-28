package discovery

import (
	"context"
	"encoding/json"
	"net"
	"net/http"
	"net/http/httptest"
	"strconv"
	"strings"
	"testing"
	"time"
)

func TestIsLANBoundAddrClassifiesCorrectly(t *testing.T) {
	cases := []struct {
		addr     net.Addr
		wantPort int
		wantLAN  bool
	}{
		{&net.TCPAddr{IP: net.ParseIP("127.0.0.1"), Port: 18492}, 0, false},
		{&net.TCPAddr{IP: net.ParseIP("::1"), Port: 18492}, 0, false},
		{&net.TCPAddr{IP: net.ParseIP("8.8.8.8"), Port: 18492}, 0, false},
		{&net.TCPAddr{IP: net.IPv4zero, Port: 18492}, 18492, true},
		{&net.TCPAddr{IP: net.IPv6unspecified, Port: 18492}, 18492, true},
		{&net.TCPAddr{IP: net.ParseIP("192.168.1.10"), Port: 18492}, 18492, true},
		{&net.TCPAddr{IP: net.ParseIP("10.0.0.5"), Port: 18499}, 18499, true},
		{&net.TCPAddr{IP: net.ParseIP("172.16.4.2"), Port: 18492}, 18492, true},
		{&net.TCPAddr{IP: net.ParseIP("172.32.0.1"), Port: 18492}, 0, false},
	}
	for _, tc := range cases {
		gotPort, gotLAN := IsLANBoundAddr(tc.addr)
		if gotLAN != tc.wantLAN || gotPort != tc.wantPort {
			t.Fatalf("IsLANBoundAddr(%v) = (%d, %v), want (%d, %v)", tc.addr, gotPort, gotLAN, tc.wantPort, tc.wantLAN)
		}
	}
}

func TestUDPResponderAndScannerEndToEndWithHealthVerification(t *testing.T) {
	// 1. Start a real HTTP /api/v1/health endpoint returning Fy1OTP identity.
	ts := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != "/api/v1/health" {
			http.NotFound(w, r)
			return
		}
		if r.Header.Get("Authorization") != "" || r.Header.Get("Cookie") != "" {
			t.Errorf("discovery health probe MUST NOT send credentials")
		}
		w.Header().Set("Content-Type", "application/json")
		_ = json.NewEncoder(w).Encode(map[string]any{
			"service":      "fy1otp",
			"status":       "ok",
			"version":      "0.2.0",
			"authRequired": true,
		})
	}))
	defer ts.Close()

	_, portStr, err := net.SplitHostPort(strings.TrimPrefix(ts.URL, "http://"))
	if err != nil {
		t.Fatalf("split test server addr: %v", err)
	}
	httpPort, _ := strconv.Atoi(portStr)

	// 2. Start UDP responder bound on ephemeral loopback UDP port.
	resp, err := StartResponder(ResponderConfig{
		UDPAddr:       "127.0.0.1:0",
		HTTPPort:      httpPort,
		Version:       "0.2.0",
		AuthRequired:  func() bool { return true },
		AllowLoopback: true,
	})
	if err != nil {
		t.Fatalf("StartResponder: %v", err)
	}
	defer resp.Close()

	// 3. Scan directly targeting responder's ephemeral UDP address -> MUST discover & verify HTTP health.
	found, err := ScanLAN(context.Background(), ScanOptions{
		Timeout:       300 * time.Millisecond,
		Targets:       []*net.UDPAddr{resp.Addr()},
		AllowLoopback: true,
	})
	if err != nil {
		t.Fatalf("ScanLAN: %v", err)
	}
	if len(found) != 1 {
		t.Fatalf("expected 1 discovered server, got %d: %+v", len(found), found)
	}
	if found[0].URL != ts.URL || found[0].Port != httpPort || found[0].Version != "0.2.0" || !found[0].AuthRequired {
		t.Fatalf("unexpected discovered payload: %+v (want url=%s)", found[0], ts.URL)
	}

	// 4. Rejects spoofed / non-Fy1OTP health endpoint (wrong service id or redirect).
	spoofTS := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		_ = json.NewEncoder(w).Encode(map[string]any{"service": "other-app", "status": "ok"})
	}))
	defer spoofTS.Close()
	_, spoofPortStr, _ := net.SplitHostPort(strings.TrimPrefix(spoofTS.URL, "http://"))
	spoofPort, _ := strconv.Atoi(spoofPortStr)

	spoofResp, err := StartResponder(ResponderConfig{
		UDPAddr:       "127.0.0.1:0",
		HTTPPort:      spoofPort,
		Version:       "0.1.0",
		AllowLoopback: true,
	})
	if err != nil {
		t.Fatalf("StartResponder spoof: %v", err)
	}
	defer spoofResp.Close()

	foundSpoof, err := ScanLAN(context.Background(), ScanOptions{
		Timeout:       250 * time.Millisecond,
		Targets:       []*net.UDPAddr{spoofResp.Addr()},
		AllowLoopback: true,
	})
	if err != nil {
		t.Fatalf("ScanLAN spoof: %v", err)
	}
	if len(foundSpoof) != 0 {
		t.Fatalf("non-fy1otp health endpoint MUST be rejected, got %+v", foundSpoof)
	}
}

func TestResponderRejectsMalformedAndOversizedPackets(t *testing.T) {
	resp, err := StartResponder(ResponderConfig{
		UDPAddr:       "127.0.0.1:0",
		HTTPPort:      18492,
		Version:       "0.1.0",
		AllowLoopback: true,
	})
	if err != nil {
		t.Fatalf("StartResponder: %v", err)
	}
	defer resp.Close()

	client, err := net.DialUDP("udp4", nil, resp.Addr())
	if err != nil {
		t.Fatalf("DialUDP: %v", err)
	}
	defer client.Close()

	badPayloads := [][]byte{
		[]byte(`not json`),
		[]byte(`{"op":"discover","service":"wrong","v":1,"nonce":"abcdefgh"}`),
		[]byte(`{"op":"discover","service":"fy1otp","v":1,"nonce":"short"}`),
		[]byte(`{"op":"discover","service":"fy1otp","v":1,"nonce":"bad space!!"}`),
		[]byte(strings.Repeat("a", maxPacketBytes+10)),
	}
	for _, p := range badPayloads {
		_, _ = client.Write(p)
	}
	_ = client.SetReadDeadline(time.Now().Add(150 * time.Millisecond))
	buf := make([]byte, 512)
	if n, err := client.Read(buf); err == nil && n > 0 {
		t.Fatalf("expected zero replies to malformed probes, got %q", string(buf[:n]))
	}
}
