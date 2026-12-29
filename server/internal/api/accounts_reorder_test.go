package api

import (
	"bytes"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"testing"
	"time"

	"github.com/fy1ng/fy1otp/internal/config"
)

func TestAccountsCreatedAtAndReorderPersistence(t *testing.T) {
	dir := t.TempDir()
	store, err := config.OpenStore(dir)
	if err != nil {
		t.Fatalf("OpenStore: %v", err)
	}
	srv := NewServer(store, Options{})
	defer srv.Close()
	handler := srv.Handler()

	create := func(name, provider, email, host string) string {
		t.Helper()
		payload := map[string]any{
			"name":     name,
			"provider": provider,
			"email":    email,
			"imapHost": host,
			"imapPort": 993,
			"authType": "password",
			"password": "secret-app-password",
			"enabled":  false,
		}
		b, _ := json.Marshal(payload)
		req := httptest.NewRequest(http.MethodPost, "http://127.0.0.1:18492/api/v1/accounts", bytes.NewReader(b))
		req.Header.Set("Content-Type", "application/json")
		rec := httptest.NewRecorder()
		handler.ServeHTTP(rec, req)
		if rec.Code != http.StatusCreated {
			t.Fatalf("create %s failed: %d %s", email, rec.Code, rec.Body.String())
		}
		var out struct {
			ID        string `json:"id"`
			CreatedAt int64  `json:"createdAt"`
		}
		if err := json.Unmarshal(rec.Body.Bytes(), &out); err != nil {
			t.Fatalf("decode create response: %v", err)
		}
		if out.ID == "" || out.CreatedAt <= 0 {
			t.Fatalf("expected non-empty id and positive createdAt, got %+v", out)
		}
		return out.ID
	}

	id1 := create("QQ 主号", "qq", "1001@qq.com", "imap.qq.com")
	time.Sleep(5 * time.Millisecond)
	id2 := create("Gmail 工作", "gmail", "work@gmail.com", "imap.gmail.com")
	time.Sleep(5 * time.Millisecond)
	id3 := create("网易备用", "163", "spare@163.com", "imap.163.com")

	// Reject duplicate IDs
	dupBody, _ := json.Marshal(map[string]any{"ids": []string{id1, id1}})
	recDup := httptest.NewRecorder()
	handler.ServeHTTP(recDup, httptest.NewRequest(http.MethodPut, "http://127.0.0.1:18492/api/v1/accounts/reorder", bytes.NewReader(dupBody)))
	if recDup.Code != http.StatusBadRequest {
		t.Fatalf("expected 400 for duplicate ids, got %d", recDup.Code)
	}

	// Reject unknown IDs
	unkBody, _ := json.Marshal(map[string]any{"ids": []string{id1, "acc_missing"}})
	recUnk := httptest.NewRecorder()
	handler.ServeHTTP(recUnk, httptest.NewRequest(http.MethodPut, "http://127.0.0.1:18492/api/v1/accounts/reorder", bytes.NewReader(unkBody)))
	if recUnk.Code != http.StatusBadRequest {
		t.Fatalf("expected 400 for unknown id, got %d", recUnk.Code)
	}

	// Valid reorder: [id3, id1, id2]
	reorderBody, _ := json.Marshal(map[string]any{"ids": []string{id3, id1, id2}})
	recRe := httptest.NewRecorder()
	handler.ServeHTTP(recRe, httptest.NewRequest(http.MethodPut, "http://127.0.0.1:18492/api/v1/accounts/reorder", bytes.NewReader(reorderBody)))
	if recRe.Code != http.StatusOK {
		t.Fatalf("reorder failed: %d %s", recRe.Code, recRe.Body.String())
	}
	var listResp struct {
		Accounts []struct {
			ID        string `json:"id"`
			CreatedAt int64  `json:"createdAt"`
		} `json:"accounts"`
	}
	if err := json.Unmarshal(recRe.Body.Bytes(), &listResp); err != nil {
		t.Fatalf("decode reorder response: %v", err)
	}
	if len(listResp.Accounts) != 3 ||
		listResp.Accounts[0].ID != id3 ||
		listResp.Accounts[1].ID != id1 ||
		listResp.Accounts[2].ID != id2 {
		t.Fatalf("unexpected reordered accounts: %+v", listResp.Accounts)
	}
	// Creation timestamps must still reflect original creation order (id1 < id2 < id3)!
	if !(listResp.Accounts[1].CreatedAt < listResp.Accounts[2].CreatedAt &&
		listResp.Accounts[2].CreatedAt < listResp.Accounts[0].CreatedAt) {
		t.Fatalf("createdAt ordering corrupted after reorder: %+v", listResp.Accounts)
	}

	// Re-open store from disk to verify custom order and createdAt persisted atomically.
	reloaded, err := config.OpenStore(dir)
	if err != nil {
		t.Fatalf("reopen store: %v", err)
	}
	persisted := reloaded.Get().Accounts
	if len(persisted) != 3 || persisted[0].ID != id3 || persisted[1].ID != id1 || persisted[2].ID != id2 {
		t.Fatalf("persisted order mismatch after reopen: %+v", persisted)
	}
}
