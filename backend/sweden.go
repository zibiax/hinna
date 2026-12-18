package main

// Sweden: Trafiklab Realtime APIs (stop lookup + departures) and ResRobot 2.1 (trips).

import (
	"context"
	"database/sql"
	"encoding/json"
	"fmt"
	"log"
	"math"
	"net/url"
	"regexp"
	"sort"
	"strconv"
	"strings"
	"sync"
	"time"
)

type Sweden struct {
	cfg Config
	db  *sql.DB

	mu    sync.RWMutex
	byID  map[string]*seStop
	grid  map[[2]int][]*seStop
	ready bool
}

type seStop struct {
	Stop
	areaType string
	daily    float64
}

const gridDeg = 0.02 // ~2 km cells

func cell(lat, lon float64) [2]int {
	return [2]int{int(math.Floor(lat / gridDeg)), int(math.Floor(lon / gridDeg))}
}

func NewSweden(cfg Config, db *sql.DB) *Sweden {
	s := &Sweden{cfg: cfg, db: db}
	s.loadIndex()
	return s
}

// GTFS extended route types used by Trafiklab's transport_mode_code.
func modeFromTrafiklab(mode string, code int) string {
	switch {
	case code == 109:
		return "COMMUTER_RAIL" // pendeltåg
	case code >= 400 && code <= 405:
		return "METRO"
	case code >= 900 && code < 1000:
		return "TRAM"
	}
	switch strings.ToUpper(mode) {
	case "BUS":
		return "BUS"
	case "METRO":
		return "METRO"
	case "TRAIN":
		return "TRAIN"
	case "TRAM":
		return "TRAM"
	case "BOAT":
		return "FERRY"
	}
	return "OTHER"
}

// ------------------------------------------------------------ stop list (SQLite + in-memory grid)

type tlStopGroup struct {
	ID             string   `json:"id"`
	Name           string   `json:"name"`
	AreaType       string   `json:"area_type"`
	AverageDaily   float64  `json:"average_daily_stop_times"`
	TransportModes []string `json:"transport_modes"`
	Stops          []struct {
		ID  string   `json:"id"`
		Lat *float64 `json:"lat"`
		Lon *float64 `json:"lon"`
	} `json:"stops"`
}

type tlStopsResponse struct {
	StopGroups []tlStopGroup `json:"stop_groups"`
}

func groupToStop(g tlStopGroup) *seStop {
	var la, lo float64
	n := 0
	for _, c := range g.Stops {
		if c.Lat != nil && c.Lon != nil {
			la += *c.Lat
			lo += *c.Lon
			n++
		}
	}
	if n == 0 {
		return nil
	}
	set := map[string]bool{}
	for _, m := range g.TransportModes {
		if mm := modeFromTrafiklab(m, 0); mm != "OTHER" {
			set[mm] = true
		}
	}
	modes := setToSorted(set)
	return &seStop{Stop: Stop{ID: g.ID, Name: displayName(g.Name, modes), Lat: la / float64(n), Lon: lo / float64(n), Country: "SE",
		Modes: modes}, areaType: g.AreaType, daily: g.AverageDaily}
}

func setToSorted(m map[string]bool) []string {
	out := make([]string, 0, len(m))
	for k := range m {
		out = append(out, k)
	}
	sort.Strings(out)
	return out
}

func (s *Sweden) loadIndex() {
	rows, err := s.db.Query(`SELECT id, name, lat, lon, COALESCE(area_type,''), modes, daily FROM se_stops`)
	if err != nil {
		log.Printf("load stops: %v", err)
		return
	}
	defer rows.Close()
	byID := map[string]*seStop{}
	grid := map[[2]int][]*seStop{}
	for rows.Next() {
		st := &seStop{}
		var modes string
		rows.Scan(&st.ID, &st.Name, &st.Lat, &st.Lon, &st.areaType, &modes, &st.daily)
		json.Unmarshal([]byte(modes), &st.Modes)
		st.Name = displayName(st.Name, st.Modes)
		st.Country = "SE"
		byID[st.ID] = st
		if st.areaType != "META_STOP" { // meta-stops group several stations; nearby lists concrete ones
			c := cell(st.Lat, st.Lon)
			grid[c] = append(grid[c], st)
		}
	}
	s.mu.Lock()
	s.byID, s.grid, s.ready = byID, grid, len(byID) > 0
	s.mu.Unlock()
	log.Printf("Swedish stop index: %d stop groups", len(byID))
}

func (s *Sweden) RefreshStopList(ctx context.Context, force bool) error {
	if s.cfg.TrafiklabKey == "" {
		return fmt.Errorf("TRAFIKLAB_REALTIME_KEY not set; Swedish nearby search disabled")
	}
	last, _ := strconv.ParseInt(metaGet(s.db, "se_stops_at"), 10, 64)
	if !force && time.Since(time.Unix(last, 0)) < stopListMaxAge && s.ready {
		return nil
	}
	log.Printf("downloading Swedish stop list from Trafiklab")
	var resp tlStopsResponse
	if err := getJSON(ctx, "trafiklab", trafiklabBase+"/stops/list", url.Values{"key": {s.cfg.TrafiklabKey}}, nil, &resp); err != nil {
		return err
	}
	// Keep modes learned from departures (e.g. COMMUTER_RAIL) across refreshes
	s.mu.RLock()
	learned := map[string][]string{}
	for id, st := range s.byID {
		learned[id] = st.Modes
	}
	s.mu.RUnlock()

	tx, err := s.db.Begin()
	if err != nil {
		return err
	}
	defer tx.Rollback()
	tx.Exec(`DELETE FROM se_stops`)
	stmt, err := tx.Prepare(`INSERT OR REPLACE INTO se_stops(id, name, lat, lon, area_type, modes, daily) VALUES (?,?,?,?,?,?,?)`)
	if err != nil {
		return err
	}
	n := 0
	for _, g := range resp.StopGroups {
		st := groupToStop(g)
		if st == nil {
			continue
		}
		set := map[string]bool{}
		for _, m := range append(st.Modes, learned[st.ID]...) {
			set[m] = true
		}
		mj, _ := json.Marshal(setToSorted(set))
		if _, err := stmt.Exec(st.ID, st.Name, st.Lat, st.Lon, st.areaType, string(mj), st.daily); err != nil {
			return err
		}
		n++
	}
	stmt.Close()
	if err := tx.Commit(); err != nil {
		return err
	}
	metaSet(s.db, "se_stops_at", strconv.FormatInt(time.Now().Unix(), 10))
	log.Printf("stored %d Swedish stop groups", n)
	s.loadIndex()
	return nil
}

func (s *Sweden) Nearby(lat, lon float64, radiusM, limit int) []Stop {
	s.mu.RLock()
	defer s.mu.RUnlock()
	here := Pt{lat, lon}
	dLat := float64(radiusM) / 111_320
	dLon := float64(radiusM) / (111_320 * math.Max(0.2, math.Cos(rad(lat))))
	c0, c1 := cell(lat-dLat, lon-dLon), cell(lat+dLat, lon+dLon)
	var out []Stop
	for i := c0[0]; i <= c1[0]; i++ {
		for j := c0[1]; j <= c1[1]; j++ {
			for _, st := range s.grid[[2]int{i, j}] {
				d := haversine(here, Pt{st.Lat, st.Lon})
				if d <= float64(radiusM) {
					cp := st.Stop
					cp.DistanceM = intp(int(math.Round(d)))
					out = append(out, cp)
				}
			}
		}
	}
	sort.Slice(out, func(a, b int) bool { return *out[a].DistanceM < *out[b].DistanceM })
	if len(out) > limit {
		out = out[:limit]
	}
	return out
}

func (s *Sweden) Get(id string) (Stop, bool) {
	s.mu.RLock()
	defer s.mu.RUnlock()
	st, ok := s.byID[id]
	if !ok {
		return Stop{}, false
	}
	return st.Stop, true
}

func (s *Sweden) learnModes(id string, modes map[string]bool) {
	s.mu.Lock()
	st, ok := s.byID[id]
	if !ok {
		s.mu.Unlock()
		return
	}
	set := map[string]bool{}
	for _, m := range st.Modes {
		set[m] = true
	}
	changed := false
	for m := range modes {
		if m != "OTHER" && !set[m] {
			set[m] = true
			changed = true
		}
	}
	if changed {
		st.Modes = setToSorted(set)
	}
	mj, _ := json.Marshal(st.Modes)
	s.mu.Unlock()
	if changed {
		s.db.Exec(`UPDATE se_stops SET modes=? WHERE id=?`, string(mj), id)
	}
}

// fold makes text comparable without accents or case: "Korsvägen" and "korsvagen" match.
func fold(x string) string {
	var b strings.Builder
	for _, r := range strings.ToLower(x) {
		switch r {
		case 'å', 'ä', 'á', 'à', 'â', 'ã', 'æ':
			r = 'a'
		case 'ö', 'ø', 'ó', 'ò', 'ô', 'õ':
			r = 'o'
		case 'é', 'è', 'ê', 'ë':
			r = 'e'
		case 'ü', 'ú', 'ù', 'û':
			r = 'u'
		case 'í', 'ì', 'î', 'ï':
			r = 'i'
		}
		b.WriteRune(r)
	}
	return b.String()
}

func words(x string) []string {
	return strings.FieldsFunc(fold(x), func(r rune) bool {
		return r == ' ' || r == '-' || r == ',' || r == '(' || r == ')' || r == '/' || r == '.'
	})
}

// searchLocal searches the in-memory stop list without caring about å/ä/ö or case. Every word
// typed must start a word of the stop's name. Exact and leading matches first, then busiest.
func (s *Sweden) searchLocal(q string, limit int) []Stop {
	qw := words(q)
	if len(qw) == 0 {
		return nil
	}
	fq := strings.Join(qw, " ")
	type hit struct {
		st    *seStop
		score int
	}
	var hits []hit
	s.mu.RLock()
	for _, st := range s.byID {
		nw := words(st.Name)
		ok := true
		for _, w := range qw {
			found := false
			for _, n := range nw {
				if strings.HasPrefix(n, w) {
					found = true
					break
				}
			}
			if !found {
				ok = false
				break
			}
		}
		if !ok {
			continue
		}
		fn := strings.Join(nw, " ")
		score := 2
		if fn == fq || strings.HasSuffix(fn, " "+fq) { // "Göteborg Korsvägen" is as exact as "Korsvägen"
			score = 0
		} else if strings.HasPrefix(fn, fq) {
			score = 1
		}
		hits = append(hits, hit{st, score})
	}
	s.mu.RUnlock()
	sort.Slice(hits, func(i, j int) bool {
		if hits[i].score != hits[j].score {
			return hits[i].score < hits[j].score
		}
		return hits[i].st.daily > hits[j].st.daily
	})
	var out []Stop
	for _, h := range hits {
		if len(out) == limit {
			break
		}
		out = append(out, h.st.Stop)
	}
	return out
}

// Search finds Swedish stops. The local stop list handles missing å/ä/ö; Trafiklab's own name
// search (exact spelling) is only needed before the stop list has been downloaded.
func (s *Sweden) Search(ctx context.Context, q string) ([]Stop, error) {
	s.mu.RLock()
	ready := s.ready
	s.mu.RUnlock()
	if ready {
		return s.searchLocal(q, 20), nil
	}
	if s.cfg.TrafiklabKey == "" {
		return nil, upstream("trafiklab", 503, "TRAFIKLAB_REALTIME_KEY is not set on the server")
	}
	var resp tlStopsResponse
	if err := getJSON(ctx, "trafiklab", trafiklabBase+"/stops/name/"+url.PathEscape(q),
		url.Values{"key": {s.cfg.TrafiklabKey}}, nil, &resp); err != nil {
		return nil, err
	}
	var out []Stop
	for _, g := range resp.StopGroups {
		if st := groupToStop(g); st != nil {
			out = append(out, st.Stop)
			if len(out) == 20 {
				break
			}
		}
	}
	return out, nil
}

// ------------------------------------------------------------ departures

func seTime(s string) *string {
	if s == "" {
		return nil
	}
	for _, layout := range []string{"2006-01-02T15:04:05", "2006-01-02T15:04"} {
		if t, err := time.ParseInLocation(layout, s, tzSE); err == nil {
			r := t.Format(time.RFC3339)
			return &r
		}
	}
	return nil
}

type tlDeparturesResponse struct {
	Departures []struct {
		Scheduled string `json:"scheduled"`
		Realtime  string `json:"realtime"`
		Canceled  any    `json:"canceled"`
		IsRT      bool   `json:"is_realtime"`
		Route     struct {
			Name        string  `json:"name"`
			Designation *string `json:"designation"`
			ModeCode    int     `json:"transport_mode_code"`
			Mode        string  `json:"transport_mode"`
			Direction   string  `json:"direction"`
			Destination struct {
				Name string `json:"name"`
			} `json:"destination"`
		} `json:"route"`
		Trip struct {
			TripID    string `json:"trip_id"`
			StartDate string `json:"start_date"`
		} `json:"trip"`
		Stop struct {
			Lat *float64 `json:"lat"`
			Lon *float64 `json:"lon"`
		} `json:"stop"`
		ScheduledPlatform *struct {
			Designation string `json:"designation"`
		} `json:"scheduled_platform"`
		RealtimePlatform *struct {
			Designation string `json:"designation"`
		} `json:"realtime_platform"`
		Alerts []struct {
			Title string `json:"title"`
			Text  string `json:"text"`
		} `json:"alerts"`
	} `json:"departures"`
}

func truthy(v any) bool {
	switch x := v.(type) {
	case bool:
		return x
	case string:
		return strings.EqualFold(x, "true")
	}
	return false
}

func (s *Sweden) Departures(ctx context.Context, id string) ([]Departure, error) {
	if s.cfg.TrafiklabKey == "" {
		return nil, upstream("trafiklab", 503, "TRAFIKLAB_REALTIME_KEY is not set on the server")
	}
	var resp tlDeparturesResponse
	if err := getJSON(ctx, "trafiklab", trafiklabBase+"/departures/"+url.PathEscape(id),
		url.Values{"key": {s.cfg.TrafiklabKey}}, nil, &resp); err != nil {
		return nil, err
	}
	if len(resp.Departures) == 0 {
		// Quiet (rural) stop: Trafiklab answers one hour at a time, so look further ahead for the
		// next departures, up to 6 hours. Cached longer than usual: rural timetables don't move.
		if hit, ok := lookahead.Get(id); ok {
			resp = hit
		} else {
			now := time.Now().In(tzSE)
			for h := 1; h <= 6 && len(resp.Departures) == 0; h++ {
				at := now.Add(time.Duration(h) * time.Hour).Format("2006-01-02T15:04")
				if err := getJSON(ctx, "trafiklab", trafiklabBase+"/departures/"+url.PathEscape(id)+"/"+at,
					url.Values{"key": {s.cfg.TrafiklabKey}}, nil, &resp); err != nil {
					break
				}
			}
			lookahead.Put(id, resp)
		}
	}
	out := make([]Departure, 0, len(resp.Departures))
	modes := map[string]bool{}
	for _, d := range resp.Departures {
		mode := modeFromTrafiklab(d.Route.Mode, d.Route.ModeCode)
		modes[mode] = true
		line := d.Route.Name
		if d.Route.Designation != nil && *d.Route.Designation != "" {
			line = *d.Route.Designation
		}
		dest := d.Route.Direction
		if dest == "" {
			dest = d.Route.Destination.Name
		}
		var plat *string
		if d.RealtimePlatform != nil {
			plat = strp(d.RealtimePlatform.Designation)
		} else if d.ScheduledPlatform != nil {
			plat = strp(d.ScheduledPlatform.Designation)
		}
		dep := Departure{
			ID:          d.Trip.TripID + ":" + d.Trip.StartDate + ":" + d.Scheduled,
			Line:        line,
			Destination: dest,
			Mode:        mode,
			Scheduled:   deref(seTime(d.Scheduled)),
			Platform:    plat,
			Cancelled:   truthy(d.Canceled),
			Realtime:    d.IsRT,
			StopLat:     d.Stop.Lat,
			StopLon:     d.Stop.Lon,
			Alerts:      []string{},
			JourneyID:   d.Trip.TripID,
		}
		if d.IsRT {
			dep.Expected = seTime(d.Realtime)
		}
		for _, a := range d.Alerts {
			if a.Title != "" {
				dep.Alerts = append(dep.Alerts, a.Title)
			} else if a.Text != "" {
				dep.Alerts = append(dep.Alerts, a.Text)
			}
		}
		out = append(out, dep)
	}
	s.learnModes(id, modes)
	return out, nil
}

// ------------------------------------------------------------ trips (ResRobot)

var resrobotCat = map[string]string{"1": "TRAIN", "2": "TRAIN", "3": "BUS", "4": "COMMUTER_RAIL", "5": "METRO",
	"6": "TRAM", "7": "BUS", "8": "FERRY", "9": "OTHER"}

// asList handles ResRobot fields that are an object when there is one item and an array otherwise.
func asList(raw json.RawMessage) []json.RawMessage {
	raw = json.RawMessage(strings.TrimSpace(string(raw)))
	if len(raw) == 0 || string(raw) == "null" {
		return nil
	}
	if raw[0] == '[' {
		var l []json.RawMessage
		json.Unmarshal(raw, &l)
		return l
	}
	return []json.RawMessage{raw}
}

type rrPoint struct {
	Name      string   `json:"name"`
	ExtID     string   `json:"extId"`
	Lat       *float64 `json:"lat"`
	Lon       *float64 `json:"lon"`
	Date      string   `json:"date"`
	Time      string   `json:"time"`
	RtDate    string   `json:"rtDate"`
	RtTime    string   `json:"rtTime"`
	Track     string   `json:"track"`
	RtTrack   string   `json:"rtTrack"`
	ArrDate   string   `json:"arrDate"`
	ArrTime   string   `json:"arrTime"`
	RtArrDate string   `json:"rtArrDate"`
	RtArrTime string   `json:"rtArrTime"`
	DepDate   string   `json:"depDate"`
	DepTime   string   `json:"depTime"`
	RtDepDate string   `json:"rtDepDate"`
	RtDepTime string   `json:"rtDepTime"`
}

// callTime is when the vehicle is at an intermediate stop: real-time arrival, else planned.
func (p rrPoint) callTime() *string {
	pick := func(a, b string) string {
		if a != "" {
			return a
		}
		return b
	}
	d, t := pick(p.RtArrDate, p.ArrDate), pick(p.RtArrTime, p.ArrTime)
	if t == "" {
		d, t = pick(p.RtDepDate, p.DepDate), pick(p.RtDepTime, p.DepTime)
	}
	if d == "" || t == "" {
		return nil
	}
	return seTime(d + "T" + t)
}

func (p rrPoint) when() *string {
	d, t := p.Date, p.Time
	if p.RtDate != "" {
		d = p.RtDate
	}
	if p.RtTime != "" {
		t = p.RtTime
	}
	if d == "" || t == "" {
		return nil
	}
	return seTime(d + "T" + t)
}

func (p rrPoint) place() LegPlace {
	tr := p.Track
	if p.RtTrack != "" {
		tr = p.RtTrack
	}
	return LegPlace{Name: cleanStopName(p.Name), Lat: p.Lat, Lon: p.Lon, StopID: strp(p.ExtID), Platform: strp(tr)}
}

// legName prefers the stop list's display name for a stop id (see displayName).
func (s *Sweden) legName(lp *LegPlace) {
	if lp.StopID == nil {
		return
	}
	if st, ok := s.Get(*lp.StopID); ok {
		lp.Name = st.Name
	}
}

var digits = regexp.MustCompile(`^\d+$`)

// Operators whose own trains take the county (länstrafik) tickets even though ResRobot labels
// them "Regional tåg". Everything else outside "Länstrafik …" needs its own ticket
// (SJ, Mälartåg, Arlanda Express, Flygbussarna, Flixbus, …).
var countyTicketOperators = []string{"öresundståg", "krösatåg", "pågatåg", "västtåg", "upptåg", "norrtåg",
	"skånetrafiken", "västtrafik", "östgötatrafiken", "länstrafik", "storstockholms lokaltrafik", "upplands lokaltrafik"}

func needsOwnTicket(catOutL, operator string) bool {
	if strings.HasPrefix(strings.ToLower(strings.TrimSpace(catOutL)), "länstrafik") {
		return false
	}
	op := strings.ToLower(operator)
	for _, ok := range countyTicketOperators {
		if strings.Contains(op, ok) {
			return false
		}
	}
	return true
}

// Trips plans with ResRobot. Unless separate tickets are allowed, trips using services that
// need their own ticket are dropped, paging forward until there are enough left.
// maxChange limits the number of changes (-1: no limit).
func (s *Sweden) Trips(ctx context.Context, from, to TripPlace, when *time.Time, arriveBy bool,
	avoid []DisruptionLine, allowSeparate bool, maxChange int) ([]*Trip, error) {
	if s.cfg.ResRobotKey == "" {
		return nil, upstream("resrobot", 503, "RESROBOT_KEY is not set on the server")
	}
	q := url.Values{"format": {"json"}, "accessId": {s.cfg.ResRobotKey}, "passlist": {"1"}, "numF": {"6"}, "lang": {"sv"}}
	for _, x := range []struct {
		prefix string
		p      TripPlace
	}{{"origin", from}, {"dest", to}} {
		if x.p.ID != "" && x.p.Country == "SE" && digits.MatchString(x.p.ID) {
			q.Set(x.prefix+"Id", x.p.ID)
		} else {
			q.Set(x.prefix+"CoordLat", strconv.FormatFloat(x.p.Lat, 'f', 6, 64))
			q.Set(x.prefix+"CoordLong", strconv.FormatFloat(x.p.Lon, 'f', 6, 64))
		}
	}
	if when != nil {
		l := when.In(tzSE)
		q.Set("date", l.Format("2006-01-02"))
		q.Set("time", l.Format("15:04"))
	}
	if arriveBy {
		q.Set("searchForArrival", "1")
	}
	if maxChange >= 0 {
		q.Set("maxChange", strconv.Itoa(maxChange))
	}
	if len(avoid) > 0 {
		// HAFAS line filter: "!" excludes a line. The caller also post-filters.
		var ex []string
		for _, a := range avoid {
			ex = append(ex, "!"+a.Line)
		}
		q.Set("lines", strings.Join(ex, ","))
		if _, _, err := s.tripPage(ctx, q); err != nil {
			q.Del("lines") // filter not accepted: plain search + post-filtering
		}
	}
	var out []*Trip
	seen := map[string]bool{}
	for page := 0; page < 4; page++ {
		trips, next, err := s.tripPage(ctx, q)
		if err != nil {
			if page == 0 {
				return nil, err
			}
			break
		}
		for _, t := range trips {
			if !allowSeparate && t.needsOwnTicket() {
				continue
			}
			k := deref(t.Start) + deref(t.End)
			for _, l := range t.Legs {
				k += "|" + deref(l.Line)
			}
			if !seen[k] {
				seen[k] = true
				out = append(out, t)
			}
		}
		if len(out) >= 4 || next == "" {
			break
		}
		q.Set("context", next) // scroll to later (or earlier, for arrive-by) connections
	}
	return out, nil
}

func (t *Trip) needsOwnTicket() bool {
	for _, l := range t.Legs {
		if l.OwnTicket {
			return true
		}
	}
	return false
}

// tripPage fetches one ResRobot result page and the context string for the next one.
func (s *Sweden) tripPage(ctx context.Context, q url.Values) ([]*Trip, string, error) {
	var resp struct {
		Trip json.RawMessage `json:"Trip"`
		ScrF string          `json:"scrF"`
		ScrB string          `json:"scrB"`
	}
	if err := getJSON(ctx, "resrobot", resrobotBase+"/trip", q, nil, &resp); err != nil {
		return nil, "", err
	}
	next := resp.ScrF
	if q.Get("searchForArrival") == "1" {
		next = resp.ScrB
	}
	var out []*Trip
	for _, rawTrip := range asList(resp.Trip) {
		var t struct {
			LegList struct {
				Leg json.RawMessage `json:"Leg"`
			} `json:"LegList"`
		}
		json.Unmarshal(rawTrip, &t)
		trip := &Trip{}
		for _, rawLeg := range asList(t.LegList.Leg) {
			var l struct {
				Type        string          `json:"type"`
				Cancelled   bool            `json:"cancelled"`
				Direction   string          `json:"direction"`
				Origin      rrPoint         `json:"Origin"`
				Destination rrPoint         `json:"Destination"`
				Product     json.RawMessage `json:"Product"`
				Stops       struct {
					Stop json.RawMessage `json:"Stop"`
				} `json:"Stops"`
			}
			json.Unmarshal(rawLeg, &l)
			leg := &Leg{Direction: strp(s.directionName(l.Direction)), From: l.Origin.place(), To: l.Destination.place(),
				Start: l.Origin.when(), End: l.Destination.when(), Country: "SE", Path: []Pt{}, Cancelled: l.Cancelled}
			if l.Type == "WALK" || l.Type == "TRSF" {
				leg.Mode = "WALK"
			} else {
				var prod struct {
					Name          string `json:"name"`
					Num           string `json:"num"`
					CatCode       any    `json:"catCode"`
					CatOutL       string `json:"catOutL"`
					Operator      string `json:"operator"`
					DisplayNumber string `json:"displayNumber"`
				}
				if ps := asList(l.Product); len(ps) > 0 {
					json.Unmarshal(ps[0], &prod)
				}
				leg.Mode = resrobotCat[fmt.Sprint(prod.CatCode)]
				if leg.Mode == "" {
					leg.Mode = "OTHER"
				}
				for _, c := range []string{prod.DisplayNumber, prod.Num, prod.Name} {
					if c != "" {
						leg.Line = strp(c)
						break
					}
				}
				leg.Operator = strings.TrimSpace(prod.Operator)
				leg.OwnTicket = needsOwnTicket(prod.CatOutL, prod.Operator)
			}
			raw := asList(l.Stops.Stop)
			leg.Stops = []LegStop{}
			for i, rs := range raw {
				var st rrPoint
				json.Unmarshal(rs, &st)
				if st.Lat != nil && st.Lon != nil {
					leg.Path = append(leg.Path, Pt{*st.Lat, *st.Lon})
				}
				if i > 0 && i < len(raw)-1 { // the list includes the boarding and alighting stops
					leg.Stops = append(leg.Stops, LegStop{Name: cleanStopName(st.Name), Time: st.callTime(), Lat: st.Lat, Lon: st.Lon})
				}
			}
			if len(leg.Path) == 0 {
				a, ok1 := leg.From.pt()
				b, ok2 := leg.To.pt()
				if ok1 && ok2 {
					leg.Path = []Pt{a, b}
				}
			}
			s.legName(&leg.From)
			s.legName(&leg.To)
			trip.Legs = append(trip.Legs, leg)
		}
		if len(trip.Legs) > 0 {
			trip.Start, trip.End = trip.Legs[0].Start, trip.Legs[len(trip.Legs)-1].End
			out = append(out, trip)
		}
	}
	return out, next, nil
}

// ResRobot appends the municipality: "Alvik T-bana (Stockholm kn)". Travellers don't need it.
var kommunSuffix = regexp.MustCompile(`\s*\([^()]* kn\)$`)

func cleanStopName(n string) string { return kommunSuffix.ReplaceAllString(n, "") }

// Mode words that Trafiklab puts on stop names ("Kristineberg T-bana", "Alvik strand Spårv").
var modeSuffix = regexp.MustCompile(`(?i)\s+(t-bana|tunnelbana|spårv|spårväg|buss|bussterminal|pendeltåg)$`)

// displayName drops a mode word from a stop's name when the stop serves several modes,
// so a bus departure isn't listed under "… T-bana". Single-mode stops keep their name.
func displayName(name string, modes []string) string {
	if len(modes) < 2 {
		return name
	}
	if n := strings.TrimSpace(modeSuffix.ReplaceAllString(name, "")); n != "" {
		return n
	}
	return name
}

// directionName: "Farsta Strand T-bana (Stockholm kn)" → "Farsta strand" style display.
func (s *Sweden) directionName(n string) string {
	n = cleanStopName(n)
	if t := strings.TrimSpace(modeSuffix.ReplaceAllString(n, "")); t != "" {
		return t // a direction names where the vehicle is heading, not which stop type it is
	}
	return n
}

// lookahead caches "next departures later" answers for quiet stops (see Departures).
var lookahead = newTTLCache[tlDeparturesResponse](5*time.Minute, 5000)
