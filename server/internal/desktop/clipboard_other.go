//go:build !windows && !(darwin && cgo)

package desktop

// CopySecretText signals that this OS lacks an OS-native privacy-marked clipboard implementation.
func CopySecretText(_ string) error {
	return ErrNativePrivacyClipboardUnsupported
}
