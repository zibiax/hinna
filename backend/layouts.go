package main

// Station layouts: platforms, stairs, lifts, escalators, entrances from OpenStreetMap, kept in SQLite.
//
// A layout is fetched from Overpass the first time a station is needed and cached for
// layoutMaxAge. `hinna-backend import-pbf` bulk-fills the same table from Geofabrik
// .osm.pbf extracts instead, which is the production path (no Overpass traffic at all).

import (
	"context"
	"database/sql"
	"encoding/json"
	"fmt"
	"log"
	"net/http"
	"net/url"
	"regexp"
	"strings"
	"sync"
	"time"
)

type Platform struct {
	OSM           string            `json:"osm"`
	Ref           string            `json:"ref,omitempty"`
	Refs          []string          `json:"refs"`
	Name          string            `json:"name,omitempty"`
	Level         string            `json:"level,omitempty"`
	Kind          string            `json:"kind,omitempty"`
	Geom          []Pt              `json:"geom"`
	Closed        bool              `json:"closed"`
	ExitCarriages map[string]string `json:"exit_carriages,omitempty"`
}

type Feature struct {
	OSM     string `json:"osm"`
	Type    string `json:"type,omitempty"` // connectors: steps | elevator | escalator
	Name    string `json:"name,omitempty"`
	Level   string `json:"level,omitempty"`
	Section string `json:"section,omitempty"`
	Geom    []Pt   `json:"geom"`
}

type Layout struct {
	Platforms  []Platform `json:"platforms"`
	Connectors []Feature  `json:"connectors"`
	Entrances  []Feature  `json:"entrances"`
	Sections   []Feature  `json:"sections"`
}

func emptyLayout() *Layout {
	return &Layout{Platforms: []Platform{}, Connectors: []Feature{}, Entrances: []Feature{}, Sections: []Feature{}}
}

var railKinds = []string{"train", "subway", "tram", "light_rail", "monorail"}
var refSplit = regexp.MustCompile(`[;/,]|\s+och\s+|\s+og\s+`)

func splitRefs(ref string) []string {
	out := []string{}
	for _, r := range refSplit.Split(ref, -1) {
		if r = strings.ToUpper(strings.TrimSpace(r)); r != "" {
			out = append(out, r)
		}
	}
	return out
}

func hasRailKind(t map[string]string) string {
	for _, k := range railKinds {
		if t[k] == "yes" {
			return k
		}
	}
	return ""
}

func isPlatform(t map[string]string) bool {
	if t["railway"] == "platform" || t["railway"] == "platform_edge" {
		return true
	}
	if t["public_transport"] == "platform" {
		if t["highway"] == "bus_stop" {
			return false
		}
		return hasRailKind(t) != ""
	}
	return false
}

func connectorType(t map[string]string) string {
	if t["highway"] == "elevator" {
		return "elevator"
	}
	if c, ok := t["conveying"]; ok && c != "no" {
		return "escalator"
	}
	if t["highway"] == "steps" {
		return "steps"
	}
	return ""
}

// Classify adds one OSM element to a layout (shared by Overpass and the .pbf importer).
// Returns true if the element was used.
func (l *Layout) Classify(osm string, t map[string]string, geom []Pt) bool {
	if len(geom) == 0 {
		return false
	}
	if isPlatform(t) {
		ref := t["ref"]
		if ref == "" {
			ref = t["local_ref"]
		}
		if ref == "" {
			ref = t["railway:track_ref"]
		}
		kind := hasRailKind(t)
		if kind == "" && (t["railway"] == "platform" || t["railway"] == "platform_edge") {
			kind = "train"
		}
		ec := map[string]string{}
		for k, v := range t {
			if strings.HasPrefix(k, "exit:carriages") {
				ec[k] = v
			}
		}
		l.Platforms = append(l.Platforms, Platform{OSM: osm, Ref: ref, Refs: splitRefs(ref), Name: t["name"],
			Level: t["level"], Kind: kind, Geom: geom, Closed: len(geom) > 3 && geom[0] == geom[len(geom)-1],
			ExitCarriages: ec})
		return true
	}
	if ct := connectorType(t); ct != "" {
		l.Connectors = append(l.Connectors, Feature{OSM: osm, Type: ct, Name: t["name"], Level: t["level"], Geom: geom})
		return true
	}
	if t["railway"] == "subway_entrance" || t["railway"] == "train_station_entrance" ||
		(t["entrance"] != "" && strings.HasPrefix(osm, "n") && (t["railway"] != "" || t["public_transport"] != "" || t["name"] != "" || t["ref"] != "")) {
		name := t["name"]
		if name == "" {
			name = t["ref"]
		}
		l.Entrances = append(l.Entrances, Feature{OSM: osm, Name: name, Level: t["level"], Geom: geom})
		return true
	}
	if s, ok := t["railway:platform:section"]; ok || t["public_transport"] == "platform_section_sign" {
		if s == "" {
			s = t["ref"]
		}
		l.Sections = append(l.Sections, Feature{OSM: osm, Section: s, Geom: geom})
		return true
	}
	return false
}

func overpassQuery(lat, lon float64) string {
	a := fmt.Sprintf("250,%.6f,%.6f", lat, lon)
	e := fmt.Sprintf("400,%.6f,%.6f", lat, lon)
	return `[out:json][timeout:25];
(
  way(around:` + a + `)["railway"~"^(platform|platform_edge)$"];
  way(around:` + a + `)["public_transport"="platform"];
  relation(around:` + a + `)["railway"="platform"];
  relation(around:` + a + `)["public_transport"="platform"];
  way(around:` + a + `)["highway"="steps"];
  way(around:` + a + `)["conveying"];
  way(around:` + a + `)["highway"="elevator"];
  node(around:` + a + `)["highway"="elevator"];
  node(around:` + e + `)["railway"~"^(subway_entrance|train_station_entrance)$"];
  node(around:` + e + `)["entrance"]["railway"];
  node(around:` + a + `)["railway:platform:section"];
  node(around:` + a + `)["public_transport"="platform_section_sign"];
);
out geom tags;`
}

var overpassClient = &http.Client{Timeout: 50 * time.Second}

type Layouts struct {
	cfg Config
	db  *sql.DB

	overpass chan struct{} // max one Overpass request at a time (be polite)
	mu       sync.Mutex
	inflight map[string]*sync.Mutex
}

func NewLayouts(cfg Config, db *sql.DB) *Layouts {
	return &Layouts{cfg: cfg, db: db, overpass: make(chan struct{}, 1), inflight: map[string]*sync.Mutex{}}
}

func layoutKey(stopID string, lat, lon float64) string {
	if stopID != "" {
		return stopID
	}
	return fmt.Sprintf("pt:%.4f,%.4f", lat, lon)
}

func (ls *Layouts) fetchOverpass(ctx context.Context, lat, lon float64) (*Layout, error) {
	select {
	case ls.overpass <- struct{}{}:
	case <-ctx.Done():
		return nil, ctx.Err()
	}
	defer func() { <-ls.overpass }()
	var resp struct {
		Elements []struct {
			Type     string            `json:"type"`
			ID       int64             `json:"id"`
			Lat      float64           `json:"lat"`
			Lon      float64           `json:"lon"`
			Tags     map[string]string `json:"tags"`
			Geometry []*struct {
				Lat float64 `json:"lat"`
				Lon float64 `json:"lon"`
			} `json:"geometry"`
			Members []struct {
				Role     string `json:"role"`
				Geometry []*struct {
					Lat float64 `json:"lat"`
					Lon float64 `json:"lon"`
				} `json:"geometry"`
			} `json:"members"`
		} `json:"elements"`
	}
	var err error
	for _, u := range ls.cfg.OverpassURLs {
		req, _ := http.NewRequest("POST", strings.TrimSpace(u),
			strings.NewReader(url.Values{"data": {overpassQuery(lat, lon)}}.Encode()))
		req.Header.Set("Content-Type", "application/x-www-form-urlencoded")
		if err = doJSONWith(overpassClient, ctx, "overpass", req, &resp); err == nil {
			break
		}
		log.Printf("overpass %s: %v", u, err)
	}
	if err != nil {
		return nil, err
	}
	l := emptyLayout()
	for _, el := range resp.Elements {
		var g []Pt
		switch el.Type {
		case "node":
			g = []Pt{{el.Lat, el.Lon}}
		case "way":
			for _, p := range el.Geometry {
				if p != nil {
					g = append(g, Pt{p.Lat, p.Lon})
				}
			}
		case "relation":
			// Multipolygon platform: its outer ring(s) are the shape
			for _, m := range el.Members {
				if m.Role != "outer" && m.Role != "" {
					continue
				}
				for _, p := range m.Geometry {
					if p != nil {
						g = append(g, Pt{p.Lat, p.Lon})
					}
				}
			}
			if len(g) > 3 {
				g = append(g, g[0]) // closed shape
			}
		default:
			continue
		}
		l.Classify(fmt.Sprintf("%c%d", el.Type[0], el.ID), el.Tags, g)
	}
	return l, nil
}

func (ls *Layouts) Store(key string, lat, lon float64, l *Layout, source string) error {
	b, _ := json.Marshal(l)
	_, err := ls.db.Exec(`INSERT INTO station_layouts(key, lat, lon, source, fetched_at, platforms, data)
	    VALUES (?,?,?,?,?,?,?)
	    ON CONFLICT(key) DO UPDATE SET lat=excluded.lat, lon=excluded.lon, source=excluded.source,
	      fetched_at=excluded.fetched_at, platforms=excluded.platforms, data=excluded.data`,
		key, lat, lon, source, time.Now().Unix(), len(l.Platforms), string(b))
	return err
}

// cached returns the stored layout and whether it is still fresh.
func (ls *Layouts) cached(key string) (*Layout, bool) {
	var src, data string
	var at int64
	var n int
	err := ls.db.QueryRow(`SELECT source, fetched_at, platforms, data FROM station_layouts WHERE key=?`, key).
		Scan(&src, &at, &n, &data)
	if err != nil {
		return nil, false
	}
	l := emptyLayout()
	if json.Unmarshal([]byte(data), l) != nil {
		return nil, false
	}
	if src == "pbf" || src == "manual" {
		return l, true
	}
	maxAge := layoutMaxAge
	if n == 0 {
		maxAge = layoutEmptyAge
	}
	return l, time.Since(time.Unix(at, 0)) < maxAge
}

// nearestPBF finds a layout imported from a .pbf by position (imports are keyed by OSM station).
func (ls *Layouts) nearestPBF(lat, lon float64) *Layout {
	d := 0.004
	rows, err := ls.db.Query(`SELECT lat, lon, data FROM station_layouts WHERE source='pbf'
	    AND lat BETWEEN ? AND ? AND lon BETWEEN ? AND ?`, lat-d, lat+d, lon-2*d, lon+2*d)
	if err != nil {
		return nil
	}
	defer rows.Close()
	var best *Layout
	bestD := 300.0
	for rows.Next() {
		var la, lo float64
		var data string
		rows.Scan(&la, &lo, &data)
		if dd := haversine(Pt{lat, lon}, Pt{la, lo}); dd < bestD {
			l := emptyLayout()
			if json.Unmarshal([]byte(data), l) == nil {
				best, bestD = l, dd
			}
		}
	}
	return best
}

func (ls *Layouts) Get(ctx context.Context, stopID string, lat, lon float64, allowFetch bool) *Layout {
	key := layoutKey(stopID, lat, lon)
	l, fresh := ls.cached(key)
	if fresh {
		return l
	}
	if l == nil {
		if p := ls.nearestPBF(lat, lon); p != nil {
			return p
		}
	}
	if !allowFetch {
		return l
	}
	ls.mu.Lock()
	m, ok := ls.inflight[key]
	if !ok {
		m = &sync.Mutex{}
		ls.inflight[key] = m
	}
	ls.mu.Unlock()
	m.Lock()
	defer func() {
		m.Unlock()
		ls.mu.Lock()
		delete(ls.inflight, key)
		ls.mu.Unlock()
	}()
	if l2, fresh := ls.cached(key); fresh {
		return l2
	}
	// Fetch detached from the caller: if the trip response has to leave without advice,
	// the layout still lands in SQLite and the next request gets it instantly.
	type res struct {
		l   *Layout
		err error
	}
	ch := make(chan res, 1)
	go func() {
		fctx, cancel := context.WithTimeout(context.Background(), 60*time.Second)
		defer cancel()
		nl, err := ls.fetchOverpass(fctx, lat, lon)
		if err == nil {
			if serr := ls.Store(key, lat, lon, nl, "overpass"); serr != nil {
				log.Printf("store layout %s: %v", key, serr)
			}
			log.Printf("layout %s: %d platforms, %d connectors, %d entrances", key, len(nl.Platforms), len(nl.Connectors), len(nl.Entrances))
		}
		ch <- res{nl, err}
	}()
	var nl *Layout
	var err error
	select {
	case r := <-ch:
		nl, err = r.l, r.err
	case <-ctx.Done():
		return l
	}
	if err != nil {
		log.Printf("overpass %s: %v", key, err)
		return l // serve stale data if Overpass is down
	}
	return nl
}
