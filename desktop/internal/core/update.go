package core

// Update plumbing on top of GitHub releases: version comparison, downloads
// (size-capped), checksum verification and zip extraction. The app (bundling
// the wisteria core) updates from this repo's releases; sing-box and xray
// from their upstream releases.

import (
	"archive/tar"
	"archive/zip"
	"compress/gzip"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"os"
	"path/filepath"
	"sort"
	"strings"
	"sync/atomic"
	"time"
)

const (
	ghTimeout   = 20 * time.Second
	downloadMax = 256 << 20 // single file cap
)

// releaseAPIBase is the GitHub API root. A variable so tests can point it
// at an httptest server.
var releaseAPIBase = "https://api.github.com"

// releaseHTTPClient builds the client for release downloads. It NEVER uses
// HTTP(S)_PROXY from the environment: the proxy in a VPN client's own env is
// the app's SOCKS bridge, which is exactly what is DOWN while the tunnel is
// off — a stale variable then turns "download the core" into
// "proxyconnect tcp: dial tcp 127.0.0.1:10808: connection refused".
func releaseHTTPClient(timeout time.Duration) *http.Client {
	tr, ok := http.DefaultTransport.(*http.Transport)
	if !ok {
		return &http.Client{Timeout: timeout}
	}
	cp := tr.Clone()
	cp.Proxy = nil
	return &http.Client{Timeout: timeout, Transport: cp}
}

// doReleaseRequest tries the request directly first and only then through
// the environment proxy (when one is configured): direct works while the
// tunnel is down, the proxy fallback keeps downloads working on networks
// where GitHub itself is blocked.
func doReleaseRequest(req *http.Request, timeout time.Duration) (*http.Response, error) {
	resp, err := releaseHTTPClient(timeout).Do(req)
	if err == nil {
		return resp, nil
	}
	directErr := err
	prox, perr := http.ProxyFromEnvironment(req)
	if perr != nil || prox == nil {
		return nil, directErr
	}
	viaProxy := &http.Client{Timeout: timeout}
	resp, err = viaProxy.Do(req.Clone(req.Context()))
	if err != nil {
		return nil, fmt.Errorf("напрямую: %v; через прокси %s: %v", directErr, prox, err)
	}
	return resp, nil
}

type ghAsset struct {
	Name string `json:"name"`
	URL  string `json:"browser_download_url"`
	Size int64  `json:"size"`
	// Digest is the sha256 GitHub computed server-side at upload
	// ("sha256:…"). Upstream cores ship no checksum files at all (sing-box)
	// or per-asset sidecars (xray), but every asset carries this.
	Digest string `json:"digest"`
	// ID addresses the asset on the API download endpoint. The browser URL
	// answers 404 for private repositories even with a token, so downloads
	// go through /releases/assets/<id> with octet-stream negotiation.
	ID int64 `json:"id"`
}

// UpdateInfo is what the UI needs to offer and apply an update.
type UpdateInfo struct {
	Current   string `json:"current"`
	Latest    string `json:"latest"`
	HasUpdate bool   `json:"has_update"`
	AssetURL  string `json:"asset_url,omitempty"`
	AssetName string `json:"asset_name,omitempty"`
	Digest    string `json:"-"` // sha256 of AssetURL per the GitHub API

	// Asset ids for the API download endpoint (ghDownload); unexported, so
	// they stay out of the JSON the frontend sees.
	zipID int64
	shaID int64 // the sibling .sha256 asset, app releases only
}

// ghTokenOverride carries the token from the app settings (set by the UI
// layer at startup and on every settings save). Env vars take precedence:
// they are the CI/advanced route and never appear in a config file.
// atomic.Value: SetGitHubToken writes it from startup/save handlers while
// the update goroutine reads it (a plain string was a data race).
var ghTokenOverride atomic.Value // string

// SetGitHubToken stores the settings-provided token for release access.
func SetGitHubToken(tok string) { ghTokenOverride.Store(strings.TrimSpace(tok)) }

// ghToken returns the GitHub access token for release access, "" when none
// is configured. The app repository is private and the anonymous API answers
// 404 for it — without a token the self-updater would forever report "no
// releases". Read from the environment rather than baked into the binary: a
// shipped token is everyone's token.
func ghToken() string {
	for _, k := range []string{"WISTERIA_GH_TOKEN", "WISTERIA_TOKEN", "GITHUB_TOKEN"} {
		if v := strings.TrimSpace(os.Getenv(k)); v != "" {
			return v
		}
	}
	if v, ok := ghTokenOverride.Load().(string); ok {
		return v
	}
	return ""
}

// ghLatest returns the tag and assets of a repo's latest stable release.
// A missing release page is reported as an error the UI can show as-is.
func ghLatest(repo string) (string, []ghAsset, error) {
	req, err := http.NewRequest("GET", releaseAPIBase+"/repos/"+repo+"/releases/latest", nil)
	if err != nil {
		return "", nil, err
	}
	req.Header.Set("Accept", "application/vnd.github+json")
	if tok := ghToken(); tok != "" {
		req.Header.Set("Authorization", "Bearer "+tok)
	}
	resp, err := doReleaseRequest(req, ghTimeout)
	if err != nil {
		return "", nil, err
	}
	defer resp.Body.Close()
	if resp.StatusCode == http.StatusNotFound {
		// The app repo is public, but the CORE repo (qqkane/wisteria) is
		// private: anonymous releases/latest 404s there forever. Name the
		// fix instead of the misleading "no releases yet".
		if repo == repoWisteria && ghToken() == "" {
			return "", nil, errors.New("репозиторий ядра wisteria приватный — добавьте GitHub-токен в Настройки → Ядра (или переменную окружения WISTERIA_GH_TOKEN)")
		}
		return "", nil, errors.New("релизов ещё нет")
	}
	if resp.StatusCode != http.StatusOK {
		return "", nil, fmt.Errorf("github: %s", resp.Status)
	}
	var rel struct {
		TagName string    `json:"tag_name"`
		Assets  []ghAsset `json:"assets"`
	}
	if err := json.NewDecoder(io.LimitReader(resp.Body, 1<<20)).Decode(&rel); err != nil {
		return "", nil, err
	}
	return rel.TagName, rel.Assets, nil
}

// CompareVersions compares dotted numeric versions ("v1.2.3" tolerated).
// Returns -1 when a < b, 0 when equal, 1 when a > b.
// CompareVersions compares SemVer-like strings including optional -rc.N /
// prerelease tags (a release 2.1.4 sorts newer than 2.1.4-rc.1).
func CompareVersions(a, b string) int {
	ac, ap := splitVersion(a)
	bc, bp := splitVersion(b)
	for i := 0; i < len(ac) || i < len(bc); i++ {
		var x, y int
		if i < len(ac) {
			x = ac[i]
		}
		if i < len(bc) {
			y = bc[i]
		}
		if x != y {
			if x < y {
				return -1
			}
			return 1
		}
	}
	if len(ap) == 0 && len(bp) == 0 {
		return 0
	}
	if len(ap) == 0 {
		return 1 // stable release > prerelease
	}
	if len(bp) == 0 {
		return -1
	}
	for i := 0; i < len(ap) || i < len(bp); i++ {
		if i >= len(ap) {
			return -1
		}
		if i >= len(bp) {
			return 1
		}
		an, aOk := parseDigits(ap[i])
		bn, bOk := parseDigits(bp[i])
		switch {
		case aOk && bOk:
			if an != bn {
				if an < bn {
					return -1
				}
				return 1
			}
		case aOk != bOk:
			if aOk {
				return -1 // SemVer: numeric identifiers have lower precedence than non-numeric
			}
			return 1
		default:
			if ap[i] != bp[i] {
				if ap[i] < bp[i] {
					return -1
				}
				return 1
			}
		}
	}
	return 0
}

func splitVersion(v string) (core []int, pre []string) {
	v = strings.TrimPrefix(strings.TrimSpace(strings.ToLower(v)), "v")
	if plus := strings.IndexByte(v, '+'); plus >= 0 {
		v = v[:plus]
	}
	preStr := ""
	if dash := strings.IndexByte(v, '-'); dash >= 0 {
		preStr = v[dash+1:]
		v = v[:dash]
	}
	for _, p := range strings.Split(v, ".") {
		n := 0
		for _, r := range p {
			if r < '0' || r > '9' {
				break
			}
			n = n*10 + int(r-'0')
		}
		core = append(core, n)
	}
	if preStr != "" {
		pre = strings.Split(preStr, ".")
	}
	return core, pre
}

func parseDigits(s string) (int, bool) {
	if s == "" {
		return 0, false
	}
	n := 0
	for _, r := range s {
		if r < '0' || r > '9' {
			return 0, false
		}
		n = n*10 + int(r-'0')
	}
	return n, true
}

// ghDownload fetches a release asset to dest through the API download
// endpoint. This is the only route that serves private repositories: the
// browser_download_url 404s there even with a token (verified 2026-10), and
// the endpoint redirects to a signed URL which Go's client follows by
// default. Public repositories work the same way, token or not.
func ghDownload(repo string, assetID int64, dest string) error {
	req, err := http.NewRequest("GET",
		fmt.Sprintf("%s/repos/%s/releases/assets/%d", releaseAPIBase, repo, assetID), nil)
	if err != nil {
		return err
	}
	req.Header.Set("Accept", "application/octet-stream")
	if tok := ghToken(); tok != "" {
		req.Header.Set("Authorization", "Bearer "+tok)
	}
	resp, err := doReleaseRequest(req, 10*time.Minute)
	if err != nil {
		return err
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		return fmt.Errorf("загрузка: %s", resp.Status)
	}
	f, err := os.Create(dest)
	if err != nil {
		return err
	}
	defer f.Close()
	n, err := io.Copy(f, io.LimitReader(resp.Body, downloadMax+1))
	if err != nil {
		return err
	}
	if n > downloadMax {
		return errors.New("файл слишком большой")
	}
	return nil
}

// verifyDigest checks a downloaded file against the sha256 the GitHub API
// reports for the release asset (computed server-side at upload).
func verifyDigest(file, digest string) error {
	want := strings.TrimPrefix(strings.ToLower(strings.TrimSpace(digest)), "sha256:")
	if len(want) != 64 {
		return errors.New("у ассета релиза нет sha256-digest — обновление отклонено")
	}
	f, err := os.Open(file)
	if err != nil {
		return err
	}
	defer f.Close()
	h := sha256.New()
	if _, err := io.Copy(h, f); err != nil {
		return err
	}
	if got := hex.EncodeToString(h.Sum(nil)); got != want {
		return fmt.Errorf("sha256 не совпал (%s…)", got[:12])
	}
	return nil
}

// verifySHA256 checks file against a "<hash>  <name>" checksum file. When
// the file lists several assets (upstream releases) the line naming our
// file wins; the first valid hash is the fallback (our own single-line
// .sha256 assets).
func verifySHA256(file, checksumFile string) error {
	data, err := os.ReadFile(checksumFile)
	if err != nil {
		return err
	}
	base := filepath.Base(file)
	want, fallback := "", ""
	for _, line := range strings.Split(string(data), "\n") {
		fields := strings.Fields(strings.TrimSpace(line))
		if len(fields) < 1 || len(fields[0]) != 64 {
			continue
		}
		hash := strings.ToLower(fields[0])
		if fallback == "" {
			fallback = hash
		}
		for _, name := range fields[1:] {
			name = strings.TrimPrefix(name, "*") // GNU binary-mode marker
			if name == base {
				want = hash
			}
		}
	}
	if want == "" {
		want = fallback
	}
	if want == "" {
		return errors.New("не удалось прочитать контрольную сумму")
	}
	f, err := os.Open(file)
	if err != nil {
		return err
	}
	defer f.Close()
	h := sha256.New()
	if _, err := io.Copy(h, f); err != nil {
		return err
	}
	if got := hex.EncodeToString(h.Sum(nil)); got != want {
		return fmt.Errorf("sha256 не совпал (%s…)", got[:12])
	}
	return nil
}

// zipExtract copies the entries whose path ends with one of the suffixes
// (flat, by base name) into dir. Base names are sanitized against zip-slip.
func zipExtract(zipPath, dir string, suffixes ...string) ([]string, error) {
	zr, err := zip.OpenReader(zipPath)
	if err != nil {
		return nil, err
	}
	defer zr.Close()
	var out []string
	for _, zf := range zr.File {
		if zf.FileInfo().IsDir() {
			continue
		}
		name := filepath.ToSlash(zf.Name)
		base := filepath.Base(name)
		matched := false
		for _, suf := range suffixes {
			s := strings.TrimPrefix(suf, "/")
			// Suffix alone would also match "EvilWisteriaDesktop.exe" for
			// "WisteriaDesktop.exe" — the base name must match exactly.
			if strings.HasSuffix(name, s) && base == filepath.Base(s) {
				matched = true
				break
			}
		}
		if !matched {
			continue
		}
		if !safeName(base) {
			return out, errors.New("подозрительное имя в архиве: " + zf.Name)
		}
		rc, err := zf.Open()
		if err != nil {
			return out, err
		}
		dest := filepath.Join(dir, base)
		f, err := os.OpenFile(dest, os.O_CREATE|os.O_WRONLY|os.O_TRUNC, 0o755)
		if err != nil {
			rc.Close()
			return out, err
		}
		// Same cap as tarExtract: a zip bomb must not fill the disk
		// between the header check and EOF.
		n, err := io.Copy(f, io.LimitReader(rc, downloadMax+1))
		rc.Close()
		f.Close()
		if err != nil {
			return out, err
		}
		if n > downloadMax {
			return out, errors.New("распакованный файл слишком большой")
		}
		out = append(out, dest)
	}
	if len(out) == 0 {
		return nil, errors.New("в архиве нет нужных файлов")
	}
	return out, nil
}

func safeName(name string) bool {
	return name != "" && name != "." && name != ".." && !strings.ContainsAny(name, `/\`)
}

// tarExtract copies the entries whose path ends with one of the suffixes
// (flat, by base name) out of a .tar.gz archive into dir. Names are
// sanitized against tar-slip; extracted files are 0755 executables.
func tarExtract(tarPath, dir string, suffixes ...string) ([]string, error) {
	f, err := os.Open(tarPath)
	if err != nil {
		return nil, err
	}
	defer f.Close()
	gz, err := gzip.NewReader(io.LimitReader(f, downloadMax+1))
	if err != nil {
		return nil, fmt.Errorf("gzip: %w", err)
	}
	defer gz.Close()
	tr := tar.NewReader(gz)
	var out []string
	for {
		hdr, err := tr.Next()
		if err == io.EOF {
			break
		}
		if err != nil {
			return out, err
		}
		if hdr.Typeflag != tar.TypeReg {
			continue
		}
		name := filepath.ToSlash(hdr.Name)
		base := filepath.Base(name)
		matched := false
		for _, suf := range suffixes {
			s := strings.TrimPrefix(suf, "/")
			// Same exact-name rule as zipExtract: suffix alone matches
			// look-alike names.
			if strings.HasSuffix(name, s) && base == filepath.Base(s) {
				matched = true
				break
			}
		}
		if !matched {
			continue
		}
		if !safeName(base) {
			return out, errors.New("подозрительное имя в архиве: " + hdr.Name)
		}
		dest := filepath.Join(dir, base)
		of, err := os.OpenFile(dest, os.O_CREATE|os.O_WRONLY|os.O_TRUNC, 0o755)
		if err != nil {
			return out, err
		}
		n, err := io.Copy(of, io.LimitReader(tr, downloadMax+1))
		of.Close()
		if err != nil {
			return out, err
		}
		if n > downloadMax {
			return out, errors.New("распакованный файл слишком большой")
		}
		out = append(out, dest)
	}
	if len(out) == 0 {
		return nil, errors.New("в архиве нет нужных файлов")
	}
	return out, nil
}

// extractArchive dispatches on the archive extension: .zip (windows
// releases, xray upstream) or .tar.gz (linux releases, sing-box upstream).
func extractArchive(archivePath, dir string, suffixes ...string) ([]string, error) {
	if strings.HasSuffix(strings.ToLower(archivePath), ".tar.gz") {
		return tarExtract(archivePath, dir, suffixes...)
	}
	return zipExtract(archivePath, dir, suffixes...)
}

// PendingSuffix marks a verified core binary waiting for the running
// process to release the target (Windows locks a running .exe).
const PendingSuffix = ".new"

// ErrCorePending reports "downloaded and verified, but the target file is
// still held by a running core". CoreUpdateApply staged the binary next to
// it; ApplyPendingCores finishes the swap on startup or after disconnect.
var ErrCorePending = errors.New("ядро занято запущенным процессом")

func copyFile(src, dst string, mode os.FileMode) error {
	// The destination directory may not exist yet: on an AppImage the
	// writable core dir is <user config>/wisteria-desktop/bin, which is
	// created lazily on the first download. Without this the verified core
	// download died with "open .../bin/sing-box.new: no such file or
	// directory" after the network part had already succeeded.
	if err := os.MkdirAll(filepath.Dir(dst), 0o755); err != nil {
		return err
	}
	in, err := os.Open(src)
	if err != nil {
		return err
	}
	defer in.Close()
	out, err := os.OpenFile(dst, os.O_CREATE|os.O_WRONLY|os.O_TRUNC, mode)
	if err != nil {
		return err
	}
	if _, err := io.Copy(out, in); err != nil {
		out.Close()
		return err
	}
	return out.Close()
}

// ApplyPendingCores finishes swaps staged as <binary>.new when the target
// was busy. Locked targets are left for the next attempt (startup or the
// next disconnect).
func ApplyPendingCores() []string {
	return applyPendingCoresIn(BinDir())
}

func applyPendingCoresIn(bin string) []string {
	entries, err := os.ReadDir(bin)
	if err != nil {
		return nil
	}
	var applied []string
	for _, e := range entries {
		if e.IsDir() || !strings.HasSuffix(e.Name(), PendingSuffix) {
			continue
		}
		src := filepath.Join(bin, e.Name())
		dst := filepath.Join(bin, strings.TrimSuffix(e.Name(), PendingSuffix))
		if err := stageReplace(src, dst); err != nil {
			continue
		}
		_ = os.Remove(src)
		applied = append(applied, filepath.Base(dst))
	}
	sort.Strings(applied)
	return applied
}

// stageReplace swaps dst for src: the running file is renamed to .old (a
// running exe cannot be deleted or overwritten on Windows, only renamed),
// then src is copied into place. If the copy fails midway the .old file is
// renamed back — without the rollback a failed update left the app (or a
// core) without a binary at all. The .old copy is cleaned up on next start.
func stageReplace(src, dst string) error {
	if err := os.MkdirAll(filepath.Dir(dst), 0o755); err != nil {
		return err
	}
	old := dst + ".old"
	_ = os.Remove(old)
	movedOld := false
	rollback := func() {
		if movedOld {
			_ = os.Remove(dst)
			_ = os.Rename(old, dst)
		}
	}
	if _, err := os.Stat(dst); err == nil {
		if err := os.Rename(dst, old); err != nil {
			return fmt.Errorf("переименование %s: %w", dst, err)
		}
		movedOld = true
	}
	in, err := os.Open(src)
	if err != nil {
		rollback()
		return err
	}
	defer in.Close()
	out, err := os.OpenFile(dst, os.O_CREATE|os.O_WRONLY|os.O_TRUNC, 0o755)
	if err != nil {
		rollback()
		return err
	}
	if _, err = io.Copy(out, in); err != nil {
		out.Close()
		rollback()
		return err
	}
	if err = out.Close(); err != nil {
		rollback()
		return err
	}
	return nil
}
