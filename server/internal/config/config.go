package config

import (
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"runtime"
	"strings"
	"sync"

	"github.com/fy1ng/fy1otp/internal/crypto"
	"github.com/fy1ng/fy1otp/internal/otp"
)

const (
	DefaultPort       = 18492
	DefaultListenAddr = "127.0.0.1:18492"
	LANListenAddr     = "0.0.0.0:18492"
)

// AuthType defines how an email account authenticates.
type AuthType string

const (
	AuthPassword       AuthType = "password"
	AuthOAuthMicrosoft AuthType = "oauth_microsoft"
	AuthOAuthGoogle    AuthType = "oauth_google"
)

// MarkReadMode controls whether OTP emails are marked read on the mail server.
type MarkReadMode string

const (
	MarkReadOff       MarkReadMode = "off"
	MarkReadOnExtract MarkReadMode = "on_extract"
	MarkReadOnUsed    MarkReadMode = "on_used"
)

// NormalizeMarkReadMode validates mode and defaults unknown/empty values safely to MarkReadOff.
func NormalizeMarkReadMode(raw MarkReadMode) MarkReadMode {
	switch MarkReadMode(strings.ToLower(strings.TrimSpace(string(raw)))) {
	case MarkReadOnExtract:
		return MarkReadOnExtract
	case MarkReadOnUsed:
		return MarkReadOnUsed
	default:
		return MarkReadOff
	}
}

// EmailAccount holds decrypted runtime config for one monitored mailbox.
// On disk, sensitive fields are stored inside encrypted envelope fields only.
type EmailAccount struct {
	ID            string       `json:"id"`
	Version       uint64       `json:"version"`
	Name          string       `json:"name"`
	Provider      string       `json:"provider"` // "qq", "163", "gmail", "outlook", "m365_edu", "custom"
	Email         string       `json:"email"`
	IMAPHost      string       `json:"imapHost"`
	IMAPPort      int          `json:"imapPort"`
	UseTLS        bool         `json:"useTls"`
	AuthType      AuthType     `json:"authType"`
	Mailbox       string       `json:"mailbox"`
	SendIMAPID    bool         `json:"sendImapId"`
	ProxyURL      string       `json:"proxyUrl"`
	OAuthClientID string       `json:"oauthClientId,omitempty"`
	MarkReadMode  MarkReadMode `json:"markReadMode,omitempty"`
	Enabled       bool         `json:"enabled"`
	CreatedAt     int64        `json:"createdAt,omitempty"` // unix ms (legacy accounts backfilled with 1..N)

	// Runtime-only plaintext secrets (never serialized directly to disk or API responses).
	Password          string `json:"-"`
	OAuthClientSecret string `json:"-"`
	AccessToken       string `json:"-"`
	RefreshToken      string `json:"-"`
	TokenExpiry       int64  `json:"tokenExpiry,omitempty"` // unix seconds

	// Encrypted on-disk envelopes.
	EncPassword          string `json:"encPassword,omitempty"`
	EncOAuthClientSecret string `json:"encOAuthClientSecret,omitempty"`
	EncAccessToken       string `json:"encAccessToken,omitempty"`
	EncRefreshToken      string `json:"encRefreshToken,omitempty"`
}

// PublicAccount is the safe API projection (never leaks raw secrets).
type PublicAccount struct {
	ID                   string       `json:"id"`
	Version              uint64       `json:"version"`
	Name                 string       `json:"name"`
	Provider             string       `json:"provider"`
	Email                string       `json:"email"`
	IMAPHost             string       `json:"imapHost"`
	IMAPPort             int          `json:"imapPort"`
	UseTLS               bool         `json:"useTls"`
	AuthType             AuthType     `json:"authType"`
	Mailbox              string       `json:"mailbox"`
	SendIMAPID           bool         `json:"sendImapId"`
	ProxyURL             string       `json:"proxyUrl"`
	OAuthClientID        string       `json:"oauthClientId,omitempty"`
	MarkReadMode         MarkReadMode `json:"markReadMode"`
	Enabled              bool         `json:"enabled"`
	CreatedAt            int64        `json:"createdAt,omitempty"`
	HasPassword          bool         `json:"hasPassword"`
	HasOAuthClientSecret bool         `json:"hasOAuthClientSecret"`
	HasOAuthToken        bool         `json:"hasOAuthToken"`
	TokenExpiry          int64        `json:"tokenExpiry,omitempty"`
}

func (a EmailAccount) Public() PublicAccount {
	return PublicAccount{
		ID:                   a.ID,
		Version:              a.Version,
		Name:                 a.Name,
		Provider:             a.Provider,
		Email:                a.Email,
		IMAPHost:             a.IMAPHost,
		IMAPPort:             a.IMAPPort,
		UseTLS:               a.UseTLS,
		AuthType:             a.AuthType,
		Mailbox:              a.Mailbox,
		SendIMAPID:           a.SendIMAPID,
		ProxyURL:             a.ProxyURL,
		OAuthClientID:        a.OAuthClientID,
		MarkReadMode:         NormalizeMarkReadMode(a.MarkReadMode),
		Enabled:              a.Enabled,
		CreatedAt:            a.CreatedAt,
		HasPassword:          a.Password != "",
		HasOAuthClientSecret: a.OAuthClientSecret != "",
		HasOAuthToken:        a.RefreshToken != "" || a.AccessToken != "",
		TokenExpiry:          a.TokenExpiry,
	}
}

// PairedDevice holds non-sensitive metadata for a paired mobile client (strictly zero OTP persistence).
type PairedDevice struct {
	ID         string `json:"id"`
	Name       string `json:"name"`
	PairedAt   string `json:"pairedAt"`
	LastSeenAt string `json:"lastSeenAt"`
}

// ServerConfig is persisted as <dataDir>/server.json (strictly server-scoped).
type ServerConfig struct {
	Version         int            `json:"version"`
	ListenAddr      string         `json:"listenAddr"`
	LANEnabled      bool           `json:"lanEnabled"`
	AllowedHosts    []string       `json:"allowedHosts"`
	OTPTTLSeconds   int            `json:"otpTtlSeconds"`
	GlobalProxy     string         `json:"globalProxy"`
	MonitorSpam     *bool          `json:"monitorSpam,omitempty"`
	AuthEnabled     bool           `json:"authEnabled"`
	SharedSecret    string         `json:"-"`
	EncSharedSecret string         `json:"encSharedSecret,omitempty"`
	Accounts        []EmailAccount `json:"accounts"`
	PairedDevices   []PairedDevice `json:"pairedDevices,omitempty"`
}

// EffectiveMonitorSpam returns true by default when MonitorSpam has not been explicitly configured.
func (c ServerConfig) EffectiveMonitorSpam() bool {
	if c.MonitorSpam == nil {
		return true
	}
	return *c.MonitorSpam
}

// PublicSettings is the safe API projection of ServerConfig.
type PublicSettings struct {
	ListenAddr    string   `json:"listenAddr"`
	LANEnabled    bool     `json:"lanEnabled"`
	AllowedHosts  []string `json:"allowedHosts"`
	OTPTTLSeconds int      `json:"otpTtlSeconds"`
	GlobalProxy   string   `json:"globalProxy"`
	MonitorSpam   bool     `json:"monitorSpam"`
	AuthEnabled   bool     `json:"authEnabled"`
	HasSecret     bool     `json:"hasSecret"`
}

// Desktop notification mode and trigger constants.
const (
	NotifyModeCustom = "custom"
	NotifyModeNative = "native"
	NotifyModeOff    = "off"

	NotifyTriggerWhenNoOTPInput = "when_no_otp_input"
	NotifyTriggerAlways         = "always"

	MinNotifyDurationSec     = 3
	MaxNotifyDurationSec     = 60
	DefaultNotifyDurationSec = 12
)

// NormalizeNotifyMode validates mode and defaults invalid/empty values to custom.
func NormalizeNotifyMode(raw string) string {
	switch strings.ToLower(strings.TrimSpace(raw)) {
	case NotifyModeNative:
		return NotifyModeNative
	case NotifyModeOff:
		return NotifyModeOff
	default:
		return NotifyModeCustom
	}
}

// NormalizeNotifyTrigger validates trigger mode and defaults invalid/empty values to when_no_otp_input.
func NormalizeNotifyTrigger(raw string) string {
	switch strings.ToLower(strings.TrimSpace(raw)) {
	case NotifyTriggerAlways:
		return NotifyTriggerAlways
	default:
		return NotifyTriggerWhenNoOTPInput
	}
}

// NormalizeNotifyDurationSec normalizes desktop toast display duration (0=manual close, or clamped 3..60s).
func NormalizeNotifyDurationSec(sec int) int {
	if sec == 0 {
		return 0
	}
	if sec < 0 {
		return DefaultNotifyDurationSec
	}
	if sec < MinNotifyDurationSec {
		return MinNotifyDurationSec
	}
	if sec > MaxNotifyDurationSec {
		return MaxNotifyDurationSec
	}
	return sec
}

// DesktopPrefs is persisted locally as <desktopDir>/desktop.json (never stored on server).
type DesktopPrefs struct {
	Version                int    `json:"version"`
	Mode                   string `json:"mode"` // "local" | "remote"
	RemoteURL              string `json:"remoteUrl"`
	RemoteToken            string `json:"-"`
	EncRemoteToken         string `json:"encRemoteToken,omitempty"`
	StartHidden            bool   `json:"startHidden"`
	AutoStart              bool   `json:"autoStart"`
	NotifyMode             string `json:"notifyMode"`             // "custom" | "native" | "off"
	NotifyTrigger          string `json:"notifyTrigger"`          // "when_no_otp_input" | "always"
	NotifyDurationSec      int    `json:"notifyDurationSec"`      // 3..60s or 0 (manual close, still closes on expiry)
	NotifySound            bool   `json:"notifySound"`            // play desktop notification chime
	NotifyHideCodeInNative bool   `json:"notifyHideCodeInNative"` // privacy shield for Windows Action Center
}

// DefaultDesktopPrefs returns the canonical safe defaults for fresh and upgraded configs.
func DefaultDesktopPrefs() DesktopPrefs {
	return DesktopPrefs{
		Version:                1,
		Mode:                   "local",
		NotifyMode:             NotifyModeCustom,
		NotifyTrigger:          NotifyTriggerWhenNoOTPInput,
		NotifyDurationSec:      DefaultNotifyDurationSec,
		NotifySound:            true,
		NotifyHideCodeInNative: true,
	}
}

// PublicDesktopPrefs is the safe desktop API view (never exposes raw remoteToken).
type PublicDesktopPrefs struct {
	Mode                   string `json:"mode"`
	RemoteURL              string `json:"remoteUrl"`
	HasRemoteToken         bool   `json:"hasRemoteToken"`
	StartHidden            bool   `json:"startHidden"`
	AutoStart              bool   `json:"autoStart"`
	NotifyMode             string `json:"notifyMode"`
	NotifyTrigger          string `json:"notifyTrigger"`
	NotifyDurationSec      int    `json:"notifyDurationSec"`
	NotifySound            bool   `json:"notifySound"`
	NotifyHideCodeInNative bool   `json:"notifyHideCodeInNative"`
}

func (p DesktopPrefs) Public() PublicDesktopPrefs {
	return PublicDesktopPrefs{
		Mode:                   p.Mode,
		RemoteURL:              p.RemoteURL,
		HasRemoteToken:         p.RemoteToken != "",
		StartHidden:            p.StartHidden,
		AutoStart:              p.AutoStart,
		NotifyMode:             NormalizeNotifyMode(p.NotifyMode),
		NotifyTrigger:          NormalizeNotifyTrigger(p.NotifyTrigger),
		NotifyDurationSec:      NormalizeNotifyDurationSec(p.NotifyDurationSec),
		NotifySound:            p.NotifySound,
		NotifyHideCodeInNative: p.NotifyHideCodeInNative,
	}
}

// DefaultDataDir returns the OS-standard per-user data directory.
func DefaultDataDir() string {
	if env := strings.TrimSpace(os.Getenv("FY1OTP_DATA_DIR")); env != "" {
		return env
	}
	if cfgDir, err := os.UserConfigDir(); err == nil && cfgDir != "" {
		return filepath.Join(cfgDir, "Fy1OTP")
	}
	home, _ := os.UserHomeDir()
	if runtime.GOOS == "windows" {
		return filepath.Join(home, "AppData", "Roaming", "Fy1OTP")
	}
	return filepath.Join(home, ".config", "fy1otp")
}

// Store manages atomic encrypted persistence of ServerConfig.
type Store struct {
	mu      sync.RWMutex
	path    string
	sealer  *crypto.Sealer
	current ServerConfig
}

// OpenStore loads or initializes server.json inside dataDir.
// Fails closed if an existing encrypted config cannot be decrypted.
func OpenStore(dataDir string) (*Store, error) {
	sealer, err := crypto.LoadOrCreateSealer(dataDir)
	if err != nil {
		return nil, err
	}
	path := filepath.Join(dataDir, "server.json")
	st := &Store{
		path:   path,
		sealer: sealer,
		current: ServerConfig{
			Version:       1,
			ListenAddr:    DefaultListenAddr,
			LANEnabled:    false,
			AllowedHosts:  []string{},
			OTPTTLSeconds: otp.DefaultTTLSeconds,
			Accounts:      []EmailAccount{},
			PairedDevices: []PairedDevice{},
		},
	}

	raw, err := os.ReadFile(path)
	if err != nil {
		if errors.Is(err, os.ErrNotExist) {
			return st, nil
		}
		return nil, fmt.Errorf("read server config: %w", err)
	}

	var cfg ServerConfig
	if err := json.Unmarshal(raw, &cfg); err != nil {
		return nil, fmt.Errorf("parse server config (refusing to overwrite): %w", err)
	}
	if err := st.decryptConfig(&cfg); err != nil {
		return nil, fmt.Errorf("decrypt server config (refusing to overwrite; check FY1OTP_MASTER_KEY or master.key): %w", err)
	}
	normalizeServerConfig(&cfg)
	st.current = cfg
	return st, nil
}

func normalizeServerConfig(cfg *ServerConfig) {
	if cfg.Version == 0 {
		cfg.Version = 1
	}
	if strings.TrimSpace(cfg.ListenAddr) == "" {
		if cfg.LANEnabled {
			cfg.ListenAddr = LANListenAddr
		} else {
			cfg.ListenAddr = DefaultListenAddr
		}
	}
	if cfg.OTPTTLSeconds < otp.MinTTLSeconds || cfg.OTPTTLSeconds > otp.MaxTTLSeconds {
		cfg.OTPTTLSeconds = otp.DefaultTTLSeconds
	}
	if cfg.AllowedHosts == nil {
		cfg.AllowedHosts = []string{}
	}
	if cfg.Accounts == nil {
		cfg.Accounts = []EmailAccount{}
	}
	if cfg.PairedDevices == nil {
		cfg.PairedDevices = []PairedDevice{}
	}
	for i := range cfg.Accounts {
		if cfg.Accounts[i].Mailbox == "" {
			cfg.Accounts[i].Mailbox = "INBOX"
		}
		if cfg.Accounts[i].IMAPPort == 0 {
			cfg.Accounts[i].IMAPPort = 993
		}
		if cfg.Accounts[i].AuthType == "" {
			cfg.Accounts[i].AuthType = AuthPassword
		}
		if cfg.Accounts[i].Version == 0 {
			cfg.Accounts[i].Version = 1
		}
		if cfg.Accounts[i].CreatedAt == 0 {
			// Assign deterministic low monotonic baseline for legacy accounts so creation order
			// stays stable even after the user later reorders accounts via drag-and-drop.
			cfg.Accounts[i].CreatedAt = int64(i + 1)
		}
		cfg.Accounts[i].MarkReadMode = NormalizeMarkReadMode(cfg.Accounts[i].MarkReadMode)
	}
}

func (s *Store) decryptConfig(cfg *ServerConfig) error {
	var err error
	if cfg.EncSharedSecret != "" {
		cfg.SharedSecret, err = s.sealer.Open(cfg.EncSharedSecret)
		if err != nil {
			return fmt.Errorf("sharedSecret: %w", err)
		}
	}
	for i := range cfg.Accounts {
		a := &cfg.Accounts[i]
		if a.EncPassword != "" {
			a.Password, err = s.sealer.Open(a.EncPassword)
			if err != nil {
				return fmt.Errorf("account %s password: %w", a.ID, err)
			}
		}
		if a.EncOAuthClientSecret != "" {
			a.OAuthClientSecret, err = s.sealer.Open(a.EncOAuthClientSecret)
			if err != nil {
				return fmt.Errorf("account %s oauthClientSecret: %w", a.ID, err)
			}
		}
		if a.EncAccessToken != "" {
			a.AccessToken, err = s.sealer.Open(a.EncAccessToken)
			if err != nil {
				return fmt.Errorf("account %s accessToken: %w", a.ID, err)
			}
		}
		if a.EncRefreshToken != "" {
			a.RefreshToken, err = s.sealer.Open(a.EncRefreshToken)
			if err != nil {
				return fmt.Errorf("account %s refreshToken: %w", a.ID, err)
			}
		}
	}
	return nil
}

func (s *Store) encryptConfigCopy(cfg ServerConfig) (ServerConfig, error) {
	cp := cloneServerConfig(cfg)
	var err error
	cp.EncSharedSecret, err = s.sealer.Seal(cp.SharedSecret)
	if err != nil {
		return ServerConfig{}, err
	}
	for i := range cp.Accounts {
		a := &cp.Accounts[i]
		a.EncPassword, err = s.sealer.Seal(a.Password)
		if err != nil {
			return ServerConfig{}, err
		}
		a.EncOAuthClientSecret, err = s.sealer.Seal(a.OAuthClientSecret)
		if err != nil {
			return ServerConfig{}, err
		}
		a.EncAccessToken, err = s.sealer.Seal(a.AccessToken)
		if err != nil {
			return ServerConfig{}, err
		}
		a.EncRefreshToken, err = s.sealer.Seal(a.RefreshToken)
		if err != nil {
			return ServerConfig{}, err
		}
	}
	return cp, nil
}

// Get returns a deep copy of the current ServerConfig.
func (s *Store) Get() ServerConfig {
	s.mu.RLock()
	defer s.mu.RUnlock()
	return cloneServerConfig(s.current)
}

// Update atomically mutates ServerConfig via fn and persists it with backup + atomic rename.
func (s *Store) Update(fn func(cfg *ServerConfig) error) (ServerConfig, error) {
	s.mu.Lock()
	defer s.mu.Unlock()

	draft := cloneServerConfig(s.current)
	if err := fn(&draft); err != nil {
		return ServerConfig{}, err
	}
	normalizeServerConfig(&draft)

	encrypted, err := s.encryptConfigCopy(draft)
	if err != nil {
		return ServerConfig{}, err
	}
	data, err := json.MarshalIndent(encrypted, "", "  ")
	if err != nil {
		return ServerConfig{}, err
	}
	if err := writeAtomicWithBackup(s.path, data, 0o600); err != nil {
		return ServerConfig{}, err
	}
	s.current = draft
	return cloneServerConfig(s.current), nil
}

// UpdateAccountTokens commits refreshed/new OAuth tokens ONLY if the account still exists
// and its version matches expectedVersion (when expectedVersion > 0).
// If bumpVersion is true (e.g. fresh interactive OAuth grant), increments Version atomically in the same save.
// Preserves existing RefreshToken if newRefresh is empty (RFC 6749 §6).
func (s *Store) UpdateAccountTokens(accountID string, expectedVersion uint64, newAccess, newRefresh string, expiry int64, bumpVersion bool) (bool, error) {
	committed := false
	_, err := s.Update(func(cfg *ServerConfig) error {
		for i := range cfg.Accounts {
			if cfg.Accounts[i].ID == accountID {
				if expectedVersion > 0 && cfg.Accounts[i].Version != expectedVersion {
					return nil // stale worker or stale OAuth flow; refuse to overwrite
				}
				cfg.Accounts[i].AccessToken = newAccess
				if newRefresh != "" {
					cfg.Accounts[i].RefreshToken = newRefresh
				}
				cfg.Accounts[i].TokenExpiry = expiry
				if bumpVersion {
					cfg.Accounts[i].Enabled = true
					cfg.Accounts[i].Version++
				}
				committed = true
				return nil
			}
		}
		return nil
	})
	return committed, err
}

// DesktopPrefsStore persists desktop-only preferences in desktop.json.
type DesktopPrefsStore struct {
	mu      sync.RWMutex
	path    string
	sealer  *crypto.Sealer
	current DesktopPrefs
}

func OpenDesktopPrefsStore(dataDir string) (*DesktopPrefsStore, error) {
	sealer, err := crypto.LoadOrCreateSealer(dataDir)
	if err != nil {
		return nil, err
	}
	path := filepath.Join(dataDir, "desktop.json")
	st := &DesktopPrefsStore{
		path:    path,
		sealer:  sealer,
		current: DefaultDesktopPrefs(),
	}
	raw, err := os.ReadFile(path)
	if err != nil {
		if errors.Is(err, os.ErrNotExist) {
			return st, nil
		}
		return nil, err
	}
	// Pre-populate defaults BEFORE json.Unmarshal so legacy desktop.json files inherit safe privacy/sound defaults,
	// while explicit false or 0 values present in JSON are preserved intact.
	p := DefaultDesktopPrefs()
	if err := json.Unmarshal(raw, &p); err != nil {
		return nil, fmt.Errorf("parse desktop prefs: %w", err)
	}
	if p.EncRemoteToken != "" {
		p.RemoteToken, err = sealer.Open(p.EncRemoteToken)
		if err != nil {
			return nil, fmt.Errorf("decrypt desktop remoteToken: %w", err)
		}
	}
	if p.Mode != "local" && p.Mode != "remote" {
		p.Mode = "local"
	}
	p.NotifyMode = NormalizeNotifyMode(p.NotifyMode)
	p.NotifyTrigger = NormalizeNotifyTrigger(p.NotifyTrigger)
	p.NotifyDurationSec = NormalizeNotifyDurationSec(p.NotifyDurationSec)
	st.current = p
	return st, nil
}

func (d *DesktopPrefsStore) Get() DesktopPrefs {
	d.mu.RLock()
	defer d.mu.RUnlock()
	return d.current
}

func (d *DesktopPrefsStore) Update(fn func(p *DesktopPrefs) error) (DesktopPrefs, error) {
	d.mu.Lock()
	defer d.mu.Unlock()

	draft := d.current
	if err := fn(&draft); err != nil {
		return DesktopPrefs{}, err
	}
	if draft.Mode != "local" && draft.Mode != "remote" {
		return DesktopPrefs{}, errors.New("desktop mode must be 'local' or 'remote'")
	}
	draft.NotifyMode = NormalizeNotifyMode(draft.NotifyMode)
	draft.NotifyTrigger = NormalizeNotifyTrigger(draft.NotifyTrigger)
	draft.NotifyDurationSec = NormalizeNotifyDurationSec(draft.NotifyDurationSec)
	var err error
	draft.EncRemoteToken, err = d.sealer.Seal(draft.RemoteToken)
	if err != nil {
		return DesktopPrefs{}, err
	}
	data, err := json.MarshalIndent(draft, "", "  ")
	if err != nil {
		return DesktopPrefs{}, err
	}
	if err := writeAtomicWithBackup(d.path, data, 0o600); err != nil {
		return DesktopPrefs{}, err
	}
	d.current = draft
	return d.current, nil
}

// NewAccountID generates a random stable account identifier.
func NewAccountID() string {
	var b [8]byte
	_, _ = rand.Read(b[:])
	return "acc_" + hex.EncodeToString(b[:])
}

func cloneServerConfig(cfg ServerConfig) ServerConfig {
	cp := cfg
	cp.AllowedHosts = append([]string(nil), cfg.AllowedHosts...)
	cp.Accounts = append([]EmailAccount(nil), cfg.Accounts...)
	cp.PairedDevices = append([]PairedDevice(nil), cfg.PairedDevices...)
	return cp
}

func writeAtomicWithBackup(path string, data []byte, perm os.FileMode) error {
	dir := filepath.Dir(path)
	if err := os.MkdirAll(dir, 0o700); err != nil {
		return err
	}
	tmp, err := os.CreateTemp(dir, ".cfg-*.tmp")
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
	_ = tmp.Chmod(perm)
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
	// Best-effort backup of previous good file before replacement.
	if old, err := os.ReadFile(path); err == nil && len(old) > 0 {
		_ = os.WriteFile(path+".bak", old, perm)
	}
	if err := os.Rename(tmpPath, path); err != nil {
		return err
	}
	cleanup = false
	return nil
}
