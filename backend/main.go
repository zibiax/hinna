// Hinna backend: holds the API keys, normalises Swedish (Trafiklab/ResRobot) and Norwegian
// (Entur) transit data into one API, and stores where-to-stand-on-the-platform data in SQLite.
package main

import (
	"context"
	"crypto/subtle"
	"database/sql"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"log"
	"net/http"
	"os"
	"os/signal"
	"sort"
	"strconv"
	"strings"
	"sync"
	"syscall"
	"time"
	_ "time/tzdata" // Europe/Stockholm in a scratch/alpine image
)

type Server struct {
	cfg         Config
	limit       *ipLimiter
	db          *sql.DB
	se          *Sweden
	no          *Norway
	layouts     *Layouts
	advisor     *Advisor
	vehicles    *Vehicles
	appFeedback *Feedback
	disruptions *Disruptions
	walker      *Walker
	deps        *ttlCache[[]Departure]
	search      *ttlCache[[]Stop]
	flights     flightGroup
}

func main() {
	cfg := loadConfig()
	if len(os.Args) > 1 && os.Args[1] == "import-pbf" {
		fs := flag.NewFlagSet("import-pbf", flag.ExitOnError)
		dbPath := fs.String("db", cfg.DBPath, "SQLite database")
		fs.Parse(os.Args[2:])
		if fs.NArg() == 0 {
			log.Fatal("usage: hinna-backend import-pbf [-db path] sweden-latest.osm.pbf [norway-latest.osm.pbf ...]")
		}
		cfg.DBPath = *dbPath
		db, err := openDB(cfg)
		if err != nil {
			log.Fatal(err)
		}
		for _, f := range fs.Args() {
			if err := importPBF(db, f); err != nil {
				log.Fatalf("%s: %v", f, err)
			}
		}
		return
	}

	db, err := openDB(cfg)
	if err != nil {
		log.Fatal(err)
	}
	usage = NewUsage(db)
	layouts := NewLayouts(cfg, db)
	s := &Server{
		cfg: cfg, limit: newIPLimiter(cfg.RatePerMinute), db: db, se: NewSweden(cfg, db), no: &Norway{cfg}, layouts: layouts,
		advisor: &Advisor{db: db, layouts: layouts},
		vehicles: func() *Vehicles {
			v := NewVehicles(cfg, &Norway{cfg})
			v.vt = NewVasttrafik(cfg.VTClientID, cfg.VTSecret)
			return v
		}(),
		appFeedback: NewFeedback(db),
		deps:        newTTLCache[[]Departure](departuresTTL, 5000),
		search:      newTTLCache[[]Stop](5*time.Minute, 5000),
	}
	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()
	s.disruptions = NewDisruptions(cfg, s.se, s.no, s.vehicles)
	if cfg.WalkRouterURL != "off" {
		s.walker = NewWalker(strings.TrimRight(cfg.WalkRouterURL, "/"))
	} else {
		s.walker = NewWalker("")
	}
	go s.stopListLoop(ctx)

	srv := &http.Server{Addr: cfg.Listen, Handler: s.routes(), ReadHeaderTimeout: 10 * time.Second}
	go func() {
		<-ctx.Done()
		sctx, c := context.WithTimeout(context.Background(), 10*time.Second)
		defer c()
		srv.Shutdown(sctx)
		usage.flush()
	}()
	log.Printf("hinna backend listening on %s (trafiklab: %v, resrobot: %v, gtfs-rt: %v, gtfs-static: %v, rate limit: %d/min per IP)",
		cfg.Listen, cfg.TrafiklabKey != "", cfg.ResRobotKey != "", cfg.GTFSRTKey != "", cfg.GTFSStaticKey != "", cfg.RatePerMinute)
	if err := srv.ListenAndServe(); err != nil && !errors.Is(err, http.ErrServerClosed) {
		log.Fatal(err)
	}
}

func (s *Server) stopListLoop(ctx context.Context) {
	for {
		if err := s.se.RefreshStopList(ctx, false); err != nil {
			log.Printf("stop list: %v", err)
		}
		select {
		case <-ctx.Done():
			return
		case <-time.After(6 * time.Hour):
		}
	}
}

func (s *Server) routes() http.Handler {
	m := http.NewServeMux()
	m.HandleFunc("GET /api/health", s.health)
	m.HandleFunc("GET /api/stops/nearby", s.nearby)
	m.HandleFunc("GET /api/stops/search", s.stopsSearch)
	m.HandleFunc("GET /api/places/search", s.placesSearch)
	m.HandleFunc("GET /api/departures", s.departures)
	m.HandleFunc("POST /api/trips", s.trips)
	m.HandleFunc("GET /api/vehicles", s.vehiclesIn)
	m.HandleFunc("GET /api/journey-vehicle", s.journeyVehicle)
	m.HandleFunc("POST /api/disruptions", s.findDisruptions)
	m.HandleFunc("POST /api/boarding", s.boarding)
	m.HandleFunc("POST /api/feedback", s.feedback)
	m.HandleFunc("POST /api/app-feedback", s.appFeedback.Handle)
	m.HandleFunc("GET /api/admin/app-feedback", s.admin(s.appFeedback.AdminList))
	m.HandleFunc("GET /api/layouts", s.layout)
	m.HandleFunc("GET /api/admin/feedback", s.admin(s.adminFeedback))
	m.HandleFunc("GET /api/admin/overrides", s.admin(s.adminOverrides))
	m.HandleFunc("POST /api/admin/overrides", s.admin(s.adminAddOverride))
	m.HandleFunc("DELETE /api/admin/overrides/{id}", s.admin(s.adminDeleteOverride))
	m.HandleFunc("POST /api/admin/refresh-stops", s.admin(s.adminRefreshStops))
	m.HandleFunc("GET /web/nearby", s.webNearby)
	m.HandleFunc("GET /download", s.download)
	m.HandleFunc("GET /download/latest.json", s.downloadInfo)
	m.HandleFunc("POST /api/admin/release", s.admin(s.adminUploadRelease))
	m.Handle("GET /", site())
	m.HandleFunc("GET /api/admin/usage", s.admin(func(w http.ResponseWriter, r *http.Request) { usage.Handle(w, r) }))
	return s.middleware(m)
}

func (s *Server) middleware(next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		start := time.Now()
		p := r.URL.Path
		// No app token: the app is open source, so it would be no secret. A per-IP limit protects the
		// upstream quotas instead. Admin endpoints keep their own token.
		if (strings.HasPrefix(p, "/api/") && p != "/api/health" && !strings.HasPrefix(p, "/api/admin/")) || strings.HasPrefix(p, "/web/") {
			if ok, retry := s.limit.allow(clientIP(r), time.Now()); !ok {
				s.limit.tooMany(w, retry)
				return
			}
		}
		rw := &statusWriter{ResponseWriter: w, status: 200}
		next.ServeHTTP(rw, r)
		if p != "/api/health" {
			log.Printf("%s %s %d %s", r.Method, p, rw.status, time.Since(start).Round(time.Millisecond))
		}
	})
}

type statusWriter struct {
	http.ResponseWriter
	status int
}

func (w *statusWriter) WriteHeader(c int) { w.status = c; w.ResponseWriter.WriteHeader(c) }

func (s *Server) admin(h http.HandlerFunc) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		if s.cfg.AdminToken == "" || subtle.ConstantTimeCompare([]byte(r.Header.Get("X-Admin-Token")), []byte(s.cfg.AdminToken)) != 1 {
			writeErr(w, 401, "admin token required")
			return
		}
		h(w, r)
	}
}

func writeJSON(w http.ResponseWriter, status int, v any) {
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	w.WriteHeader(status)
	json.NewEncoder(w).Encode(v)
}

func writeErr(w http.ResponseWriter, status int, msg string) {
	writeJSON(w, status, map[string]string{"error": msg})
}

func writeUpstream(w http.ResponseWriter, err error) {
	var ue *UpstreamError
	if errors.As(err, &ue) {
		log.Printf("upstream: %v", ue)
		writeErr(w, ue.Status, ue.Error())
		return
	}
	writeErr(w, 500, err.Error())
}

func qFloat(r *http.Request, k string) (float64, bool) {
	f, err := strconv.ParseFloat(r.URL.Query().Get(k), 64)
	return f, err == nil
}

func qInt(r *http.Request, k string, def, max int) int {
	if v, err := strconv.Atoi(r.URL.Query().Get(k)); err == nil && v > 0 {
		return min(v, max)
	}
	return def
}

// ------------------------------------------------------------------ handlers

func (s *Server) health(w http.ResponseWriter, r *http.Request) {
	var stops, layouts int
	s.db.QueryRow(`SELECT COUNT(*) FROM se_stops`).Scan(&stops)
	s.db.QueryRow(`SELECT COUNT(*) FROM station_layouts`).Scan(&layouts)
	writeJSON(w, 200, map[string]any{"ok": true, "se_stops": stops, "layouts": layouts,
		"keys": map[string]bool{"trafiklab": s.cfg.TrafiklabKey != "", "resrobot": s.cfg.ResRobotKey != "",
			"gtfs_rt": s.cfg.GTFSRTKey != "", "gtfs_static": s.cfg.GTFSStaticKey != ""},
		"rate_limit_per_minute": s.cfg.RatePerMinute})
}

func (s *Server) nearby(w http.ResponseWriter, r *http.Request) {
	lat, ok1 := qFloat(r, "lat")
	lon, ok2 := qFloat(r, "lon")
	if !ok1 || !ok2 {
		writeErr(w, 400, "lat and lon required")
		return
	}
	radius := qInt(r, "radius", 2500, 5000)
	limit := qInt(r, "limit", 80, 200)
	out := s.se.Nearby(lat, lon, radius, limit)
	if inNorwayBBox(lat, lon) {
		no, err := s.no.Nearby(r.Context(), lat, lon, radius, limit)
		if err != nil && len(out) == 0 {
			writeUpstream(w, err)
			return
		}
		out = append(out, no...)
	}
	sort.SliceStable(out, func(i, j int) bool { return *out[i].DistanceM < *out[j].DistanceM })
	if len(out) > limit {
		out = out[:limit]
	}
	if out == nil {
		out = []Stop{}
	}
	if r.URL.Query().Get("walk") == "1" {
		s.walker.Annotate(r.Context(), lat, lon, out)
	}
	writeJSON(w, 200, map[string]any{"stops": out})
}

func (s *Server) searchStops(ctx context.Context, q, country string) ([]Stop, error) {
	key := strings.ToLower(q) + "|" + country
	if hit, ok := s.search.Get(key); ok {
		return hit, nil
	}
	var mu sync.Mutex
	var wg sync.WaitGroup
	var se, no []Stop
	var errs []error
	if country == "" || country == "SE" {
		wg.Add(1)
		go func() {
			defer wg.Done()
			res, err := s.se.Search(ctx, q)
			mu.Lock()
			defer mu.Unlock()
			if err != nil {
				errs = append(errs, err)
			}
			se = res
		}()
	}
	if country == "" || country == "NO" {
		wg.Add(1)
		go func() {
			defer wg.Done()
			res, err := s.no.Search(ctx, q, "venue")
			mu.Lock()
			defer mu.Unlock()
			if err != nil {
				errs = append(errs, err)
			}
			for _, p := range res {
				if p.Kind == "stop" {
					no = append(no, Stop{ID: deref(p.ID), Name: p.Name, Lat: p.Lat, Lon: p.Lon, Country: "NO", Modes: p.Modes})
				}
			}
		}()
	}
	wg.Wait()
	out := append(se, no...)
	out = relevantNames(out, q)
	if len(out) == 0 && len(errs) > 0 {
		return nil, errs[0]
	}
	// Each provider ranks its own results (Sweden: exact name, then busiest stop), so keep that order
	if out == nil {
		out = []Stop{}
	}
	s.search.Put(key, out)
	return out, nil
}

func (s *Server) stopsSearch(w http.ResponseWriter, r *http.Request) {
	q := strings.TrimSpace(r.URL.Query().Get("q"))
	if len([]rune(q)) < 2 {
		writeErr(w, 400, "q must be at least 2 characters")
		return
	}
	out, err := s.searchStops(r.Context(), q, r.URL.Query().Get("country"))
	if err != nil {
		writeUpstream(w, err)
		return
	}
	writeJSON(w, 200, map[string]any{"stops": out})
}

// placesSearch returns stops + street addresses, for the trip planner's From/To fields.
func (s *Server) placesSearch(w http.ResponseWriter, r *http.Request) {
	q := strings.TrimSpace(r.URL.Query().Get("q"))
	if len([]rune(q)) < 2 {
		writeErr(w, 400, "q must be at least 2 characters")
		return
	}
	var wg sync.WaitGroup
	var stops []Stop
	var stopsErr error
	var photon struct {
		Features []struct {
			Geometry struct {
				Coordinates []float64 `json:"coordinates"`
			} `json:"geometry"`
			Properties map[string]any `json:"properties"`
		} `json:"features"`
	}
	wg.Add(2)
	go func() { defer wg.Done(); stops, stopsErr = s.searchStops(r.Context(), q, "") }()
	go func() {
		defer wg.Done()
		pq := map[string][]string{"q": {q}, "limit": {"10"}, "lang": {"en"}}
		if lat, ok := qFloat(r, "lat"); ok {
			if lon, ok := qFloat(r, "lon"); ok {
				pq["lat"], pq["lon"] = []string{fmt.Sprint(lat)}, []string{fmt.Sprint(lon)}
			}
		}
		if err := getJSON(r.Context(), "photon", s.cfg.PhotonURL, pq, nil, &photon); err != nil {
			log.Printf("photon: %v", err)
		}
	}()
	wg.Wait()
	places := []Place{}
	for i, st := range stops {
		if i == 8 {
			break
		}
		places = append(places, Place{Kind: "stop", ID: strp(st.ID), Name: st.Name, Lat: st.Lat, Lon: st.Lon,
			Country: st.Country, Modes: st.Modes})
	}
	str := func(m map[string]any, k string) string { v, _ := m[k].(string); return v }
	for _, f := range photon.Features {
		p := f.Properties
		cc := str(p, "countrycode")
		if (cc != "SE" && cc != "NO") || len(f.Geometry.Coordinates) < 2 {
			continue
		}
		street := strings.TrimSpace(str(p, "street") + " " + str(p, "housenumber"))
		var parts []string
		if n := str(p, "name"); n != "" {
			parts = append(parts, n)
			if street != "" {
				parts = append(parts, street)
			}
		} else if street != "" {
			parts = append(parts, street)
		}
		if c := str(p, "city"); c != "" {
			parts = append(parts, c)
		}
		if len(parts) == 0 {
			continue
		}
		places = append(places, Place{Kind: "address", Name: strings.Join(parts, ", "),
			Lat: f.Geometry.Coordinates[1], Lon: f.Geometry.Coordinates[0], Country: cc, Modes: []string{}})
	}
	if len(places) == 0 && stopsErr != nil {
		writeUpstream(w, stopsErr)
		return
	}
	writeJSON(w, 200, map[string]any{"places": places})
}

func (s *Server) departures(w http.ResponseWriter, r *http.Request) {
	id := r.URL.Query().Get("stop_id")
	country := r.URL.Query().Get("country")
	if id == "" || (country != "SE" && country != "NO") {
		writeErr(w, 400, "stop_id and country (SE|NO) required")
		return
	}
	deps, err := s.getDepartures(country, id)
	if err != nil {
		writeUpstream(w, err)
		return
	}
	writeJSON(w, 200, map[string]any{"stop_id": id, "country": country,
		"fetched_at": time.Now().Format(time.RFC3339), "departures": deps})
}

// getDepartures is the shared, cached, coalesced departures fetch.
func (s *Server) getDepartures(country, id string) ([]Departure, error) {
	key := country + "|" + id
	deps, ok := s.deps.Get(key)
	if !ok {
		v, err := s.flights.Do(key, func() (any, error) {
			// Detached from the request so one client hanging up doesn't fail the others waiting
			ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
			defer cancel()
			var d []Departure
			var err error
			if country == "SE" {
				d, err = s.se.Departures(ctx, id)
			} else {
				d, err = s.no.Departures(ctx, id)
			}
			if err == nil {
				s.deps.Put(key, d)
			}
			return d, err
		})
		if err != nil {
			return nil, err
		}
		deps = v.([]Departure)
	}
	return deps, nil
}

type TripPlace struct {
	ID      string  `json:"id"`
	Name    string  `json:"name"`
	Lat     float64 `json:"lat"`
	Lon     float64 `json:"lon"`
	Country string  `json:"country"`
}

func (s *Server) countryFor(p TripPlace) string {
	if p.Country == "SE" || p.Country == "NO" {
		return p.Country
	}
	if strings.HasPrefix(p.ID, "NSR:") {
		return "NO"
	}
	if len(s.se.Nearby(p.Lat, p.Lon, 4000, 1)) > 0 {
		return "SE"
	}
	if inNorwayBBox(p.Lat, p.Lon) {
		return "NO"
	}
	return "SE"
}

func (s *Server) trips(w http.ResponseWriter, r *http.Request) {
	var req struct {
		From     TripPlace        `json:"from"`
		To       TripPlace        `json:"to"`
		Time     *flexTime        `json:"time"`
		ArriveBy bool             `json:"arrive_by"`
		StepFree bool             `json:"step_free"`
		Avoid    []DisruptionLine `json:"avoid_lines"`
		// Off by default: only trips valid with the regional ticket
		AllowSeparateTickets bool `json:"allow_separate_tickets"`
		// "fewest_transfers" ranks trips by number of changes and searches for ones with fewer
		// changes; anything else ("fastest", empty) ranks by arrival
		Prefer string `json:"prefer"`
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
		writeErr(w, 400, "bad JSON: "+err.Error())
		return
	}
	if (req.From.Lat == 0 && req.From.ID == "") || (req.To.Lat == 0 && req.To.ID == "") {
		writeErr(w, 400, "from and to need lat/lon or id")
		return
	}
	req.From.Country, req.To.Country = s.countryFor(req.From), s.countryFor(req.To)
	useEntur := req.From.Country == "NO" || req.To.Country == "NO"
	fewest := req.Prefer == "fewest_transfers"
	var trips []*Trip
	var err error
	if useEntur {
		trips, err = s.no.Trips(r.Context(), req.From, req.To, req.Time.ptr(), req.ArriveBy, req.Avoid, fewest)
	} else {
		trips, err = s.se.Trips(r.Context(), req.From, req.To, req.Time.ptr(), req.ArriveBy, req.Avoid, req.AllowSeparateTickets, -1)
		if err == nil && fewest {
			trips = s.fewerChanges(r.Context(), trips, req.From, req.To, req.Time.ptr(), req.ArriveBy, req.Avoid, req.AllowSeparateTickets)
		}
	}
	if err != nil {
		writeUpstream(w, err)
		return
	}
	trips = avoidFilter(trips, req.Avoid)
	// Coordinate endpoints come back named "59.3295, 18.0016"; use what the user picked instead
	for _, t := range trips {
		if n := len(t.Legs); n > 0 {
			if req.From.ID == "" && req.From.Name != "" {
				t.Legs[0].From.Name = req.From.Name
			}
			if req.To.ID == "" && req.To.Name != "" {
				t.Legs[n-1].To.Name = req.To.Name
			}
		}
	}
	rankTrips(trips, fewest)
	if !useEntur {
		s.fillBusStopPositions(trips)
	}
	var wg sync.WaitGroup
	wg.Add(2)
	go func() {
		defer wg.Done()
		s.advisor.AnnotateTrips(r.Context(), trips, Pt{req.To.Lat, req.To.Lon}, req.StepFree)
	}()
	go func() { defer wg.Done(); s.disruptions.ForLegs(trips) }()
	wg.Wait()
	for _, t := range trips {
		for _, l := range t.Legs {
			if l.Disruptions == nil {
				l.Disruptions = []LegDisruption{}
			}
		}
	}
	provider := "resrobot"
	if useEntur {
		provider = "entur"
	}
	if trips == nil {
		trips = []*Trip{}
	}
	writeJSON(w, 200, map[string]any{"provider": provider, "trips": trips})
}

func (s *Server) boarding(w http.ResponseWriter, r *http.Request) {
	var req struct {
		StopID         string  `json:"stop_id"`
		Country        string  `json:"country"`
		Mode           string  `json:"mode"`
		Line           *string `json:"line"`
		ArrivalLat     float64 `json:"arrival_lat"`
		ArrivalLon     float64 `json:"arrival_lon"`
		Platform       *string `json:"platform"`
		ApproachLat    float64 `json:"approach_lat"`
		ApproachLon    float64 `json:"approach_lon"`
		TargetLat      float64 `json:"target_lat"`
		TargetLon      float64 `json:"target_lon"`
		TargetPlatform *string `json:"target_platform"`
		TargetLabel    string  `json:"target_label"`
		StepFree       bool    `json:"step_free"`
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
		writeErr(w, 400, "bad JSON: "+err.Error())
		return
	}
	ap, tg := Pt{req.ApproachLat, req.ApproachLon}, Pt{req.TargetLat, req.TargetLon}
	adv := s.advisor.Advise(r.Context(), AdviceInput{StopID: req.StopID, Country: req.Country, Mode: req.Mode,
		Line: req.Line, Arrival: Pt{req.ArrivalLat, req.ArrivalLon}, Platform: req.Platform, Approach: &ap,
		Target: &tg, TargetPlatform: req.TargetPlatform, TargetLabel: req.TargetLabel, StepFree: req.StepFree,
		AllowFetch: true})
	writeJSON(w, 200, map[string]any{"boarding": adv})
}

func (s *Server) feedback(w http.ResponseWriter, r *http.Request) {
	var f struct {
		StopKey    string   `json:"stop_key"`
		Platform   *string  `json:"platform"`
		Line       *string  `json:"line"`
		HeadingDeg *float64 `json:"heading_deg"`
		Target     *Pt      `json:"target"`
		Part       *string  `json:"part"`
		Car        *int     `json:"car"`
		Source     *string  `json:"source"`
		Vote       int      `json:"vote"`
	}
	if err := json.NewDecoder(r.Body).Decode(&f); err != nil || f.StopKey == "" || (f.Vote != 1 && f.Vote != -1) {
		writeErr(w, 400, "stop_key and vote (1|-1) required")
		return
	}
	var tlat, tlon *float64
	if f.Target != nil {
		tlat, tlon = &f.Target[0], &f.Target[1]
	}
	_, err := s.db.Exec(`INSERT INTO boarding_feedback(created_at, stop_key, platform, line, heading_deg, target_lat,
	    target_lon, part, car, source, vote) VALUES (?,?,?,?,?,?,?,?,?,?,?)`,
		time.Now().Unix(), f.StopKey, f.Platform, f.Line, f.HeadingDeg, tlat, tlon, f.Part, f.Car, f.Source, f.Vote)
	if err != nil {
		writeErr(w, 500, err.Error())
		return
	}
	writeJSON(w, 200, map[string]bool{"ok": true})
}

// layout returns the stored/fetched OSM layout for a station (debugging + curating overrides).
func (s *Server) layout(w http.ResponseWriter, r *http.Request) {
	lat, ok1 := qFloat(r, "lat")
	lon, ok2 := qFloat(r, "lon")
	if !ok1 || !ok2 {
		writeErr(w, 400, "lat and lon required")
		return
	}
	key := r.URL.Query().Get("stop_id")
	if r.URL.Query().Get("refresh") == "1" {
		s.db.Exec(`DELETE FROM station_layouts WHERE key=? AND source='overpass'`, layoutKey(key, lat, lon))
	}
	writeJSON(w, 200, map[string]any{"key": layoutKey(key, lat, lon), "layout": s.layouts.Get(r.Context(), key, lat, lon, true)})
}

// ------------------------------------------------------------------ admin

func rowsToMaps(rows *sql.Rows) []map[string]any {
	defer rows.Close()
	cols, _ := rows.Columns()
	out := []map[string]any{}
	for rows.Next() {
		vals := make([]any, len(cols))
		ptrs := make([]any, len(cols))
		for i := range vals {
			ptrs[i] = &vals[i]
		}
		rows.Scan(ptrs...)
		m := map[string]any{}
		for i, c := range cols {
			if b, ok := vals[i].([]byte); ok {
				m[c] = string(b)
			} else {
				m[c] = vals[i]
			}
		}
		out = append(out, m)
	}
	return out
}

func (s *Server) adminFeedback(w http.ResponseWriter, r *http.Request) {
	rows, err := s.db.Query(`SELECT stop_key, platform, line, part, source, ROUND(heading_deg, -1) AS heading,
	    SUM(vote = 1) AS up, SUM(vote = -1) AS down, COUNT(*) AS n, MAX(created_at) AS last
	    FROM boarding_feedback GROUP BY stop_key, platform, line, part, heading
	    HAVING n >= ? ORDER BY down DESC, n DESC LIMIT 500`, qInt(r, "min_votes", 1, 1000))
	if err != nil {
		writeErr(w, 500, err.Error())
		return
	}
	writeJSON(w, 200, map[string]any{"feedback": rowsToMaps(rows)})
}

func (s *Server) adminOverrides(w http.ResponseWriter, r *http.Request) {
	rows, err := s.db.Query(`SELECT * FROM boarding_overrides ORDER BY stop_key, id`)
	if err != nil {
		writeErr(w, 500, err.Error())
		return
	}
	writeJSON(w, 200, map[string]any{"overrides": rowsToMaps(rows)})
}

func (s *Server) adminAddOverride(w http.ResponseWriter, r *http.Request) {
	var o OverrideSeed
	if err := json.NewDecoder(r.Body).Decode(&o); err != nil || o.StopKey == "" || o.Reason == "" {
		writeErr(w, 400, "stop_key, part and reason required")
		return
	}
	switch o.Part {
	case "FRONT", "MIDDLE", "BACK", "ANY":
	default:
		writeErr(w, 400, "part must be FRONT, MIDDLE, BACK or ANY")
		return
	}
	res, err := s.db.Exec(`INSERT INTO boarding_overrides(stop_key, platform, line, heading_deg, heading_tol, target_lat,
	    target_lon, target_radius_m, part, car, cars, reason, seed, created_at) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,0,?)`,
		o.StopKey, o.Platform, o.Line, o.HeadingDeg, orDefault(o.HeadingTol, 60), o.TargetLat, o.TargetLon,
		orDefault(o.TargetRadiusM, 150), o.Part, o.Car, o.Cars, o.Reason, time.Now().Unix())
	if err != nil {
		writeErr(w, 500, err.Error())
		return
	}
	id, _ := res.LastInsertId()
	writeJSON(w, 200, map[string]int64{"id": id})
}

func (s *Server) adminDeleteOverride(w http.ResponseWriter, r *http.Request) {
	s.db.Exec(`DELETE FROM boarding_overrides WHERE id=?`, r.PathValue("id"))
	writeJSON(w, 200, map[string]bool{"ok": true})
}

func (s *Server) adminRefreshStops(w http.ResponseWriter, r *http.Request) {
	if err := s.se.RefreshStopList(r.Context(), true); err != nil {
		writeUpstream(w, err)
		return
	}
	var n int
	s.db.QueryRow(`SELECT COUNT(*) FROM se_stops`).Scan(&n)
	writeJSON(w, 200, map[string]any{"ok": true, "se_stops": n})
}

// vehiclesIn returns live vehicles inside the map viewport.
func (s *Server) vehiclesIn(w http.ResponseWriter, r *http.Request) {
	var b BBox
	var ok [4]bool
	b.MinLat, ok[0] = qFloat(r, "min_lat")
	b.MinLon, ok[1] = qFloat(r, "min_lon")
	b.MaxLat, ok[2] = qFloat(r, "max_lat")
	b.MaxLon, ok[3] = qFloat(r, "max_lon")
	if !ok[0] || !ok[1] || !ok[2] || !ok[3] || b.MinLat >= b.MaxLat || b.MinLon >= b.MaxLon {
		writeErr(w, 400, "min_lat, min_lon, max_lat, max_lon required")
		return
	}
	vs, sources, err := s.vehicles.In(r.Context(), b)
	if err != nil {
		writeUpstream(w, err)
		return
	}
	writeJSON(w, 200, map[string]any{"vehicles": vs, "sources": sources, "fetched_at": time.Now().Format(time.RFC3339)})
}

// findDisruptions returns active disruptions on the lines and stops the user follows, plus
// those affecting stops near them.
func (s *Server) findDisruptions(w http.ResponseWriter, r *http.Request) {
	var q DisruptionQuery
	if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 64<<10)).Decode(&q); err != nil {
		writeErr(w, 400, "bad JSON")
		return
	}
	if len(q.Lines) > 100 || len(q.Stops) > 100 {
		writeErr(w, 400, "follow at most 100 lines and 100 stops")
		return
	}
	ds, err := s.disruptions.Find(q)
	if err != nil {
		writeUpstream(w, err)
		return
	}
	writeJSON(w, 200, map[string]any{"disruptions": ds, "fetched_at": time.Now().Format(time.RFC3339)})
}

// relevantNames drops fuzzy matches that share no word with the query (Entur returns "Oslo S"
// for "T-Centralen"). A word counts if one is a prefix of the other, so typing is forgiving.
func relevantNames(stops []Stop, q string) []Stop {
	split := words // accent-insensitive: "Korsvagen" is relevant to "Korsvägen"
	qw := split(q)
	if len(qw) == 0 {
		return stops
	}
	var out []Stop
	for _, s := range stops {
		ok := false
		for _, n := range split(s.Name) {
			for _, w := range qw {
				if len(w) >= 2 && (strings.HasPrefix(n, w) || strings.HasPrefix(w, n) && len(n) >= 3) {
					ok = true
				}
			}
		}
		if ok {
			out = append(out, s)
		}
	}
	return out
}

// changes: how many times you change vehicle (transit legs minus one)
func (t *Trip) changes() int {
	n := 0
	for _, l := range t.Legs {
		if l.Mode != "WALK" {
			n++
		}
	}
	return max(n-1, 0)
}

// fewerChanges: ResRobot ranks by arrival, so a direct bus 10 minutes slower than a trip with
// two changes may not be among the results at all. Ask again with fewer changes allowed until
// nothing more turns up, keeping trips that aren't much later than the quickest one
// (a direct bus two hours later isn't an alternative).
func (s *Server) fewerChanges(ctx context.Context, trips []*Trip, from, to TripPlace, when *time.Time,
	arriveBy bool, avoid []DisruptionLine, allowSeparate bool) []*Trip {
	if len(trips) == 0 {
		return trips
	}
	least := trips[0].changes()
	var bestEnd, bestStart time.Time
	for _, t := range trips {
		least = min(least, t.changes())
		if e := tripTime(t.End); bestEnd.IsZero() || e.Before(bestEnd) {
			bestEnd = e
		}
		if st := tripTime(t.Start); bestStart.IsZero() || st.After(bestStart) {
			bestStart = st
		}
	}
	const slack = time.Hour
	for mc := least - 1; mc >= 0; mc-- {
		more, err := s.se.Trips(ctx, from, to, when, arriveBy, avoid, allowSeparate, mc)
		if err != nil || len(more) == 0 {
			break
		}
		added := false
		for _, t := range more {
			if (!arriveBy && tripTime(t.End).After(bestEnd.Add(slack))) || (arriveBy && tripTime(t.Start).Before(bestStart.Add(-slack))) {
				continue
			}
			trips = append(trips, t)
			added = true
		}
		if !added {
			break
		}
	}
	// The same trip can come back from both searches
	seen := map[string]bool{}
	out := trips[:0]
	for _, t := range trips {
		k := deref(t.Start) + deref(t.End)
		for _, l := range t.Legs {
			k += "|" + deref(l.Line)
		}
		if !seen[k] {
			seen[k] = true
			out = append(out, t)
		}
	}
	return out
}

func tripTime(p *string) time.Time {
	if p == nil {
		return time.Time{}
	}
	t, _ := time.Parse(time.RFC3339, *p)
	return t
}

// rankTrips puts the trip that gets you there first on top (ties: shorter trip first), or with
// fewestChanges the trips with the fewest changes first, and marks the one with the shortest
// travel time.
func rankTrips(trips []*Trip, fewestChanges bool) {
	parse := func(p *string) time.Time {
		if p == nil {
			return time.Time{}
		}
		t, _ := time.Parse(time.RFC3339, *p)
		return t
	}
	dur := func(t *Trip) time.Duration { return parse(t.End).Sub(parse(t.Start)) }
	sort.SliceStable(trips, func(i, j int) bool {
		if ci, cj := trips[i].changes(), trips[j].changes(); fewestChanges && ci != cj {
			return ci < cj
		}
		ei, ej := parse(trips[i].End), parse(trips[j].End)
		if !ei.Equal(ej) {
			return ei.Before(ej)
		}
		return dur(trips[i]) < dur(trips[j])
	})
	best := -1
	for i, t := range trips {
		if best < 0 || dur(t) < dur(trips[best]) {
			best = i
		}
	}
	if best >= 0 && len(trips) > 1 {
		trips[best].Fastest = true
	}
}

// journeyVehicle returns the vehicle running one trip leg ("your train"), or null if it isn't
// on its way yet. Norway: by Entur serviceJourney id. Sweden: the leg's departure is looked up
// on the boarding stop's departure board (line + time) to get its GTFS trip_id, which the
// regional vehicle feed carries. The resolved journey_id is returned so callers can reuse it.

// stopTimeFor returns when a journey is expected at a stop, from that stop's departure board.
func (s *Server) stopTimeFor(country, stopID, jid string) (string, bool) {
	if stopID == "" || jid == "" {
		return "", false
	}
	deps, err := s.getDepartures(country, stopID)
	if err != nil {
		return "", false
	}
	for _, d := range deps {
		if d.JourneyID == jid {
			if d.Expected != nil {
				return *d.Expected, true
			}
			return d.Scheduled, false
		}
	}
	return "", false
}

func (s *Server) journeyVehicle(w http.ResponseWriter, r *http.Request) {
	qv := r.URL.Query()
	country, jid := qv.Get("country"), qv.Get("journey_id")
	lat, _ := qFloat(r, "lat")
	lon, _ := qFloat(r, "lon")
	if country == "NO" {
		if jid == "" {
			writeErr(w, 400, "journey_id required for Norway")
			return
		}
		v, err := s.vehicles.norwayJourney(r.Context(), jid)
		if err != nil {
			writeUpstream(w, err)
			return
		}
		at, rt := s.stopTimeFor("NO", qv.Get("stop_id"), jid)
		writeJSON(w, 200, map[string]any{"vehicle": v, "journey_id": jid, "at_stop": strp(at), "at_stop_realtime": rt})
		return
	}
	// Västra Götaland: Västtrafik's own departures + positions (it has no Trafiklab real-time feed)
	if s.vehicles.vt.Enabled() && (strings.HasPrefix(jid, "VT:") || (jid == "" && vtArea.contains(lat, lon))) {
		at, _ := time.Parse(time.RFC3339, qv.Get("time"))
		v, j, atStop, err := s.vehicles.vt.Journey(r.Context(), jid, qv.Get("line"), qv.Get("dest"), qv.Get("platform"), at, lat, lon)
		if err != nil && v == nil && j == "" {
			writeUpstream(w, err)
			return
		}
		writeJSON(w, 200, map[string]any{"vehicle": v, "journey_id": strp(j), "at_stop": strp(atStop), "at_stop_realtime": atStop != ""})
		return
	}
	if jid == "" {
		stopID, line := qv.Get("stop_id"), qv.Get("line")
		at, err := time.Parse(time.RFC3339, qv.Get("time"))
		if stopID == "" || line == "" || err != nil {
			writeErr(w, 400, "journey_id, or stop_id + line + time required")
			return
		}
		deps, err := s.getDepartures("SE", stopID)
		if err != nil {
			writeUpstream(w, err)
			return
		}
		best := time.Duration(1 << 62)
		for _, d := range deps {
			if d.Line != line || d.JourneyID == "" {
				continue
			}
			for _, ts := range []*string{d.Expected, &d.Scheduled} {
				if ts == nil {
					continue
				}
				if t, err := time.Parse(time.RFC3339, *ts); err == nil {
					diff := t.Sub(at)
					if diff < 0 {
						diff = -diff
					}
					if diff <= 3*time.Minute && diff < best {
						best, jid = diff, d.JourneyID
					}
				}
			}
		}
		if jid == "" {
			writeJSON(w, 200, map[string]any{"vehicle": nil, "journey_id": nil})
			return
		}
	}
	if s.cfg.GTFSRTKey == "" {
		at, rt := s.stopTimeFor("SE", qv.Get("stop_id"), jid)
		writeJSON(w, 200, map[string]any{"vehicle": nil, "journey_id": jid, "at_stop": strp(at), "at_stop_realtime": rt})
		return
	}
	v, err := s.vehicles.swedenJourney(jid, lat, lon)
	if err != nil && v == nil {
		writeUpstream(w, err)
		return
	}
	if v != nil {
		cp := *v // the shared feed entry may lack a line number; the caller knows it
		if cp.Line == "" {
			cp.Line = qv.Get("line")
		}
		if cp.Mode == "OTHER" && qv.Get("mode") != "" {
			cp.Mode = qv.Get("mode")
		}
		v = &cp
	}
	at, rt := s.stopTimeFor("SE", qv.Get("stop_id"), jid)
	writeJSON(w, 200, map[string]any{"vehicle": v, "journey_id": jid, "at_stop": strp(at), "at_stop_realtime": rt})
}

// flexTime accepts RFC 3339 with or without seconds ("2026-12-24T08:15+01:00").
type flexTime time.Time

func (f *flexTime) UnmarshalJSON(b []byte) error {
	str := strings.Trim(string(b), `"`)
	for _, layout := range []string{time.RFC3339Nano, "2006-01-02T15:04Z07:00", "2006-01-02T15:04:05", "2006-01-02T15:04"} {
		if t, err := time.ParseInLocation(layout, str, tzSE); err == nil {
			*f = flexTime(t)
			return nil
		}
	}
	return fmt.Errorf("can't read time %q", str)
}

func (f *flexTime) ptr() *time.Time {
	if f == nil {
		return nil
	}
	t := time.Time(*f)
	return &t
}
