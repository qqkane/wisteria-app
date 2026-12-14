package core

import (
	"os"
	"path/filepath"
	"testing"
)

func TestEngineDefaultsXray(t *testing.T) {
	// Fresh install: no saved choices — xray across the family.
	fresh := Settings{}
	fresh.defaults()
	for name, v := range map[string]string{
		"ss": fresh.CoreSS, "vmess": fresh.CoreVmess,
		"vless": fresh.CoreVless, "trojan": fresh.CoreTrojan,
	} {
		if v != "xray" {
			t.Errorf("fresh %s engine = %q, want xray", name, v)
		}
	}

	// Settings saved by pre-1.1.3 builds: explicit "sing-box" values that
	// were just the old default — migrate once to xray.
	old := Settings{CoreSS: "sing-box", CoreVmess: "sing-box",
		CoreVless: "sing-box", CoreTrojan: "sing-box", MPCore: "sing-box"}
	old.defaults()
	if old.CoreSS != "xray" || old.CoreVmess != "xray" ||
		old.CoreVless != "xray" || old.CoreTrojan != "xray" || old.MPCore != "xray" {
		t.Errorf("old-default settings must migrate to xray, got ss=%q vmess=%q vless=%q trojan=%q mp=%q",
			old.CoreSS, old.CoreVmess, old.CoreVless, old.CoreTrojan, old.MPCore)
	}
	if !old.EnginesXrayMigration {
		t.Error("migration must set the one-shot marker")
	}

	// After the marker, a deliberate sing-box choice is never touched again.
	kept := Settings{CoreSS: "sing-box", CoreVmess: "xray", EnginesXrayMigration: true}
	kept.defaults()
	if kept.CoreSS != "sing-box" {
		t.Errorf("post-migration sing-box choice must be kept, got %q", kept.CoreSS)
	}
	if kept.CoreVmess != "xray" {
		t.Errorf("post-migration xray choice must be kept, got %q", kept.CoreVmess)
	}
}

func TestIntlsShapingV3Migration(t *testing.T) {
	// Fresh install: zero-value Settings migrates once to intls_shaping = true.
	fresh := Settings{}
	fresh.defaults()
	if !fresh.IntlsShaping || !fresh.IntlsShapingV3Migration {
		t.Fatalf("fresh defaults must enable intls_shaping and set marker: %+v", fresh)
	}

	// Upgrading v2.x settings with persisted intls_shaping=false: flips once to true.
	old := Settings{IntlsShaping: false}
	old.defaults()
	if !old.IntlsShaping || !old.IntlsShapingV3Migration {
		t.Fatalf("v2.x upgrade must enable intls_shaping once: %+v", old)
	}

	// Post-migration deliberate disable must be preserved.
	kept := Settings{IntlsShaping: false, IntlsShapingV3Migration: true}
	kept.defaults()
	if kept.IntlsShaping {
		t.Fatal("post-migration explicit intls_shaping=false must be preserved")
	}

	// Service LoadSettings + SaveSettings preserves migration marker even if UI omits it.
	dataDir := t.TempDir()
	if err := os.WriteFile(filepath.Join(dataDir, "settings.json"), []byte(`{"intls_shaping": false}`), 0o600); err != nil {
		t.Fatal(err)
	}
	svc := NewService(Dirs{Data: dataDir, Runtime: t.TempDir()}, NewLogRing(16), nil)
	loaded := svc.LoadSettings()
	if !loaded.IntlsShaping || !loaded.IntlsShapingV3Migration {
		t.Fatalf("LoadSettings did not migrate v2.x settings: %+v", loaded)
	}
	saved := svc.SaveSettings(Settings{IntlsShaping: false})
	if saved.IntlsShaping || !saved.IntlsShapingV3Migration {
		t.Fatalf("SaveSettings must preserve marker and keep explicit false: %+v", saved)
	}
}
