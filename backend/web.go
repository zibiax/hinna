package main

import (
	"math"
	"net"
	"net/http"
	"sort"
	"strings"
	"sync"
	"time"
)

// Public endpoint for the website's "departures near me" board. The app API needs the app token,
// which can't live in a public page, so this one answers a single narrow question instead:
// the next departures from the closest stop of each kind of transport. It reuses the shared
// departures cache and is rate limited, so the website can't run down the upstream API quotas.

type webDeparture struct {
	Line        string  `json:"line"`
	Destination string  `json:"destination"`
	Mode        string  `json:"mode"`
	Platform    *string `json:"platform,omitempty"`
	Time        string  `json:"time"` // expected if known, else scheduled
	Realtime    bool    `json:"realtime"`
	DelayMin    int     `json:"delay_min,omitempty"`
}

type webStop struct {
	Name       string         `json:"name"`
	Mode       string         `json:"mode"`
	Country    string         `json:"country"`
	DistanceM  int            `json:"distance_m"`
	Departures []webDeparture `json:"departures"`
}

// How far people walk for each mode (matches the app's modeRadiusM)
var webModeRadius = map[string]int{"BUS": 500, "TRAM": 800, "METRO": 1200, "COMMUTER_RAIL": 2000, "TRAIN": 3000, "FERRY": 1500}

var webModeOrder = map[string]int{"METRO": 0, "COMMUTER_RAIL": 1, "TRAM": 2, "TRAIN": 3, "BUS": 4, "FERRY": 5, "OTHER": 6}

type webLimiter struct {
	mu     sync.Mutex
	perIP  map[string][]time.Time
	global []time.Time
}

var webLimit = &webLimiter{perIP: map[string][]time.Time{}}

// allow: 12 requests a minute per visitor, 300 a minute for the whole site
func (l *webLimiter) allow(ip string) bool {
	l.mu.Lock()
	defer l.mu.Unlock()
	now := time.Now()
	cut := now.Add(-time.Minute)
	trim := func(ts []time.Time) []time.Time {
		i := 0
		for i < len(ts) && ts[i].Before(cut) {
			i++
		}
		return ts[i:]
	}
	l.global = trim(l.global)
	mine := trim(l.perIP[ip])
	if len(mine) >= 12 || len(l.global) >= 300 {
		l.perIP[ip] = mine
		return false
	}
	l.perIP[ip] = append(mine, now)
	l.global = append(l.global, now)
	if len(l.perIP) > 10000 { // forget idle visitors
		for k, v := range l.perIP {
			if len(trim(v)) == 0 {
				delete(l.perIP, k)
			}
		}
	}
	return true
}

// visitorIP: Cloudflare's header (set by the tunnel, not by the visitor), else the socket address
func visitorIP(r *http.Request) string {
	if ip := strings.TrimSpace(r.Header.Get("CF-Connecting-IP")); ip != "" {
		return ip
	}
	host, _, _ := net.SplitHostPort(r.RemoteAddr)
	return host
}

func (s *Server) webNearby(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("Cache-Control", "no-store")
	lat, ok1 := qFloat(r, "lat")
	lon, ok2 := qFloat(r, "lon")
	if !ok1 || !ok2 || math.Abs(lat) > 90 || math.Abs(lon) > 180 {
		writeErr(w, 400, "lat and lon required")
		return
	}
	if !webLimit.allow(visitorIP(r)) {
		w.Header().Set("Retry-After", "60")
		writeErr(w, 429, "too many requests, try again in a minute")
		return
	}
	// ~100 m grid: enough to pick stops, and nearby visitors share cache entries
	lat, lon = math.Round(lat*1000)/1000, math.Round(lon*1000)/1000

	stops := s.se.Nearby(lat, lon, 3000, 60)
	if inNorwayBBox(lat, lon) {
		if no, err := s.no.Nearby(r.Context(), lat, lon, 3000, 60); err == nil {
			stops = append(stops, no...)
		}
	}
	sort.SliceStable(stops, func(i, j int) bool { return *stops[i].DistanceM < *stops[j].DistanceM })

	// Closest stop per mode; modes within walking distance win over far ones (as in the app)
	type pick struct {
		stop Stop
		mode string
	}
	seen := map[string]bool{}
	var close, far []pick
	for _, st := range stops {
		for _, m := range st.Modes {
			if seen[m] {
				continue
			}
			seen[m] = true
			radius := webModeRadius[m]
			if radius == 0 {
				radius = 800
			}
			if *st.DistanceM <= radius {
				close = append(close, pick{st, m})
			} else {
				far = append(far, pick{st, m})
			}
		}
	}
	picks := close
	if len(picks) == 0 {
		picks = far
	}
	sort.SliceStable(picks, func(i, j int) bool { return webModeOrder[picks[i].mode] < webModeOrder[picks[j].mode] })
	if len(picks) > 4 {
		picks = picks[:4]
	}

	out := make([]webStop, len(picks))
	var wg sync.WaitGroup
	now := time.Now()
	for i, p := range picks {
		wg.Add(1)
		go func(i int, p pick) {
			defer wg.Done()
			ws := webStop{Name: p.stop.Name, Mode: p.mode, Country: p.stop.Country, DistanceM: *p.stop.DistanceM, Departures: []webDeparture{}}
			deps, err := s.getDepartures(p.stop.Country, p.stop.ID)
			if err == nil {
				shown := map[string]bool{}
				for _, d := range deps {
					if d.Cancelled || d.Mode != p.mode {
						continue
					}
					at := d.Scheduled
					if d.Expected != nil {
						at = *d.Expected
					}
					t, err := time.Parse(time.RFC3339, at)
					if err != nil || t.Before(now.Add(-time.Minute)) {
						continue
					}
					key := d.Line + "|" + d.Destination
					if shown[key] { // next departure per line and direction
						continue
					}
					shown[key] = true
					wd := webDeparture{Line: d.Line, Destination: d.Destination, Mode: d.Mode, Platform: d.Platform, Time: at, Realtime: d.Realtime}
					if p.mode == "BUS" || p.mode == "FERRY" {
						wd.Platform = nil // stop letters on buses read as noise
					}
					if st, err := time.Parse(time.RFC3339, d.Scheduled); err == nil && d.Expected != nil {
						wd.DelayMin = int(math.Round(t.Sub(st).Minutes()))
					}
					ws.Departures = append(ws.Departures, wd)
					if len(ws.Departures) == 5 {
						break
					}
				}
			}
			out[i] = ws
		}(i, p)
	}
	wg.Wait()

	// Drop stops with nothing coming up, unless that leaves nothing
	var withDeps []webStop
	for _, ws := range out {
		if len(ws.Departures) > 0 {
			withDeps = append(withDeps, ws)
		}
	}
	if withDeps == nil {
		withDeps = []webStop{}
	}
	writeJSON(w, 200, map[string]any{"stops": withDeps, "fetched_at": now.Format(time.RFC3339)})
}
