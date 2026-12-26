package main

import (
	"os"
	"strconv"
	"strings"
	"time"
)

type Config struct {
	TrafiklabKey    string
	ResRobotKey     string
	EnturClientName string
	RatePerMinute   int // requests per client IP per minute on /api and /web; 0 = no limit
	AdminToken      string
	DBPath          string
	SeedDir         string
	GTFSRTKey       string
	VTClientID      string
	VTSecret        string
	GTFSStaticKey   string
	OverpassURLs    []string
	PhotonURL       string
	WalkRouterURL   string
	Listen          string
}

const (
	trafiklabBase  = "https://realtime-api.trafiklab.se/v1"
	resrobotBase   = "https://api.resrobot.se/v2.1"
	enturJP        = "https://api.entur.io/journey-planner/v3/graphql"
	enturGeocoder  = "https://api.entur.io/geocoder/v1/autocomplete"
	userAgent      = "hinna-backend/1.0 (transit departures app)"
	stopListMaxAge = 7 * 24 * time.Hour  // refresh the Swedish stop list weekly
	layoutMaxAge   = 30 * 24 * time.Hour // re-fetch a station layout from OSM monthly
	layoutEmptyAge = 24 * time.Hour      // retry stations that had no OSM data daily
	departuresTTL  = 30 * time.Second    // shared cache; Trafiklab caches 60 s upstream anyway
)

var tzSE *time.Location

func env(k, def string) string {
	if v := strings.TrimSpace(os.Getenv(k)); v != "" {
		return v
	}
	return def
}

func envInt(k string, def int) int {
	if n, err := strconv.Atoi(env(k, "")); err == nil {
		return n
	}
	return def
}

func loadConfig() Config {
	var err error
	if tzSE, err = time.LoadLocation("Europe/Stockholm"); err != nil {
		panic(err)
	}
	return Config{
		TrafiklabKey:    env("TRAFIKLAB_REALTIME_KEY", ""),
		ResRobotKey:     env("RESROBOT_KEY", ""),
		EnturClientName: env("ENTUR_CLIENT_NAME", "martin-hinna"),
		RatePerMinute:   envInt("RATE_LIMIT_PER_MINUTE", 300),
		AdminToken:      env("ADMIN_TOKEN", ""),
		DBPath:          env("HINNA_DB", "/data/hinna.sqlite"),
		SeedDir:         env("HINNA_SEED_DIR", "seed"),
		GTFSRTKey:       env("TRAFIKLAB_GTFS_RT_KEY", ""),
		VTClientID:      env("VASTTRAFIK_CLIENT_ID", ""),
		VTSecret:        env("VASTTRAFIK_CLIENT_SECRET", ""),
		GTFSStaticKey:   env("TRAFIKLAB_GTFS_STATIC_KEY", ""),
		// Tried in order. Public Overpass mirrors come and go; for production use `import-pbf` instead
		OverpassURLs: strings.Split(env("OVERPASS_URLS",
			"https://maps.mail.ru/osm/tools/overpass/api/interpreter,https://overpass-api.de/api/interpreter,https://overpass.kumi.systems/api/interpreter"), ","),
		PhotonURL: env("PHOTON_URL", "https://photon.komoot.io/api/"),
		// Valhalla pedestrian routing for real walking distances; set to "off" to disable
		WalkRouterURL: env("WALK_ROUTER_URL", "https://valhalla1.openstreetmap.de"),
		Listen:        env("LISTEN", ":8080"),
	}
}
