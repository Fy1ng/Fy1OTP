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
	"github.com/wailsapp/wails/v3/pkg/services/notifications"

	"github.com/fy1ng/fy1otp/internal/api"
	"github.com/fy1ng/fy1otp/internal/config"
	"github.com/fy1ng/fy1otp/internal/desktop"
	"github.com/fy1ng/fy1otp/internal/webui"
)

func main() {
	filteredArgs, isPureCOMColdLaunch := filterCOMActivationArgs(os.Args)
	if isPureCOMColdLaunch {
		// Launched by Windows COM solely because the user clicked a stale Action Center toast after Fy1OTP exited.
		// Because OTPs are strictly zero-disk-persistence, no live OTP exists in RAM; exit cleanly without crashing or popping UI.
		return
	}
	os.Args = filteredArgs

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
		mainWinID  uint64
		mainFocus  bool
		trayMu     sync.Mutex
		tray       *application.SystemTray
		notifyMgr  *notifyManager
	)

	setTrayTooltip := func(text string) {
		trayMu.Lock()
		t := tray
		trayMu.Unlock()
		if t != nil {
			t.SetTooltip(text)
		}
	}

	getMainHWND := func() uintptr {
		winMu.Lock()
		w := mainWindow
		winMu.Unlock()
		if w == nil {
			return 0
		}
		return uintptr(w.NativeWindow())
	}

	isMainWindowFocused := func() bool {
		winMu.Lock()
		focused := mainWindow != nil && mainFocus
		winMu.Unlock()
		return focused
	}

	startHidden := *flagStartHidden
	if !startHidden {
		if prefsStore, pErr := config.OpenDesktopPrefsStore(dataDir); pErr == nil {
			startHidden = prefsStore.Get().StartHidden
		}
	}

	ctrl, err := desktop.NewControllerWithOptions(dataDir, webui.DistFS(), nil, desktop.ControllerOptions{
		AutoPromptFirewallOnStartup: !startHidden,
	})
	if err != nil {
		log.Fatalf("initialize Fy1OTP desktop controller: %v", err)
	}
	defer func() {
		if notifyMgr != nil {
			notifyMgr.Close()
		}
		ctrl.Close()
	}()

	ensureWindow := func() {
		winMu.Lock()
		if existing := mainWindow; existing != nil {
			winMu.Unlock()
			existing.Show()
			existing.Focus()
			return
		}
		winMu.Unlock()

		winOpts := application.WebviewWindowOptions{
			Name:             "main",
			Title:            winTitle,
			Width:            1040,
			Height:           700,
			MinWidth:         780,
			MinHeight:        540,
			Frameless:        runtime.GOOS == "windows",
			BackgroundColour: application.NewRGB(243, 245, 248),
			Windows: application.WindowsWindow{
				Theme:                             application.Light,
				DisableFramelessWindowDecorations: false,
				NonClientRegionSupport:            true,
				WebView2CompositionHosting:        true,
			},
			Mac: application.MacWindow{
				Appearance:              application.NSAppearanceNameAqua,
				TitleBar:                application.MacTitleBarHiddenInset,
				InvisibleTitleBarHeight: 38,
			},
			Linux: application.LinuxWindow{
				Icon:             desktop.AppIconPNG(),
				WebviewGpuPolicy: application.WebviewGpuPolicyOnDemand,
			},
			URL: ctrl.BridgeURL(),
		}

		w := app.Window.NewWithOptions(winOpts)

		winMu.Lock()
		if existing := mainWindow; existing != nil {
			winMu.Unlock()
			w.Close()
			existing.Show()
			existing.Focus()
			return
		}
		mainWinID++
		thisID := mainWinID
		mainWindow = w
		mainFocus = true
		winMu.Unlock()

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
		w.OnWindowEvent(events.Common.WindowFocus, func(e *application.WindowEvent) {
			winMu.Lock()
			if mainWinID == thisID && mainWindow == w {
				mainFocus = true
			}
			winMu.Unlock()
		})
		w.OnWindowEvent(events.Common.WindowLostFocus, func(e *application.WindowEvent) {
			winMu.Lock()
			if mainWinID == thisID && mainWindow == w {
				mainFocus = false
			}
			winMu.Unlock()
		})
		w.OnWindowEvent(events.Common.WindowMinimise, func(e *application.WindowEvent) {
			winMu.Lock()
			if mainWinID == thisID && mainWindow == w {
				mainFocus = false
			}
			winMu.Unlock()
		})
		// Allow destroying window on close to release WebView memory while staying resident in tray.
		w.RegisterHook(events.Common.WindowClosing, func(e *application.WindowEvent) {
			winMu.Lock()
			if mainWinID == thisID && mainWindow == w {
				mainWindow = nil
				mainFocus = false
			}
			winMu.Unlock()
		})
		w.Show()
		w.Focus()
	}

	// Only enforce single-instance lock & native COM registration for standard user sessions (skip if custom test data-dir is used).
	customDataDir := strings.TrimSpace(*flagDataDir) != ""
	var singleInstance *application.SingleInstanceOptions
	if !customDataDir {
		singleInstance = &application.SingleInstanceOptions{
			UniqueID: "io.github.fy1ng.fy1otp.desktop",
			OnSecondInstanceLaunch: func(data application.SecondInstanceData) {
				ensureWindow()
			},
		}
	}

	nativeSvc := newSafeNativeNotifyService(
		dataDir,
		customDataDir,
		func(avail bool, errMsg string) {
			ctrl.SetNativeNotifyStatus(avail, errMsg)
		},
		func(res notifications.NotificationResult) {
			if notifyMgr != nil {
				notifyMgr.handleNativeResponse(res)
			}
		},
	)
	notifyMgr = newNotifyManager(ctrl, nativeSvc, getMainHWND, isMainWindowFocused, ensureWindow, setTrayTooltip)

	app = application.New(application.Options{
		Name:           "Fy1OTP",
		Description:    "Real-time SMS & Email OTP collector and relay",
		Icon:           desktop.AppIconPNG(),
		SingleInstance: singleInstance,
		Services: []application.Service{
			application.NewService(nativeSvc),
		},
		RawMessageHandler: func(window application.Window, message string, originInfo *application.OriginInfo) {
			notifyMgr.HandleRawMessage(window, message, originInfo)
		},
		Windows: application.WindowsOptions{
			DisableQuitOnLastWindowClosed: true,
			WndProcInterceptor: func(hwnd uintptr, msg uint32, wParam, lParam uintptr) (uintptr, bool) {
				return notifyMgr.InterceptWndProc(hwnd, msg, wParam, lParam)
			},
		},
		Linux: application.LinuxOptions{
			DisableQuitOnLastWindowClosed: true,
			ApplicationID:                 "io.github.fy1ng.fy1otp",
		},
		Mac: application.MacOptions{
			ApplicationShouldTerminateAfterLastWindowClosed: false,
		},
		OnShutdown: func() {
			notifyMgr.Close()
			ctrl.Close()
		},
	})
	notifyMgr.BindApp(app)
	ctrl.SetOTPEventHandler(notifyMgr.HandleOTPEvent)
	ctrl.SetTestNotifyHandler(notifyMgr.TriggerTestPreview)
	ctrl.SetOpenURLHandler(app.Browser.OpenURL)
	ctrl.SetCopySecretHandler(func(text string) error {
		return copyDesktopSecret(app, text)
	})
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
	switch runtime.GOOS {
	case "darwin":
		t.SetTemplateIcon(desktop.TrayTemplateIconPNG())
	case "linux":
		// Use a single static tray icon on Linux: Wails v3.2.0's Linux tray backend can leave
		// D-Bus props nil when no StatusNotifierWatcher is present, and SetDarkModeIcon overwrites SetIcon.
		t.SetIcon(desktop.TrayStatusIconForPlatform(desktop.TrayStatusOnline, false))
	default:
		initStatus := ctrl.CurrentTrayStatus()
		t.SetIcon(desktop.TrayStatusIconForPlatform(initStatus, false))
		t.SetDarkModeIcon(desktop.TrayStatusIconForPlatform(initStatus, true))

		var (
			statusMu   sync.Mutex
			lastStatus = initStatus
		)
		ctrl.SetTrayStatusHandler(func(st desktop.TrayStatus) {
			statusMu.Lock()
			if st == lastStatus {
				statusMu.Unlock()
				return
			}
			lastStatus = st
			statusMu.Unlock()
			application.InvokeAsync(func() {
				t.SetIcon(desktop.TrayStatusIconForPlatform(st, false))
				t.SetDarkModeIcon(desktop.TrayStatusIconForPlatform(st, true))
			})
		})
	}
	t.SetTooltip("Fy1OTP · 实时验证码中转")

	menu := app.NewMenu()
	menu.Add("打开 Fy1OTP 面板").OnClick(func(ctx *application.Context) {
		ensureWindow()
	})
	menu.Add("复制最新验证码").OnClick(func(ctx *application.Context) {
		cctx, cancel := context.WithTimeout(context.Background(), 4*time.Second)
		defer cancel()
		epoch := ctrl.CurrentTargetEpoch()
		entry, ok, err := ctrl.LatestOTP(cctx)
		if err != nil || !ok {
			notifyMgr.setTransientTrayTooltip("Fy1OTP · 当前无有效验证码", 4*time.Second)
			return
		}
		if err := copyDesktopSecret(app, entry.Code); err != nil {
			notifyMgr.setTransientTrayTooltip("Fy1OTP · 复制失败，剪贴板被占用", 4*time.Second)
			return
		}
		if _, markErr := ctrl.MarkOTPUsed(cctx, epoch, entry.ID); markErr != nil {
			notifyMgr.setTransientTrayTooltip("Fy1OTP · 已复制最新验证码 (标已读待同步)", 4*time.Second)
			return
		}
		notifyMgr.setTransientTrayTooltip("Fy1OTP · 已复制最新验证码并标已读", 4*time.Second)
	})
	menu.AddSeparator()
	menu.Add("彻底退出 Fy1OTP").OnClick(func(ctx *application.Context) {
		ctrl.Close()
		app.Quit()
	})

	t.SetMenu(menu)
	// On macOS, registering OnClick intercepts left-click before the menu opens; leaving it unset
	// matches standard macOS menu bar UX where left-clicking opens the dropdown menu.
	if runtime.GOOS != "darwin" {
		t.OnClick(func() {
			ensureWindow()
		})
	}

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
