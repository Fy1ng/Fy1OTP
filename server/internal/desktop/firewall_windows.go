//go:build windows

package desktop

import (
	"context"
	"errors"
	"fmt"
	"net"
	"os"
	"os/exec"
	"path/filepath"
	"strconv"
	"strings"
	"syscall"
	"unsafe"

	"golang.org/x/sys/windows"
	"golang.org/x/sys/windows/registry"

	"github.com/fy1ng/fy1otp/internal/discovery"
)

const (
	FirewallRuleNameTCP     = "Fy1OTP LAN Relay (TCP)"
	FirewallRuleNameUDP     = "Fy1OTP LAN Discovery (UDP)"
	FirewallManagedRuleDesc = "Fy1OTP Managed Private-Subnet LAN Rule v1"

	// PrivateSubnetRemoteIPScope restricts inbound LAN rules across Private & Public profiles
	// (including FlClash/Mihomo/sing-box TUN Public adapters) strictly to local/private subnets.
	PrivateSubnetRemoteIPScope = "LocalSubnet,192.168.0.0/16,10.0.0.0/8,172.16.0.0/12,100.64.0.0/10"

	firewallRulesRegPath       = `SYSTEM\CurrentControlSet\Services\SharedAccess\Parameters\FirewallPolicy\FirewallRules`
	firewallPublicProfilePolicy = `SOFTWARE\Policies\Microsoft\WindowsFirewall\PublicProfile`
	firewallPrivateProfilePolicy = `SOFTWARE\Policies\Microsoft\WindowsFirewall\StandardProfile`
)

// FirewallStatus describes the current host firewall state for LAN access.
type FirewallStatus string

const (
	FirewallNotNeeded       FirewallStatus = "not_needed"
	FirewallOK              FirewallStatus = "ok"
	FirewallMissing         FirewallStatus = "missing"
	FirewallBlockedByPolicy FirewallStatus = "blocked_by_policy"
	FirewallDeclined        FirewallStatus = "declined"
)

var (
	errUACDeclined = errors.New("用户取消了防火墙管理员授权")

	shell32             = windows.NewLazySystemDLL("shell32.dll")
	procShellExecuteExW = shell32.NewProc("ShellExecuteExW")
)

type shellExecuteInfoW struct {
	cbSize       uint32
	fMask        uint32
	hwnd         uintptr
	lpVerb       *uint16
	lpFile       *uint16
	lpParameters *uint16
	lpDirectory  *uint16
	nShow        int32
	hInstApp     uintptr
	lpIDList     uintptr
	lpClass      *uint16
	hkeyClass    uintptr
	dwHotKey     uint32
	hIconMonitor uintptr
	hProcess     windows.Handle
}

const (
	seeMaskNoCloseProcess = 0x00000040
	swHide                = 0
	errorCancelled        = 1223
)

func currentCleanExecutable() (string, error) {
	exe, err := os.Executable()
	if err != nil {
		return "", err
	}
	if resolved, err := filepath.EvalSymlinks(exe); err == nil && resolved != "" {
		exe = resolved
	}
	return filepath.Clean(exe), nil
}

// InspectFirewallStatus performs a fast (<1ms), non-elevated, zero-window registry inspection
// of Windows Defender Firewall rules for the current executable and tcpPort.
// Respects existing user/admin Block rules and enterprise Group Policy local-rule restrictions.
func InspectFirewallStatus(tcpPort int) FirewallStatus {
	if tcpPort <= 0 || tcpPort > 65535 {
		return FirewallNotNeeded
	}
	exePath, err := currentCleanExecutable()
	if err != nil {
		return FirewallMissing
	}
	return inspectFirewallStatusForExe(exePath, tcpPort)
}

func inspectFirewallStatusForExe(exePath string, tcpPort int) FirewallStatus {
	if isLocalFirewallMergeDisabledByGPO() {
		return FirewallBlockedByPolicy
	}

	k, err := registry.OpenKey(registry.LOCAL_MACHINE, firewallRulesRegPath, registry.QUERY_VALUE)
	if err != nil {
		return FirewallMissing
	}
	defer k.Close()

	names, err := k.ReadValueNames(-1)
	if err != nil {
		return FirewallMissing
	}

	var rawRules []string
	lowExe := strings.ToLower(filepath.Clean(exePath))
	for _, name := range names {
		val, _, err := k.GetStringValue(name)
		if err != nil || val == "" {
			continue
		}
		if strings.Contains(strings.ToLower(val), lowExe) {
			rawRules = append(rawRules, val)
		}
	}

	return evaluateFirewallRuleStrings(rawRules, exePath, tcpPort, discovery.DefaultPort)
}

func isLocalFirewallMergeDisabledByGPO() bool {
	for _, p := range []string{firewallPublicProfilePolicy, firewallPrivateProfilePolicy} {
		k, err := registry.OpenKey(registry.LOCAL_MACHINE, p, registry.QUERY_VALUE)
		if err != nil {
			continue
		}
		v, _, err := k.GetIntegerValue("AllowLocalPolicyMerge")
		_ = k.Close()
		if err == nil && v == 0 {
			return true
		}
	}
	return false
}

// evaluateFirewallRuleStrings parses serialized Windows Firewall rule strings for exePath.
// Exported within package for deterministic table-driven unit tests.
func evaluateFirewallRuleStrings(rules []string, exePath string, tcpPort, udpPort int) FirewallStatus {
	cleanExe := filepath.Clean(exePath)
	tcpPortStr := strconv.Itoa(tcpPort)
	udpPortStr := strconv.Itoa(udpPort)

	hasTCPAllow := false
	hasUDPAllow := false

	for _, raw := range rules {
		fields := parseFirewallRuleFields(raw)
		if !strings.EqualFold(fields["active"], "TRUE") {
			continue
		}
		if !strings.EqualFold(fields["dir"], "In") {
			continue
		}
		appVal := filepath.Clean(os.ExpandEnv(fields["app"]))
		if !strings.EqualFold(appVal, cleanExe) {
			continue
		}

		action := strings.ToLower(fields["action"])
		proto := fields["protocol"] // "6" = TCP, "17" = UDP, "" = Any
		lport := fields["lport"]    // "" or "18492"

		if action == "block" {
			// Respect user/admin Block rules: if an active inbound Block rule covers our TCP or UDP port, do NOT overwrite it.
			if (proto == "" || proto == "6") && portFieldMatches(lport, tcpPortStr) {
				return FirewallBlockedByPolicy
			}
			if (proto == "" || proto == "17") && portFieldMatches(lport, udpPortStr) {
				return FirewallBlockedByPolicy
			}
			continue
		}

		if action != "allow" {
			continue
		}

		// Must cover both Private and Public profiles so TUN virtual adapters classified as Public do not block LAN traffic.
		if !profilesCoverPrivateAndPublic(fields["profiles"]) {
			continue
		}
		// Must restrict remote IPv4 scope (never count an unrestricted world-open rule as compliant unless named by user;
		// our managed rule always sets RA4=LocalSubnet + private CIDRs).
		if strings.TrimSpace(fields["ra4"]) == "" &&
			(strings.EqualFold(fields["name"], FirewallRuleNameTCP) || strings.EqualFold(fields["name"], FirewallRuleNameUDP)) {
			continue
		}

		if (proto == "" || proto == "6") && portFieldMatches(lport, tcpPortStr) {
			hasTCPAllow = true
		}
		if (proto == "" || proto == "17") && portFieldMatches(lport, udpPortStr) {
			hasUDPAllow = true
		}
	}

	if hasTCPAllow && hasUDPAllow {
		return FirewallOK
	}
	return FirewallMissing
}

func parseFirewallRuleFields(raw string) map[string]string {
	out := make(map[string]string, 12)
	var profiles []string
	var ra4 []string
	for _, seg := range strings.Split(raw, "|") {
		kv := strings.SplitN(seg, "=", 2)
		if len(kv) != 2 {
			continue
		}
		k := strings.ToLower(strings.TrimSpace(kv[0]))
		v := strings.TrimSpace(kv[1])
		switch k {
		case "profile":
			profiles = append(profiles, strings.ToLower(v))
		case "ra4":
			ra4 = append(ra4, v)
		default:
			out[k] = v
		}
	}
	out["profiles"] = strings.Join(profiles, ",")
	out["ra4"] = strings.Join(ra4, ",")
	return out
}

func profilesCoverPrivateAndPublic(joined string) bool {
	if joined == "" {
		// Omitted Profile= in Windows Firewall rule serialization means "All profiles" (Domain, Private, Public).
		return true
	}
	hasPriv := false
	hasPub := false
	for _, p := range strings.Split(joined, ",") {
		switch strings.TrimSpace(p) {
		case "private":
			hasPriv = true
		case "public":
			hasPub = true
		case "all", "any":
			return true
		}
	}
	return hasPriv && hasPub
}

func portFieldMatches(lport, want string) bool {
	if lport == "" || strings.EqualFold(lport, "any") {
		return true
	}
	for _, tok := range strings.Split(lport, ",") {
		if strings.TrimSpace(tok) == want {
			return true
		}
	}
	return false
}

func readAllFirewallRuleStrings() ([]string, error) {
	k, err := registry.OpenKey(registry.LOCAL_MACHINE, firewallRulesRegPath, registry.QUERY_VALUE)
	if err != nil {
		return nil, err
	}
	defer k.Close()

	names, err := k.ReadValueNames(-1)
	if err != nil {
		return nil, err
	}
	out := make([]string, 0, len(names))
	for _, name := range names {
		val, _, valErr := k.GetStringValue(name)
		if valErr == nil && val != "" {
			out = append(out, val)
		}
	}
	return out, nil
}

type managedFirewallUpdatePlan struct {
	DeleteTCPPorts []string
	DeleteUDPPorts []string
	AddTCP         bool
	AddUDP         bool
	Blocked        bool
}

// planManagedFirewallRuleUpdate determines which existing rules may be safely deleted and added.
// Ownership invariant:
//   - Rules for any other executable (or empty App=) are NEVER deleted.
//   - Same-name rules even for exePath that lack Desc=FirewallManagedRuleDesc (user/admin-authored)
//     are NEVER deleted.
//   - Only verifiably self-managed rules (App=exePath + Action=Allow + Desc=FirewallManagedRuleDesc)
//     whose port/profile/remote-subnet no longer matches are scheduled for scoped deletion.
func planManagedFirewallRuleUpdate(allRules []string, exePath string, tcpPort, udpPort int) managedFirewallUpdatePlan {
	cleanExe := filepath.Clean(exePath)
	if evaluateFirewallRuleStrings(allRules, cleanExe, tcpPort, udpPort) == FirewallBlockedByPolicy {
		return managedFirewallUpdatePlan{Blocked: true}
	}

	tcpPortStr := strconv.Itoa(tcpPort)
	udpPortStr := strconv.Itoa(udpPort)

	hasCompliantTCP := false
	hasCompliantUDP := false
	var delTCP []string
	var delUDP []string
	seenTCP := map[string]bool{}
	seenUDP := map[string]bool{}

	for _, raw := range allRules {
		fields := parseFirewallRuleFields(raw)
		if !strings.EqualFold(fields["dir"], "In") {
			continue
		}
		appVal := filepath.Clean(os.ExpandEnv(fields["app"]))
		if !strings.EqualFold(appVal, cleanExe) {
			continue
		}
		if !strings.EqualFold(fields["action"], "allow") {
			continue
		}

		proto := fields["protocol"]
		lport := strings.TrimSpace(fields["lport"])
		active := strings.EqualFold(fields["active"], "TRUE")
		profilesOK := profilesCoverPrivateAndPublic(fields["profiles"])
		hasRA4 := strings.TrimSpace(fields["ra4"]) != ""
		isManagedTCP := strings.EqualFold(fields["name"], FirewallRuleNameTCP) && fields["desc"] == FirewallManagedRuleDesc && proto == "6"
		isManagedUDP := strings.EqualFold(fields["name"], FirewallRuleNameUDP) && fields["desc"] == FirewallManagedRuleDesc && proto == "17"

		if active && profilesOK {
			isNamedManaged := strings.EqualFold(fields["name"], FirewallRuleNameTCP) || strings.EqualFold(fields["name"], FirewallRuleNameUDP)
			if (!isNamedManaged || hasRA4) && (proto == "" || proto == "6") && portFieldMatches(lport, tcpPortStr) {
				hasCompliantTCP = true
			}
			if (!isNamedManaged || hasRA4) && (proto == "" || proto == "17") && portFieldMatches(lport, udpPortStr) {
				hasCompliantUDP = true
			}
		}

		if isManagedTCP {
			exactCurrent := active && profilesOK && hasRA4 && lport == tcpPortStr
			if !exactCurrent && !seenTCP[lport] {
				seenTCP[lport] = true
				delTCP = append(delTCP, lport)
			}
		}
		if isManagedUDP {
			exactCurrent := active && profilesOK && hasRA4 && lport == udpPortStr
			if !exactCurrent && !seenUDP[lport] {
				seenUDP[lport] = true
				delUDP = append(delUDP, lport)
			}
		}
	}

	return managedFirewallUpdatePlan{
		DeleteTCPPorts: delTCP,
		DeleteUDPPorts: delUDP,
		AddTCP:         !hasCompliantTCP || len(delTCP) > 0,
		AddUDP:         !hasCompliantUDP || len(delUDP) > 0,
	}
}

// ApplyManagedFirewallRulesInElevatedProcess updates ONLY Fy1OTP's verifiably self-managed firewall rules
// for the running os.Executable() via System32\netsh.exe (invoked by `fy1otp-desktop.exe --ensure-firewall`).
// Preserves all non-managed rules (including same-named rules for other programs or user/admin custom rules).
func ApplyManagedFirewallRulesInElevatedProcess(tcpPort int) error {
	if tcpPort <= 0 || tcpPort > 65535 {
		return fmt.Errorf("invalid firewall TCP port %d", tcpPort)
	}
	if isLocalFirewallMergeDisabledByGPO() {
		return errors.New("Windows 防火墙组策略禁止合并本地规则")
	}
	exePath, err := currentCleanExecutable()
	if err != nil {
		return fmt.Errorf("resolve executable path: %w", err)
	}
	allRules, _ := readAllFirewallRuleStrings()
	plan := planManagedFirewallRuleUpdate(allRules, exePath, tcpPort, discovery.DefaultPort)
	if plan.Blocked {
		return errors.New("存在针对当前程序的阻止规则, 拒绝覆盖管理员策略")
	}

	sysDir, err := windows.GetSystemDirectory()
	if err != nil || sysDir == "" {
		return fmt.Errorf("resolve Windows system32 directory: %w", err)
	}
	netshPath := filepath.Join(sysDir, "netsh.exe")

	runNetsh := func(ignoreErr bool, args ...string) error {
		cmd := exec.Command(netshPath, args...)
		cmd.SysProcAttr = &syscall.SysProcAttr{HideWindow: true}
		out, runErr := cmd.CombinedOutput()
		if runErr != nil && !ignoreErr {
			return fmt.Errorf("netsh %s failed: %w (%s)", strings.Join(args, " "), runErr, strings.TrimSpace(string(out)))
		}
		return nil
	}

	// 1. Delete ONLY verifiably self-managed stale rules scoped strictly by program + dir + protocol (+ localport).
	for _, oldPort := range plan.DeleteTCPPorts {
		args := []string{
			"advfirewall", "firewall", "delete", "rule",
			"name=" + FirewallRuleNameTCP,
			"dir=in",
			"program=" + exePath,
			"protocol=TCP",
		}
		if oldPort != "" {
			args = append(args, "localport="+oldPort)
		}
		_ = runNetsh(true, args...)
	}
	for _, oldPort := range plan.DeleteUDPPorts {
		args := []string{
			"advfirewall", "firewall", "delete", "rule",
			"name=" + FirewallRuleNameUDP,
			"dir=in",
			"program=" + exePath,
			"protocol=UDP",
		}
		if oldPort != "" {
			args = append(args, "localport="+oldPort)
		}
		_ = runNetsh(true, args...)
	}

	// 2. Add private-subnet-scoped inbound Allow rules with self-managed description tag.
	if plan.AddTCP {
		if err := runNetsh(
			false,
			"advfirewall", "firewall", "add", "rule",
			"name="+FirewallRuleNameTCP,
			"description="+FirewallManagedRuleDesc,
			"dir=in",
			"action=allow",
			"enable=yes",
			"profile=any",
			"program="+exePath,
			"protocol=TCP",
			"localport="+strconv.Itoa(tcpPort),
			"remoteip="+PrivateSubnetRemoteIPScope,
		); err != nil {
			return err
		}
	}

	if plan.AddUDP {
		if err := runNetsh(
			false,
			"advfirewall", "firewall", "add", "rule",
			"name="+FirewallRuleNameUDP,
			"description="+FirewallManagedRuleDesc,
			"dir=in",
			"action=allow",
			"enable=yes",
			"profile=any",
			"program="+exePath,
			"protocol=UDP",
			"localport="+strconv.Itoa(discovery.DefaultPort),
			"remoteip="+PrivateSubnetRemoteIPScope,
		); err != nil {
			return err
		}
	}

	return nil
}

// RequestFirewallRulesElevation triggers a single UAC prompt ("runas") executing the current
// fy1otp-desktop.exe binary with `--ensure-firewall --firewall-tcp-port <tcpPort>`, waits up to 25s,
// and re-verifies actual effective firewall status from registry.
func RequestFirewallRulesElevation(tcpPort int) (FirewallStatus, error) {
	st := InspectFirewallStatus(tcpPort)
	if st == FirewallOK || st == FirewallNotNeeded {
		return st, nil
	}
	if st == FirewallBlockedByPolicy {
		return st, errors.New("Windows 防火墙存在针对当前程序的阻止策略或组策略限制, 请在系统防火墙中手动放行")
	}

	exePath, err := currentCleanExecutable()
	if err != nil {
		return FirewallMissing, err
	}

	verbPtr, _ := windows.UTF16PtrFromString("runas")
	filePtr, err := windows.UTF16PtrFromString(exePath)
	if err != nil {
		return FirewallMissing, err
	}
	params := fmt.Sprintf("--ensure-firewall --firewall-tcp-port %d", tcpPort)
	paramPtr, err := windows.UTF16PtrFromString(params)
	if err != nil {
		return FirewallMissing, err
	}

	info := shellExecuteInfoW{
		cbSize:       uint32(unsafe.Sizeof(shellExecuteInfoW{})),
		fMask:        seeMaskNoCloseProcess,
		lpVerb:       verbPtr,
		lpFile:       filePtr,
		lpParameters: paramPtr,
		nShow:        swHide,
	}

	ret, _, callErr := procShellExecuteExW.Call(uintptr(unsafe.Pointer(&info)))
	if ret == 0 {
		if errno, ok := callErr.(syscall.Errno); ok && uintptr(errno) == errorCancelled {
			return FirewallDeclined, errUACDeclined
		}
		return FirewallMissing, fmt.Errorf("无法拉起防火墙管理员授权: %w", callErr)
	}
	if info.hProcess != 0 {
		defer windows.CloseHandle(info.hProcess)
		waitRes, _ := windows.WaitForSingleObject(info.hProcess, 25_000)
		if waitRes == uint32(windows.WAIT_TIMEOUT) {
			return InspectFirewallStatus(tcpPort), errors.New("防火墙配置等待超时")
		}
		var exitCode uint32
		if err := windows.GetExitCodeProcess(info.hProcess, &exitCode); err == nil && exitCode != 0 {
			return InspectFirewallStatus(tcpPort), fmt.Errorf("防火墙规则写入未完成 (退出码 %d)", exitCode)
		}
	}

	after := InspectFirewallStatus(tcpPort)
	if after != FirewallOK {
		return after, errors.New("防火墙规则写入后未在有效策略中生效, 请检查系统安全软件或组策略")
	}
	return FirewallOK, nil
}

const soExclusiveAddrUse = ^windows.SO_REUSEADDR

// probeExclusiveTCP checks whether addr is genuinely unoccupied across all overlapping
// wildcard/specific interface bindings on Windows using SO_EXCLUSIVEADDRUSE, closing
// immediately without accepting connections so subsequent same-port hot-rebinds remain fast.
func probeExclusiveTCP(network, addr string) error {
	lc := net.ListenConfig{
		Control: func(_, _ string, c syscall.RawConn) error {
			var sockErr error
			if err := c.Control(func(fd uintptr) {
				sockErr = windows.SetsockoptInt(windows.Handle(fd), windows.SOL_SOCKET, soExclusiveAddrUse, 1)
			}); err != nil {
				return err
			}
			return sockErr
		},
	}
	ln, err := lc.Listen(context.Background(), network, addr)
	if err != nil {
		return err
	}
	return ln.Close()
}
