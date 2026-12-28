package mail

import (
	"context"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/fy1ng/fy1otp/internal/config"
	"github.com/fy1ng/fy1otp/internal/otp"
)

func b64url(s string) string {
	return base64.RawURLEncoding.EncodeToString([]byte(s))
}

func TestGmailRESTSyncPaginationMarkReadAndEdgeCases(t *testing.T) {
	var (
		mu              sync.Mutex
		profileEmail    = "user@gmail.com"
		profileHistory  = "9" // intentionally tests numeric 9 -> 10 boundary (lexicographically "10" < "9"!)
		historyCalls    = 0
		msgFailOnce     = true
		modifiedMsgIDs  []string
		forbidModify403 = false
	)

	nowMS := fmt.Sprintf("%d", time.Now().UnixMilli())
	messages := map[string]gmailMessageResp{
		"m_promo": {
			ID:           "m_promo",
			LabelIDs:     []string{"INBOX", "UNREAD"},
			InternalDate: nowMS,
			Payload: &gmailMessagePart{
				MimeType: "text/plain",
				Headers: []struct {
					Name  string `json:"name"`
					Value string `json:"value"`
				}{
					{Name: "From", Value: "Shop <orders@shop.example.com>"},
					{Name: "Subject", Value: "Receipt"},
				},
				Body: struct {
					AttachmentID string `json:"attachmentId"`
					Size         int    `json:"size"`
					Data         string `json:"data"`
				}{Data: b64url("Order confirmation: 482910. Use discount code: 482910 at checkout.")},
			},
		},
		"m_otp_1": {
			ID:           "m_otp_1",
			LabelIDs:     []string{"INBOX", "UNREAD"},
			InternalDate: nowMS,
			Payload: &gmailMessagePart{
				MimeType: "multipart/mixed",
				Headers: []struct {
					Name  string `json:"name"`
					Value string `json:"value"`
				}{
					{Name: "From", Value: "Cloudflare <no-reply@notify.cloudflare.com>"},
					{Name: "Subject", Value: "Verify your login"},
				},
				Parts: []*gmailMessagePart{
					{
						MimeType: "text/html",
						Body: struct {
							AttachmentID string `json:"attachmentId"`
							Size         int    `json:"size"`
							Data         string `json:"data"`
						}{Data: b64url("<p>Your verification code is <b>619482</b>.</p>")},
					},
					{
						MimeType: "application/pdf",
						Filename: "huge.pdf",
						Body: struct {
							AttachmentID string `json:"attachmentId"`
							Size         int    `json:"size"`
							Data         string `json:"data"`
						}{AttachmentID: "att_1", Size: 9999999},
					},
				},
			},
		},
		"m_label_inbox": {
			ID:           "m_label_inbox",
			LabelIDs:     []string{"INBOX", "UNREAD"},
			InternalDate: nowMS,
			Payload: &gmailMessagePart{
				MimeType: "text/plain",
				Headers: []struct {
					Name  string `json:"name"`
					Value string `json:"value"`
				}{
					{Name: "From", Value: "GitHub <noreply@github.com>"},
					{Name: "Subject", Value: "Login code"},
				},
				Body: struct {
					AttachmentID string `json:"attachmentId"`
					Size         int    `json:"size"`
					Data         string `json:"data"`
				}{Data: b64url("Your login code is 314159.")},
			},
		},
	}

	ts := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Header.Get("Authorization") != "Bearer valid-access-token" {
			w.WriteHeader(http.StatusUnauthorized)
			_, _ = w.Write([]byte(`{"error":{"message":"invalid token"}}`))
			return
		}
		mu.Lock()
		defer mu.Unlock()

		switch {
		case r.Method == http.MethodGet && r.URL.Path == "/users/me/profile":
			_ = json.NewEncoder(w).Encode(gmailProfileResp{
				EmailAddress:  profileEmail,
				MessagesTotal: 42,
				HistoryID:     profileHistory,
			})

		case r.Method == http.MethodGet && r.URL.Path == "/users/me/messages":
			// Empty startup catchup; we push via incremental history.
			_ = json.NewEncoder(w).Encode(gmailListMessagesResp{})

		case r.Method == http.MethodGet && r.URL.Path == "/users/me/history":
			historyCalls++
			startID := r.URL.Query().Get("startHistoryId")
			pageTok := r.URL.Query().Get("pageToken")
			if startID == "9" && pageTok == "" {
				// Page 1: promo + vanished 404 message + nextPageToken
				_ = json.NewEncoder(w).Encode(gmailHistoryResp{
					HistoryID:     "10",
					NextPageToken: "p2",
					History: []gmailHistoryRecord{
						{
							ID: "10",
							MessagesAdded: []struct {
								Message struct {
									ID       string   `json:"id"`
									LabelIDs []string `json:"labelIds"`
								} `json:"message"`
							}{
								{Message: struct {
									ID       string   `json:"id"`
									LabelIDs []string `json:"labelIds"`
								}{ID: "m_promo", LabelIDs: []string{"INBOX", "UNREAD"}}},
								{Message: struct {
									ID       string   `json:"id"`
									LabelIDs []string `json:"labelIds"`
								}{ID: "m_vanished_404", LabelIDs: []string{"INBOX"}}},
							},
						},
					},
				})
				return
			}
			if startID == "9" && pageTok == "p2" {
				// Page 2: authentic OTP (messagesAdded) + moved-to-INBOX OTP (labelsAdded)
				_ = json.NewEncoder(w).Encode(gmailHistoryResp{
					HistoryID: "12",
					History: []gmailHistoryRecord{
						{
							ID: "11",
							MessagesAdded: []struct {
								Message struct {
									ID       string   `json:"id"`
									LabelIDs []string `json:"labelIds"`
								} `json:"message"`
							}{
								{Message: struct {
									ID       string   `json:"id"`
									LabelIDs []string `json:"labelIds"`
								}{ID: "m_otp_1", LabelIDs: []string{"INBOX", "UNREAD"}}},
							},
						},
						{
							ID: "12",
							LabelsAdded: []struct {
								Message struct {
									ID       string   `json:"id"`
									LabelIDs []string `json:"labelIds"`
								} `json:"message"`
								LabelIDs []string `json:"labelIds"`
							}{
								{
									Message: struct {
										ID       string   `json:"id"`
										LabelIDs []string `json:"labelIds"`
									}{ID: "m_label_inbox", LabelIDs: []string{"INBOX", "UNREAD"}},
									LabelIDs: []string{"INBOX"},
								},
							},
						},
					},
				})
				return
			}
			// After cursor advanced to 12, empty history
			_ = json.NewEncoder(w).Encode(gmailHistoryResp{HistoryID: "12"})

		case r.Method == http.MethodGet && strings.HasPrefix(r.URL.Path, "/users/me/messages/"):
			id := strings.TrimPrefix(r.URL.Path, "/users/me/messages/")
			if id == "m_vanished_404" {
				w.WriteHeader(http.StatusNotFound)
				_, _ = w.Write([]byte(`{"error":{"message":"Requested entity was not found."}}`))
				return
			}
			if id == "m_otp_1" && msgFailOnce {
				// First fetch fails transiently (500): cursor MUST NOT advance to 12 so next poll retries!
				msgFailOnce = false
				w.WriteHeader(http.StatusInternalServerError)
				_, _ = w.Write([]byte(`{"error":{"message":"transient backend error"}}`))
				return
			}
			m, ok := messages[id]
			if !ok {
				w.WriteHeader(http.StatusNotFound)
				return
			}
			_ = json.NewEncoder(w).Encode(m)

		case r.Method == http.MethodPost && strings.HasSuffix(r.URL.Path, "/modify"):
			if forbidModify403 {
				w.WriteHeader(http.StatusForbidden)
				_, _ = w.Write([]byte(`{"error":{"message":"Request had insufficient authentication scopes.","errors":[{"reason":"insufficientPermissions"}]}}`))
				return
			}
			id := strings.TrimSuffix(strings.TrimPrefix(r.URL.Path, "/users/me/messages/"), "/modify")
			var body struct {
				RemoveLabelIDs []string `json:"removeLabelIds"`
			}
			_ = json.NewDecoder(r.Body).Decode(&body)
			if hasString(body.RemoveLabelIDs, "UNREAD") {
				modifiedMsgIDs = append(modifiedMsgIDs, id)
			}
			_ = json.NewEncoder(w).Encode(map[string]any{"id": id})

		default:
			w.WriteHeader(http.StatusNotFound)
		}
	}))
	defer ts.Close()

	origBase := gmailAPIBaseURL
	origPoll := gmailPollInterval
	gmailAPIBaseURL = ts.URL
	gmailPollInterval = 40 * time.Millisecond
	t.Cleanup(func() {
		gmailAPIBaseURL = origBase
		gmailPollInterval = origPoll
	})

	// 1. TestConnection succeeds on matching email and rejects mismatched email (read-only profile check).
	acc := config.EmailAccount{
		ID:           "acc_gmail_rest",
		Version:      1,
		Name:         "My Gmail",
		Provider:     "gmail",
		Email:        "user@gmail.com",
		AuthType:     config.AuthOAuthGoogle,
		AccessToken:  "valid-access-token",
		TokenExpiry:  time.Now().Add(time.Hour).Unix(),
		MarkReadMode: config.MarkReadOnExtract,
		Enabled:      true,
	}
	msg, err := TestConnection(context.Background(), acc, "", nil, nil)
	if err != nil || !strings.Contains(msg, "Gmail REST API") {
		t.Fatalf("TestConnection Gmail failed: msg=%q err=%v", msg, err)
	}
	mismatchAcc := acc
	mismatchAcc.Email = "someoneelse@gmail.com"
	if _, err := TestConnection(context.Background(), mismatchAcc, "", nil, nil); err == nil || !strings.Contains(err.Error(), "不一致") {
		t.Fatalf("expected identity mismatch error, got %v", err)
	}

	// 2. Worker sync with pagination, transient 500 retry (without cursor skip!), vanished 404, labelsAdded, and selective mark-read.
	dir := t.TempDir()
	t.Setenv("FY1OTP_MASTER_KEY", "gmail-rest-test-key")
	cfgStore, err := config.OpenStore(dir)
	if err != nil {
		t.Fatalf("OpenStore: %v", err)
	}
	_, err = cfgStore.Update(func(c *config.ServerConfig) error {
		c.Accounts = []config.EmailAccount{acc}
		return nil
	})
	if err != nil {
		t.Fatalf("Update: %v", err)
	}

	otpStore := otp.NewStore(300, nil)
	defer otpStore.Close()
	gotCodes := make(map[string]otp.Entry)
	var gotMu sync.Mutex

	mgr := NewManager(cfgStore, otpStore, nil, func(req otp.IngestRequest) otp.AddResult {
		res := otpStore.Add(req)
		if res.Accepted && !res.Duplicate {
			gotMu.Lock()
			gotCodes[res.Entry.Code] = res.Entry
			gotMu.Unlock()
		}
		return res
	}, nil)
	mgr.SyncFromConfig()
	defer mgr.Stop()

	deadline := time.Now().Add(4 * time.Second)
	for time.Now().Before(deadline) {
		gotMu.Lock()
		_, has1 := gotCodes["619482"]
		_, has2 := gotCodes["314159"]
		gotMu.Unlock()
		if has1 && has2 {
			break
		}
		time.Sleep(30 * time.Millisecond)
	}

	gotMu.Lock()
	e1, ok1 := gotCodes["619482"]
	e2, ok2 := gotCodes["314159"]
	ePromo, hasPromo := gotCodes["482910"]
	gotMu.Unlock()
	if !ok1 || !ok2 {
		t.Fatalf("expected both m_otp_1 (619482) and m_label_inbox (314159) after transient retry; got ok1=%v ok2=%v", ok1, ok2)
	}
	if hasPromo && ePromo.MailRef != nil {
		t.Fatalf("non-AutoMarkEligible Gmail promo email must NOT attach MailRef: %+v", ePromo.MailRef)
	}
	if e1.MailRef == nil || e1.MailRef.Transport != "gmail_rest" || e1.MailRef.GmailMsgID != "m_otp_1" {
		t.Fatalf("unexpected MailRef for e1: %+v", e1.MailRef)
	}
	if e2.MailRef == nil || e2.MailRef.GmailMsgID != "m_label_inbox" {
		t.Fatalf("unexpected MailRef for e2: %+v", e2.MailRef)
	}

	mu.Lock()
	mods := append([]string(nil), modifiedMsgIDs...)
	mu.Unlock()
	// m_promo must NOT be marked read; ONLY m_otp_1 and m_label_inbox should be modified.
	if hasString(mods, "m_promo") {
		t.Fatalf("promo email m_promo must NOT be marked read! modified=%v", mods)
	}
	if !hasString(mods, "m_otp_1") || !hasString(mods, "m_label_inbox") {
		t.Fatalf("expected m_otp_1 and m_label_inbox marked read, got %v", mods)
	}
}

func TestHistoryIDNumericComparison(t *testing.T) {
	if !historyIDGreater("10", "9") {
		t.Fatalf("expected numeric 10 > 9")
	}
	if historyIDGreater("9", "10") {
		t.Fatalf("expected numeric 9 < 10")
	}
	if historyIDGreater("100000000000", "100000000000") {
		t.Fatalf("equal IDs must return false")
	}
	if !historyIDGreater("18446744073709551615", "18446744073709551614") {
		t.Fatalf("expected 64-bit uint max > max-1")
	}
}

func TestGmailREST404HistoryRebaselineOnUsedAnd403ScopeFallback(t *testing.T) {
	var (
		mu              sync.Mutex
		expiredOnce     = true
		forbidModify403 = false
		modifiedIDs     []string
		profileCalls    = 0
	)
	nowMS := fmt.Sprintf("%d", time.Now().UnixMilli())
	msgOnUsed := gmailMessageResp{
		ID:           "m_used_1",
		LabelIDs:     []string{"INBOX", "UNREAD"},
		InternalDate: nowMS,
		Payload: &gmailMessagePart{
			MimeType: "text/plain",
			Headers: []struct {
				Name  string `json:"name"`
				Value string `json:"value"`
			}{
				{Name: "From", Value: "OpenAI <noreply@openai.com>"},
				{Name: "Subject", Value: "Verification code"},
			},
			Body: struct {
				AttachmentID string `json:"attachmentId"`
				Size         int    `json:"size"`
				Data         string `json:"data"`
			}{Data: b64url("Your OpenAI verification code is 842109.")},
		},
	}

	ts := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		mu.Lock()
		defer mu.Unlock()
		switch {
		case r.Method == http.MethodGet && r.URL.Path == "/users/me/profile":
			profileCalls++
			hid := "100"
			if profileCalls > 1 {
				hid = "200"
			}
			_ = json.NewEncoder(w).Encode(gmailProfileResp{
				EmailAddress:  "used@gmail.com",
				MessagesTotal: 10,
				HistoryID:     hid,
			})
		case r.Method == http.MethodGet && r.URL.Path == "/users/me/messages":
			if profileCalls == 1 {
				_ = json.NewEncoder(w).Encode(gmailListMessagesResp{})
				return
			}
			// After 404 history re-baseline, return m_used_1 in bounded catch-up!
			_ = json.NewEncoder(w).Encode(gmailListMessagesResp{
				Messages: []struct {
					ID string `json:"id"`
				}{{ID: "m_used_1"}},
			})
		case r.Method == http.MethodGet && r.URL.Path == "/users/me/history":
			if expiredOnce {
				expiredOnce = false
				w.WriteHeader(http.StatusNotFound)
				_, _ = w.Write([]byte(`{"error":{"message":"Start history id too old"}}`))
				return
			}
			_ = json.NewEncoder(w).Encode(gmailHistoryResp{HistoryID: "200"})
		case r.Method == http.MethodGet && r.URL.Path == "/users/me/messages/m_used_1":
			_ = json.NewEncoder(w).Encode(msgOnUsed)
		case r.Method == http.MethodPost && r.URL.Path == "/users/me/messages/m_used_1/modify":
			if forbidModify403 {
				w.WriteHeader(http.StatusForbidden)
				_, _ = w.Write([]byte(`{"error":{"message":"Insufficient Permission","errors":[{"reason":"insufficientPermissions"}]}}`))
				return
			}
			modifiedIDs = append(modifiedIDs, "m_used_1")
			_ = json.NewEncoder(w).Encode(map[string]any{"id": "m_used_1"})
		default:
			w.WriteHeader(http.StatusNotFound)
		}
	}))
	defer ts.Close()

	origBase := gmailAPIBaseURL
	origPoll := gmailPollInterval
	gmailAPIBaseURL = ts.URL
	gmailPollInterval = 40 * time.Millisecond
	t.Cleanup(func() {
		gmailAPIBaseURL = origBase
		gmailPollInterval = origPoll
	})

	dir := t.TempDir()
	t.Setenv("FY1OTP_MASTER_KEY", "gmail-rebaseline-key")
	cfgStore, _ := config.OpenStore(dir)
	_, _ = cfgStore.Update(func(c *config.ServerConfig) error {
		c.Accounts = []config.EmailAccount{{
			ID:           "acc_gmail_used",
			Version:      3,
			Name:         "Gmail Used",
			Provider:     "gmail",
			Email:        "used@gmail.com",
			AuthType:     config.AuthOAuthGoogle,
			AccessToken:  "tok",
			TokenExpiry:  time.Now().Add(time.Hour).Unix(),
			MarkReadMode: config.MarkReadOnUsed,
			Enabled:      true,
		}}
		return nil
	})

	otpStore := otp.NewStore(300, nil)
	defer otpStore.Close()
	gotCh := make(chan otp.Entry, 2)
	mgr := NewManager(cfgStore, otpStore, nil, func(req otp.IngestRequest) otp.AddResult {
		res := otpStore.Add(req)
		if res.Accepted && !res.Duplicate {
			gotCh <- res.Entry
		}
		return res
	}, nil)
	mgr.SyncFromConfig()
	defer mgr.Stop()

	var entry otp.Entry
	select {
	case entry = <-gotCh:
	case <-time.After(3 * time.Second):
		t.Fatalf("timed out waiting for OTP after 404 history re-baseline")
	}
	if entry.Code != "842109" || entry.MailRef == nil || entry.MailRef.AccountVersion != 3 {
		t.Fatalf("unexpected entry: %+v", entry)
	}

	// Must NOT be marked read before EnqueueMarkRead.
	time.Sleep(100 * time.Millisecond)
	mu.Lock()
	if len(modifiedIDs) != 0 {
		mu.Unlock()
		t.Fatalf("on_used marked read prematurely: %v", modifiedIDs)
	}
	mu.Unlock()

	// Stale version rejected.
	stale := *entry.MailRef
	stale.AccountVersion = 2
	if mgr.EnqueueMarkRead(stale) {
		t.Fatalf("stale version must be rejected")
	}

	// First test 403 insufficient scope: status surfaces warning without crashing or dropping OTP.
	mu.Lock()
	forbidModify403 = true
	mu.Unlock()
	if !mgr.EnqueueMarkRead(*entry.MailRef) {
		t.Fatalf("EnqueueMarkRead failed")
	}
	deadline := time.Now().Add(2 * time.Second)
	warned := false
	for time.Now().Before(deadline) {
		if strings.Contains(mgr.StatusOf("acc_gmail_used").LastError, "gmail.modify") {
			warned = true
			break
		}
		time.Sleep(25 * time.Millisecond)
	}
	if !warned {
		t.Fatalf("expected scope warning on 403 insufficientPermissions, status=%+v", mgr.StatusOf("acc_gmail_used"))
	}

	// Now allow modify and verify clean execution.
	mu.Lock()
	forbidModify403 = false
	mu.Unlock()
	_ = mgr.EnqueueMarkRead(*entry.MailRef)
	deadline = time.Now().Add(2 * time.Second)
	for time.Now().Before(deadline) {
		mu.Lock()
		ok := len(modifiedIDs) == 1 && modifiedIDs[0] == "m_used_1"
		mu.Unlock()
		if ok {
			return
		}
		time.Sleep(25 * time.Millisecond)
	}
	t.Fatalf("timed out waiting for Gmail modify on_used")
}

func TestGmailRESTMultiCyclePaginationAndOversizedSkip(t *testing.T) {
	var (
		mu                  sync.Mutex
		page11FailOnce      = true
		sawStart9Page11     = false
		sawAdvancedStart120 = false
		hugePayload         = strings.Repeat("X", gmailMaxResponseBytes+2048)
	)
	nowMS := fmt.Sprintf("%d", time.Now().UnixMilli())
	page11OTP := gmailMessageResp{
		ID:           "m_page11_otp",
		LabelIDs:     []string{"INBOX", "UNREAD"},
		InternalDate: nowMS,
		Payload: &gmailMessagePart{
			MimeType: "text/plain",
			Headers: []struct {
				Name  string `json:"name"`
				Value string `json:"value"`
			}{
				{Name: "From", Value: "GitHub <noreply@github.com>"},
				{Name: "Subject", Value: "Verify login"},
			},
			Body: struct {
				AttachmentID string `json:"attachmentId"`
				Size         int    `json:"size"`
				Data         string `json:"data"`
			}{Data: b64url("Your verification code is 776655.")},
		},
	}

	ts := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		mu.Lock()
		defer mu.Unlock()
		switch {
		case r.Method == http.MethodGet && r.URL.Path == "/users/me/profile":
			_ = json.NewEncoder(w).Encode(gmailProfileResp{
				EmailAddress:  "burst@gmail.com",
				MessagesTotal: 5000,
				HistoryID:     "9",
			})
		case r.Method == http.MethodGet && r.URL.Path == "/users/me/messages":
			_ = json.NewEncoder(w).Encode(gmailListMessagesResp{})
		case r.Method == http.MethodGet && r.URL.Path == "/users/me/history":
			startID := r.URL.Query().Get("startHistoryId")
			tok := r.URL.Query().Get("pageToken")
			if startID == "120" {
				sawAdvancedStart120 = true
				_ = json.NewEncoder(w).Encode(gmailHistoryResp{HistoryID: "120"})
				return
			}
			if startID != "9" {
				t.Errorf("unexpected startHistoryId=%q before page 11 completed (tok=%q)", startID, tok)
				_ = json.NewEncoder(w).Encode(gmailHistoryResp{HistoryID: "120"})
				return
			}
			// Serve 11 pages: "" -> p2 -> ... -> p10 -> p11 -> ""
			pageNum := 1
			if strings.HasPrefix(tok, "p") {
				_, _ = fmt.Sscanf(tok, "p%d", &pageNum)
			}
			if pageNum < 11 {
				nextTok := fmt.Sprintf("p%d", pageNum+1)
				_ = json.NewEncoder(w).Encode(gmailHistoryResp{
					HistoryID:     fmt.Sprintf("%d", 100+pageNum),
					NextPageToken: nextTok,
				})
				return
			}
			sawStart9Page11 = true
			_ = json.NewEncoder(w).Encode(gmailHistoryResp{
				HistoryID: "120",
				History: []gmailHistoryRecord{
					{
						ID: "119",
						MessagesAdded: []struct {
							Message struct {
								ID       string   `json:"id"`
								LabelIDs []string `json:"labelIds"`
							} `json:"message"`
						}{
							{Message: struct {
								ID       string   `json:"id"`
								LabelIDs []string `json:"labelIds"`
							}{ID: "m_huge", LabelIDs: []string{"INBOX"}}},
							{Message: struct {
								ID       string   `json:"id"`
								LabelIDs []string `json:"labelIds"`
							}{ID: "m_page11_otp", LabelIDs: []string{"INBOX", "UNREAD"}}},
						},
					},
				},
			})
		case r.Method == http.MethodGet && r.URL.Path == "/users/me/messages/m_huge":
			// Return >4 MiB JSON response to verify deterministic skip without wedging cursor.
			_, _ = fmt.Fprintf(w, `{"id":"m_huge","blob":"%s"}`, hugePayload)
		case r.Method == http.MethodGet && r.URL.Path == "/users/me/messages/m_page11_otp":
			if page11FailOnce {
				page11FailOnce = false
				w.WriteHeader(http.StatusInternalServerError)
				_, _ = w.Write([]byte(`{"error":{"message":"transient 500 on page 11"}}`))
				return
			}
			_ = json.NewEncoder(w).Encode(page11OTP)
		default:
			w.WriteHeader(http.StatusNotFound)
		}
	}))
	defer ts.Close()

	origBase := gmailAPIBaseURL
	origPoll := gmailPollInterval
	gmailAPIBaseURL = ts.URL
	gmailPollInterval = 40 * time.Millisecond
	t.Cleanup(func() {
		gmailAPIBaseURL = origBase
		gmailPollInterval = origPoll
	})

	dir := t.TempDir()
	t.Setenv("FY1OTP_MASTER_KEY", "gmail-11page-key")
	cfgStore, _ := config.OpenStore(dir)
	_, _ = cfgStore.Update(func(c *config.ServerConfig) error {
		c.Accounts = []config.EmailAccount{{
			ID:           "acc_gmail_11p",
			Version:      1,
			Name:         "Burst Gmail",
			Provider:     "gmail",
			Email:        "burst@gmail.com",
			AuthType:     config.AuthOAuthGoogle,
			AccessToken:  "tok",
			TokenExpiry:  time.Now().Add(time.Hour).Unix(),
			MarkReadMode: config.MarkReadOff,
			Enabled:      true,
		}}
		return nil
	})

	otpStore := otp.NewStore(300, nil)
	defer otpStore.Close()
	gotCh := make(chan otp.Entry, 2)
	mgr := NewManager(cfgStore, otpStore, nil, func(req otp.IngestRequest) otp.AddResult {
		res := otpStore.Add(req)
		if res.Accepted && !res.Duplicate {
			gotCh <- res.Entry
		}
		return res
	}, nil)
	mgr.SyncFromConfig()
	defer mgr.Stop()

	select {
	case entry := <-gotCh:
		if entry.Code != "776655" {
			t.Fatalf("unexpected code from page 11: %q", entry.Code)
		}
	case <-time.After(6 * time.Second):
		t.Fatalf("timed out waiting for OTP on page 11 (after oversized skip + 500 retry)")
	}

	// Wait briefly for next poll cycle to prove cursor finally committed to 120.
	deadline := time.Now().Add(2 * time.Second)
	for time.Now().Before(deadline) {
		mu.Lock()
		ok := sawStart9Page11 && sawAdvancedStart120
		mu.Unlock()
		if ok {
			return
		}
		time.Sleep(30 * time.Millisecond)
	}
	mu.Lock()
	defer mu.Unlock()
	t.Fatalf("expected page11 resume & final commit to 120: sawStart9Page11=%v sawAdvancedStart120=%v", sawStart9Page11, sawAdvancedStart120)
}

func TestGmailRESTCustomLabelAndStartupScopeWarnPreserved(t *testing.T) {
	var (
		mu                  sync.Mutex
		sawListLabel99      = false
		sawHistLabel99      = false
		sawModifyCalled     = false
		relabelHistCall     = 0
		relabelHasTargetLbl = false
	)
	nowMS := fmt.Sprintf("%d", time.Now().UnixMilli())
	startupMsg := gmailMessageResp{
		ID:           "m_custom_startup",
		LabelIDs:     []string{"Label_99", "UNREAD"},
		InternalDate: nowMS,
		Payload: &gmailMessagePart{
			MimeType: "text/plain",
			Headers: []struct {
				Name  string `json:"name"`
				Value string `json:"value"`
			}{
				{Name: "From", Value: "Cloudflare <no-reply@cloudflare.com>"},
				{Name: "Subject", Value: "Verification code"},
			},
			Body: struct {
				AttachmentID string `json:"attachmentId"`
				Size         int    `json:"size"`
				Data         string `json:"data"`
			}{Data: b64url("Your verification code is 246810.")},
		},
	}
	relabelMsg := gmailMessageResp{
		ID:           "m_relabel_later",
		InternalDate: nowMS,
		Payload: &gmailMessagePart{
			MimeType: "text/plain",
			Headers: []struct {
				Name  string `json:"name"`
				Value string `json:"value"`
			}{
				{Name: "From", Value: "GitHub <noreply@github.com>"},
				{Name: "Subject", Value: "Verify device"},
			},
			Body: struct {
				AttachmentID string `json:"attachmentId"`
				Size         int    `json:"size"`
				Data         string `json:"data"`
			}{Data: b64url("Your verification code is 975310.")},
		},
	}

	ts := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		mu.Lock()
		defer mu.Unlock()
		switch {
		case r.Method == http.MethodGet && r.URL.Path == "/users/me/profile":
			_ = json.NewEncoder(w).Encode(gmailProfileResp{
				EmailAddress:  "label@gmail.com",
				MessagesTotal: 5,
				HistoryID:     "50",
			})
		case r.Method == http.MethodGet && r.URL.Path == "/users/me/labels":
			_ = json.NewEncoder(w).Encode(gmailLabelsListResp{
				Labels: []struct {
					ID   string `json:"id"`
					Name string `json:"name"`
					Type string `json:"type"`
				}{
					{ID: "INBOX", Name: "INBOX", Type: "system"},
					{ID: "Label_99", Name: "OTP", Type: "user"},
				},
			})
		case r.Method == http.MethodGet && r.URL.Path == "/users/me/messages":
			if r.URL.Query().Get("labelIds") == "Label_99" {
				sawListLabel99 = true
				_ = json.NewEncoder(w).Encode(gmailListMessagesResp{
					Messages: []struct {
						ID string `json:"id"`
					}{{ID: "m_custom_startup"}},
				})
				return
			}
			_ = json.NewEncoder(w).Encode(gmailListMessagesResp{})
		case r.Method == http.MethodGet && r.URL.Path == "/users/me/messages/m_custom_startup":
			_ = json.NewEncoder(w).Encode(startupMsg)
		case r.Method == http.MethodGet && r.URL.Path == "/users/me/messages/m_relabel_later":
			m := relabelMsg
			if relabelHasTargetLbl {
				m.LabelIDs = []string{"Label_99", "UNREAD"}
			} else {
				// Initially archived / missing Label_99 -> must NOT be poisoned into seen cache!
				m.LabelIDs = []string{"UNREAD"}
			}
			_ = json.NewEncoder(w).Encode(m)
		case r.Method == http.MethodGet && r.URL.Path == "/users/me/history":
			if r.URL.Query().Get("labelId") == "Label_99" {
				sawHistLabel99 = true
			}
			relabelHistCall++
			switch relabelHistCall {
			case 1:
				// First history event mentions m_relabel_later while it lacks Label_99 at fetch time.
				_ = json.NewEncoder(w).Encode(gmailHistoryResp{
					HistoryID: "51",
					History: []gmailHistoryRecord{{
						ID: "51",
						MessagesAdded: []struct {
							Message struct {
								ID       string   `json:"id"`
								LabelIDs []string `json:"labelIds"`
							} `json:"message"`
						}{{Message: struct {
							ID       string   `json:"id"`
							LabelIDs []string `json:"labelIds"`
						}{ID: "m_relabel_later", LabelIDs: []string{"Label_99"}}}},
					}},
				})
			case 2:
				// Later history event re-adds Label_99 to m_relabel_later -> must be fetched and extracted!
				relabelHasTargetLbl = true
				_ = json.NewEncoder(w).Encode(gmailHistoryResp{
					HistoryID: "52",
					History: []gmailHistoryRecord{{
						ID: "52",
						LabelsAdded: []struct {
							Message struct {
								ID       string   `json:"id"`
								LabelIDs []string `json:"labelIds"`
							} `json:"message"`
							LabelIDs []string `json:"labelIds"`
						}{{
							Message: struct {
								ID       string   `json:"id"`
								LabelIDs []string `json:"labelIds"`
							}{ID: "m_relabel_later", LabelIDs: []string{"Label_99", "UNREAD"}},
							LabelIDs: []string{"Label_99"},
						}},
					}},
				})
			default:
				_ = json.NewEncoder(w).Encode(gmailHistoryResp{HistoryID: "52"})
			}
		case r.Method == http.MethodPost && strings.HasSuffix(r.URL.Path, "/modify"):
			sawModifyCalled = true
			w.WriteHeader(http.StatusForbidden)
			_, _ = w.Write([]byte(`{"error":{"message":"Insufficient Permission","errors":[{"reason":"insufficientPermissions"}]}}`))
		default:
			w.WriteHeader(http.StatusNotFound)
		}
	}))
	defer ts.Close()

	origBase := gmailAPIBaseURL
	origPoll := gmailPollInterval
	gmailAPIBaseURL = ts.URL
	gmailPollInterval = 40 * time.Millisecond
	t.Cleanup(func() {
		gmailAPIBaseURL = origBase
		gmailPollInterval = origPoll
	})

	// 1. TestConnection succeeds for existing custom label "OTP" and rejects missing label.
	acc := config.EmailAccount{
		ID:           "acc_gmail_label",
		Version:      1,
		Name:         "Gmail OTP Label",
		Provider:     "gmail",
		Email:        "label@gmail.com",
		AuthType:     config.AuthOAuthGoogle,
		Mailbox:      "OTP",
		AccessToken:  "tok",
		TokenExpiry:  time.Now().Add(time.Hour).Unix(),
		MarkReadMode: config.MarkReadOnExtract,
		Enabled:      true,
	}
	if _, err := TestConnection(context.Background(), acc, "", nil, nil); err != nil {
		t.Fatalf("TestConnection custom label OTP failed: %v", err)
	}
	badAcc := acc
	badAcc.Mailbox = "DoesNotExist"
	if _, err := TestConnection(context.Background(), badAcc, "", nil, nil); err == nil || !strings.Contains(err.Error(), "未找到监听标签") {
		t.Fatalf("expected missing label error, got %v", err)
	}

	// 2. Worker resolves "OTP" -> "Label_99", catches up startup OTP, hits 403 on modify, and PRESERVES scope warning!
	// Explicitly disable global MonitorSpam here to verify single-custom-label history labelId filtering.
	dir := t.TempDir()
	t.Setenv("FY1OTP_MASTER_KEY", "gmail-label-key")
	cfgStore, _ := config.OpenStore(dir)
	_, _ = cfgStore.Update(func(c *config.ServerConfig) error {
		off := false
		c.MonitorSpam = &off
		c.Accounts = []config.EmailAccount{acc}
		return nil
	})
	otpStore := otp.NewStore(300, nil)
	defer otpStore.Close()
	gotCh := make(chan otp.Entry, 2)
	mgr := NewManager(cfgStore, otpStore, nil, func(req otp.IngestRequest) otp.AddResult {
		res := otpStore.Add(req)
		if res.Accepted && !res.Duplicate {
			gotCh <- res.Entry
		}
		return res
	}, nil)
	mgr.SyncFromConfig()
	defer mgr.Stop()

	select {
	case e := <-gotCh:
		if e.Code != "246810" || e.MailRef == nil || e.MailRef.Mailbox != "OTP" {
			t.Fatalf("unexpected startup custom-label entry: %+v", e)
		}
	case <-time.After(3 * time.Second):
		t.Fatalf("timed out waiting for custom-label startup OTP")
	}

	// Also verify message initially seen without target label is NOT poisoned and extracts once label is re-added.
	select {
	case e2 := <-gotCh:
		if e2.Code != "975310" || e2.MailRef == nil || e2.MailRef.GmailMsgID != "m_relabel_later" {
			t.Fatalf("unexpected re-labeled OTP entry: %+v", e2)
		}
	case <-time.After(3 * time.Second):
		t.Fatalf("timed out waiting for OTP after target label was re-added")
	}

	deadline := time.Now().Add(2 * time.Second)
	for time.Now().Before(deadline) {
		mu.Lock()
		ok := sawListLabel99 && sawHistLabel99 && sawModifyCalled
		mu.Unlock()
		if ok {
			break
		}
		time.Sleep(30 * time.Millisecond)
	}

	st := mgr.StatusOf("acc_gmail_label")
	if !strings.Contains(st.LastError, "gmail.modify") {
		t.Fatalf("expected startup 403 scope warning to be PRESERVED after catch-up, got status=%+v", st)
	}
	mu.Lock()
	defer mu.Unlock()
	if !sawListLabel99 || !sawHistLabel99 {
		t.Fatalf("expected custom Label_99 used in messages & history queries: list=%v hist=%v", sawListLabel99, sawHistLabel99)
	}
}

func TestGmailRESTGlobalSpamMonitoringAndMarkRead(t *testing.T) {
	var (
		mu                  sync.Mutex
		sawSpamListInclude  = false
		sawHistoryNoLabelID = false
		modifiedIDs         []string
		histSentSpam        = false
	)
	nowMS := fmt.Sprintf("%d", time.Now().UnixMilli())
	spamMsg := gmailMessageResp{
		ID:           "m_spam_otp",
		LabelIDs:     []string{"SPAM", "UNREAD"},
		InternalDate: nowMS,
		Payload: &gmailMessagePart{
			MimeType: "text/plain",
			Headers: []struct {
				Name  string `json:"name"`
				Value string `json:"value"`
			}{
				{Name: "From", Value: "Gitee <noreply@gitee.com>"},
				{Name: "Subject", Value: "帐号登录验证码"},
			},
			Body: struct {
				AttachmentID string `json:"attachmentId"`
				Size         int    `json:"size"`
				Data         string `json:"data"`
			}{Data: b64url("您的登录验证码是 604918，请在5分钟内输入。")},
		},
	}

	ts := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		mu.Lock()
		defer mu.Unlock()
		switch {
		case r.Method == http.MethodGet && r.URL.Path == "/users/me/profile":
			_ = json.NewEncoder(w).Encode(gmailProfileResp{
				EmailAddress:  "spam@gmail.com",
				MessagesTotal: 20,
				HistoryID:     "70",
			})
		case r.Method == http.MethodGet && r.URL.Path == "/users/me/messages":
			if r.URL.Query().Get("labelIds") == "SPAM" && r.URL.Query().Get("includeSpamTrash") == "true" {
				sawSpamListInclude = true
			}
			_ = json.NewEncoder(w).Encode(gmailListMessagesResp{})
		case r.Method == http.MethodGet && r.URL.Path == "/users/me/history":
			if r.URL.Query().Get("labelId") == "" {
				sawHistoryNoLabelID = true
			}
			if !histSentSpam {
				histSentSpam = true
				_ = json.NewEncoder(w).Encode(gmailHistoryResp{
					HistoryID: "71",
					History: []gmailHistoryRecord{{
						ID: "71",
						MessagesAdded: []struct {
							Message struct {
								ID       string   `json:"id"`
								LabelIDs []string `json:"labelIds"`
							} `json:"message"`
						}{{
							Message: struct {
								ID       string   `json:"id"`
								LabelIDs []string `json:"labelIds"`
							}{ID: "m_spam_otp", LabelIDs: []string{"SPAM", "UNREAD"}},
						}},
					}},
				})
				return
			}
			_ = json.NewEncoder(w).Encode(gmailHistoryResp{HistoryID: "71"})
		case r.Method == http.MethodGet && r.URL.Path == "/users/me/messages/m_spam_otp":
			_ = json.NewEncoder(w).Encode(spamMsg)
		case r.Method == http.MethodPost && r.URL.Path == "/users/me/messages/m_spam_otp/modify":
			modifiedIDs = append(modifiedIDs, "m_spam_otp")
			_ = json.NewEncoder(w).Encode(map[string]any{"id": "m_spam_otp"})
		default:
			w.WriteHeader(http.StatusNotFound)
		}
	}))
	defer ts.Close()

	origBase := gmailAPIBaseURL
	origPoll := gmailPollInterval
	gmailAPIBaseURL = ts.URL
	gmailPollInterval = 40 * time.Millisecond
	t.Cleanup(func() {
		gmailAPIBaseURL = origBase
		gmailPollInterval = origPoll
	})

	dir := t.TempDir()
	t.Setenv("FY1OTP_MASTER_KEY", "gmail-spam-key")
	cfgStore, _ := config.OpenStore(dir)
	_, _ = cfgStore.Update(func(c *config.ServerConfig) error {
		// MonitorSpam defaults to true when nil.
		c.Accounts = []config.EmailAccount{{
			ID:           "acc_gmail_spam",
			Version:      1,
			Name:         "My Gmail",
			Provider:     "gmail",
			Email:        "spam@gmail.com",
			AuthType:     config.AuthOAuthGoogle,
			AccessToken:  "tok",
			TokenExpiry:  time.Now().Add(time.Hour).Unix(),
			MarkReadMode: config.MarkReadOnExtract,
			Enabled:      true,
		}}
		return nil
	})

	otpStore := otp.NewStore(300, nil)
	defer otpStore.Close()
	gotCh := make(chan otp.Entry, 2)
	mgr := NewManager(cfgStore, otpStore, nil, func(req otp.IngestRequest) otp.AddResult {
		res := otpStore.Add(req)
		if res.Accepted && !res.Duplicate {
			gotCh <- res.Entry
		}
		return res
	}, nil)
	mgr.SyncFromConfig()
	defer mgr.Stop()

	var entry otp.Entry
	select {
	case entry = <-gotCh:
	case <-time.After(3 * time.Second):
		t.Fatalf("timed out waiting for Gmail SPAM OTP")
	}
	if entry.Code != "604918" || !entry.FromSpam || !strings.Contains(entry.SourceLabel, "垃圾箱") {
		t.Fatalf("unexpected Gmail spam OTP entry: %+v", entry)
	}

	deadline := time.Now().Add(2 * time.Second)
	for time.Now().Before(deadline) {
		mu.Lock()
		ok := sawSpamListInclude && sawHistoryNoLabelID && hasString(modifiedIDs, "m_spam_otp")
		mu.Unlock()
		if ok {
			return
		}
		time.Sleep(25 * time.Millisecond)
	}
	mu.Lock()
	defer mu.Unlock()
	t.Fatalf("Gmail spam check incomplete: listInclude=%v histNoLabel=%v modified=%v", sawSpamListInclude, sawHistoryNoLabelID, modifiedIDs)
}

func TestGmailRESTSpamSourceClassificationForOverlapAndDirectSpamTarget(t *testing.T) {
	nowMS := fmt.Sprintf("%d", time.Now().UnixMilli())

	// Subtest 1: Message carries BOTH custom target Label_99 AND SPAM -> MUST set FromSpam=true!
	t.Run("custom label overlapping with SPAM is still marked FromSpam", func(t *testing.T) {
		overlapMsg := gmailMessageResp{
			ID:           "m_overlap_spam",
			LabelIDs:     []string{"Label_99", "SPAM", "UNREAD"},
			InternalDate: nowMS,
			Payload: &gmailMessagePart{
				MimeType: "text/plain",
				Headers: []struct {
					Name  string `json:"name"`
					Value string `json:"value"`
				}{
					{Name: "From", Value: "Gitee <noreply@gitee.com>"},
					{Name: "Subject", Value: "登录验证码"},
				},
				Body: struct {
					AttachmentID string `json:"attachmentId"`
					Size         int    `json:"size"`
					Data         string `json:"data"`
				}{Data: b64url("您的登录验证码是 441122。")},
			},
		}

		ts := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			switch {
			case r.URL.Path == "/users/me/profile":
				_ = json.NewEncoder(w).Encode(gmailProfileResp{EmailAddress: "ov@gmail.com", HistoryID: "100"})
			case r.URL.Path == "/users/me/labels":
				_ = json.NewEncoder(w).Encode(gmailLabelsListResp{
					Labels: []struct {
						ID   string `json:"id"`
						Name string `json:"name"`
						Type string `json:"type"`
					}{{ID: "Label_99", Name: "OTP", Type: "user"}},
				})
			case r.URL.Path == "/users/me/messages":
				if r.URL.Query().Get("labelIds") == "SPAM" && r.URL.Query().Get("includeSpamTrash") == "true" {
					_ = json.NewEncoder(w).Encode(gmailListMessagesResp{
						Messages: []struct {
							ID string `json:"id"`
						}{{ID: "m_overlap_spam"}},
					})
					return
				}
				_ = json.NewEncoder(w).Encode(gmailListMessagesResp{})
			case r.URL.Path == "/users/me/messages/m_overlap_spam":
				_ = json.NewEncoder(w).Encode(overlapMsg)
			case r.URL.Path == "/users/me/history":
				_ = json.NewEncoder(w).Encode(gmailHistoryResp{HistoryID: "100"})
			default:
				w.WriteHeader(http.StatusNotFound)
			}
		}))
		defer ts.Close()

		origBase := gmailAPIBaseURL
		origPoll := gmailPollInterval
		gmailAPIBaseURL = ts.URL
		gmailPollInterval = 40 * time.Millisecond
		t.Cleanup(func() {
			gmailAPIBaseURL = origBase
			gmailPollInterval = origPoll
		})

		dir := t.TempDir()
		t.Setenv("FY1OTP_MASTER_KEY", "gmail-overlap-key")
		cfgStore, _ := config.OpenStore(dir)
		_, _ = cfgStore.Update(func(c *config.ServerConfig) error {
			c.Accounts = []config.EmailAccount{{
				ID:          "acc_overlap",
				Version:     1,
				Name:        "Overlap Gmail",
				Provider:    "gmail",
				Email:       "ov@gmail.com",
				AuthType:    config.AuthOAuthGoogle,
				AccessToken: "tok",
				TokenExpiry: time.Now().Add(time.Hour).Unix(),
				Mailbox:     "OTP",
				Enabled:     true,
			}}
			return nil
		})
		otpStore := otp.NewStore(300, nil)
		defer otpStore.Close()
		gotCh := make(chan otp.Entry, 2)
		mgr := NewManager(cfgStore, otpStore, nil, func(req otp.IngestRequest) otp.AddResult {
			res := otpStore.Add(req)
			if res.Accepted && !res.Duplicate {
				gotCh <- res.Entry
			}
			return res
		}, nil)
		mgr.SyncFromConfig()
		defer mgr.Stop()

		select {
		case e := <-gotCh:
			if e.Code != "441122" || !e.FromSpam || !strings.Contains(e.SourceLabel, "垃圾箱") {
				t.Fatalf("expected overlapping custom+SPAM message to be classified FromSpam=true, got %+v", e)
			}
		case <-time.After(3 * time.Second):
			t.Fatalf("timed out waiting for overlapping SPAM OTP")
		}
	})

	// Subtest 2: Account directly targets Mailbox="SPAM" -> startup catchup MUST pass includeSpamTrash=true AND mark FromSpam=true!
	t.Run("direct SPAM target includes includeSpamTrash and marks FromSpam", func(t *testing.T) {
		var sawIncludeSpamTrash bool
		var mu sync.Mutex
		directSpamMsg := gmailMessageResp{
			ID:           "m_direct_spam",
			LabelIDs:     []string{"SPAM", "UNREAD"},
			InternalDate: nowMS,
			Payload: &gmailMessagePart{
				MimeType: "text/plain",
				Headers: []struct {
					Name  string `json:"name"`
					Value string `json:"value"`
				}{
					{Name: "From", Value: "Gitee <noreply@gitee.com>"},
					{Name: "Subject", Value: "登录验证码"},
				},
				Body: struct {
					AttachmentID string `json:"attachmentId"`
					Size         int    `json:"size"`
					Data         string `json:"data"`
				}{Data: b64url("您的登录验证码是 559900。")},
			},
		}

		ts := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			switch {
			case r.URL.Path == "/users/me/profile":
				_ = json.NewEncoder(w).Encode(gmailProfileResp{EmailAddress: "direct@gmail.com", HistoryID: "120"})
			case r.URL.Path == "/users/me/labels":
				_ = json.NewEncoder(w).Encode(gmailLabelsListResp{
					Labels: []struct {
						ID   string `json:"id"`
						Name string `json:"name"`
						Type string `json:"type"`
					}{{ID: "SPAM", Name: "SPAM", Type: "system"}},
				})
			case r.URL.Path == "/users/me/messages":
				if r.URL.Query().Get("labelIds") == "SPAM" && r.URL.Query().Get("includeSpamTrash") == "true" {
					mu.Lock()
					sawIncludeSpamTrash = true
					mu.Unlock()
					_ = json.NewEncoder(w).Encode(gmailListMessagesResp{
						Messages: []struct {
							ID string `json:"id"`
						}{{ID: "m_direct_spam"}},
					})
					return
				}
				_ = json.NewEncoder(w).Encode(gmailListMessagesResp{})
			case r.URL.Path == "/users/me/messages/m_direct_spam":
				_ = json.NewEncoder(w).Encode(directSpamMsg)
			case r.URL.Path == "/users/me/history":
				_ = json.NewEncoder(w).Encode(gmailHistoryResp{HistoryID: "120"})
			default:
				w.WriteHeader(http.StatusNotFound)
			}
		}))
		defer ts.Close()

		origBase := gmailAPIBaseURL
		origPoll := gmailPollInterval
		gmailAPIBaseURL = ts.URL
		gmailPollInterval = 40 * time.Millisecond
		t.Cleanup(func() {
			gmailAPIBaseURL = origBase
			gmailPollInterval = origPoll
		})

		dir := t.TempDir()
		t.Setenv("FY1OTP_MASTER_KEY", "gmail-direct-spam-key")
		cfgStore, _ := config.OpenStore(dir)
		_, _ = cfgStore.Update(func(c *config.ServerConfig) error {
			c.Accounts = []config.EmailAccount{{
				ID:          "acc_direct_spam",
				Version:     1,
				Name:        "Direct Spam Gmail",
				Provider:    "gmail",
				Email:       "direct@gmail.com",
				AuthType:    config.AuthOAuthGoogle,
				AccessToken: "tok",
				TokenExpiry: time.Now().Add(time.Hour).Unix(),
				Mailbox:     "SPAM",
				Enabled:     true,
			}}
			return nil
		})
		otpStore := otp.NewStore(300, nil)
		defer otpStore.Close()
		gotCh := make(chan otp.Entry, 2)
		mgr := NewManager(cfgStore, otpStore, nil, func(req otp.IngestRequest) otp.AddResult {
			res := otpStore.Add(req)
			if res.Accepted && !res.Duplicate {
				gotCh <- res.Entry
			}
			return res
		}, nil)
		mgr.SyncFromConfig()
		defer mgr.Stop()

		select {
		case e := <-gotCh:
			if e.Code != "559900" || !e.FromSpam || !strings.Contains(e.SourceLabel, "垃圾箱") {
				t.Fatalf("expected direct SPAM target message to have FromSpam=true, got %+v", e)
			}
		case <-time.After(3 * time.Second):
			t.Fatalf("timed out waiting for direct SPAM OTP")
		}
		mu.Lock()
		inc := sawIncludeSpamTrash
		mu.Unlock()
		if !inc {
			t.Fatalf("expected includeSpamTrash=true when directly targeting SPAM")
		}
	})
}
