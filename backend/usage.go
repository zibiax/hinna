package main

// Upstream API usage: every call the backend makes to Trafiklab, ResRobot, Entur, Overpass,
// Photon and the walking router is counted, so you can see real usage against each key's quota
// before asking Trafiklab for an upgrade. Monthly totals live in SQLite; per-minute counts
// (for the "calls per minute" limits) are kept in memory with the day's peak.

import (
	"database/sql"
	"log"
	"net/http"
	"sort"
	"strings"
	"sync"
	"time"
)

// Bronze-level limits per Trafiklab key (calls per minute, calls per month). 0 = no published limit.
var apiLimits = map[string][2]int{
	"trafiklab-realtime": {25, 100_000},
	"resrobot":           {0, 0}, // check the ResRobot page for your key's level
	"gtfs-rt":            {50, 30_000},
	"gtfs-static":        {10, 50},
}

// apiFor maps the service names used in the code to the quota they count against.
func apiFor(service string) string {
	s := strings.SplitN(service, "/", 2)[0]
	switch s {
	case "trafiklab":
		return "trafiklab-realtime"
	case "alerts", "gtfs-rt":
		return "gtfs-rt"
	case "entur", "entur-geocoder", "entur-vehicles":
		return "entur"
	}
	return s
}

type Usage struct {
	db *sql.DB

	mu      sync.Mutex
	pending map[string]int           // not yet flushed to SQLite
	minute  map[string]map[int64]int // api -> unix minute -> calls
	peak    map[string]int           // api -> highest calls in one minute today
	peakDay string
}

func NewUsage(db *sql.DB) *Usage {
	db.Exec(`CREATE TABLE IF NOT EXISTS api_usage (month TEXT NOT NULL, api TEXT NOT NULL, calls INTEGER NOT NULL,
	    PRIMARY KEY (month, api))`)
	u := &Usage{db: db, pending: map[string]int{}, minute: map[string]map[int64]int{}, peak: map[string]int{}}
	go u.flushLoop()
	return u
}

var usage *Usage // set in main; nil-safe

func countCall(service string) {
	if usage == nil {
		return
	}
	usage.add(apiFor(service))
}

func (u *Usage) add(api string) {
	now := time.Now()
	m := now.Unix() / 60
	u.mu.Lock()
	defer u.mu.Unlock()
	u.pending[api]++
	if u.minute[api] == nil {
		u.minute[api] = map[int64]int{}
	}
	u.minute[api][m]++
	day := now.Format("2006-01-02")
	if day != u.peakDay {
		u.peakDay, u.peak = day, map[string]int{}
	}
	if c := u.minute[api][m]; c > u.peak[api] {
		u.peak[api] = c
	}
	for k := range u.minute[api] {
		if k < m-60 {
			delete(u.minute[api], k)
		}
	}
}

func (u *Usage) flushLoop() {
	for range time.Tick(30 * time.Second) {
		u.flush()
	}
}

func (u *Usage) flush() {
	u.mu.Lock()
	p := u.pending
	u.pending = map[string]int{}
	u.mu.Unlock()
	month := time.Now().Format("2006-01")
	for api, n := range p {
		if _, err := u.db.Exec(`INSERT INTO api_usage(month, api, calls) VALUES (?,?,?)
		    ON CONFLICT(month, api) DO UPDATE SET calls = calls + excluded.calls`, month, api, n); err != nil {
			log.Printf("usage flush: %v", err)
		}
	}
}

type usageRow struct {
	API            string  `json:"api"`
	ThisMonth      int     `json:"this_month"`
	LastMinute     int     `json:"last_minute"`
	PeakMinute     int     `json:"peak_minute_today"`
	LimitPerMinute int     `json:"bronze_per_minute,omitempty"`
	LimitPerMonth  int     `json:"bronze_per_month,omitempty"`
	MonthPct       float64 `json:"month_pct_of_bronze,omitempty"`
	ProjectedMonth int     `json:"projected_month"`
}

func (u *Usage) Handle(w http.ResponseWriter, r *http.Request) {
	u.flush()
	month := time.Now().Format("2006-01")
	rows, err := u.db.Query(`SELECT api, calls FROM api_usage WHERE month=?`, month)
	if err != nil {
		writeErr(w, 500, err.Error())
		return
	}
	totals := map[string]int{}
	for rows.Next() {
		var a string
		var n int
		rows.Scan(&a, &n)
		totals[a] = n
	}
	rows.Close()
	for a := range apiLimits {
		if _, ok := totals[a]; !ok {
			totals[a] = 0
		}
	}
	now := time.Now()
	start := time.Date(now.Year(), now.Month(), 1, 0, 0, 0, 0, now.Location())
	elapsed := now.Sub(start).Hours()
	monthHours := start.AddDate(0, 1, 0).Sub(start).Hours()
	u.mu.Lock()
	var out []usageRow
	for a, n := range totals {
		row := usageRow{API: a, ThisMonth: n, LastMinute: u.minute[a][now.Unix()/60-1] + u.minute[a][now.Unix()/60],
			PeakMinute: u.peak[a]}
		if elapsed > 1 {
			row.ProjectedMonth = int(float64(n) / elapsed * monthHours)
		}
		if l, ok := apiLimits[a]; ok {
			row.LimitPerMinute, row.LimitPerMonth = l[0], l[1]
			if l[1] > 0 {
				row.MonthPct = float64(int(float64(n)/float64(l[1])*1000)) / 10
			}
		}
		out = append(out, row)
	}
	u.mu.Unlock()
	sort.Slice(out, func(i, j int) bool { return out[i].API < out[j].API })
	writeJSON(w, 200, map[string]any{"month": month, "apis": out,
		"note": "Counts are upstream calls made by this backend (cache hits are free). Limits are Trafiklab Bronze levels."})
}
