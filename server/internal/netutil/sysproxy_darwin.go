//go:build darwin

package netutil

import (
	"context"
	"os/exec"
	"time"
)

var darwinProxyCache = newCachedOSProxyReader(5 * time.Second)

func detectOSSystemProxy(host string) string {
	snap := darwinProxyCache.Get(readDarwinScutilProxy)
	return resolveOSProxyForHost(snap, host)
}

func readDarwinScutilProxy() osProxySnapshot {
	ctx, cancel := context.WithTimeout(context.Background(), 500*time.Millisecond)
	defer cancel()
	out, err := exec.CommandContext(ctx, "/usr/sbin/scutil", "--proxy").Output()
	if err != nil {
		return osProxySnapshot{}
	}
	return parseScutilProxyOutput(string(out))
}
