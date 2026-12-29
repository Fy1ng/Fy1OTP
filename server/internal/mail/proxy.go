package mail

import (
	"context"
	"crypto/tls"
	"fmt"
	"net"
	"strconv"
	"time"

	"github.com/emersion/go-imap/v2/imapclient"

	"github.com/fy1ng/fy1otp/internal/netutil"
)

// DialIMAP connects to an IMAP server using unified proxy policy:
//   - Explicit proxyURL (account or global): strictly uses that proxy with zero direct fallback.
//   - Empty proxyURL + useTLS=true: adapts to live OS system proxy with pre-TLS TCP/CONNECT fallback.
//   - Empty proxyURL + useTLS=false: strictly dials direct (never exposes cleartext auth to auto-detected proxy).
func DialIMAP(ctx context.Context, host string, port int, useTLS bool, proxyURL string, opts *imapclient.Options) (*imapclient.Client, net.Conn, error) {
	addr := net.JoinHostPort(host, strconv.Itoa(port))
	rawConn, err := netutil.DialUpstreamTCP(ctx, addr, proxyURL, useTLS)
	if err != nil {
		return nil, nil, err
	}

	if tcpConn, ok := rawConn.(*net.TCPConn); ok {
		_ = tcpConn.SetKeepAlive(true)
		_ = tcpConn.SetKeepAlivePeriod(30 * time.Second)
	}

	conn := rawConn
	if useTLS {
		tlsCfg := &tls.Config{
			ServerName: host,
			MinVersion: tls.VersionTLS12,
		}
		if opts != nil && opts.TLSConfig != nil {
			tlsCfg = opts.TLSConfig.Clone()
			if tlsCfg.ServerName == "" {
				tlsCfg.ServerName = host
			}
		}
		tlsConn := tls.Client(rawConn, tlsCfg)
		if err := tlsConn.HandshakeContext(ctx); err != nil {
			_ = rawConn.Close()
			return nil, nil, fmt.Errorf("TLS handshake with %s failed: %w", addr, err)
		}
		conn = tlsConn
	}

	client := imapclient.New(conn, opts)
	return client, conn, nil
}
