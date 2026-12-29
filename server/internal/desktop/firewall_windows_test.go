//go:build windows

package desktop

import "testing"

func TestEvaluateFirewallRuleStrings(t *testing.T) {
	const exe = `C:\Apps\Fy1 OTP\fy1otp-desktop.exe`

	goodTCP := `v2.33|Action=Allow|Active=TRUE|Dir=In|Protocol=6|LPort=18492|RA4=LocalSubnet|RA4=192.168.0.0/16|App=c:\apps\fy1 otp\fy1otp-desktop.exe|Name=Fy1OTP LAN Relay (TCP)|`
	goodUDP := `v2.33|Action=Allow|Active=TRUE|Dir=In|Protocol=17|LPort=18493|RA4=LocalSubnet|RA4=192.168.0.0/16|App=C:\Apps\Fy1 OTP\fy1otp-desktop.exe|Name=Fy1OTP LAN Discovery (UDP)|`

	if st := evaluateFirewallRuleStrings([]string{goodTCP, goodUDP}, exe, 18492, 18493); st != FirewallOK {
		t.Fatalf("expected FirewallOK when both TCP and UDP private-subnet rules cover all profiles, got %s", st)
	}

	// Missing UDP rule -> FirewallMissing.
	if st := evaluateFirewallRuleStrings([]string{goodTCP}, exe, 18492, 18493); st != FirewallMissing {
		t.Fatalf("expected FirewallMissing when UDP rule is missing, got %s", st)
	}

	// Private-only rule (missing Public profile needed when FlClash TUN virtual adapter is active) -> FirewallMissing.
	privateOnlyTCP := `v2.33|Action=Allow|Active=TRUE|Dir=In|Protocol=6|Profile=Private|LPort=18492|RA4=LocalSubnet|App=C:\Apps\Fy1 OTP\fy1otp-desktop.exe|Name=Fy1OTP LAN Relay (TCP)|`
	if st := evaluateFirewallRuleStrings([]string{privateOnlyTCP, goodUDP}, exe, 18492, 18493); st != FirewallMissing {
		t.Fatalf("expected FirewallMissing when TCP rule only covers Private profile, got %s", st)
	}

	// Pre-existing user/admin Block rule MUST take precedence and return FirewallBlockedByPolicy.
	adminBlock := `v2.33|Action=Block|Active=TRUE|Dir=In|Protocol=6|Profile=Public|App=C:\Apps\Fy1 OTP\fy1otp-desktop.exe|Name=Custom Block|`
	if st := evaluateFirewallRuleStrings([]string{goodTCP, goodUDP, adminBlock}, exe, 18492, 18493); st != FirewallBlockedByPolicy {
		t.Fatalf("expected FirewallBlockedByPolicy when an active Block rule exists, got %s", st)
	}

	// Managed rule lacking RA4 remote-subnet restriction must NOT be counted as compliant.
	unrestrictedTCP := `v2.33|Action=Allow|Active=TRUE|Dir=In|Protocol=6|LPort=18492|App=C:\Apps\Fy1 OTP\fy1otp-desktop.exe|Name=Fy1OTP LAN Relay (TCP)|`
	if st := evaluateFirewallRuleStrings([]string{unrestrictedTCP, goodUDP}, exe, 18492, 18493); st != FirewallMissing {
		t.Fatalf("expected FirewallMissing when managed rule has empty RA4 restriction, got %s", st)
	}
}

func TestPlanManagedFirewallRuleUpdatePreservesNonManagedSameNameRules(t *testing.T) {
	const exe = `C:\Apps\Fy1 OTP\fy1otp-desktop.exe`
	const otherExe = `D:\OtherApp\relay.exe`

	// 1. Same-named rules belonging to another executable or lacking self-managed Desc tag MUST NEVER be deleted!
	otherAppSameName := `v2.33|Action=Allow|Active=TRUE|Dir=In|Protocol=6|LPort=18492|RA4=LocalSubnet|App=` + otherExe + `|Name=Fy1OTP LAN Relay (TCP)|`
	adminCustomSameName := `v2.33|Action=Allow|Active=TRUE|Dir=In|Protocol=6|Profile=Private|LPort=9999|RA4=LocalSubnet|App=` + exe + `|Name=Fy1OTP LAN Relay (TCP)|Desc=Admin Custom Rule|`

	plan1 := planManagedFirewallRuleUpdate([]string{otherAppSameName, adminCustomSameName}, exe, 18492, 18493)
	if plan1.Blocked {
		t.Fatalf("unexpected Blocked in plan1")
	}
	if len(plan1.DeleteTCPPorts) != 0 || len(plan1.DeleteUDPPorts) != 0 {
		t.Fatalf("non-managed same-name rules MUST NOT be deleted, got delTCP=%v delUDP=%v", plan1.DeleteTCPPorts, plan1.DeleteUDPPorts)
	}
	if !plan1.AddTCP || !plan1.AddUDP {
		t.Fatalf("expected AddTCP=true AddUDP=true when no compliant rule exists for exe, got %+v", plan1)
	}

	// 2. Verifiably self-managed rule (App=exe + Desc=FirewallManagedRuleDesc) on old port 18492 updates cleanly to 19500,
	//    while compliant UDP 18493 and otherAppSameName remain untouched!
	selfManagedOldTCP := `v2.33|Action=Allow|Active=TRUE|Dir=In|Protocol=6|LPort=18492|RA4=LocalSubnet|App=` + exe + `|Name=Fy1OTP LAN Relay (TCP)|Desc=` + FirewallManagedRuleDesc + `|`
	selfManagedUDP := `v2.33|Action=Allow|Active=TRUE|Dir=In|Protocol=17|LPort=18493|RA4=LocalSubnet|App=` + exe + `|Name=Fy1OTP LAN Discovery (UDP)|Desc=` + FirewallManagedRuleDesc + `|`

	plan2 := planManagedFirewallRuleUpdate([]string{otherAppSameName, adminCustomSameName, selfManagedOldTCP, selfManagedUDP}, exe, 19500, 18493)
	if len(plan2.DeleteTCPPorts) != 1 || plan2.DeleteTCPPorts[0] != "18492" {
		t.Fatalf("expected ONLY self-managed old port 18492 scheduled for scoped delete, got %v", plan2.DeleteTCPPorts)
	}
	if len(plan2.DeleteUDPPorts) != 0 || plan2.AddUDP {
		t.Fatalf("expected already-compliant self-managed UDP rule not to be churned, got %+v", plan2)
	}
	if !plan2.AddTCP {
		t.Fatalf("expected AddTCP=true for new port 19500")
	}
}
