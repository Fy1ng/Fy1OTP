//go:build linux

package netutil

import (
	"context"
	"os/exec"
	"time"
)

var linuxProxyCache = newCachedOSProxyReader(5 * time.Second)

func detectOSSystemProxy(host string) string {
	snap := linuxProxyCache.Get(readLinuxGnomeProxy)
	return resolveOSProxyForHost(snap, host)
}

func readLinuxGnomeProxy() osProxySnapshot {
	gsettingsPath, err := exec.LookPath("gsettings")
	if err != nil {
		return osProxySnapshot{}
	}
	ctx, cancel := context.WithTimeout(context.Background(), 500*time.Millisecond)
	defer cancel()
	out, err := exec.CommandContext(ctx, gsettingsPath, "list-recursively", "org.gnome.system.proxy").Output()
	if err != nil {
		return osProxySnapshot{}
	}
	return parseGnomeListRecursively(string(out))
}
