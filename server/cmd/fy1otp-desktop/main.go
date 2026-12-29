package main

import (
	"context"
	"flag"
	"fmt"
	"log"
	"os"
	"runtime"
	"strings"
	"sync"
	"time"

	"github.com/wailsapp/wails/v3/pkg/application"
	"github.com/wailsapp/wails/v3/pkg/events"

	"github.com/fy1ng/fy1otp/internal/api"
	"github.com/fy1ng/fy1otp/internal/config"
	"github.com/fy1ng/fy1otp/internal/desktop"
	"github.com/fy1ng/fy1otp/internal/otp"
	"github.com/fy1ng/fy1otp/internal/webui"
)

func main() {
	var (
		flagDataDir         = flag.String("data-dir", "", "Directory for config files (default: OS config dir)")
		flagStartHidden     = flag.Bool("start-hidden", false, "Start minimized in system tray without opening main window")
		flagWindowTitle     = flag.String("window-title", "", "Optional custom window title (for dev/test instances)")
		flagVersion         = flag.Bool("version", false, "Print version and exit")
		flagEnsureFirewall  = flag.Bool("ensure-firewall", false, "Register Fy1OTP private-subnet LAN firewall rules and exit")
		flagFirewallTCPPort = flag.Int("firewall-tcp-port", config.DefaultPort, "Bound TCP port for Fy1OTP LAN firewall rule")
	)
	flag.Parse()

	if *flagVersion {
		fmt.Printf("fy1otp-desktop %s\n", api.AppVersion)
		return
	}
	if *flagEnsureFirewall {
		if err := desktop.ApplyManagedFirewallRulesInElevatedProcess(*flagFirewallTCPPort); err != nil {
			log.Printf("ensure firewall failed: %v", err)
			os.Exit(1)
		}
		return
	}

	dataDir := strings.TrimSpace(*flagDataDir)
	if dataDir == "" {
		dataDir = config.DefaultDataDir()
	}

	winTitle := strings.TrimSpace(*flagWindowTitle)
	if winTitle == "" {
		if envTitle := strings.TrimSpace(os.Getenv("FY1OTP_WINDOW_TITLE")); envTitle != "" {
			winTitle = envTitle
		} else {
			winTitle = "Fy1OTP"
		}
	}

	var (
		app        *application.App
		winMu      sync.Mutex
		mainWindow *application.WebviewWindow
		trayMu     sync.Mutex
		tray       *application.SystemTray
		tipTimer   *time.Timer
	)

	setTrayTooltip := func(text string) {
		trayMu.Lock()
		t := tray
		trayMu.Unlock()
		if t != nil {
			t.SetTooltip(text)
		}
	}

	startHidden := *flagStartHidden
	if !startHidden {
		if prefsStore, pErr := config.OpenDesktopPrefsStore(dataDir); pErr == nil {
			startHidden = prefsStore.Get().StartHidden
		}
	}

	ctrl, err := desktop.NewControllerWithOptions(dataDir, webui.DistFS(), func(entry otp.Entry) {
		issuer := entry.Issuer
		if issuer == "" {
			issuer = "新验证码"
		}
		setTrayTooltip(fmt.Sprintf("Fy1OTP · 最新: %s %s", issuer, entry.Code))
		// Reset tray tooltip automatically when this OTP expires so stale codes never linger.
		rem := time.Until(entry.ExpiresAt)
		if rem > 0 {
			trayMu.Lock()
			if tipTimer != nil {
				tipTimer.Stop()
			}
			tipTimer = time.AfterFunc(rem, func() {
				setTrayTooltip("Fy1OTP · 实时验证码中转")
			})
			trayMu.Unlock()
		}
	}, desktop.ControllerOptions{
		AutoPromptFirewallOnStartup: !startHidden,
	})
	if err != nil {
		log.Fatalf("initialize Fy1OTP desktop controller: %v", err)
	}
	defer func() {
		trayMu.Lock()
		if tipTimer != nil {
			tipTimer.Stop()
		}
		trayMu.Unlock()
		ctrl.Close()
	}()

	ensureWindow := func() {
		winMu.Lock()
		defer winMu.Unlock()
		if mainWindow != nil {
			mainWindow.Show()
			mainWindow.Focus()
			return
		}
		w := app.Window.NewWithOptions(application.WebviewWindowOptions{
			Name:             "main",
			Title:            winTitle,
			Width:            1040,
			Height:           700,
			MinWidth:         780,
			MinHeight:        540,
			Frameless:        true,
			BackgroundColour: application.NewRGB(243, 245, 248),
			Windows: application.WindowsWindow{
				Theme:                             application.Light,
				DisableFramelessWindowDecorations: false,
				NonClientRegionSupport:            true,
				WebView2CompositionHosting:        true,
			},
			URL: ctrl.BridgeURL(),
		})
		pushMaxState := func(maximized bool) {
			w.ExecJS(fmt.Sprintf("window.dispatchEvent(new CustomEvent('fy1otp:window-state',{detail:{maximized:%t}}));", maximized))
		}
		w.OnWindowEvent(events.Common.WindowMaximise, func(e *application.WindowEvent) {
			pushMaxState(true)
		})
		w.OnWindowEvent(events.Common.WindowUnMaximise, func(e *application.WindowEvent) {
			pushMaxState(false)
		})
		w.OnWindowEvent(events.Common.WindowRestore, func(e *application.WindowEvent) {
			pushMaxState(w.IsMaximised())
		})
		// Allow destroying window on close to release WebView memory while staying resident in tray.
		w.RegisterHook(events.Common.WindowClosing, func(e *application.WindowEvent) {
			winMu.Lock()
			if mainWindow == w {
				mainWindow = nil
			}
			winMu.Unlock()
		})
		mainWindow = w
		w.Show()
		w.Focus()
	}

	// Only enforce single-instance lock for standard user sessions (skip if custom test data-dir is used).
	var singleInstance *application.SingleInstanceOptions
	if *flagDataDir == "" {
		singleInstance = &application.SingleInstanceOptions{
			UniqueID: "io.github.fy1ng.fy1otp.desktop",
			OnSecondInstanceLaunch: func(data application.SecondInstanceData) {
				ensureWindow()
			},
		}
	}

	app = application.New(application.Options{
		Name:           "Fy1OTP",
		Description:    "Real-time SMS & Email OTP collector and relay",
		Icon:           desktop.AppIconPNG(),
		SingleInstance: singleInstance,
		Windows: application.WindowsOptions{
			DisableQuitOnLastWindowClosed: true,
		},
		Linux: application.LinuxOptions{
			DisableQuitOnLastWindowClosed: true,
			ApplicationID:                 "io.github.fy1ng.fy1otp",
		},
		Mac: application.MacOptions{
			ApplicationShouldTerminateAfterLastWindowClosed: false,
		},
		OnShutdown: func() {
			ctrl.Close()
		},
	})
	ctrl.SetOpenURLHandler(app.Browser.OpenURL)
	ctrl.SetWindowControls(desktop.WindowControls{
		Title: winTitle,
		Minimize: func() {
			winMu.Lock()
			w := mainWindow
			winMu.Unlock()
			if w != nil {
				w.Minimise()
			}
		},
		ToggleMaximize: func() bool {
			winMu.Lock()
			w := mainWindow
			winMu.Unlock()
			if w == nil {
				return false
			}
			if w.IsMaximised() {
				w.UnMaximise()
				return false
			}
			w.Maximise()
			return true
		},
		IsMaximized: func() bool {
			winMu.Lock()
			w := mainWindow
			winMu.Unlock()
			if w == nil {
				return false
			}
			return w.IsMaximised()
		},
		Close: func() {
			winMu.Lock()
			w := mainWindow
			winMu.Unlock()
			if w != nil {
				w.Close()
			}
		},
	})

	t := app.SystemTray.New()
	trayMu.Lock()
	tray = t
	trayMu.Unlock()
	if runtime.GOOS == "darwin" {
		t.SetTemplateIcon(desktop.TrayTemplateIconPNG())
	} else {
		t.SetIcon(desktop.TrayIconPNG())
	}
	t.SetTooltip("Fy1OTP · 实时验证码中转")

	menu := app.NewMenu()
	menu.Add("打开 Fy1OTP 面板").OnClick(func(ctx *application.Context) {
		ensureWindow()
	})
	menu.Add("复制最新验证码").OnClick(func(ctx *application.Context) {
		cctx, cancel := context.WithTimeout(context.Background(), 4*time.Second)
		defer cancel()
		entry, ok, err := ctrl.LatestOTP(cctx)
		if err != nil || !ok {
			setTrayTooltip("Fy1OTP · 当前无有效验证码")
			return
		}
		app.Clipboard.SetText(entry.Code)
		setTrayTooltip(fmt.Sprintf("Fy1OTP · 已复制 %s (%s)", entry.Code, entry.Issuer))
	})
	menu.AddSeparator()
	menu.Add("彻底退出 Fy1OTP").OnClick(func(ctx *application.Context) {
		ctrl.Close()
		app.Quit()
	})

	t.SetMenu(menu)
	t.OnClick(func() {
		ensureWindow()
	})

	app.Event.OnApplicationEvent(events.Mac.ApplicationShouldHandleReopen, func(event *application.ApplicationEvent) {
		ensureWindow()
	})

	if !startHidden {
		ensureWindow()
	}

	if err := app.Run(); err != nil {
		log.Fatalf("Fy1OTP desktop error: %v", err)
	}
}
