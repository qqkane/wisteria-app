package core

import (
	"archive/tar"
	"archive/zip"
	"compress/gzip"
	"net/http"
	"os"
	"path/filepath"
	"runtime"
	"strings"
	"testing"
	"time"
)

func TestCompareVersions(t *testing.T) {
	cases := []struct {
		a, b string
		want int
	}{
		{"0.6.8", "0.6.9", -1},
		{"v0.6.9", "0.6.9", 0},
		{"0.10.0", "0.9.5", 1},
		{"1.12.14", "1.12.14", 0},
		{"1.12", "1.12.0", 0},     // missing parts pad with zero
		{"25.8.29", "1.99.99", 1}, // date-style xray versions compare numerically
		{"0.6.8", "0.6.10", -1},
		{"2.1.4-rc.1", "2.1.4", -1},
		{"2.1.4-rc.1", "2.1.4-rc.2", -1},
		{"2.1.4-rc.1", "2.1.3", 1},
		{"v2.1.4-rc.1", "2.1.4-rc.1", 0},
	}
	for _, c := range cases {
		if got := CompareVersions(c.a, c.b); got != c.want {
			t.Errorf("CompareVersions(%q, %q) = %d, want %d", c.a, c.b, got, c.want)
		}
	}
}

func TestProbeVersionParsing(t *testing.T) {
	// The regex powering probeVersion, against real output shapes.
	for out, want := range map[string]string{
		"sing-box version 1.12.14\n\nEnvironment: go1.24": "1.12.14",
		"Xray 25.8.29 (Xray, Penetrates All.)":            "25.8.29",
		"Wisteria client v0.7.1 (abc123)":                 "0.7.1",
		"wisteria-client v2.1.3-rc.1 (linux/amd64)":       "2.1.3-rc.1",
		"no version here":                                 "",
	} {
		if got := versionToken.FindString(out); got != want && trimV(got) != want {
			t.Errorf("token(%q) = %q, want %q", out, got, want)
		}
	}
}

func trimV(s string) string {
	if len(s) > 0 && s[0] == 'v' {
		return s[1:]
	}
	return s
}

func TestPickCoreAsset(t *testing.T) {
	assets := []ghAsset{
		{Name: "sing-box-1.12.14-linux-amd64.tar.gz", URL: "u3"},
		{Name: "sing-box-1.12.14-windows-arm64.zip"},
		{Name: "sing-box-1.12.14-windows-amd64.zip", URL: "u1"},
		{Name: "SFA-1.12.14.apk"},
	}
	wantSing := "u1"
	if runtime.GOOS != "windows" {
		wantSing = "u3"
	}
	a, err := pickCoreAsset("sing-box", assets)
	if err != nil || a.URL != wantSing {
		t.Fatalf("sing-box asset = %v, %v (want %s)", a, err, wantSing)
	}
	xr := []ghAsset{
		{Name: "Xray-linux-64.zip", URL: "u4"},
		{Name: "Xray-windows-64.zip", URL: "u2"},
		{Name: "Xray-windows-32.zip"},
	}
	wantXr := "u2"
	if runtime.GOOS != "windows" {
		wantXr = "u4"
	}
	a, err = pickCoreAsset("xray", xr)
	if err != nil || a.URL != wantXr {
		t.Fatalf("xray asset = %v, %v (want %s)", a, err, wantXr)
	}
	if _, err := pickCoreAsset("xray", assets[:0]); err == nil {
		t.Fatal("empty asset list must error")
	}
}

// writeTar builds a real .tar.gz fixture with the given entries.
func writeTar(t *testing.T, path string, entries ...[2]string) {
	t.Helper()
	f, err := os.Create(path)
	if err != nil {
		t.Fatal(err)
	}
	defer f.Close()
	gz := gzip.NewWriter(f)
	defer gz.Close()
	tw := tar.NewWriter(gz)
	defer tw.Close()
	for _, e := range entries {
		if err := tw.WriteHeader(&tar.Header{Name: e[0], Mode: 0o755, Size: int64(len(e[1])), Typeflag: tar.TypeReg}); err != nil {
			t.Fatal(err)
		}
		if _, err := tw.Write([]byte(e[1])); err != nil {
			t.Fatal(err)
		}
	}
}

func TestTarExtract(t *testing.T) {
	dir := t.TempDir()
	arc := filepath.Join(dir, "sb.tar.gz")
	writeTar(t, arc,
		[2]string{"sing-box-1.12.14/sing-box", "BINARY"},
		[2]string{"sing-box-1.12.14/README.md", "readme"},
	)
	out, err := tarExtract(arc, dir, "/sing-box")
	if err != nil || len(out) != 1 || filepath.Base(out[0]) != "sing-box" {
		t.Fatalf("tarExtract = %v, %v", out, err)
	}
	b, err := os.ReadFile(out[0])
	if err != nil || string(b) != "BINARY" {
		t.Fatalf("content = %q, %v", b, err)
	}

	// A "../evil" entry must not escape the extraction dir: like
	// zipExtract, the entry is written flat by its base name.
	bad := filepath.Join(dir, "bad.tar.gz")
	writeTar(t, bad, [2]string{"../evil", "x"}, [2]string{"deep/dir/evil", "y"})
	out2, err := tarExtract(bad, dir, "/evil")
	if err != nil || len(out2) != 2 {
		t.Fatalf("tarExtract slip = %v, %v", out2, err)
	}
	for _, got := range out2 {
		if filepath.Dir(got) != dir {
			t.Fatalf("entry escaped the dir: %s", got)
		}
	}
}

// --- wisteria core channel (release-assets CI layout) --------------------

func TestCoreBinaryMapping(t *testing.T) {
	for name, want := range map[string]string{
		"wisteria": "wisteria-client",
		"sing-box": "sing-box",
		"xray":     "xray",
	} {
		if got := coreBinary(name); got != want {
			t.Errorf("coreBinary(%q) = %q, want %q", name, got, want)
		}
	}
}

func TestPickCoreAssetWisteria(t *testing.T) {
	assets := []ghAsset{
		{Name: "wisteria-server-linux-amd64.zip"},
		{Name: "wisteria-client-linux-amd64.zip", URL: "wl"},
		{Name: "wisteria-client-windows-amd64.zip", URL: "ww"},
		{Name: "wisteria-client-linux-arm64.zip"},
	}
	want := "ww"
	if runtime.GOOS != "windows" {
		if runtime.GOARCH != "amd64" {
			t.Skip("asset fixture covers amd64 only")
		}
		want = "wl"
	}
	a, err := pickCoreAsset("wisteria", assets)
	if err != nil || a.URL != want {
		t.Fatalf("wisteria asset = %v, %v (want %s)", a, err, want)
	}
	if _, err := pickCoreAsset("wisteria", assets[:1]); err == nil {
		t.Fatal("asset list without the client archive must error")
	}
}

func TestZipExtractWisteriaLayout(t *testing.T) {
	// The release-assets CI job zips the binary at the archive ROOT; the
	// updater must find it with the "/"+coreBinary(name)+exeSuffix filter.
	dir := t.TempDir()
	zp := filepath.Join(dir, "wisteria-client-windows-amd64.zip")
	f, err := os.Create(zp)
	if err != nil {
		t.Fatal(err)
	}
	w := zip.NewWriter(f)
	bin := "wisteria-client" + exeSuffix
	fw, err := w.Create(bin)
	if err != nil {
		t.Fatal(err)
	}
	fw.Write([]byte("fake-binary"))
	if err := w.Close(); err != nil {
		t.Fatal(err)
	}
	f.Close()

	out := t.TempDir()
	staged, err := extractArchive(zp, out, "/"+bin)
	if err != nil {
		t.Fatalf("extractArchive: %v", err)
	}
	if len(staged) != 1 || filepath.Base(staged[0]) != bin {
		t.Fatalf("staged = %v, want exactly %s", staged, bin)
	}
}

// TestPickSingBoxAssetVariants: the release lists the legacy-windows-7 and
// fips builds next to the normal one, and their names contain the plain
// platform string. Picking either of them silently installed a core that
// cannot talk to current servers.
func TestPickSingBoxAssetVariants(t *testing.T) {
	win := []ghAsset{
		{Name: "sing-box-1.14.0-windows-amd64-legacy-windows-7.zip", URL: "legacy"},
		{Name: "sing-box-1.14.0-windows-amd64-fips.zip", URL: "fips"},
		{Name: "sing-box-1.14.0-windows-arm64.zip", URL: "arm"},
		{Name: "sing-box-1.14.0-windows-amd64.zip", URL: "plain"},
	}
	a, err := pickSingBoxAsset("windows", win)
	if err != nil || a.URL != "plain" {
		t.Fatalf("windows asset = %v, %v (want plain)", a, err)
	}
	linux := []ghAsset{
		{Name: "sing-box-1.14.0-linux-amd64-legacy.tar.gz", URL: "legacy"},
		{Name: "sing-box-1.14.0-linux-amd64.tar.gz", URL: "plain"},
		{Name: "sing-box-1.14.0-linux-arm64.tar.gz", URL: "arm"},
	}
	a, err = pickSingBoxAsset("linux", linux)
	if err != nil || a.URL != "plain" {
		t.Fatalf("linux asset = %v, %v (want plain)", a, err)
	}
	if _, err := pickSingBoxAsset("windows", []ghAsset{{Name: "SFA-1.14.0.apk"}}); err == nil {
		t.Fatal("an android-only release must error")
	}
}

// TestCorePathForNoDoubleSuffix: FindCore appends exeSuffix itself, so
// passing it "sing-box.exe" made Windows look for sing-box.exe.exe and
// report a perfectly installed core as missing.
func TestCorePathForNoDoubleSuffix(t *testing.T) {
	for _, name := range []string{"sing-box", "xray", "wisteria"} {
		lookup := coreLookupName(name)
		if lookup != coreBinary(name) {
			t.Fatalf("coreLookupName(%q) = %q", name, lookup)
		}
		if exeSuffix != "" && strings.HasSuffix(lookup, exeSuffix) {
			t.Fatalf("FindCore would receive the suffixed name %q and look for %q", lookup, lookup+exeSuffix)
		}
	}
	// An explicit path is returned verbatim: no suffix handling at all.
	explicit := filepath.Join(t.TempDir(), "sing-box"+exeSuffix)
	if got := corePathFor("sing-box", explicit); got != explicit {
		t.Fatalf("explicit path = %q, want %q", got, explicit)
	}
	// Whatever BinDir/FindCore resolve, the result must never end with the
	// suffix repeated.
	if got := corePathFor("sing-box", ""); exeSuffix != "" && strings.HasSuffix(got, exeSuffix+exeSuffix) {
		t.Fatalf("corePathFor returned a doubled suffix: %q", got)
	}
}

// The updater must not inherit HTTPS_PROXY from the app environment: that
// proxy is the app's own SOCKS bridge and is down while disconnected, which
// used to make every core download fail with "connection refused".
func TestReleaseClientBypassesEnvProxy(t *testing.T) {
	c := releaseHTTPClient(time.Second)
	tr, ok := c.Transport.(*http.Transport)
	if !ok {
		t.Fatalf("unexpected transport %T", c.Transport)
	}
	if tr.Proxy != nil {
		t.Fatal("release client must not use the environment proxy")
	}
}

// Regression: on an AppImage the writable core dir does not exist before
// the first download; copying the verified binary there must create it
// instead of failing with "no such file or directory".
func TestCopyFileCreatesParentDir(t *testing.T) {
	src := filepath.Join(t.TempDir(), "core")
	if err := os.WriteFile(src, []byte("binary"), 0o755); err != nil {
		t.Fatal(err)
	}
	dst := filepath.Join(t.TempDir(), "wisteria-desktop", "bin", "sing-box"+PendingSuffix)
	if err := copyFile(src, dst, 0o755); err != nil {
		t.Fatalf("copy into a fresh bin dir: %v", err)
	}
	if b, err := os.ReadFile(dst); err != nil || string(b) != "binary" {
		t.Fatalf("copied file = %q (%v)", b, err)
	}
	if runtime.GOOS != "windows" {
		st, err := os.Stat(dst)
		if err != nil {
			t.Fatal(err)
		}
		if st.Mode().Perm() != 0o755 {
			t.Fatalf("mode = %v, want 0755", st.Mode())
		}
	}
}

func TestApplyPendingCores(t *testing.T) {
	dir := t.TempDir()
	target := filepath.Join(dir, "sing-box"+exeSuffix)
	pending := target + PendingSuffix
	if err := os.WriteFile(target, []byte("old"), 0o755); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(pending, []byte("new"), 0o755); err != nil {
		t.Fatal(err)
	}
	applied := applyPendingCoresIn(dir)
	if len(applied) != 1 || applied[0] != filepath.Base(target) {
		t.Fatalf("applied = %v", applied)
	}
	if b, err := os.ReadFile(target); err != nil || string(b) != "new" {
		t.Fatalf("target = %q (%v), want the staged binary", b, err)
	}
	if _, err := os.Stat(pending); !os.IsNotExist(err) {
		t.Fatalf(".new file must be consumed, stat err = %v", err)
	}
	if b, err := os.ReadFile(target + ".old"); err != nil || string(b) != "old" {
		t.Fatalf("rollback copy = %q (%v)", b, err)
	}
	// Nothing staged: no-op.
	if got := applyPendingCoresIn(t.TempDir()); len(got) != 0 {
		t.Fatalf("empty dir applied = %v", got)
	}
}
