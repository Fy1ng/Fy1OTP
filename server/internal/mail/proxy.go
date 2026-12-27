package mail

import (
	"bufio"
	"context"
	"crypto/tls"
	"encoding/base64"
	"fmt"
	"net"
	"net/http"
	"net/url"
	"strconv"
	"strings"
	"time"

	"github.com/emersion/go-imap/v2/imapclient"
	"golang.org/x/net/proxy"
)

// DialIMAP connects to an IMAP server with optional HTTP CONNECT or SOCKS5 proxy,
// wrapping TLS before constructing the go-imap v2 client.
func DialIMAP(ctx context.Context, host string, port int, useTLS bool, proxyURL string, opts *imapclient.Options) (*imapclient.Client, net.Conn, error) {
	addr := net.JoinHostPort(host, strconv.Itoa(port))
	rawConn, err := dialThroughProxy(ctx, addr, proxyURL)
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

func dialThroughProxy(ctx context.Context, targetAddr, rawProxy string) (net.Conn, error) {
	baseDialer := &net.Dialer{
		Timeout:   20 * time.Second,
		KeepAlive: 30 * time.Second,
	}
	rawProxy = strings.TrimSpace(rawProxy)
	if rawProxy == "" {
		return baseDialer.DialContext(ctx, "tcp", targetAddr)
	}

	u, err := url.Parse(rawProxy)
	if err != nil {
		return nil, fmt.Errorf("invalid proxy URL: %w", err)
	}

	switch strings.ToLower(u.Scheme) {
	case "socks5", "socks5h":
		var auth *proxy.Auth
		if u.User != nil {
			pw, _ := u.User.Password()
			auth = &proxy.Auth{User: u.User.Username(), Password: pw}
		}
		d, err := proxy.SOCKS5("tcp", u.Host, auth, baseDialer)
		if err != nil {
			return nil, fmt.Errorf("create SOCKS5 dialer: %w", err)
		}
		if cd, ok := d.(proxy.ContextDialer); ok {
			return cd.DialContext(ctx, "tcp", targetAddr)
		}
		return d.Dial("tcp", targetAddr)

	case "http", "https":
		pConn, err := baseDialer.DialContext(ctx, "tcp", u.Host)
		if err != nil {
			return nil, fmt.Errorf("connect HTTP proxy %s: %w", u.Host, err)
		}
		if u.Scheme == "https" {
			tConn := tls.Client(pConn, &tls.Config{ServerName: u.Hostname(), MinVersion: tls.VersionTLS12})
			if err := tConn.HandshakeContext(ctx); err != nil {
				_ = pConn.Close()
				return nil, fmt.Errorf("TLS handshake with proxy %s: %w", u.Host, err)
			}
			pConn = tConn
		}
		req := &http.Request{
			Method: http.MethodConnect,
			URL:    &url.URL{Opaque: targetAddr},
			Host:   targetAddr,
			Header: make(http.Header),
		}
		if u.User != nil {
			pw, _ := u.User.Password()
			cred := base64.StdEncoding.EncodeToString([]byte(u.User.Username() + ":" + pw))
			req.Header.Set("Proxy-Authorization", "Basic "+cred)
		}
		if dl, ok := ctx.Deadline(); ok {
			_ = pConn.SetDeadline(dl)
		} else {
			_ = pConn.SetDeadline(time.Now().Add(20 * time.Second))
		}
		if err := req.Write(pConn); err != nil {
			_ = pConn.Close()
			return nil, fmt.Errorf("write proxy CONNECT: %w", err)
		}
		br := bufio.NewReader(pConn)
		resp, err := http.ReadResponse(br, req)
		if err != nil {
			_ = pConn.Close()
			return nil, fmt.Errorf("read proxy CONNECT response: %w", err)
		}
		_ = resp.Body.Close()
		_ = pConn.SetDeadline(time.Time{})
		if resp.StatusCode != http.StatusOK {
			_ = pConn.Close()
			return nil, fmt.Errorf("proxy CONNECT rejected with status %s", resp.Status)
		}
		return pConn, nil

	default:
		return nil, fmt.Errorf("unsupported proxy scheme %q (use http:// or socks5://)", u.Scheme)
	}
}
