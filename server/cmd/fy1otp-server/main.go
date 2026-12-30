package main

import (
	"context"
	"flag"
	"fmt"
	"log"
	"net"
	"net/http"
	"os"
	"os/signal"
	"strings"
	"syscall"
	"time"

	"github.com/fy1ng/fy1otp/internal/api"
	"github.com/fy1ng/fy1otp/internal/config"
	"github.com/fy1ng/fy1otp/internal/webui"
)

func main() {
	var (
		flagDataDir      = flag.String("data-dir", "", "Directory for server.json and master.key (default: OS config dir)")
		flagListen       = flag.String("listen", "", "Override listen address (e.g. 0.0.0.0:18492 or 127.0.0.1:18492)")
		flagLAN          = flag.Bool("lan", false, "Listen on 0.0.0.0:18492 for LAN devices if -listen is not set")
		flagAllowedHosts = flag.String("allowed-hosts", "", "Comma-separated extra trusted hostnames or IPs (fallback: FY1OTP_ALLOWED_HOSTS)")
		flagWebUI        = flag.Bool("web-ui", true, "Serve embedded Web management UI")
		flagVersion      = flag.Bool("version", false, "Print version and exit")
	)
	flag.Parse()

	if *flagVersion {
		fmt.Printf("fy1otp-server %s\n", api.AppVersion)
		return
	}

	dataDir := strings.TrimSpace(*flagDataDir)
	if dataDir == "" {
		dataDir = config.DefaultDataDir()
	}

	cfgStore, err := config.OpenStore(dataDir)
	if err != nil {
		log.Fatalf("failed to load server config from %s: %v", dataDir, err)
	}

	cfg := cfgStore.Get()
	listenAddr := cfg.ListenAddr
	if strings.TrimSpace(*flagListen) != "" {
		listenAddr = strings.TrimSpace(*flagListen)
	} else if *flagLAN {
		listenAddr = config.LANListenAddr
	}
	if listenAddr == "" {
		listenAddr = config.DefaultListenAddr
	}

	ln, err := net.Listen("tcp", listenAddr)
	if err != nil {
		log.Fatalf("failed to bind http listener on %s: %v", listenAddr, err)
	}

	rawAllowedHosts := strings.TrimSpace(*flagAllowedHosts)
	if rawAllowedHosts == "" {
		rawAllowedHosts = strings.TrimSpace(os.Getenv("FY1OTP_ALLOWED_HOSTS"))
	}
	var extraAllowedHosts []string
	for _, part := range strings.Split(rawAllowedHosts, ",") {
		if h := strings.TrimSpace(part); h != "" {
			extraAllowedHosts = append(extraAllowedHosts, h)
		}
	}

	coreSrv := api.NewServer(cfgStore, api.Options{
		DataDir:             dataDir,
		EffectiveListenAddr: ln.Addr().String(),
		ExtraAllowedHosts:   extraAllowedHosts,
		EnableWebUI:         *flagWebUI,
		WebFS:               webui.DistFS(),
	})
	coreSrv.StartWorkers()
	coreSrv.StartLANDiscovery(ln.Addr())

	httpSrv := &http.Server{
		Handler:           coreSrv.Handler(),
		ReadHeaderTimeout: 10 * time.Second,
	}

	errCh := make(chan error, 1)
	go func() {
		log.Printf("Fy1OTP headless server v%s listening on http://%s (web-ui=%v, data-dir=%s)", api.AppVersion, ln.Addr().String(), *flagWebUI, dataDir)
		if err := httpSrv.Serve(ln); err != nil && err != http.ErrServerClosed {
			errCh <- err
		}
		close(errCh)
	}()

	sigCh := make(chan os.Signal, 1)
	signal.Notify(sigCh, syscall.SIGINT, syscall.SIGTERM)

	select {
	case err := <-errCh:
		if err != nil {
			coreSrv.Close()
			log.Fatalf("server error: %v", err)
		}
	case sig := <-sigCh:
		log.Printf("received signal %s, shutting down cleanly...", sig)
		// Close WebSocket hub & mail workers BEFORE HTTP shutdown so upgraded sockets don't block shutdown.
		coreSrv.Close()
		ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
		defer cancel()
		_ = httpSrv.Shutdown(ctx)
	}
}
