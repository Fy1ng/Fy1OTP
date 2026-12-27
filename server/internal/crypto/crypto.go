package crypto

import (
	"crypto/aes"
	"crypto/cipher"
	"crypto/rand"
	"crypto/sha256"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"strings"
)

const (
	MasterKeyEnv = "FY1OTP_MASTER_KEY"
	envelopeVer  = 1
)

var (
	ErrDecryptFailed = errors.New("failed to decrypt secret with current master key")
	ErrKeyMismatch   = errors.New("master key file exists but could not be unprotected")
)

// Envelope is a versioned AES-256-GCM ciphertext wrapper.
type Envelope struct {
	Version    int    `json:"v"`
	Nonce      string `json:"nonce"`
	Ciphertext string `json:"ct"`
}

// Sealer encrypts and decrypts short secrets using AES-256-GCM.
type Sealer struct {
	aead cipher.AEAD
}

// NewSealer creates a Sealer from a raw 32-byte key.
func NewSealer(key []byte) (*Sealer, error) {
	if len(key) != 32 {
		return nil, fmt.Errorf("master key must be 32 bytes, got %d", len(key))
	}
	block, err := aes.NewCipher(key)
	if err != nil {
		return nil, err
	}
	aead, err := cipher.NewGCM(block)
	if err != nil {
		return nil, err
	}
	return &Sealer{aead: aead}, nil
}

// LoadOrCreateSealer loads the master key from FY1OTP_MASTER_KEY env var first,
// otherwise loads or generates <dataDir>/master.key using OS-appropriate protection.
func LoadOrCreateSealer(dataDir string) (*Sealer, error) {
	if envKey := strings.TrimSpace(os.Getenv(MasterKeyEnv)); envKey != "" {
		sum := sha256.Sum256([]byte("fy1otp-master-v1:" + envKey))
		return NewSealer(sum[:])
	}
	if err := os.MkdirAll(dataDir, 0o700); err != nil {
		return nil, fmt.Errorf("create data dir: %w", err)
	}
	keyPath := filepath.Join(dataDir, "master.key")
	raw, err := os.ReadFile(keyPath)
	if err == nil {
		key, err := unprotectKeyBlob(raw)
		if err != nil || len(key) != 32 {
			return nil, fmt.Errorf("%w: %v", ErrKeyMismatch, err)
		}
		return NewSealer(key)
	}
	if !errors.Is(err, os.ErrNotExist) {
		return nil, fmt.Errorf("read master key: %w", err)
	}

	key := make([]byte, 32)
	if _, err := io.ReadFull(rand.Reader, key); err != nil {
		return nil, fmt.Errorf("generate master key: %w", err)
	}
	blob, err := protectKeyBlob(key)
	if err != nil {
		return nil, fmt.Errorf("protect master key: %w", err)
	}
	if err := writeFileAtomic(keyPath, blob, 0o600); err != nil {
		return nil, fmt.Errorf("write master key: %w", err)
	}
	return NewSealer(key)
}

// Seal encrypts plaintext into a versioned JSON envelope string.
// Empty plaintext returns empty string so unset secrets stay distinguishable.
func (s *Sealer) Seal(plaintext string) (string, error) {
	if plaintext == "" {
		return "", nil
	}
	nonce := make([]byte, s.aead.NonceSize())
	if _, err := io.ReadFull(rand.Reader, nonce); err != nil {
		return "", err
	}
	ct := s.aead.Seal(nil, nonce, []byte(plaintext), []byte("fy1otp:v1"))
	env := Envelope{
		Version:    envelopeVer,
		Nonce:      base64.StdEncoding.EncodeToString(nonce),
		Ciphertext: base64.StdEncoding.EncodeToString(ct),
	}
	b, err := json.Marshal(env)
	if err != nil {
		return "", err
	}
	return string(b), nil
}

// Open decrypts a versioned JSON envelope string back to plaintext.
func (s *Sealer) Open(sealed string) (string, error) {
	if sealed == "" {
		return "", nil
	}
	var env Envelope
	if err := json.Unmarshal([]byte(sealed), &env); err != nil {
		return "", fmt.Errorf("%w: invalid envelope", ErrDecryptFailed)
	}
	if env.Version != envelopeVer {
		return "", fmt.Errorf("%w: unsupported version %d", ErrDecryptFailed, env.Version)
	}
	nonce, err := base64.StdEncoding.DecodeString(env.Nonce)
	if err != nil || len(nonce) != s.aead.NonceSize() {
		return "", fmt.Errorf("%w: bad nonce", ErrDecryptFailed)
	}
	ct, err := base64.StdEncoding.DecodeString(env.Ciphertext)
	if err != nil {
		return "", fmt.Errorf("%w: bad ciphertext", ErrDecryptFailed)
	}
	pt, err := s.aead.Open(nil, nonce, ct, []byte("fy1otp:v1"))
	if err != nil {
		return "", fmt.Errorf("%w: authentication failed", ErrDecryptFailed)
	}
	return string(pt), nil
}

func writeFileAtomic(path string, data []byte, perm os.FileMode) error {
	dir := filepath.Dir(path)
	tmp, err := os.CreateTemp(dir, ".tmp-*")
	if err != nil {
		return err
	}
	tmpPath := tmp.Name()
	cleanup := true
	defer func() {
		if cleanup {
			_ = os.Remove(tmpPath)
		}
	}()
	if err := tmp.Chmod(perm); err != nil {
		// On Windows Chmod only toggles read-only; ignore harmless chmod errors if needed.
		_ = err
	}
	if _, err := tmp.Write(data); err != nil {
		_ = tmp.Close()
		return err
	}
	if err := tmp.Sync(); err != nil {
		_ = tmp.Close()
		return err
	}
	if err := tmp.Close(); err != nil {
		return err
	}
	if err := os.Rename(tmpPath, path); err != nil {
		return err
	}
	cleanup = false
	return nil
}
