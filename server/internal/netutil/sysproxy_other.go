//go:build !windows

package netutil

func detectOSSystemProxy(_ string) string {
	return ""
}
