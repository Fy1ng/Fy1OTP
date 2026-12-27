package crypto

import (
	"errors"
	"os"
	"path/filepath"
	"testing"
)

func TestSealerRoundTripAndKeyMismatch(t *testing.T) {
	dir := t.TempDir()
	t.Setenv(MasterKeyEnv, "")

	s1, err := LoadOrCreateSealer(dir)
	if err != nil {
		t.Fatalf("LoadOrCreateSealer create: %v", err)
	}
	if _, err := os.Stat(filepath.Join(dir, "master.key")); err != nil {
		t.Fatalf("master.key not created: %v", err)
	}

	ct, err := s1.Seal("my-super-secret-app-password")
	if err != nil {
		t.Fatalf("Seal: %v", err)
	}
	if ct == "" || ct == "my-super-secret-app-password" {
		t.Fatalf("unexpected ciphertext: %q", ct)
	}

	// Reload from disk using OS protection (DPAPI on Windows / keyfile on Unix).
	s2, err := LoadOrCreateSealer(dir)
	if err != nil {
		t.Fatalf("LoadOrCreateSealer reload: %v", err)
	}
	pt, err := s2.Open(ct)
	if err != nil {
		t.Fatalf("Open: %v", err)
	}
	if pt != "my-super-secret-app-password" {
		t.Fatalf("plaintext mismatch: got %q", pt)
	}

	// Empty plaintext round-trips to empty.
	emptyCT, err := s2.Seal("")
	if err != nil || emptyCT != "" {
		t.Fatalf("expected empty seal, got %q err=%v", emptyCT, err)
	}

	// Different env master key must fail closed with ErrDecryptFailed.
	t.Setenv(MasterKeyEnv, "completely-different-key")
	s3, err := LoadOrCreateSealer(dir)
	if err != nil {
		t.Fatalf("LoadOrCreateSealer env: %v", err)
	}
	_, err = s3.Open(ct)
	if !errors.Is(err, ErrDecryptFailed) {
		t.Fatalf("expected ErrDecryptFailed, got %v", err)
	}
}
