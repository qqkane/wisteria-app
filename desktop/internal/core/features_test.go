package core

import (
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"
)

func TestRankAutoCandidates(t *testing.T) {
	profiles := []Profile{
		{ID: AutoProfileID, Name: "Auto"},
		{ID: "dead", Name: "Dead", LatencyMs: -1},
		{ID: "slow", Name: "Slow", LatencyMs: 180},
		{ID: "untested", Name: "Untested", LatencyMs: 0},
		{ID: "fast", Name: "Fast", LatencyMs: 25},
	}
	ranked := rankAutoCandidates(profiles)
	if len(ranked) != 4 {
		t.Fatalf("expected 4 candidates, got %d", len(ranked))
	}
	want := []string{"fast", "slow", "untested", "dead"}
	for i, id := range want {
		if ranked[i].ID != id {
			t.Errorf("ranked[%d] = %q, want %q", i, ranked[i].ID, id)
		}
	}
}

func TestRankAutoCandidatesUDP(t *testing.T) {
	// A stale TCP-probe failure (-1) on a QUIC/UDP profile must not rank it
	// below genuinely dead TCP nodes.
	profiles := []Profile{
		{ID: "dead", Name: "Dead", Type: TVLESS, LatencyMs: -1},
		{ID: "hy2", Name: "Hy2", Type: THysteria2, LatencyMs: -1},
		{ID: "fast", Name: "Fast", Type: TVLESS, LatencyMs: 30},
	}
	ranked := rankAutoCandidates(profiles)
	want := []string{"fast", "hy2", "dead"}
	for i, id := range want {
		if ranked[i].ID != id {
			t.Errorf("ranked[%d] = %q, want %q", i, ranked[i].ID, id)
		}
	}
	if !(Profile{Type: THysteria2}).UDPOnly() || !(Profile{Type: TTuic}).UDPOnly() {
		t.Error("hysteria2/tuic must be UDPOnly")
	}
	if (Profile{Type: TVLESS}).UDPOnly() {
		t.Error("vless must not be UDPOnly")
	}
}

func TestPickNextAutoProfileRotation(t *testing.T) {
	svc := NewService(Dirs{Data: t.TempDir(), Runtime: t.TempDir()}, NewLogRing(100), nil)
	svc.SetProfileProvider(func() []Profile {
		return []Profile{
			{ID: "p1", Name: "One", LatencyMs: 20},
			{ID: "p2", Name: "Two", LatencyMs: 40},
			{ID: "p3", Name: "Three", LatencyMs: 60},
		}
	})
	svc.mu.Lock()
	svc.autoMode = true
	svc.autoTried = map[string]bool{"p1": true}
	svc.mu.Unlock()

	n1, ok := svc.pickNextAutoProfile("p1")
	if !ok || n1.ID != "p2" {
		t.Fatalf("first failover = (%q, %v), want p2", n1.ID, ok)
	}
	n2, ok := svc.pickNextAutoProfile("p2")
	if !ok || n2.ID != "p3" {
		t.Fatalf("second failover = (%q, %v), want p3", n2.ID, ok)
	}
	// All exhausted -> resets round, avoiding the just-failed p3
	n3, ok := svc.pickNextAutoProfile("p3")
	if !ok || n3.ID != "p1" {
		t.Fatalf("wrapped failover = (%q, %v), want p1", n3.ID, ok)
	}
}

func TestFetchSubscriptionWithDeviceHeaders(t *testing.T) {
	var gotID, gotName, gotOS string
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		gotID = r.Header.Get("X-Device-ID")
		gotName = r.Header.Get("X-Device-Name")
		gotOS = r.Header.Get("X-Device-OS")
		if gotID == "blocked-hwid" {
			http.Error(w, "device limit reached (1/1)", http.StatusForbidden)
			return
		}
		_, _ = w.Write([]byte("vless://11111111-1111-1111-1111-111111111111@example.com:443?security=tls#TestNode\n"))
	}))
	defer srv.Close()

	res, err := FetchSubscriptionWithDevice(srv.URL, 5*time.Second, DeviceHeaders{
		ID:   "0123456789abcdef0123456789abcdef",
		Name: "workstation",
		OS:   "linux",
	})
	if err != nil {
		t.Fatalf("FetchSubscriptionWithDevice failed: %v", err)
	}
	if len(res.Profiles) != 1 {
		t.Fatalf("expected 1 profile, got %d", len(res.Profiles))
	}
	if gotID != "0123456789abcdef0123456789abcdef" || gotName != "workstation" || gotOS != "linux" {
		t.Fatalf("unexpected headers: id=%q name=%q os=%q", gotID, gotName, gotOS)
	}

	_, err = FetchSubscriptionWithDevice(srv.URL, 5*time.Second, DeviceHeaders{ID: "blocked-hwid"})
	if err == nil || !strings.Contains(err.Error(), "device limit reached") {
		t.Fatalf("expected 403 device limit error, got %v", err)
	}
}
