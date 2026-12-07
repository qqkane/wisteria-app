package core

// Third-party core updates (sing-box, xray) from their upstream GitHub
// releases. Only the copy in the app's own bin/ is replaced: an explicitly
// configured external path (e.g. pointing into v2rayN's directory) is never
// touched.

import (
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"regexp"
	"runtime"
	"strings"
)

const (
	repoSingBox  = "SagerNet/sing-box"
	repoXray     = "XTLS/Xray-core"
	repoWisteria = "qqkane/wisteria"
)

// BinDir is the app's own core directory — <exe dir>/bin when that is
// usable (Windows zip, tar.gz, plain installs). When the exe directory is
// not writable (an AppImage mounts its /tmp/.mount_* squashfs read-only)
// downloaded cores go to <user config>/wisteria-desktop/bin instead, next
// to the settings; FindCore searches both.
func BinDir() string {
	if exe, err := os.Executable(); err == nil {
		bin := filepath.Join(filepath.Dir(exe), "bin")
		if dirWritable(bin) {
			return bin
		}
	}
	base, err := os.UserConfigDir()
	if err != nil || base == "" {
		base = "."
	}
	return filepath.Join(base, "wisteria-desktop", "bin")
}

// dirWritable reports whether dir exists or can be created, and accepts
// writes. A mount-point check alone is not enough: squashfs stats fine and
// only fails on actual use.
func dirWritable(dir string) bool {
	if err := os.MkdirAll(dir, 0o755); err != nil {
		return false
	}
	probe := filepath.Join(dir, ".wisteria-writable")
	f, err := os.OpenFile(probe, os.O_CREATE|os.O_WRONLY, 0o600)
	if err != nil {
		return false
	}
	_ = f.Close()
	return os.Remove(probe) == nil
}

var versionToken = regexp.MustCompile(`v?\d+(?:\.\d+)+(?:-rc\.\d+|-alpha(?:\.\d+)?|-beta(?:\.\d+)?)?`)

// probeVersion runs `<core> version` and extracts the first version-looking
// token ("sing-box version 1.12.14", "Xray 25.8.29 ...").
func probeVersion(bin string) string {
	if bin == "" {
		return ""
	}
	out, err := runCoreOutput(bin, "version")
	if err != nil && out == "" {
		return ""
	}
	if m := versionToken.FindString(out); m != "" {
		return strings.TrimPrefix(m, "v")
	}
	return ""
}

// pickCoreAsset chooses the amd64 archive of a core release for the
// running platform (sing-box ships tar.gz for linux, zips for windows).
func pickCoreAsset(name string, assets []ghAsset) (ghAsset, error) {
	if name == "sing-box" {
		return pickSingBoxAsset(runtime.GOOS, assets)
	}
	for _, a := range assets {
		l := strings.ToLower(a.Name)
		switch name {
		case "xray":
			if !strings.HasSuffix(l, ".zip") {
				continue
			}
			if runtime.GOOS == "windows" && l == "xray-windows-64.zip" {
				return a, nil
			}
			if runtime.GOOS == "linux" && l == "xray-linux-64.zip" {
				return a, nil
			}
		case "wisteria":
			// release-assets CI job layout: wisteria-client-<goos>-<goarch>.zip
			// with the binary at the archive root (repo qqkane/wisteria).
			want := fmt.Sprintf("wisteria-client-%s-%s.zip", runtime.GOOS, runtime.GOARCH)
			if l == want {
				return a, nil
			}
		}
	}
	return ghAsset{}, fmt.Errorf("в релизе нет архива для %s amd64", runtime.GOOS)
}

// pickSingBoxAsset chooses the amd64 archive for goos. The exact platform
// suffix is checked first: the release also carries -legacy-windows-7 and
// -fips variants whose names contain the plain one as a substring. Split
// out of pickCoreAsset so the Windows choice is testable from any host.
func pickSingBoxAsset(goos string, assets []ghAsset) (ghAsset, error) {
	want := "-linux-amd64.tar.gz"
	if goos == "windows" {
		want = "-windows-amd64.zip"
	}
	for _, a := range assets {
		if strings.HasSuffix(strings.ToLower(a.Name), want) {
			return a, nil
		}
	}
	// Fallback for an unexpected naming scheme, still excluding the build
	// variants that must never be picked automatically.
	for _, a := range assets {
		l := strings.ToLower(a.Name)
		if goos == "windows" {
			if strings.HasSuffix(l, ".zip") && strings.Contains(l, "windows-amd64") &&
				!strings.Contains(l, "android") && !strings.Contains(l, "legacy") && !strings.Contains(l, "fips") {
				return a, nil
			}
		} else {
			if strings.HasSuffix(l, ".tar.gz") && strings.Contains(l, "linux-amd64") &&
				!strings.Contains(l, "android") && !strings.Contains(l, "fips") {
				return a, nil
			}
		}
	}
	return ghAsset{}, fmt.Errorf("в релизе нет архива для %s amd64", goos)
}

// coreBinary maps a core name to the binary file it ships: the wisteria
// core's updatable binary is wisteria-client(.exe), not <name>.exe.
func coreBinary(name string) string {
	if name == "wisteria" {
		return "wisteria-client"
	}
	return name
}

// coreRepo maps a core name to its upstream repository.
func coreRepo(name string) string {
	if name == "xray" {
		return repoXray
	}
	if name == "wisteria" {
		return repoWisteria
	}
	return repoSingBox
}

// CoreUpdateCheck looks up the latest upstream release for "sing-box" or
// "xray". The installed version (if the binary is resolvable) is probed to
// decide HasUpdate; an unprobeable binary leaves the choice to the user.
func CoreUpdateCheck(name, explicitPath string) (UpdateInfo, error) {
	info := UpdateInfo{}
	switch name {
	case "sing-box", "xray", "wisteria":
	default:
		return info, errors.New("неизвестное ядро")
	}
	repo := coreRepo(name)
	tag, assets, err := ghLatest(repo)
	if err != nil {
		return info, err
	}
	info.Latest = strings.TrimPrefix(tag, "v")
	asset, err := pickCoreAsset(name, assets)
	if err != nil {
		return info, err
	}
	info.AssetURL, info.AssetName = asset.URL, asset.Name
	info.zipID = asset.ID
	info.Digest = asset.Digest
	info.HasUpdate = true
	if path := corePathFor(name, explicitPath); path != "" {
		info.Current = probeVersion(path)
	}
	if info.Current != "" {
		info.HasUpdate = CompareVersions(info.Current, info.Latest) < 0
	}
	return info, nil
}

// coreLookupName is the bare name corePathFor hands to FindCore. FindCore
// appends exeSuffix itself, so this must never carry it.
func coreLookupName(name string) string { return coreBinary(name) }

// corePathFor resolves the binary whose version Check reports: the explicit
// path if set, else the app's own bin/ copy, else whatever FindCore finds.
func corePathFor(name, explicitPath string) string {
	if explicitPath != "" {
		return explicitPath
	}
	exe := coreBinary(name) + exeSuffix
	if bin := BinDir(); bin != "" {
		p := filepath.Join(bin, exe)
		if st, err := os.Stat(p); err == nil && !st.IsDir() {
			return p
		}
	}
	// FindCore appends exeSuffix itself; passing "sing-box.exe" made it
	// look for "sing-box.exe.exe" on Windows and report the installed core
	// as absent (check → false "update available" loop).
	return FindCore(coreLookupName(name))
}

// CoreUpdateApply downloads the latest release and replaces the app's own
// bin/<name>.exe via the rename trick. The service must not be running.
func CoreUpdateApply(name, explicitPath string) (string, error) {
	if explicitPath != "" {
		return "", errors.New("ядро подключено по внешнему пути — обновите его вне приложения")
	}
	bin := BinDir()
	if bin == "" {
		return "", errors.New("не удалось определить каталог приложения")
	}
	info, err := CoreUpdateCheck(name, explicitPath)
	if err != nil {
		return "", err
	}
	if !info.HasUpdate {
		return "", fmt.Errorf("%s актуален (v%s)", name, info.Current)
	}
	tmp, err := os.MkdirTemp("", "wisteria-core")
	if err != nil {
		return "", err
	}
	defer os.RemoveAll(tmp)
	zipPath := filepath.Join(tmp, info.AssetName)
	if err := ghDownload(coreRepo(name), info.zipID, zipPath); err != nil {
		return "", err
	}
	// The API-reported digest is the only checksum sing-box publishes;
	// xray's sidecar .dgst files say the same thing. A mismatch (or a
	// release without a digest) aborts the update.
	if err := verifyDigest(zipPath, info.Digest); err != nil {
		return "", fmt.Errorf("%s: %v", info.AssetName, err)
	}
	staged, err := extractArchive(zipPath, tmp, "/"+coreBinary(name)+exeSuffix)
	if err != nil {
		return "", err
	}
	// The destination must use the BINARY name, not the core family name:
	// the wisteria release ships wisteria-client, and FindCore looks for
	// exactly that — staging it as "wisteria.exe" downloaded a core the
	// app could never find.
	//
	// The verified binary lands as <target>.new first and is swapped in on
	// a second step: updating while the tunnel is up is allowed, and on
	// Windows a running core holds its .exe, so the swap keeps the staged
	// copy for ApplyPendingCores instead of failing the whole download.
	target := filepath.Join(bin, coreBinary(name)+exeSuffix)
	pending := target + PendingSuffix
	if err := copyFile(staged[0], pending, 0o755); err != nil {
		return "", err
	}
	if err := stageReplace(pending, target); err != nil {
		return info.Latest, fmt.Errorf("%w — скачано и проверено, применится после перезапуска приложения или отключения: %v", ErrCorePending, err)
	}
	_ = os.Remove(pending)
	return info.Latest, nil
}
