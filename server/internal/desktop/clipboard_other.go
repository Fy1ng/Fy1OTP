//go:build !windows

package desktop

import "errors"

// CopySecretText is implemented natively on Windows; non-Windows falls back to Wails clipboard in caller.
func CopySecretText(text string) error {
	return errors.New("native privacy clipboard unsupported on this OS")
}
