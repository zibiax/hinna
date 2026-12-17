package main

// SQLite storage.
//
//   se_stops            Swedish stop groups from Trafiklab Stop Lookup (for nearby search)
//   station_layouts     OSM platform/connector geometry per station (where to stand on the platform)
//   boarding_overrides  curated "board here" answers that beat the computed ones
//   train_specs         train length / car count / stopping rule per line or mode
//   boarding_feedback   thumbs up/down from the app on each piece of advice

import (
	"crypto/sha256"
	"database/sql"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"log"
	"os"
	"path/filepath"
	"time"

	_ "modernc.org/sqlite"
)

const schema = `
CREATE TABLE IF NOT EXISTS meta (k TEXT PRIMARY KEY, v TEXT);

CREATE TABLE IF NOT EXISTS se_stops (
    id TEXT PRIMARY KEY,
    name TEXT NOT NULL,
    lat REAL NOT NULL,
    lon REAL NOT NULL,
    area_type TEXT,
    modes TEXT NOT NULL DEFAULT '[]',
    daily REAL NOT NULL DEFAULT 0
);
CREATE INDEX IF NOT EXISTS se_stops_lat ON se_stops(lat);

CREATE TABLE IF NOT EXISTS station_layouts (
    key TEXT PRIMARY KEY,           -- stop id (Trafiklab area id / NSR:StopPlace) or "pt:lat,lon"
    lat REAL NOT NULL,
    lon REAL NOT NULL,
    source TEXT NOT NULL,           -- overpass | pbf | manual
    fetched_at INTEGER NOT NULL,
    platforms INTEGER NOT NULL DEFAULT 0,
    data TEXT NOT NULL              -- JSON: {platforms, connectors, entrances, sections}
);
CREATE INDEX IF NOT EXISTS station_layouts_lat ON station_layouts(lat);

CREATE TABLE IF NOT EXISTS boarding_overrides (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    stop_key TEXT NOT NULL,
    platform TEXT,                  -- NULL = any platform
    line TEXT,                      -- NULL = any line
    heading_deg REAL,               -- travel direction; NULL = any
    heading_tol REAL NOT NULL DEFAULT 60,
    target_lat REAL, target_lon REAL,
    target_radius_m REAL NOT NULL DEFAULT 150,
    part TEXT NOT NULL,             -- FRONT | MIDDLE | BACK | ANY
    car INTEGER, cars INTEGER,
    reason TEXT NOT NULL,
    seed INTEGER NOT NULL DEFAULT 0,
    created_at INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS boarding_overrides_stop ON boarding_overrides(stop_key);

CREATE TABLE IF NOT EXISTS train_specs (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    country TEXT,                   -- SE | NO | NULL
    mode TEXT NOT NULL,
    line TEXT,                      -- NULL = default for the mode
    length_m REAL NOT NULL,
    cars INTEGER NOT NULL,
    stops_at TEXT NOT NULL DEFAULT 'front'   -- front | centre
);

CREATE TABLE IF NOT EXISTS boarding_feedback (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    created_at INTEGER NOT NULL,
    stop_key TEXT NOT NULL,
    platform TEXT,
    line TEXT,
    heading_deg REAL,
    target_lat REAL, target_lon REAL,
    part TEXT, car INTEGER,
    source TEXT,
    vote INTEGER NOT NULL           -- +1 / -1
);
CREATE INDEX IF NOT EXISTS boarding_feedback_stop ON boarding_feedback(stop_key);
`

type trainSpecSeed struct {
	country, mode string
	length        float64
	cars          int
	stopsAt       string
}

var defaultTrainSpecs = []trainSpecSeed{
	{"SE", "METRO", 140, 3, "front"},         // Stockholm: full-length C20 = 3 cars (units)
	{"SE", "COMMUTER_RAIL", 214, 2, "front"}, // X60 double unit
	{"SE", "TRAM", 40, 1, "front"},
	{"SE", "TRAIN", 160, 6, "centre"},
	{"NO", "METRO", 108, 6, "front"}, // Oslo MX3000, 2 x 3-car units
	{"NO", "COMMUTER_RAIL", 214, 2, "front"},
	{"NO", "TRAM", 33, 1, "front"},
	{"NO", "TRAIN", 160, 6, "centre"},
}

func openDB(cfg Config) (*sql.DB, error) {
	if err := os.MkdirAll(filepath.Dir(cfg.DBPath), 0o755); err != nil {
		return nil, err
	}
	db, err := sql.Open("sqlite", cfg.DBPath+"?_pragma=journal_mode(WAL)&_pragma=busy_timeout(5000)&_pragma=foreign_keys(1)")
	if err != nil {
		return nil, err
	}
	db.SetMaxOpenConns(8) // WAL: concurrent readers; busy_timeout serialises the rare writes
	if _, err := db.Exec(schema); err != nil {
		return nil, fmt.Errorf("schema: %w", err)
	}
	var n int
	db.QueryRow(`SELECT COUNT(*) FROM train_specs`).Scan(&n)
	if n == 0 {
		for _, s := range defaultTrainSpecs {
			db.Exec(`INSERT INTO train_specs(country, mode, line, length_m, cars, stops_at) VALUES (?,?,NULL,?,?,?)`,
				s.country, s.mode, s.length, s.cars, s.stopsAt)
		}
	}
	migrateTrainSpecs(db)
	if err := loadSeedOverrides(db, cfg.SeedDir); err != nil {
		log.Printf("seed overrides: %v", err)
	}
	return db, nil
}

func metaGet(db *sql.DB, k string) string {
	var v string
	db.QueryRow(`SELECT v FROM meta WHERE k=?`, k).Scan(&v)
	return v
}

func metaSet(db *sql.DB, k, v string) {
	db.Exec(`INSERT INTO meta(k, v) VALUES (?, ?) ON CONFLICT(k) DO UPDATE SET v=excluded.v`, k, v)
}

// OverrideSeed is one entry of seed/overrides.json, which ships curated advice with the image.
type OverrideSeed struct {
	StopKey       string   `json:"stop_key"`
	Platform      *string  `json:"platform"`
	Line          *string  `json:"line"`
	HeadingDeg    *float64 `json:"heading_deg"`
	HeadingTol    *float64 `json:"heading_tol"`
	TargetLat     *float64 `json:"target_lat"`
	TargetLon     *float64 `json:"target_lon"`
	TargetRadiusM *float64 `json:"target_radius_m"`
	Part          string   `json:"part"`
	Car           *int     `json:"car"`
	Cars          *int     `json:"cars"`
	Reason        string   `json:"reason"`
}

func orDefault(p *float64, d float64) float64 {
	if p == nil {
		return d
	}
	return *p
}

// loadSeedOverrides replaces the seed rows whenever seed/overrides.json changes.
func loadSeedOverrides(db *sql.DB, dir string) error {
	raw, err := os.ReadFile(filepath.Join(dir, "overrides.json"))
	if os.IsNotExist(err) {
		return nil
	} else if err != nil {
		return err
	}
	sum := sha256.Sum256(raw)
	version := hex.EncodeToString(sum[:])
	if metaGet(db, "seed_overrides") == version {
		return nil
	}
	var f struct {
		Overrides []OverrideSeed `json:"overrides"`
	}
	if err := json.Unmarshal(raw, &f); err != nil {
		return err
	}
	tx, err := db.Begin()
	if err != nil {
		return err
	}
	defer tx.Rollback()
	tx.Exec(`DELETE FROM boarding_overrides WHERE seed = 1`)
	for _, o := range f.Overrides {
		if _, err := tx.Exec(`INSERT INTO boarding_overrides(stop_key, platform, line, heading_deg, heading_tol,
		    target_lat, target_lon, target_radius_m, part, car, cars, reason, seed, created_at)
		    VALUES (?,?,?,?,?,?,?,?,?,?,?,?,1,?)`,
			o.StopKey, o.Platform, o.Line, o.HeadingDeg, orDefault(o.HeadingTol, 60), o.TargetLat, o.TargetLon,
			orDefault(o.TargetRadiusM, 150), o.Part, o.Car, o.Cars, o.Reason, time.Now().Unix()); err != nil {
			return err
		}
	}
	if err := tx.Commit(); err != nil {
		return err
	}
	metaSet(db, "seed_overrides", version)
	log.Printf("loaded %d seed boarding overrides", len(f.Overrides))
	return nil
}

// Stockholm metro per line, as riders count cars (units with a gap between them):
// C20 runs as 3 cars on the green and blue lines (2 on some short trains),
// C30 runs as 2 cars on the red line. Both stop at the front of the platform.
var stockholmMetroSpecs = []struct {
	lines  []string
	length float64
	cars   int
}{
	{[]string{"10", "11", "17", "18", "19"}, 140, 3}, // C20
	{[]string{"13", "14"}, 140, 2},                   // C30
}

func migrateTrainSpecs(db *sql.DB) {
	// The first release used 8 for the Stockholm default; riders count units, not car bodies
	db.Exec(`UPDATE train_specs SET cars=3 WHERE country='SE' AND mode='METRO' AND line IS NULL AND cars=8`)
	for _, g := range stockholmMetroSpecs {
		for _, l := range g.lines {
			db.Exec(`INSERT INTO train_specs(country, mode, line, length_m, cars, stops_at)
			    SELECT 'SE','METRO',?,?,?,'front' WHERE NOT EXISTS
			    (SELECT 1 FROM train_specs WHERE country='SE' AND mode='METRO' AND line=?)`, l, g.length, g.cars, l)
		}
	}
}
