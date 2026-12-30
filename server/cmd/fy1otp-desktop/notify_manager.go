package main

import (
	"context"
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"log"
	"net/url"
	"os"
	"path/filepath"
	"runtime"
	"strings"
	"sync"
	"time"

	"github.com/wailsapp/wails/v3/pkg/application"
	"github.com/wailsapp/wails/v3/pkg/events"
	"github.com/wailsapp/wails/v3/pkg/services/notifications"

	"github.com/fy1ng/fy1otp/internal/config"
	"github.com/fy1ng/fy1otp/internal/desktop"
	"github.com/fy1ng/fy1otp/internal/otp"
)

const (
	nativeCategoryID = "fy1otp.otp.v1"
	nativeActionCopy = "copy"
	nativeActionRead = "read"

	toastWindowName   = "otp-toast"
	toastWindowWidth  = 368
	toastWindowHeight = 168
	toastWindowMargin = 16

	wmMouseActivate     = 0x0021
	maNoActivate        = 3
	wmWindowPosChanging = 0x0046
)

type activeToastState struct {
	version     uint64
	epoch       uint64
	entry       otp.Entry
	durationSec int
	isTest      bool
	hovered     bool
	playSound   bool
	soundPlayed bool
}

type nativeToastRef struct {
	epoch     uint64
	otpID     string
	code      string // populated ONLY for virtual test previews (real OTPs always re-read live RAM by ID)
	isTest    bool
	expiresAt time.Time
}

type toastPayload struct {
	Version     uint64 `json:"version"`
	ID          string `json:"id"`
	Code        string `json:"code"`
	Issuer      string `json:"issuer"`
	Channel     string `json:"channel"`
	SourceLabel string `json:"sourceLabel"`
	ExpiresAt   string `json:"expiresAt"`
	DurationSec int    `json:"durationSec"`
	IsTest      bool   `json:"isTest"`
}

// safeNativeNotifyService wraps Wails's OS notifications service so COM/registry/bundle/D-Bus errors
// or isolated test instances (--data-dir) NEVER crash app.Run() or pollute production registration.
type safeNativeNotifyService struct {
	mu             sync.RWMutex
	inner          *notifications.NotificationService
	disabled       bool
	disabledNote   string
	started        bool
	available      bool
	authGranted    bool
	authChecked    bool
	authRequesting bool
	actionsOK      bool
	initErr        string
	iconPath       string
	onStatus       func(available bool, errMsg string)
	onResponse     func(res notifications.NotificationResult)
}

func newSafeNativeNotifyService(dataDir string, disableRegistration bool, onStatus func(bool, string), onResponse func(notifications.NotificationResult)) *safeNativeNotifyService {
	s := &safeNativeNotifyService{
		disabled:   disableRegistration,
		onStatus:   onStatus,
		onResponse: onResponse,
	}
	if disableRegistration {
		s.disabledNote = "当前使用独立数据目录运行，已禁用系统原生通知注册以避免影响正式实例"
	} else {
		s.inner = notifications.New()
		if runtime.GOOS == "windows" {
			s.iconPath = filepath.Join(dataDir, "toast-icon.png")
		}
	}
	return s
}

func (s *safeNativeNotifyService) ServiceName() string {
	return "fy1otp.desktop.safe_native_notifications"
}

func (s *safeNativeNotifyService) ServiceStartup(ctx context.Context, opts application.ServiceOptions) error {
	if s.disabled || s.inner == nil {
		s.mu.Lock()
		s.available = false
		s.initErr = s.disabledNote
		s.mu.Unlock()
		if s.onStatus != nil {
			s.onStatus(false, s.disabledNote)
		}
		return nil
	}

	if err := s.inner.ServiceStartup(ctx, opts); err != nil {
		msg := fmt.Sprintf("系统原生通知初始化失败: %v", err)
		if runtime.GOOS == "darwin" && strings.Contains(strings.ToLower(err.Error()), "bundle") {
			msg = "macOS 系统原生通知需要以 Fy1OTP.app 应用程序包形态运行"
		}
		log.Printf("[fy1otp-desktop] %s", msg)
		s.mu.Lock()
		s.started = false
		s.available = false
		s.initErr = msg
		s.mu.Unlock()
		if s.onStatus != nil {
			s.onStatus(false, msg)
		}
		// Never abort app.Run() on optional native notification registration failure.
		return nil
	}

	s.inner.OnNotificationResponse(func(res notifications.NotificationResult) {
		if s.onResponse != nil {
			s.onResponse(res)
		}
	})

	actionsOK := true
	if err := s.inner.RegisterNotificationCategory(notifications.NotificationCategory{
		ID: nativeCategoryID,
		Actions: []notifications.NotificationAction{
			{ID: nativeActionCopy, Title: "复制"},
			{ID: nativeActionRead, Title: "已读"},
		},
	}); err != nil {
		actionsOK = false
		log.Printf("[fy1otp-desktop] register notification category failed: %v", err)
	}

	// Persist crisp app icon PNG once on Windows so Toast renders the Fy1OTP badge cleanly via appLogoOverride.
	if s.iconPath != "" {
		if err := os.MkdirAll(filepath.Dir(s.iconPath), 0o700); err == nil {
			_ = os.WriteFile(s.iconPath, desktop.AppIconPNG(), 0o600)
		}
	}

	s.mu.Lock()
	s.started = true
	s.actionsOK = actionsOK
	s.available = true
	s.authGranted = runtime.GOOS != "darwin"
	s.authChecked = runtime.GOOS != "darwin"
	s.initErr = ""
	s.mu.Unlock()
	if s.onStatus != nil {
		s.onStatus(true, "")
	}

	// On macOS, UNUserNotificationCenter startup does not confirm user authorization.
	// Probe authorization asynchronously so app startup never blocks up to 15s.
	if runtime.GOOS == "darwin" {
		go s.probeDarwinAuthorization()
	}
	return nil
}

func (s *safeNativeNotifyService) probeDarwinAuthorization() {
	s.mu.RLock()
	inner := s.inner
	started := s.started
	s.mu.RUnlock()
	if !started || inner == nil {
		return
	}
	granted, err := inner.CheckNotificationAuthorization()
	s.mu.Lock()
	s.authChecked = true
	if err != nil {
		s.authGranted = false
		s.initErr = fmt.Sprintf("macOS 系统通知权限检测失败: %v", err)
	} else if !granted {
		s.authGranted = false
		s.initErr = "尚未授权 macOS 系统通知，请点击「发送测试通知」或前往「系统设置 -> 通知」允许 Fy1OTP"
	} else {
		s.authGranted = true
		s.initErr = ""
	}
	avail := s.available && s.authGranted
	msg := s.initErr
	onStatus := s.onStatus
	s.mu.Unlock()
	if onStatus != nil {
		onStatus(avail, msg)
	}
}

func (s *safeNativeNotifyService) RequestAuthAsync() {
	if runtime.GOOS != "darwin" {
		return
	}
	s.mu.Lock()
	if !s.started || s.inner == nil || s.authGranted || s.authRequesting {
		s.mu.Unlock()
		return
	}
	s.authRequesting = true
	inner := s.inner
	s.mu.Unlock()

	go func() {
		granted, err := inner.RequestNotificationAuthorization()
		s.mu.Lock()
		s.authRequesting = false
		s.authChecked = true
		if err != nil {
			s.authGranted = false
			s.initErr = fmt.Sprintf("请求 macOS 系统通知权限失败: %v", err)
		} else if !granted {
			s.authGranted = false
			s.initErr = "macOS 系统通知权限未开启，请在「系统设置 -> 通知 -> Fy1OTP」中开启"
		} else {
			s.authGranted = true
			s.initErr = ""
		}
		avail := s.available && s.authGranted
		msg := s.initErr
		onStatus := s.onStatus
		s.mu.Unlock()
		if onStatus != nil {
			onStatus(avail, msg)
		}
	}()
}

func (s *safeNativeNotifyService) ServiceShutdown() error {
	s.mu.RLock()
	started := s.started
	inner := s.inner
	s.mu.RUnlock()
	if started && inner != nil {
		return inner.ServiceShutdown()
	}
	return nil
}

func (s *safeNativeNotifyService) Available() (bool, string) {
	s.mu.RLock()
	defer s.mu.RUnlock()
	if runtime.GOOS == "darwin" && s.authChecked && !s.authGranted {
		return false, s.initErr
	}
	return s.available, s.initErr
}

func (s *safeNativeNotifyService) SendWithActions(opts notifications.NotificationOptions) error {
	s.mu.RLock()
	avail := s.available
	authChecked := s.authChecked
	authGranted := s.authGranted
	actionsOK := s.actionsOK
	errMsg := s.initErr
	inner := s.inner
	iconPath := s.iconPath
	s.mu.RUnlock()
	if !avail || inner == nil {
		if errMsg == "" {
			errMsg = "系统原生通知当前不可用"
		}
		return errors.New(errMsg)
	}
	if runtime.GOOS == "darwin" && authChecked && !authGranted {
		s.RequestAuthAsync()
		if errMsg == "" {
			errMsg = "macOS 系统通知尚未授权，已发起权限请求或在系统设置中开启"
		}
		return errors.New(errMsg)
	}
	if iconPath != "" {
		if _, err := os.Stat(iconPath); err == nil {
			opts.Attachments = []notifications.NotificationAttachment{
				{ID: "app-logo", Path: iconPath, Type: "appLogoOverride"},
			}
		}
	}
	if !actionsOK {
		opts.CategoryID = ""
		return inner.SendNotification(opts)
	}
	return inner.SendNotificationWithActions(opts)
}

// notifyManager owns desktop OTP alert routing, suppression policy evaluation,
// reusable frameless floating toast lifecycle, native toast action callbacks, and tray tooltip sync.
type notifyManager struct {
	app            *application.App
	ctrl           *desktop.Controller
	nativeSvc      *safeNativeNotifyService
	getMainHWND    func() uintptr
	isMainFocused  func() bool
	openMainWindow func()
	setTrayTooltip func(string)
	playSoundFn    func()
	presentFn      func(tw *application.WebviewWindow, snapshot activeToastState)
	bridgeOrigin   string

	mu           sync.Mutex
	toastWin     *application.WebviewWindow
	toastHWND    uintptr
	toastReady   bool
	toastNavDone bool
	toastVersion uint64
	activeToast  *activeToastState
	displayTimer *time.Timer
	expiryTimer  *time.Timer
	hideTimer    *time.Timer

	sentNative map[string]nativeToastRef

	tipGen   uint64
	tipOtpID string
	tipTimer *time.Timer
}

func newNotifyManager(
	ctrl *desktop.Controller,
	nativeSvc *safeNativeNotifyService,
	getMainHWND func() uintptr,
	isMainFocused func() bool,
	openMainWindow func(),
	setTrayTooltip func(string),
) *notifyManager {
	return &notifyManager{
		ctrl:           ctrl,
		nativeSvc:      nativeSvc,
		getMainHWND:    getMainHWND,
		isMainFocused:  isMainFocused,
		openMainWindow: openMainWindow,
		setTrayTooltip: setTrayTooltip,
		bridgeOrigin:   canonicalOrigin(ctrl.BridgeURL()),
		sentNative:     make(map[string]nativeToastRef),
	}
}

func (m *notifyManager) BindApp(app *application.App) {
	m.mu.Lock()
	m.app = app
	m.mu.Unlock()
}

func (m *notifyManager) Close() {
	desktop.StopNotificationSound()
	m.mu.Lock()
	if m.displayTimer != nil {
		m.displayTimer.Stop()
		m.displayTimer = nil
	}
	if m.expiryTimer != nil {
		m.expiryTimer.Stop()
		m.expiryTimer = nil
	}
	if m.hideTimer != nil {
		m.hideTimer.Stop()
		m.hideTimer = nil
	}
	if m.tipTimer != nil {
		m.tipTimer.Stop()
		m.tipTimer = nil
	}
	m.activeToast = nil
	m.sentNative = make(map[string]nativeToastRef)
	m.mu.Unlock()
}

// InterceptWndProc prevents clicking inside the floating toast window from activating/stealing focus
// and blocks Wails's ShowInactive HWND_BOTTOM Z-order demotion from stripping WS_EX_TOPMOST.
func (m *notifyManager) InterceptWndProc(hwnd uintptr, msg uint32, wParam, lParam uintptr) (uintptr, bool) {
	if msg != wmMouseActivate && msg != wmWindowPosChanging {
		return 0, false
	}
	m.mu.Lock()
	th := m.toastHWND
	m.mu.Unlock()
	if th == 0 || hwnd != th {
		return 0, false
	}
	switch msg {
	case wmMouseActivate:
		return maNoActivate, true
	case wmWindowPosChanging:
		desktop.BlockToastBottomDemotion(hwnd, lParam)
		return 0, false
	}
	return 0, false
}

// isTrustedToastOrigin validates Wails RawMessageHandler originInfo across platforms.
// On Windows, Wails v3.2.0 populates Origin (sender frame URL) and TopOrigin (top frame URL)
// while leaving IsMainFrame=false; comparing Origin == TopOrigin enforces main-frame identity.
func isTrustedToastOrigin(originInfo *application.OriginInfo, bridgeOrigin string) bool {
	if originInfo == nil {
		return false
	}
	if bridgeOrigin != "" {
		if !strings.EqualFold(canonicalOrigin(originInfo.Origin), bridgeOrigin) {
			return false
		}
		if strings.TrimSpace(originInfo.TopOrigin) != "" {
			return strings.EqualFold(strings.TrimSpace(originInfo.Origin), strings.TrimSpace(originInfo.TopOrigin))
		}
		return originInfo.IsMainFrame
	}
	if strings.TrimSpace(originInfo.TopOrigin) != "" {
		return strings.EqualFold(strings.TrimSpace(originInfo.Origin), strings.TrimSpace(originInfo.TopOrigin))
	}
	return originInfo.IsMainFrame
}

// HandleRawMessage handles IPC strictly from the dedicated floating toast WebviewWindow's main frame.
func (m *notifyManager) HandleRawMessage(win application.Window, message string, originInfo *application.OriginInfo) {
	if win == nil {
		return
	}
	if win.Name() != toastWindowName {
		return
	}
	if !isTrustedToastOrigin(originInfo, m.bridgeOrigin) {
		return
	}

	if message == "fy1otp:toast:ready" {
		m.mu.Lock()
		m.toastReady = true
		tw := m.toastWin
		var snapshot activeToastState
		hasActive := false
		if tw != nil && m.activeToast != nil && (m.activeToast.isTest || m.activeToast.entry.ExpiresAt.IsZero() || time.Now().UTC().Before(m.activeToast.entry.ExpiresAt)) {
			snapshot = *m.activeToast
			hasActive = true
		}
		m.mu.Unlock()
		if hasActive {
			m.dispatchPresentToast(tw, snapshot)
		}
		return
	}

	m.mu.Lock()
	tw := m.toastWin
	m.mu.Unlock()
	if tw == nil || win.Name() != tw.Name() {
		return
	}

	const prefix = "fy1otp:toast:action:"
	if !strings.HasPrefix(message, prefix) {
		return
	}
	var req struct {
		Action  string `json:"action"`
		Version uint64 `json:"version"`
		ID      string `json:"id"`
	}
	if err := json.Unmarshal([]byte(strings.TrimPrefix(message, prefix)), &req); err != nil {
		return
	}
	m.handleToastAction(req.Action, req.Version, req.ID)
}

func (m *notifyManager) handleToastNavigationCompleted() {
	m.mu.Lock()
	if m.toastNavDone {
		m.mu.Unlock()
		return
	}
	m.toastNavDone = true
	tw := m.toastWin
	var snapshot activeToastState
	hasActive := false
	if tw != nil && m.toastReady && m.activeToast != nil &&
		(m.activeToast.isTest || m.activeToast.entry.ExpiresAt.IsZero() || time.Now().UTC().Before(m.activeToast.entry.ExpiresAt)) {
		snapshot = *m.activeToast
		hasActive = true
	}
	m.mu.Unlock()
	if hasActive {
		m.dispatchPresentToast(tw, snapshot)
	}
}

func (m *notifyManager) playSound() {
	if m.playSoundFn != nil {
		m.playSoundFn()
		return
	}
	desktop.PlayNotificationSound()
}

func (m *notifyManager) dispatchPresentToast(tw *application.WebviewWindow, snapshot activeToastState) {
	if m.presentFn != nil {
		m.presentFn(tw, snapshot)
		return
	}
	m.presentCustomToastAsync(tw, snapshot)
}

// HandleOTPEvent processes ordered OTP lifecycle events from Local Hub or Remote Observer.
func (m *notifyManager) HandleOTPEvent(ev desktop.OTPEvent) {
	switch ev.Kind {
	case desktop.OTPEventReset, desktop.OTPEventCleared:
		m.dismissActiveToast()
		m.clearSentNative()
		m.resetTrayTooltip()
	case desktop.OTPEventUsed, desktop.OTPEventDeleted:
		m.dismissToastIfID(ev.ID)
		m.deleteSentNativeByOTPID(ev.ID)
		m.clearTrayTooltipIfID(ev.ID)
	case desktop.OTPEventNew:
		if ev.Entry == nil {
			return
		}
		entry := *ev.Entry
		if entry.UsedAt != nil || (!entry.ExpiresAt.IsZero() && !time.Now().UTC().Before(entry.ExpiresAt)) {
			return
		}
		m.updateTrayTooltipForOTP(entry)
		m.dispatchOTPNotification(ev.Epoch, entry, ev.IsUpdate, false, nil)
	}
}

// TriggerTestPreview sends a virtual preview alert using transient override settings (never mutates desktop.json
// and never pollutes the live OTP store).
func (m *notifyManager) TriggerTestPreview(override *desktop.TestNotifyPreviewPrefs) error {
	prefs := m.ctrl.Prefs()
	if override != nil {
		if override.NotifyMode != nil {
			prefs.NotifyMode = config.NormalizeNotifyMode(*override.NotifyMode)
		}
		if override.NotifyTrigger != nil {
			prefs.NotifyTrigger = config.NormalizeNotifyTrigger(*override.NotifyTrigger)
		}
		if override.NotifyDurationSec != nil {
			prefs.NotifyDurationSec = config.NormalizeNotifyDurationSec(*override.NotifyDurationSec)
		}
		if override.NotifySound != nil {
			prefs.NotifySound = *override.NotifySound
		}
	}
	mode := config.NormalizeNotifyMode(prefs.NotifyMode)
	if mode == config.NotifyModeOff {
		return errors.New("当前桌面通知已关闭，请先选择提醒方式")
	}
	if mode == config.NotifyModeCustom && !desktop.SupportsCustomToast(runtime.GOOS) {
		mode = config.NotifyModeNative
		prefs.NotifyMode = mode
	}
	now := time.Now().UTC()
	sample := otp.Entry{
		ID:          "preview_" + randomHex(6),
		Code:        "482916",
		Channel:     "email",
		SourceLabel: "预览演示",
		Issuer:      "GitHub 登录验证",
		ReceivedAt:  now,
		ExpiresAt:   now.Add(5 * time.Minute),
	}
	return m.dispatchOTPNotification(m.ctrl.CurrentTargetEpoch(), sample, false, true, &prefs)
}

func (m *notifyManager) dispatchOTPNotification(epoch uint64, entry otp.Entry, isUpdate bool, isTest bool, overridePrefs *config.DesktopPrefs) error {
	prefs := m.ctrl.Prefs()
	if overridePrefs != nil {
		prefs = *overridePrefs
	}
	mode := config.NormalizeNotifyMode(prefs.NotifyMode)
	if mode == config.NotifyModeOff {
		return nil
	}
	if mode == config.NotifyModeCustom && !desktop.SupportsCustomToast(runtime.GOOS) {
		mode = config.NotifyModeNative
	}

	// Same-ID enrichment updates an already-visible custom toast in-place without replaying sound or re-sending native toast.
	if isUpdate && !isTest {
		m.mu.Lock()
		active := m.activeToast
		tw := m.toastWin
		ready := m.toastReady
		if active != nil && active.entry.ID == entry.ID && active.epoch == epoch {
			active.entry = entry
			snapshot := *active
			m.mu.Unlock()
			if tw != nil && ready {
				m.pushToastPayload(tw, &snapshot)
			}
			return nil
		}
		m.mu.Unlock()
		return nil
	}

	mainHWND := uintptr(0)
	if m.getMainHWND != nil {
		mainHWND = m.getMainHWND()
	}
	fg := desktop.InspectForegroundWindow(mainHWND)
	mainFG := fg.IsMainWindow
	switch runtime.GOOS {
	case "darwin":
		mainFG = fg.IsOwnProcess && m.isMainFocused != nil && m.isMainFocused()
	case "linux":
		mainFG = m.isMainFocused != nil && m.isMainFocused()
	}
	extOtpFocus := false
	if fg.IsBrowser && !fg.Minimized {
		extOtpFocus = m.ctrl.HasLoopbackBrowserOtpFocus(fg.BrowserFamily)
	}

	should, _ := desktop.ShouldNotify(desktop.NotifyPolicyInput{
		Mode:                     mode,
		Trigger:                  prefs.NotifyTrigger,
		BypassSuppression:        isTest,
		MainWindowForeground:     mainFG,
		OSForegroundIsBrowser:    fg.IsBrowser,
		OSForegroundMinimized:    fg.Minimized,
		ExtensionReportsOtpFocus: extOtpFocus,
	})
	if !should {
		return nil
	}

	switch mode {
	case config.NotifyModeNative:
		if err := m.sendNativeToast(epoch, entry, prefs, isTest); err != nil {
			return err
		}
		if prefs.NotifySound {
			m.playSound()
		}
		return nil
	default:
		m.showCustomToast(epoch, entry, prefs, isTest)
		return nil
	}
}

func (m *notifyManager) ensureToastWindow() *application.WebviewWindow {
	m.mu.Lock()
	if m.toastWin != nil {
		tw := m.toastWin
		m.mu.Unlock()
		return tw
	}
	app := m.app
	m.mu.Unlock()
	if app == nil {
		return nil
	}

	var created *application.WebviewWindow
	application.InvokeSync(func() {
		m.mu.Lock()
		if m.toastWin != nil {
			created = m.toastWin
			m.mu.Unlock()
			return
		}
		m.mu.Unlock()

		w := app.Window.NewWithOptions(application.WebviewWindowOptions{
			Name:             toastWindowName,
			Title:            "Fy1OTP 验证码提醒",
			Width:            toastWindowWidth,
			Height:           toastWindowHeight,
			Frameless:        true,
			DisableResize:    true,
			AlwaysOnTop:      true,
			// CRITICAL (macOS): ShowInactive=true calls [NSWindow orderFront:] which puts the window BEHIND
			// the active application. Leaving ShowInactive=false on macOS while using a NonActivating NSPanel
			// makes Wails call [NSWindow orderFrontRegardless], floating above fullscreen/active apps without stealing focus.
			ShowInactive:     runtime.GOOS != "darwin",
			Hidden:           true,
			BackgroundColour: application.NewRGB(255, 255, 255),
			Windows: application.WindowsWindow{
				Theme:                             application.Light,
				DisableFramelessWindowDecorations: true,
				HiddenOnTaskbar:                   true,
				WebView2CompositionHosting:        true,
			},
			Mac: application.MacWindow{
				Appearance:  application.NSAppearanceNameAqua,
				WindowClass: application.MacWindowClassPanel,
				WindowLevel: application.MacWindowLevelFloating,
				CollectionBehavior: application.MacWindowCollectionBehaviorCanJoinAllSpaces |
					application.MacWindowCollectionBehaviorFullScreenAuxiliary |
					application.MacWindowCollectionBehaviorStationary |
					application.MacWindowCollectionBehaviorIgnoresCycle,
				PanelPreferences: application.MacPanelPreferences{
					FloatingPanel:          true,
					NonActivating:          true,
					BecomesKeyOnlyIfNeeded: true,
				},
			},
			URL: m.ctrl.BridgeURL() + "/?view=desktop-toast",
		})
		// Prevent user Alt+F4 from permanently destroying the reusable window; hide instead.
		w.RegisterHook(events.Common.WindowClosing, func(e *application.WindowEvent) {
			e.Cancel()
			m.dismissActiveToast()
		})
		if runtime.GOOS == "windows" {
			// On Windows cold start, ToastApp can post fy1otp:toast:ready slightly before Wails finishes
			// its initial NavigationCompleted Hide/Show nudge. Re-present once (idempotently, without
			// replaying sound) so the first floating toast is guaranteed visible and topmost.
			w.OnWindowEvent(events.Windows.WebViewNavigationCompleted, func(e *application.WindowEvent) {
				m.handleToastNavigationCompleted()
			})
		}

		hwnd := uintptr(w.NativeWindow())
		m.mu.Lock()
		m.toastWin = w
		m.toastHWND = hwnd
		m.mu.Unlock()
		created = w
	})
	return created
}

func (m *notifyManager) showCustomToast(epoch uint64, entry otp.Entry, prefs config.DesktopPrefs, isTest bool) {
	tw := m.ensureToastWindow()
	if tw == nil {
		return
	}

	durSec := config.NormalizeNotifyDurationSec(prefs.NotifyDurationSec)

	m.mu.Lock()
	m.toastVersion++
	ver := m.toastVersion
	if m.displayTimer != nil {
		m.displayTimer.Stop()
		m.displayTimer = nil
	}
	if m.expiryTimer != nil {
		m.expiryTimer.Stop()
		m.expiryTimer = nil
	}
	if m.hideTimer != nil {
		m.hideTimer.Stop()
		m.hideTimer = nil
	}
	st := &activeToastState{
		version:     ver,
		epoch:       epoch,
		entry:       entry,
		durationSec: durSec,
		isTest:      isTest,
		playSound:   prefs.NotifySound,
	}
	m.activeToast = st
	ready := m.toastReady

	if durSec > 0 {
		m.displayTimer = time.AfterFunc(time.Duration(durSec)*time.Second, func() {
			m.dismissToastIfVersion(ver)
		})
	}
	// Expiry timer is ALWAYS independent of hover pause and durationSec=0 so expired OTPs vanish immediately.
	if !entry.ExpiresAt.IsZero() {
		rem := time.Until(entry.ExpiresAt)
		if rem <= 0 {
			m.activeToast = nil
			m.mu.Unlock()
			return
		}
		m.expiryTimer = time.AfterFunc(rem, func() {
			m.dismissToastIfVersion(ver)
		})
	}
	snapshot := *st
	m.mu.Unlock()

	if ready {
		m.dispatchPresentToast(tw, snapshot)
	}
}

func (m *notifyManager) claimToastPresentation(tw *application.WebviewWindow, snapshot activeToastState) (current activeToastState, ok bool, shouldPlaySound bool) {
	m.mu.Lock()
	defer m.mu.Unlock()
	cur := m.activeToast
	if cur == nil || m.toastWin != tw || cur.version != snapshot.version || cur.epoch != snapshot.epoch ||
		(!cur.isTest && !cur.entry.ExpiresAt.IsZero() && !time.Now().UTC().Before(cur.entry.ExpiresAt)) {
		return activeToastState{}, false, false
	}
	play := cur.playSound && !cur.soundPlayed
	if play {
		cur.soundPlayed = true
	}
	return *cur, true, play
}

func (m *notifyManager) presentCustomToastAsync(tw *application.WebviewWindow, snapshot activeToastState) {
	if tw == nil {
		return
	}
	application.InvokeAsync(func() {
		// Re-check live version/epoch/expiry on UI thread so stale async tasks never pop a closed or expired toast.
		live, ok, shouldPlaySound := m.claimToastPresentation(tw, snapshot)
		if !ok {
			return
		}
		m.mu.Lock()
		app := m.app
		m.mu.Unlock()

		if runtime.GOOS == "windows" {
			// Show and raise TOPMOST first (restoring WebView2 controller visibility and undoing Wails's
			// ShowInactive HWND_BOTTOM Z-order push), then push the OTP payload so DirectComposition paints
			// onto a live visible surface.
			tw.Show()
			hwnd := uintptr(tw.NativeWindow())
			if hwnd != 0 {
				m.mu.Lock()
				m.toastHWND = hwnd
				m.mu.Unlock()
				desktop.PositionAndRaiseTopMostNoActivate(hwnd, toastWindowMargin)
			}
			m.pushToastPayload(tw, &live)
			if shouldPlaySound {
				m.playSound()
			}
			return
		}

		// macOS: compute logical-point coordinates inside primary WorkArea and call SetPosition BEFORE Show().
		m.pushToastPayload(tw, &live)
		if app != nil && app.Screen != nil {
			if primary := app.Screen.GetPrimary(); primary != nil {
				wa := primary.WorkArea
				x, y := desktop.SafeToastWindowPos(wa.X, wa.Y, wa.Width, wa.Height, toastWindowWidth, toastWindowHeight, toastWindowMargin)
				tw.SetPosition(x, y)
			}
		}
		tw.Show()
		if shouldPlaySound {
			m.playSound()
		}
	})
}

func (m *notifyManager) pushToastPayload(tw *application.WebviewWindow, st *activeToastState) {
	if tw == nil || st == nil {
		return
	}
	payload := toastPayload{
		Version:     st.version,
		ID:          st.entry.ID,
		Code:        st.entry.Code,
		Issuer:      st.entry.Issuer,
		Channel:     string(st.entry.Channel),
		SourceLabel: st.entry.SourceLabel,
		ExpiresAt:   st.entry.ExpiresAt.UTC().Format(time.RFC3339),
		DurationSec: st.durationSec,
		IsTest:      st.isTest,
	}
	raw, err := json.Marshal(payload)
	if err != nil {
		return
	}
	tw.ExecJS(fmt.Sprintf("window.__fy1otpToastShow && window.__fy1otpToastShow(%s);", string(raw)))
}

func (m *notifyManager) pushToastFeedback(tw *application.WebviewWindow, version uint64, status, text string) {
	if tw == nil {
		return
	}
	raw, err := json.Marshal(map[string]any{
		"version": version,
		"status":  status,
		"text":    text,
	})
	if err != nil {
		return
	}
	tw.ExecJS(fmt.Sprintf("window.__fy1otpToastFeedback && window.__fy1otpToastFeedback(%s);", string(raw)))
}

func (m *notifyManager) handleToastAction(action string, version uint64, id string) {
	m.mu.Lock()
	active := m.activeToast
	tw := m.toastWin
	app := m.app
	if active == nil || active.version != version || active.entry.ID != id {
		m.mu.Unlock()
		return
	}
	switch action {
	case "hover-enter":
		active.hovered = true
		if m.displayTimer != nil {
			m.displayTimer.Stop()
			m.displayTimer = nil
		}
		m.mu.Unlock()
		return
	case "hover-leave":
		active.hovered = false
		if active.durationSec > 0 {
			ver := active.version
			if m.displayTimer != nil {
				m.displayTimer.Stop()
			}
			m.displayTimer = time.AfterFunc(time.Duration(active.durationSec)*time.Second, func() {
				m.dismissToastIfVersion(ver)
			})
		}
		m.mu.Unlock()
		return
	case "close":
		m.mu.Unlock()
		m.dismissToastIfVersion(version)
		return
	case "read":
		epoch := active.epoch
		isTest := active.isTest
		m.mu.Unlock()
		if !isTest {
			go func() {
				ctx, cancel := context.WithTimeout(context.Background(), 4*time.Second)
				defer cancel()
				_, _ = m.ctrl.MarkOTPUsed(ctx, epoch, id)
			}()
		}
		m.dismissToastIfVersion(version)
		return
	case "copy":
		epoch := active.epoch
		entry := active.entry
		isTest := active.isTest
		m.mu.Unlock()
		go func() {
			if !isTest && !entry.ExpiresAt.IsZero() && !time.Now().UTC().Before(entry.ExpiresAt) {
				m.dismissToastIfVersion(version)
				return
			}
			if err := copyDesktopSecret(app, entry.Code); err != nil {
				m.pushToastFeedback(tw, version, "error", "剪贴板占用，请重试")
				return
			}
			if !isTest {
				ctx, cancel := context.WithTimeout(context.Background(), 4*time.Second)
				_, markErr := m.ctrl.MarkOTPUsed(ctx, epoch, entry.ID)
				cancel()
				if markErr != nil {
					m.pushToastFeedback(tw, version, "ok", "已复制 (标已读稍后同步)")
				} else {
					m.pushToastFeedback(tw, version, "ok", "已复制并标已读")
				}
			} else {
				m.pushToastFeedback(tw, version, "ok", "已复制测试码")
			}
			m.mu.Lock()
			if m.activeToast != nil && m.activeToast.version == version {
				if m.hideTimer != nil {
					m.hideTimer.Stop()
				}
				m.hideTimer = time.AfterFunc(550*time.Millisecond, func() {
					m.dismissToastIfVersion(version)
				})
			}
			m.mu.Unlock()
		}()
		return
	default:
		m.mu.Unlock()
	}
}

func (m *notifyManager) dismissActiveToastLocked() (*application.WebviewWindow, uint64) {
	m.toastVersion++
	ver := m.toastVersion
	m.activeToast = nil
	if m.displayTimer != nil {
		m.displayTimer.Stop()
		m.displayTimer = nil
	}
	if m.expiryTimer != nil {
		m.expiryTimer.Stop()
		m.expiryTimer = nil
	}
	if m.hideTimer != nil {
		m.hideTimer.Stop()
		m.hideTimer = nil
	}
	return m.toastWin, ver
}

func (m *notifyManager) hideToastWindowAsync(tw *application.WebviewWindow, expectedVer uint64) {
	if tw == nil {
		return
	}
	application.InvokeAsync(func() {
		// Re-check under lock on UI thread so a stale hide callback never clears/hides a newer reused toast.
		m.mu.Lock()
		stale := m.activeToast != nil || m.toastVersion != expectedVer
		m.mu.Unlock()
		if stale {
			return
		}
		tw.ExecJS("window.__fy1otpToastClear && window.__fy1otpToastClear();")
		tw.Hide()
	})
}

func (m *notifyManager) dismissActiveToast() {
	m.mu.Lock()
	tw, ver := m.dismissActiveToastLocked()
	m.mu.Unlock()
	m.hideToastWindowAsync(tw, ver)
}

func (m *notifyManager) dismissToastIfVersion(ver uint64) {
	m.mu.Lock()
	if m.activeToast == nil || m.activeToast.version != ver {
		m.mu.Unlock()
		return
	}
	tw, hideVer := m.dismissActiveToastLocked()
	m.mu.Unlock()
	m.hideToastWindowAsync(tw, hideVer)
}

func (m *notifyManager) dismissToastIfID(id string) {
	if id == "" {
		return
	}
	m.mu.Lock()
	if m.activeToast == nil || m.activeToast.entry.ID != id {
		m.mu.Unlock()
		return
	}
	tw, hideVer := m.dismissActiveToastLocked()
	m.mu.Unlock()
	m.hideToastWindowAsync(tw, hideVer)
}

func (m *notifyManager) sendNativeToast(epoch uint64, entry otp.Entry, prefs config.DesktopPrefs, isTest bool) error {
	if m.nativeSvc == nil {
		return errors.New("系统原生通知服务未初始化")
	}
	notifID := "fy1otp_" + randomHex(8)
	// Strict zero-disk-persistence invariant (B02): Windows persists native Toast XML & action payloads in
	// wpndatabase.db for up to 3 days and cannot retract them. Always hide plaintext OTP in native toast text.
	title, body := desktop.NativeNotificationContent(entry, true)

	ref := nativeToastRef{
		epoch:     epoch,
		otpID:     entry.ID,
		isTest:    isTest,
		expiresAt: entry.ExpiresAt,
	}
	if isTest {
		ref.code = entry.Code
	}

	m.mu.Lock()
	m.pruneSentNativeLocked(time.Now().UTC())
	m.sentNative[notifID] = ref
	m.mu.Unlock()

	// Privacy & Audio invariants:
	// 1. NEVER place plaintext OTP code into Data (Data is base64-encoded into Windows wpndatabase.db XML).
	// 2. Always set Toast XML Sound Silent=true so Windows never plays its jarring system beep over our O3 chime.
	err := m.nativeSvc.SendWithActions(notifications.NotificationOptions{
		ID:         notifID,
		Title:      title,
		Body:       body,
		CategoryID: nativeCategoryID,
		Data:       map[string]any{"notifId": notifID},
		Sound:      &notifications.NotificationSound{Silent: true},
	})
	if err != nil {
		m.mu.Lock()
		delete(m.sentNative, notifID)
		m.mu.Unlock()
		return err
	}
	return nil
}

func (m *notifyManager) handleNativeResponse(res notifications.NotificationResult) {
	if res.Error != nil {
		return
	}
	resp := res.Response
	notifID := strings.TrimSpace(resp.ID)
	if notifID == "" && resp.UserInfo != nil {
		if v, ok := resp.UserInfo["notifId"].(string); ok {
			notifID = strings.TrimSpace(v)
		}
	}

	if resp.ActionIdentifier == notifications.DefaultActionIdentifier || resp.ActionIdentifier == "" {
		if m.openMainWindow != nil {
			m.openMainWindow()
		}
		return
	}

	if notifID == "" {
		return
	}

	m.mu.Lock()
	ref, ok := m.sentNative[notifID]
	if ok {
		delete(m.sentNative, notifID)
	}
	app := m.app
	m.mu.Unlock()

	// Unknown / expired / pre-restart notification -> strictly ignore, NEVER fall back to LatestOTP().
	if !ok {
		return
	}
	if !ref.expiresAt.IsZero() && !time.Now().UTC().Before(ref.expiresAt) {
		return
	}

	switch resp.ActionIdentifier {
	case nativeActionCopy:
		go func() {
			var code string
			if ref.isTest {
				code = ref.code
			} else {
				ctx, cancel := context.WithTimeout(context.Background(), 4*time.Second)
				entry, found, err := m.ctrl.GetOTPByID(ctx, ref.epoch, ref.otpID)
				cancel()
				if err != nil || !found || entry.Code == "" {
					return
				}
				code = entry.Code
			}
			if err := copyDesktopSecret(app, code); err != nil {
				return
			}
			if !ref.isTest {
				ctx, cancel := context.WithTimeout(context.Background(), 4*time.Second)
				_, _ = m.ctrl.MarkOTPUsed(ctx, ref.epoch, ref.otpID)
				cancel()
			}
		}()
	case nativeActionRead:
		if ref.isTest {
			return
		}
		go func() {
			ctx, cancel := context.WithTimeout(context.Background(), 4*time.Second)
			defer cancel()
			_, _ = m.ctrl.MarkOTPUsed(ctx, ref.epoch, ref.otpID)
		}()
	}
}

func (m *notifyManager) pruneSentNativeLocked(now time.Time) {
	for k, ref := range m.sentNative {
		if !ref.expiresAt.IsZero() && !now.Before(ref.expiresAt) {
			delete(m.sentNative, k)
		}
	}
	if len(m.sentNative) > 64 {
		m.sentNative = make(map[string]nativeToastRef)
	}
}

func (m *notifyManager) clearSentNative() {
	m.mu.Lock()
	m.sentNative = make(map[string]nativeToastRef)
	m.mu.Unlock()
}

func (m *notifyManager) deleteSentNativeByOTPID(otpID string) {
	if otpID == "" {
		return
	}
	m.mu.Lock()
	for k, ref := range m.sentNative {
		if ref.otpID == otpID {
			delete(m.sentNative, k)
		}
	}
	m.mu.Unlock()
}

func (m *notifyManager) updateTrayTooltipForOTP(entry otp.Entry) {
	m.mu.Lock()
	m.tipGen++
	gen := m.tipGen
	m.tipOtpID = entry.ID
	if m.tipTimer != nil {
		m.tipTimer.Stop()
		m.tipTimer = nil
	}
	rem := time.Until(entry.ExpiresAt)
	if rem > 0 {
		m.tipTimer = time.AfterFunc(rem, func() {
			m.resetTrayTooltipIfGen(gen)
		})
	}
	m.mu.Unlock()

	// Privacy invariant: NEVER expose plaintext OTP codes or issuer names in OS tray tooltips
	// (on Linux StatusNotifierItem publishes tooltips over Session D-Bus).
	if m.setTrayTooltip != nil {
		m.setTrayTooltip("Fy1OTP · 收到新验证码 (点击复制)")
	}
}

func (m *notifyManager) setTransientTrayTooltip(text string, duration time.Duration) {
	m.mu.Lock()
	m.tipGen++
	gen := m.tipGen
	m.tipOtpID = ""
	if m.tipTimer != nil {
		m.tipTimer.Stop()
		m.tipTimer = nil
	}
	if duration > 0 {
		m.tipTimer = time.AfterFunc(duration, func() {
			m.resetTrayTooltipIfGen(gen)
		})
	}
	m.mu.Unlock()

	if m.setTrayTooltip != nil {
		m.setTrayTooltip(text)
	}
}

func (m *notifyManager) clearTrayTooltipIfID(otpID string) {
	m.mu.Lock()
	match := otpID != "" && m.tipOtpID == otpID
	m.mu.Unlock()
	if match {
		m.resetTrayTooltip()
	}
}

func (m *notifyManager) resetTrayTooltipIfGen(gen uint64) {
	m.mu.Lock()
	if m.tipGen != gen {
		m.mu.Unlock()
		return
	}
	m.tipOtpID = ""
	m.tipTimer = nil
	m.mu.Unlock()
	if m.setTrayTooltip != nil {
		m.setTrayTooltip("Fy1OTP · 实时验证码中转")
	}
}

func (m *notifyManager) resetTrayTooltip() {
	m.mu.Lock()
	m.tipGen++
	m.tipOtpID = ""
	if m.tipTimer != nil {
		m.tipTimer.Stop()
		m.tipTimer = nil
	}
	m.mu.Unlock()
	if m.setTrayTooltip != nil {
		m.setTrayTooltip("Fy1OTP · 实时验证码中转")
	}
}

func copyDesktopSecret(app *application.App, text string) error {
	err := desktop.CopySecretText(text)
	if err == nil {
		return nil
	}
	// Never silently fall back to an unprotected clipboard when Windows/macOS native privacy copy failed.
	if !errors.Is(err, desktop.ErrNativePrivacyClipboardUnsupported) {
		return err
	}
	if app != nil && app.Clipboard != nil {
		if app.Clipboard.SetText(text) {
			return nil
		}
		return errors.New("clipboard set failed")
	}
	return errors.New("clipboard unavailable")
}

func canonicalOrigin(raw string) string {
	u, err := url.Parse(strings.TrimSpace(raw))
	if err != nil || u.Scheme == "" || u.Host == "" {
		return ""
	}
	return strings.ToLower(u.Scheme + "://" + u.Host)
}

func randomHex(n int) string {
	b := make([]byte, n)
	_, _ = rand.Read(b)
	return hex.EncodeToString(b)
}

// filterCOMActivationArgs handles Windows COM LocalServer32 launch arguments (e.g. "-Embedding")
// BEFORE flag.Parse() runs, so clicking a stale Action Center toast after Fy1OTP exited never crashes flag parsing.
func filterCOMActivationArgs(args []string) (filtered []string, isPureCOMColdLaunch bool) {
	if len(args) <= 1 {
		return args, false
	}
	out := make([]string, 0, len(args))
	out = append(out, args[0])
	sawEmbedding := false
	for _, a := range args[1:] {
		if strings.EqualFold(strings.TrimSpace(a), "-embedding") || strings.EqualFold(strings.TrimSpace(a), "/embedding") {
			sawEmbedding = true
			continue
		}
		out = append(out, a)
	}
	return out, sawEmbedding && len(out) == 1
}
