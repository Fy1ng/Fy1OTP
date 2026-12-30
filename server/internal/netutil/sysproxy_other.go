//go:build !windows && !darwin && !linux

package netutil

func detectOSSystemProxy(_ string) string {
	return ""
}
