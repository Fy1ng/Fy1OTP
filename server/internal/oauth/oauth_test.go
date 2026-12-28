package oauth

import (
	"context"
	"net/http"
	"net/http/httptest"
	"net/url"
	"sync"
	"testing"
)

func TestRefreshSingleflightGoogleAndMicrosoftFormParameters(t *testing.T) {
	var (
		mu         sync.Mutex
		googleForm url.Values
		msForm     url.Values
	)

	googleSrv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		_ = r.ParseForm()
		mu.Lock()
		googleForm = r.PostForm
		mu.Unlock()
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write([]byte(`{"access_token":"google-new-access","expires_in":3600}`))
	}))
	defer googleSrv.Close()

	msSrv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		_ = r.ParseForm()
		mu.Lock()
		msForm = r.PostForm
		mu.Unlock()
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write([]byte(`{"access_token":"ms-new-access","refresh_token":"ms-rotated","expires_in":3600}`))
	}))
	defer msSrv.Close()

	origGoogle := googleTokenURL
	origMS := microsoftTokenURL
	googleTokenURL = googleSrv.URL
	microsoftTokenURL = msSrv.URL
	t.Cleanup(func() {
		googleTokenURL = origGoogle
		microsoftTokenURL = origMS
	})

	mgr := NewManager(nil)

	// 1. Google refresh MUST send client_secret, omit scope, and preserve refreshToken when omitted by response.
	gTok, err := mgr.RefreshSingleflight(
		context.Background(),
		"acc_g", 1,
		ProviderGoogle,
		"cid-google.apps.googleusercontent.com",
		"GOCSPX-test-secret-xyz",
		"google-refresh-1",
		"",
	)
	if err != nil {
		t.Fatalf("Google RefreshSingleflight failed: %v", err)
	}
	if gTok.AccessToken != "google-new-access" || gTok.RefreshToken != "google-refresh-1" {
		t.Fatalf("unexpected Google token result: %+v", gTok)
	}
	mu.Lock()
	gf := googleForm
	mu.Unlock()
	if gf.Get("client_id") != "cid-google.apps.googleusercontent.com" ||
		gf.Get("client_secret") != "GOCSPX-test-secret-xyz" ||
		gf.Get("refresh_token") != "google-refresh-1" ||
		gf.Get("grant_type") != "refresh_token" {
		t.Fatalf("unexpected Google refresh form: %v", gf)
	}
	if gf.Get("scope") != "" {
		t.Fatalf("Google refresh must NOT send scope, got %q", gf.Get("scope"))
	}

	// 2. Microsoft public client refresh MUST send MicrosoftIMAPScope and NEVER send client_secret (even if caller passed one).
	msTok, err := mgr.RefreshSingleflight(
		context.Background(),
		"acc_m", 1,
		ProviderMicrosoft,
		"",
		"stray-secret-must-not-be-sent",
		"ms-refresh-1",
		"",
	)
	if err != nil {
		t.Fatalf("Microsoft RefreshSingleflight failed: %v", err)
	}
	if msTok.AccessToken != "ms-new-access" || msTok.RefreshToken != "ms-rotated" {
		t.Fatalf("unexpected Microsoft token result: %+v", msTok)
	}
	mu.Lock()
	mf := msForm
	mu.Unlock()
	if mf.Get("client_id") != DefaultMicrosoftClientID || mf.Get("scope") != MicrosoftIMAPScope {
		t.Fatalf("unexpected Microsoft refresh form: %v", mf)
	}
	if mf.Get("client_secret") != "" {
		t.Fatalf("Microsoft public client refresh MUST NOT send client_secret, got %q", mf.Get("client_secret"))
	}
}
