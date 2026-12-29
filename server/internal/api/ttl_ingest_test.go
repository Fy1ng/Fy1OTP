package api

import (
	"bytes"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"testing"
	"time"
)

func TestSimulateAndIngestDynamicTTLAndEnrichment(t *testing.T) {
	srv, _ := newTestServer(t)

	// 1. handleSimulate honors 30-minute validity parsed from body.
	simBody := `{"channel":"sms","body":"【百度】验证码：599686（有效期30分钟）。"}`
	req := httptest.NewRequest(http.MethodPost, "http://127.0.0.1:18492/api/v1/ingest/simulate", bytes.NewBufferString(simBody))
	req.Header.Set("Content-Type", "application/json")
	rec := httptest.NewRecorder()
	srv.Handler().ServeHTTP(rec, req)
	if rec.Code != http.StatusOK {
		t.Fatalf("simulate status=%d body=%s", rec.Code, rec.Body.String())
	}
	var simResp struct {
		Accepted bool `json:"accepted"`
		OTP      struct {
			Code       string    `json:"code"`
			ReceivedAt time.Time `json:"receivedAt"`
			ExpiresAt  time.Time `json:"expiresAt"`
		} `json:"otp"`
	}
	if err := json.Unmarshal(rec.Body.Bytes(), &simResp); err != nil {
		t.Fatalf("unmarshal simulate resp: %v", err)
	}
	if !simResp.Accepted || simResp.OTP.Code != "599686" {
		t.Fatalf("unexpected simulate resp: %+v", simResp)
	}
	if dur := simResp.OTP.ExpiresAt.Sub(simResp.OTP.ReceivedAt); dur != 30*time.Minute {
		t.Fatalf("simulate TTL = %v, want 30m", dur)
	}

	// 2. Redacted SMS ingest honors client ttlSeconds=1800 and ignores sub-30s (falls back to default 300s).
	redacted30m := `{"messageId":"m1","deviceId":"dev1","deviceName":"vivo","simSlot":1,"sender":"1068","body":"","code":"445566","issuer":"Adobe","redacted":true,"ttlSeconds":1800}`
	req2 := httptest.NewRequest(http.MethodPost, "http://127.0.0.1:18492/api/v1/ingest/sms", bytes.NewBufferString(redacted30m))
	req2.Header.Set("Content-Type", "application/json")
	rec2 := httptest.NewRecorder()
	srv.Handler().ServeHTTP(rec2, req2)
	if rec2.Code != http.StatusOK {
		t.Fatalf("ingest redacted30m status=%d body=%s", rec2.Code, rec2.Body.String())
	}
	var ing2 struct {
		Accepted bool `json:"accepted"`
		OTP      struct {
			ReceivedAt time.Time `json:"receivedAt"`
			ExpiresAt  time.Time `json:"expiresAt"`
		} `json:"otp"`
	}
	if err := json.Unmarshal(rec2.Body.Bytes(), &ing2); err != nil {
		t.Fatalf("unmarshal ingest2: %v", err)
	}
	if dur := ing2.OTP.ExpiresAt.Sub(ing2.OTP.ReceivedAt); dur != 30*time.Minute {
		t.Fatalf("redacted30m TTL = %v, want 30m", dur)
	}

	redactedTiny := `{"messageId":"m2","deviceId":"dev1","deviceName":"vivo","simSlot":1,"sender":"1068","body":"","code":"778899","issuer":"Test","redacted":true,"ttlSeconds":10}`
	req3 := httptest.NewRequest(http.MethodPost, "http://127.0.0.1:18492/api/v1/ingest/sms", bytes.NewBufferString(redactedTiny))
	req3.Header.Set("Content-Type", "application/json")
	rec3 := httptest.NewRecorder()
	srv.Handler().ServeHTTP(rec3, req3)
	var ing3 struct {
		Accepted bool `json:"accepted"`
		OTP      struct {
			ReceivedAt time.Time `json:"receivedAt"`
			ExpiresAt  time.Time `json:"expiresAt"`
		} `json:"otp"`
	}
	_ = json.Unmarshal(rec3.Body.Bytes(), &ing3)
	if dur := ing3.OTP.ExpiresAt.Sub(ing3.OTP.ReceivedAt); dur != 5*time.Minute {
		t.Fatalf("sub-30s ttlSeconds should fallback to default 5m, got %v", dur)
	}

	// 3. Notification-first then Broadcast-second enrichment produces strictly 1 OTP with upgraded 30m TTL & SIM1.
	notifFirst := `{"messageId":"n1","deviceId":"dev1","deviceName":"vivo","simSlot":0,"sender":"百度","body":"验证码 998877","code":"998877","issuer":"百度","redacted":false}`
	req4 := httptest.NewRequest(http.MethodPost, "http://127.0.0.1:18492/api/v1/ingest/sms", bytes.NewBufferString(notifFirst))
	req4.Header.Set("Content-Type", "application/json")
	rec4 := httptest.NewRecorder()
	srv.Handler().ServeHTTP(rec4, req4)

	bcastSecond := `{"messageId":"b1","deviceId":"dev1","deviceName":"vivo","simSlot":1,"sender":"106834","body":"【百度】验证码：998877（有效期30分钟） https://baidu.com","code":"998877","issuer":"百度","redacted":false}`
	req5 := httptest.NewRequest(http.MethodPost, "http://127.0.0.1:18492/api/v1/ingest/sms", bytes.NewBufferString(bcastSecond))
	req5.Header.Set("Content-Type", "application/json")
	rec5 := httptest.NewRecorder()
	srv.Handler().ServeHTTP(rec5, req5)

	var ing5 struct {
		Accepted  bool `json:"accepted"`
		Duplicate bool `json:"duplicate"`
		OTP       struct {
			SourceLabel string    `json:"sourceLabel"`
			ReceivedAt  time.Time `json:"receivedAt"`
			ExpiresAt   time.Time `json:"expiresAt"`
		} `json:"otp"`
	}
	if err := json.Unmarshal(rec5.Body.Bytes(), &ing5); err != nil {
		t.Fatalf("unmarshal ing5: %v", err)
	}
	if !ing5.Accepted || !ing5.Duplicate {
		t.Fatalf("expected accepted+duplicate enrichment, got %+v", ing5)
	}
	if ing5.OTP.SourceLabel != "vivo (SIM1)" {
		t.Fatalf("expected upgraded SIM1 label, got %q", ing5.OTP.SourceLabel)
	}
	if dur := ing5.OTP.ExpiresAt.Sub(ing5.OTP.ReceivedAt); dur < 29*time.Minute {
		t.Fatalf("expected upgraded ~30m TTL, got %v", dur)
	}
}
