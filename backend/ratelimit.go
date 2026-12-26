package main

import (
	"net"
	"net/http"
	"strconv"
	"strings"
	"sync"
	"time"
)

// ipLimiter caps requests per client IP per minute. The app is open source and has no secret to
// prove it is the app, so this is what keeps one client from using up the Trafiklab and ResRobot
// quotas for everyone. Fixed one-minute windows: simple, and generous enough for normal use (the
// Nearby screen asks for a dozen stops' departures at once).
type ipLimiter struct {
	perMinute int
	mu        sync.Mutex
	window    time.Time
	counts    map[string]int
}

func newIPLimiter(perMinute int) *ipLimiter {
	return &ipLimiter{perMinute: perMinute, counts: map[string]int{}}
}

// allow counts one request from ip and reports whether it is within the limit, and if not, how
// many seconds are left until the next window.
func (l *ipLimiter) allow(ip string, now time.Time) (bool, int) {
	if l == nil || l.perMinute <= 0 {
		return true, 0
	}
	l.mu.Lock()
	defer l.mu.Unlock()
	w := now.Truncate(time.Minute)
	if !w.Equal(l.window) {
		l.window = w
		clear(l.counts) // also what keeps the map from growing
	}
	l.counts[ip]++
	if l.counts[ip] > l.perMinute {
		return false, int(w.Add(time.Minute).Sub(now).Seconds()) + 1
	}
	return true, 0
}

// clientIP is the caller's address. Behind the Cloudflare tunnel every request comes from
// cloudflared, so the real one is in CF-Connecting-IP; behind another proxy, X-Forwarded-For;
// otherwise the TCP peer.
func clientIP(r *http.Request) string {
	if ip := strings.TrimSpace(r.Header.Get("CF-Connecting-IP")); ip != "" {
		return ip
	}
	if xf := r.Header.Get("X-Forwarded-For"); xf != "" {
		return strings.TrimSpace(strings.Split(xf, ",")[0])
	}
	host, _, err := net.SplitHostPort(r.RemoteAddr)
	if err != nil {
		return r.RemoteAddr
	}
	return host
}

func (l *ipLimiter) tooMany(w http.ResponseWriter, retry int) {
	w.Header().Set("Retry-After", strconv.Itoa(retry))
	writeErr(w, 429, "too many requests, try again in "+strconv.Itoa(retry)+" s")
}
