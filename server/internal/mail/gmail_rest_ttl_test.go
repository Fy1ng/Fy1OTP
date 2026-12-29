package mail

import (
	"context"
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"testing"
	"time"

	"github.com/fy1ng/fy1otp/internal/config"
	"github.com/fy1ng/fy1otp/internal/otp"
)

func TestGmailRESTLiveDeltaHonorsLongParsedTTL(t *testing.T) {
	eightMinAgoMS := fmt.Sprintf("%d", time.Now().Add(-8*time.Minute).UnixMilli())
	messages := map[string]gmailMessageResp{
		"m_long_30m": {
			ID:           "m_long_30m",
			LabelIDs:     []string{"INBOX", "UNREAD"},
			InternalDate: eightMinAgoMS,
			Payload: &gmailMessagePart{
				MimeType: "text/plain",
				Headers: []struct {
					Name  string `json:"name"`
					Value string `json:"value"`
				}{
					{Name: "From", Value: "Adobe <message@adobe.com>"},
					{Name: "Subject", Value: "Security Code"},
				},
				Body: struct {
					AttachmentID string `json:"attachmentId"`
					Size         int    `json:"size"`
					Data         string `json:"data"`
				}{Data: b64url("Your Adobe security code is 618290. Valid for 30 minutes.")},
			},
		},
		"m_default_5m": {
			ID:           "m_default_5m",
			LabelIDs:     []string{"INBOX", "UNREAD"},
			InternalDate: eightMinAgoMS,
			Payload: &gmailMessagePart{
				MimeType: "text/plain",
				Headers: []struct {
					Name  string `json:"name"`
					Value string `json:"value"`
				}{
					{Name: "From", Value: "Example <no-reply@example.com>"},
					{Name: "Subject", Value: "Login Code"},
				},
				Body: struct {
					AttachmentID string `json:"attachmentId"`
					Size         int    `json:"size"`
					Data         string `json:"data"`
				}{Data: b64url("Your verification code is 777888.")},
			},
		},
	}

	ts := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/users/me/messages/m_long_30m":
			_ = json.NewEncoder(w).Encode(messages["m_long_30m"])
		case "/users/me/messages/m_default_5m":
			_ = json.NewEncoder(w).Encode(messages["m_default_5m"])
		default:
			w.WriteHeader(http.StatusNotFound)
		}
	}))
	defer ts.Close()

	origBase := gmailAPIBaseURL
	gmailAPIBaseURL = ts.URL
	t.Cleanup(func() { gmailAPIBaseURL = origBase })

	dir := t.TempDir()
	t.Setenv("FY1OTP_MASTER_KEY", "gmail-ttl-test-key")
	cfgStore, err := config.OpenStore(dir)
	if err != nil {
		t.Fatalf("OpenStore: %v", err)
	}
	acc := config.EmailAccount{
		ID:          "acc_ttl",
		Version:     1,
		Name:        "Gmail TTL",
		Provider:    "gmail",
		Email:       "user@gmail.com",
		AuthType:    config.AuthOAuthGoogle,
		AccessToken: "tok",
		TokenExpiry: time.Now().Add(time.Hour).Unix(),
		Enabled:     true,
	}
	otpStore := otp.NewStore(300, nil)
	defer otpStore.Close()
	mgr := NewManager(cfgStore, otpStore, nil, func(req otp.IngestRequest) otp.AddResult {
		return otpStore.Add(req)
	}, nil)

	w := &Worker{
		mgr:         mgr,
		account:     acc,
		gmailCursor: gmailCursorState{},
	}

	// Live delta sync (isStartup=false): 8m-old 30m email MUST be ingested with ~22m remaining.
	if _, err := w.fetchAndProcessGmailMsg(context.Background(), ts.Client(), "m_long_30m", false); err != nil {
		t.Fatalf("fetchAndProcessGmailMsg long: %v", err)
	}
	// Live delta sync (isStartup=false): 8m-old default-5m email MUST be rejected by Store.Add.
	if _, err := w.fetchAndProcessGmailMsg(context.Background(), ts.Client(), "m_default_5m", false); err != nil {
		t.Fatalf("fetchAndProcessGmailMsg default: %v", err)
	}

	items, _ := otpStore.List("", false)
	if len(items) != 1 || items[0].Code != "618290" {
		t.Fatalf("expected only 618290 accepted, got %+v", items)
	}
	rem := time.Until(items[0].ExpiresAt)
	if rem < 20*time.Minute || rem > 23*time.Minute {
		t.Fatalf("expected ~22m remaining on 8m-old 30m email, got %v", rem)
	}
}
