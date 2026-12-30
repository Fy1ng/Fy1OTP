package api

import (
	"encoding/json"
	"net/http"
	"strings"
	"testing"
	"time"

	"github.com/gorilla/websocket"
)

func TestSMSIngestSetsSourceDeviceIDAndOmitsWebhook(t *testing.T) {
	_, ts := newTestServer(t)

	wsURL := "ws" + strings.TrimPrefix(ts.URL, "http") + "/ws"
	wsConn, _, err := websocket.DefaultDialer.Dial(wsURL, nil)
	if err != nil {
		t.Fatalf("dial ws: %v", err)
	}
	defer wsConn.Close()
	_ = wsConn.SetReadDeadline(time.Now().Add(2 * time.Second))
	if _, _, err := wsConn.ReadMessage(); err != nil {
		t.Fatalf("read snapshot: %v", err)
	}

	// 1. Real Android device populates sourceDeviceId in HTTP response and WS otp.new.
	body1 := `{"deviceId":"and-phone-1","messageId":"m1","deviceName":"vivo X200","simSlot":1,"sender":"10690","body":"【GitHub】您的验证码是 482910，5分钟内有效。"}`
	resp1, err := http.Post(ts.URL+"/api/v1/ingest/sms", "application/json", strings.NewReader(body1))
	if err != nil {
		t.Fatalf("post sms 1: %v", err)
	}
	var out1 struct {
		Accepted bool `json:"accepted"`
		OTP      struct {
			ID             string `json:"id"`
			SourceDeviceID string `json:"sourceDeviceId"`
		} `json:"otp"`
	}
	_ = json.NewDecoder(resp1.Body).Decode(&out1)
	resp1.Body.Close()
	if !out1.Accepted || out1.OTP.SourceDeviceID != "and-phone-1" {
		t.Fatalf("expected sourceDeviceId=and-phone-1, got %+v", out1)
	}

	_ = wsConn.SetReadDeadline(time.Now().Add(2 * time.Second))
	_, ev1Raw, err := wsConn.ReadMessage()
	if err != nil {
		t.Fatalf("read ws otp.new: %v", err)
	}
	var ev1 struct {
		Type string `json:"type"`
		Data struct {
			SourceDeviceID string `json:"sourceDeviceId"`
		} `json:"data"`
	}
	if err := json.Unmarshal(ev1Raw, &ev1); err != nil {
		t.Fatalf("unmarshal ev1: %v", err)
	}
	if ev1.Type != "otp.new" || ev1.Data.SourceDeviceID != "and-phone-1" {
		t.Fatalf("expected WS otp.new with sourceDeviceId=and-phone-1, got %s", string(ev1Raw))
	}

	// 2. Semantic merge from a DIFFERENT device within 30s must NEVER overwrite existing sourceDeviceId.
	bodyOtherDev := `{"deviceId":"and-phone-2","messageId":"m1b","deviceName":"Pixel 9","simSlot":2,"sender":"10690","body":"【GitHub】您的验证码是 482910，30分钟内有效，请勿泄露给任何人。"}`
	respOther, err := http.Post(ts.URL+"/api/v1/ingest/sms", "application/json", strings.NewReader(bodyOtherDev))
	if err != nil {
		t.Fatalf("post sms other dev: %v", err)
	}
	var outOther struct {
		Accepted  bool `json:"accepted"`
		Duplicate bool `json:"duplicate"`
		OTP       struct {
			ID             string `json:"id"`
			SourceDeviceID string `json:"sourceDeviceId"`
		} `json:"otp"`
	}
	_ = json.NewDecoder(respOther.Body).Decode(&outOther)
	respOther.Body.Close()
	if !outOther.Accepted || !outOther.Duplicate {
		t.Fatalf("expected semantic merge duplicate, got %+v", outOther)
	}
	if outOther.OTP.SourceDeviceID != "and-phone-1" {
		t.Fatalf("semantic merge overwrote sourceDeviceId: got %q, want and-phone-1", outOther.OTP.SourceDeviceID)
	}

	// 3. Webhook ingest (empty deviceId or explicit "webhook") omits sourceDeviceId;
	//    later merge from a real device backfills sourceDeviceId when previously empty.
	bodyWebhook := `{"messageId":"wh1","sender":"10690","body":"验证码 739205"}`
	respWh, err := http.Post(ts.URL+"/api/v1/ingest/sms", "application/json", strings.NewReader(bodyWebhook))
	if err != nil {
		t.Fatalf("post webhook sms: %v", err)
	}
	var outWh struct {
		Accepted bool           `json:"accepted"`
		OTP      map[string]any `json:"otp"`
	}
	_ = json.NewDecoder(respWh.Body).Decode(&outWh)
	respWh.Body.Close()
	if !outWh.Accepted {
		t.Fatalf("expected webhook sms accepted, got %+v", outWh)
	}
	if _, exists := outWh.OTP["sourceDeviceId"]; exists {
		t.Fatalf("webhook ingest must omit sourceDeviceId, got %+v", outWh.OTP)
	}

	bodyBackfill := `{"deviceId":"and-phone-3","messageId":"bf1","deviceName":"vivo X200","simSlot":1,"sender":"10690","body":"【Cloudflare】您的验证码 739205，10分钟内有效。"}`
	respBf, err := http.Post(ts.URL+"/api/v1/ingest/sms", "application/json", strings.NewReader(bodyBackfill))
	if err != nil {
		t.Fatalf("post backfill sms: %v", err)
	}
	var outBf struct {
		Accepted  bool `json:"accepted"`
		Duplicate bool `json:"duplicate"`
		OTP       struct {
			SourceDeviceID string `json:"sourceDeviceId"`
		} `json:"otp"`
	}
	_ = json.NewDecoder(respBf.Body).Decode(&outBf)
	respBf.Body.Close()
	if !outBf.Accepted || !outBf.Duplicate || outBf.OTP.SourceDeviceID != "and-phone-3" {
		t.Fatalf("expected sourceDeviceId backfill to and-phone-3, got %+v", outBf)
	}
}

func TestSemanticMergeDoesNotRebroadcastAlreadyUsedOTP(t *testing.T) {
	_, ts := newTestServer(t)

	wsURL := "ws" + strings.TrimPrefix(ts.URL, "http") + "/ws"
	wsConn, _, err := websocket.DefaultDialer.Dial(wsURL, nil)
	if err != nil {
		t.Fatalf("dial ws: %v", err)
	}
	defer wsConn.Close()
	_ = wsConn.SetReadDeadline(time.Now().Add(2 * time.Second))
	if _, _, err := wsConn.ReadMessage(); err != nil {
		t.Fatalf("read snapshot: %v", err)
	}

	// 1. Initial notification-fallback SMS (sparse metadata).
	notifBody := `{"deviceId":"and-1","messageId":"notif_1","deviceName":"vivo X200","sender":"10690","body":"验证码 599686"}`
	r1, err := http.Post(ts.URL+"/api/v1/ingest/sms", "application/json", strings.NewReader(notifBody))
	if err != nil {
		t.Fatalf("post notif sms: %v", err)
	}
	var out1 struct {
		Accepted bool `json:"accepted"`
		OTP      struct {
			ID string `json:"id"`
		} `json:"otp"`
	}
	_ = json.NewDecoder(r1.Body).Decode(&out1)
	r1.Body.Close()
	if !out1.Accepted || out1.OTP.ID == "" {
		t.Fatalf("expected notif sms accepted, got %+v", out1)
	}

	// Drain WS events until we see otp.new (may also see device.updated).
	readUntilType := func(wantType string) uint64 {
		t.Helper()
		deadline := time.Now().Add(2 * time.Second)
		for time.Now().Before(deadline) {
			_ = wsConn.SetReadDeadline(deadline)
			_, raw, err := wsConn.ReadMessage()
			if err != nil {
				t.Fatalf("waiting for %s: %v", wantType, err)
			}
			var ev struct {
				Type string `json:"type"`
				Seq  uint64 `json:"seq"`
			}
			if json.Unmarshal(raw, &ev) == nil && ev.Type == wantType {
				return ev.Seq
			}
		}
		t.Fatalf("timed out waiting for %s", wantType)
		return 0
	}

	readUntilType("otp.new")

	// 2. Mark OTP used immediately.
	rUsed, err := http.Post(ts.URL+"/api/v1/otps/"+out1.OTP.ID+"/used", "application/json", nil)
	if err != nil || rUsed.StatusCode != http.StatusOK {
		t.Fatalf("mark used failed: err=%v resp=%v", err, rUsed)
	}
	rUsed.Body.Close()
	usedSeq := readUntilType("otp.used")

	// 3. Richer broadcast SMS arrives within 30s -> MUST NOT upgrade, MUST NOT create new entry, MUST NOT broadcast otp.new!
	bcastBody := `{"deviceId":"and-1","messageId":"bcast_1","deviceName":"vivo X200","simSlot":1,"sender":"10690","body":"【百度】验证码：599686（有效期30分钟），请勿泄露。"}`
	r2, err := http.Post(ts.URL+"/api/v1/ingest/sms", "application/json", strings.NewReader(bcastBody))
	if err != nil {
		t.Fatalf("post bcast sms: %v", err)
	}
	var out2 struct {
		Accepted  bool   `json:"accepted"`
		Duplicate bool   `json:"duplicate"`
		Seq       uint64 `json:"seq"`
		OTP       struct {
			ID     string  `json:"id"`
			Issuer string  `json:"issuer"`
			UsedAt *string `json:"usedAt"`
		} `json:"otp"`
	}
	_ = json.NewDecoder(r2.Body).Decode(&out2)
	r2.Body.Close()
	if !out2.Accepted || !out2.Duplicate {
		t.Fatalf("expected duplicate for already-used OTP merge, got %+v", out2)
	}
	if out2.OTP.ID != out1.OTP.ID {
		t.Fatalf("expected same entry ID %s, got %s", out1.OTP.ID, out2.OTP.ID)
	}
	if out2.OTP.UsedAt == nil {
		t.Fatalf("expected existing usedAt preserved, got nil")
	}
	if out2.OTP.Issuer == "百度" {
		t.Fatalf("must NOT mutate/upgrade already-used entry issuer, got %q", out2.OTP.Issuer)
	}
	if out2.Seq != usedSeq {
		t.Fatalf("must NOT bump hub seq when merging into already-used entry: got %d, want %d", out2.Seq, usedSeq)
	}

	// Verify GET /api/v1/otps?includeUsed=false returns 0 items (no resurrection).
	rList, err := http.Get(ts.URL + "/api/v1/otps?includeUsed=false")
	if err != nil {
		t.Fatalf("list otps: %v", err)
	}
	var listResp struct {
		Items []map[string]any `json:"items"`
	}
	_ = json.NewDecoder(rList.Body).Decode(&listResp)
	rList.Body.Close()
	if len(listResp.Items) != 0 {
		t.Fatalf("expected 0 active unused OTPs, got %d", len(listResp.Items))
	}

	// Verify NO otp.new event is broadcast on WebSocket (device.updated is okay to ignore if any).
	_ = wsConn.SetReadDeadline(time.Now().Add(200 * time.Millisecond))
	for {
		_, raw, err := wsConn.ReadMessage()
		if err != nil {
			break // expected timeout
		}
		var ev struct {
			Type string `json:"type"`
		}
		if json.Unmarshal(raw, &ev) == nil && ev.Type == "otp.new" {
			t.Fatalf("must NOT re-broadcast otp.new for already-used OTP, got: %s", string(raw))
		}
	}
}

func TestWebSocketBearerHeaderAuthAndRotation(t *testing.T) {
	_, ts := newTestServer(t)

	// Enable auth.
	reqSet, _ := http.NewRequest(http.MethodPut, ts.URL+"/api/v1/settings", strings.NewReader(`{"authEnabled":true,"newSharedSecret":"android-lan-secret"}`))
	reqSet.Header.Set("Content-Type", "application/json")
	respSet, err := http.DefaultClient.Do(reqSet)
	if err != nil || respSet.StatusCode != http.StatusOK {
		t.Fatalf("enable auth: err=%v resp=%v", err, respSet)
	}
	respSet.Body.Close()

	wsURL := "ws" + strings.TrimPrefix(ts.URL, "http") + "/ws"

	// 1. Missing Authorization header -> 401.
	_, respNoAuth, err := websocket.DefaultDialer.Dial(wsURL, nil)
	if err == nil {
		t.Fatalf("expected unauthenticated WS dial to fail")
	}
	if respNoAuth == nil || respNoAuth.StatusCode != http.StatusUnauthorized {
		t.Fatalf("expected 401 without auth header, got %v", respNoAuth)
	}

	// 2. Wrong Bearer token -> 401.
	_, respWrong, err := websocket.DefaultDialer.Dial(wsURL, http.Header{"Authorization": {"Bearer wrong-secret"}})
	if err == nil {
		t.Fatalf("expected wrong-token WS dial to fail")
	}
	if respWrong == nil || respWrong.StatusCode != http.StatusUnauthorized {
		t.Fatalf("expected 401 with wrong Bearer token, got %v", respWrong)
	}

	// 3. Valid Bearer header (no query token!) -> connects & receives snapshot.
	wsConn, _, err := websocket.DefaultDialer.Dial(wsURL, http.Header{"Authorization": {"Bearer android-lan-secret"}})
	if err != nil {
		t.Fatalf("dial ws with Bearer header: %v", err)
	}
	defer wsConn.Close()

	_ = wsConn.SetReadDeadline(time.Now().Add(2 * time.Second))
	_, snapRaw, err := wsConn.ReadMessage()
	if err != nil {
		t.Fatalf("read snapshot: %v", err)
	}
	if !strings.Contains(string(snapRaw), `"type":"snapshot"`) {
		t.Fatalf("expected snapshot frame, got %s", string(snapRaw))
	}

	// 4. Native WS Ping gets Pong control frame reply with matching payload.
	pongCh := make(chan string, 1)
	wsConn.SetPongHandler(func(appData string) error {
		select {
		case pongCh <- appData:
		default:
		}
		return nil
	})
	if err := wsConn.WriteControl(websocket.PingMessage, []byte("fy1-ping-42"), time.Now().Add(time.Second)); err != nil {
		t.Fatalf("write ping: %v", err)
	}
	// Pump reader in background to process control frame.
	readErrCh := make(chan error, 1)
	go func() {
		for {
			_ = wsConn.SetReadDeadline(time.Now().Add(3 * time.Second))
			if _, _, err := wsConn.ReadMessage(); err != nil {
				readErrCh <- err
				return
			}
		}
	}()
	select {
	case got := <-pongCh:
		if got != "fy1-ping-42" {
			t.Fatalf("unexpected pong payload %q", got)
		}
	case <-time.After(2 * time.Second):
		t.Fatalf("timed out waiting for Pong control frame")
	}

	// 5. Rotating secret disconnects existing Bearer WS connection immediately.
	reqRot, _ := http.NewRequest(http.MethodPut, ts.URL+"/api/v1/settings", strings.NewReader(`{"newSharedSecret":"rotated-secret-2"}`))
	reqRot.Header.Set("Content-Type", "application/json")
	reqRot.Header.Set("Authorization", "Bearer android-lan-secret")
	respRot, err := http.DefaultClient.Do(reqRot)
	if err != nil || respRot.StatusCode != http.StatusOK {
		t.Fatalf("rotate secret: err=%v resp=%v", err, respRot)
	}
	respRot.Body.Close()

	select {
	case err := <-readErrCh:
		if err == nil {
			t.Fatalf("expected disconnect error after secret rotation")
		}
	case <-time.After(2 * time.Second):
		t.Fatalf("expected Bearer WS connection to be disconnected after secret rotation")
	}
}
