package main

import (
	"os/exec"
	"testing"
	"time"
)

func TestScrubURLs(t *testing.T) {
	cases := []struct{ in, want string }{
		// Go wraps fetch errors in *url.Error, quoting the full URL.
		{`Get "https://sub.host/api/v1/client/subscribe?token=SECRET": dial tcp: lookup failure`,
			`Get "https://sub.host/api/v1/client/subscribe": dial tcp: lookup failure`},
		// Redirect targets embedded in errors get the same treatment.
		{`302 to https://other.host/dl?sig=abc%2Fdef stopped`,
			`302 to https://other.host/dl stopped`},
		// Fragments are dropped too; text without URLs passes through.
		{`сервер ответил 502 Bad Gateway`, `сервер ответил 502 Bad Gateway`},
		{`https://a.b/c#frag и https://d.e/f?x=1`, `https://a.b/c и https://d.e/f`},
	}
	for _, c := range cases {
		if got := scrubURLs(c.in); got != c.want {
			t.Errorf("scrubURLs(%q) = %q, want %q", c.in, got, c.want)
		}
	}
}

func TestParseWaitPID(t *testing.T) {
	cases := []struct {
		args []string
		want int
	}{
		{nil, 0},
		{[]string{"--foo"}, 0},
		{[]string{"--wait-pid=12345"}, 12345},
		{[]string{"--other", "--wait-pid", "987"}, 987},
		{[]string{"--wait-pid=0"}, 0},
		{[]string{"--wait-pid=-5"}, 0},
		{[]string{"--wait-pid=abc"}, 0},
		{[]string{"--wait-pid"}, 0},
	}
	for _, c := range cases {
		if got := parseWaitPID(c.args); got != c.want {
			t.Errorf("parseWaitPID(%v) = %d, want %d", c.args, got, c.want)
		}
	}
}

func TestWaitForExitedPID(t *testing.T) {
	cmd := exec.Command("true")
	if err := cmd.Run(); err != nil {
		t.Skipf("unable to run true: %v", err)
	}
	start := time.Now()
	waitForPID(cmd.Process.Pid, 2*time.Second)
	if elapsed := time.Since(start); elapsed > time.Second {
		t.Fatalf("waitForPID on exited pid took %v, expected immediate return", elapsed)
	}
}
