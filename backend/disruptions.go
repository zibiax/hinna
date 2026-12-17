package main

// Disruptions: Swedish GTFS-RT ServiceAlerts (per regional operator) and Norwegian Entur
// situations, normalised into one model and matched against what a user follows.
//
// Both sources are fetched at most once a minute per region and shared by every user.

import (
	"context"
	"fmt"
	"io"
	"log"
	"net/http"
	"net/url"
	"sort"
	"strings"
	"time"

	"github.com/MobilityData/gtfs-realtime-bindings/golang/gtfs"
	"google.golang.org/protobuf/proto"
)

type DisruptionLine struct {
	Line string `json:"line"`
	Mode string `json:"mode"`
}

type DisruptionStop struct {
	ID   string   `json:"id"`
	Name string   `json:"name"`
	Lat  *float64 `json:"lat,omitempty"`
	Lon  *float64 `json:"lon,omitempty"`
}

type Disruption struct {
	ID          string           `json:"id"`
	Country     string           `json:"country"`
	Region      string           `json:"region"` // SE operator (sl, ul…) or NO codespace (RUT, VYG…)
	Title       string           `json:"title"`
	Description string           `json:"description"`
	Severity    string           `json:"severity"` // info | warning | severe
	Start       *string          `json:"start"`
	End         *string          `json:"end"`
	Lines       []DisruptionLine `json:"lines"`
	Stops       []DisruptionStop `json:"stops"`
	Match       string           `json:"match,omitempty"` // line | stop | nearby (why the user sees it)
}

const disruptionsTTL = 60 * time.Second

type Disruptions struct {
	cfg      Config
	se       *Sweden
	no       *Norway
	vehicles *Vehicles // for the operators' static GTFS (route_id → line number)

	cache   *ttlCache[[]Disruption]
	flights flightGroup
}

func NewDisruptions(cfg Config, se *Sweden, no *Norway, v *Vehicles) *Disruptions {
	return &Disruptions{cfg: cfg, se: se, no: no, vehicles: v, cache: newTTLCache[[]Disruption](disruptionsTTL, 100)}
}

func activeNow(start, end int64) bool {
	now := time.Now().Unix()
	return (start == 0 || start <= now+12*3600) && (end == 0 || end >= now)
}

func unixRFC(t int64) *string {
	if t == 0 {
		return nil
	}
	s := time.Unix(t, 0).In(tzSE).Format(time.RFC3339)
	return &s
}

// seAreaID turns a GTFS Regional stop id (9021001080351000 / 9022001050315001) into the
// Trafiklab area id used everywhere else in Hinna (740080351 / 740050315).
func seAreaID(gtfsID string) string {
	if len(gtfsID) == 16 && (strings.HasPrefix(gtfsID, "9021") || strings.HasPrefix(gtfsID, "9022")) {
		return "740" + gtfsID[7:13]
	}
	return ""
}

func translated(t *gtfs.TranslatedString) string {
	var fallback string
	for _, tr := range t.GetTranslation() {
		txt := strings.TrimSpace(tr.GetText())
		switch strings.ToLower(tr.GetLanguage()) {
		case "sv", "swe", "":
			if txt != "" {
				return txt
			}
		default:
			if fallback == "" {
				fallback = txt
			}
		}
	}
	return fallback
}

func gtfsSeverity(a *gtfs.Alert) string {
	switch a.GetSeverityLevel() {
	case gtfs.Alert_SEVERE:
		return "severe"
	case gtfs.Alert_WARNING:
		return "warning"
	}
	switch a.GetEffect() {
	case gtfs.Alert_NO_SERVICE:
		return "severe"
	case gtfs.Alert_REDUCED_SERVICE, gtfs.Alert_SIGNIFICANT_DELAYS, gtfs.Alert_DETOUR, gtfs.Alert_MODIFIED_SERVICE:
		return "warning"
	}
	return "info"
}

// sweden returns the active alerts of one regional operator.
func (d *Disruptions) sweden(op string) ([]Disruption, error) {
	key := "se|" + op
	if hit, ok := d.cache.Get(key); ok {
		return hit, nil
	}
	v, err := d.flights.Do(key, func() (any, error) {
		ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
		defer cancel()
		u := fmt.Sprintf("https://opendata.samtrafiken.se/gtfs-rt/%s/ServiceAlerts.pb?key=%s", op, url.QueryEscape(d.cfg.GTFSRTKey))
		req, _ := http.NewRequestWithContext(ctx, "GET", u, nil)
		req.Header.Set("User-Agent", userAgent)
		countCall("gtfs-rt")
		resp, err := httpClient.Do(req)
		if err != nil {
			return nil, upstream("alerts/"+op, 502, "request failed: %v", err)
		}
		defer resp.Body.Close()
		if resp.StatusCode != 200 {
			return nil, upstream("alerts/"+op, 502, "HTTP %d", resp.StatusCode)
		}
		body, err := io.ReadAll(io.LimitReader(resp.Body, 32<<20))
		if err != nil {
			return nil, err
		}
		var feed gtfs.FeedMessage
		if err := proto.Unmarshal(body, &feed); err != nil {
			return nil, upstream("alerts/"+op, 502, "protobuf: %v", err)
		}
		st := d.vehicles.staticWait(op, 20*time.Second)
		out := []Disruption{}
		for _, e := range feed.Entity {
			a := e.GetAlert()
			if a == nil {
				continue
			}
			var start, end int64
			active := len(a.GetActivePeriod()) == 0
			for _, p := range a.GetActivePeriod() {
				if activeNow(int64(p.GetStart()), int64(p.GetEnd())) {
					active, start, end = true, int64(p.GetStart()), int64(p.GetEnd())
					break
				}
			}
			if !active {
				continue
			}
			dis := Disruption{ID: "SE:" + op + ":" + e.GetId(), Country: "SE", Region: op,
				Title: translated(a.GetHeaderText()), Description: translated(a.GetDescriptionText()),
				Severity: gtfsSeverity(a), Start: unixRFC(start), End: unixRFC(end),
				Lines: []DisruptionLine{}, Stops: []DisruptionStop{}}
			seenL, seenS := map[string]bool{}, map[string]bool{}
			for _, ie := range a.GetInformedEntity() {
				rid := ie.GetRouteId()
				if rid == "" && ie.GetTrip() != nil {
					rid = ie.GetTrip().GetRouteId()
					if rid == "" && st != nil {
						if ti, ok := st.trips[ie.GetTrip().GetTripId()]; ok {
							r := st.routes[ti.route]
							if !seenL[r.mode+r.short] {
								seenL[r.mode+r.short] = true
								dis.Lines = append(dis.Lines, DisruptionLine{r.short, r.mode})
							}
						}
					}
				}
				if rid != "" && st != nil {
					if idx, ok := st.routeIdx[rid]; ok {
						r := st.routes[idx]
						if !seenL[r.mode+r.short] {
							seenL[r.mode+r.short] = true
							dis.Lines = append(dis.Lines, DisruptionLine{r.short, r.mode})
						}
					}
				}
				if sid := ie.GetStopId(); sid != "" {
					ds := DisruptionStop{}
					// Stop points (platforms) roll up to their parent stop area
					if st != nil {
						if si, ok := st.stops[sid]; ok {
							if si.parent != "" {
								if p, ok := st.stops[si.parent]; ok {
									sid, si = si.parent, p
								}
							}
							ds.Name = si.name
							if si.lat != 0 {
								ds.Lat, ds.Lon = f64p(si.lat), f64p(si.lon)
							}
						}
					}
					// Map to Trafiklab's area id only when that area really is this stop: the
					// numbers inside GTFS ids sometimes collide with unrelated areas.
					ds.ID = sid
					if area := seAreaID(sid); area != "" {
						if s, ok := d.se.Get(area); ok && (ds.Name == "" || sameStopName(s.Name, ds.Name) ||
							(ds.Lat != nil && haversine(Pt{s.Lat, s.Lon}, Pt{*ds.Lat, *ds.Lon}) < 400)) {
							ds.ID = area
							if ds.Name == "" {
								ds.Name = s.Name
							}
							if ds.Lat == nil {
								ds.Lat, ds.Lon = f64p(s.Lat), f64p(s.Lon)
							}
						}
					}
					if !seenS[ds.ID] {
						seenS[ds.ID] = true
						dis.Stops = append(dis.Stops, ds)
					}
				}
			}
			if (dis.Title == "" && dis.Description == "") || internalNotice(dis.Title) {
				continue
			}
			dis.Title = readableTitle(dis.Title, dis.Description)
			out = append(out, dis)
		}
		d.cache.Put(key, out)
		return out, nil
	})
	if err != nil {
		return nil, err
	}
	return v.([]Disruption), nil
}

func firstLine(s string, n int) string {
	s = strings.SplitN(strings.TrimSpace(s), "\n", 2)[0]
	if r := []rune(s); len(r) > n {
		return string(r[:n]) + "…"
	}
	return s
}

const situationsQ = `
{ situations {
    id situationNumber severity reportType
    summary { value language } description { value language }
    validityPeriod { startTime endTime }
    affects {
      __typename
      ... on AffectedLine { line { id publicCode transportMode transportSubmode } }
      ... on AffectedStopPlace { stopPlace { id name latitude longitude } }
      ... on AffectedStopPlaceOnLine { line { id publicCode transportMode transportSubmode } stopPlace { id name latitude longitude } }
      ... on AffectedServiceJourney { serviceJourney { line { id publicCode transportMode transportSubmode } } }
    }
} }`

type enturText []struct {
	Value    string `json:"value"`
	Language string `json:"language"`
}

func (t enturText) pick() string {
	var fb string
	for _, x := range t {
		switch strings.ToLower(x.Language) {
		case "no", "nob", "nb", "nn", "":
			return strings.TrimSpace(x.Value)
		}
		if fb == "" {
			fb = strings.TrimSpace(x.Value)
		}
	}
	return fb
}

type enturLineRef struct {
	ID         string `json:"id"`
	PublicCode string `json:"publicCode"`
	Mode       string `json:"transportMode"`
	Submode    string `json:"transportSubmode"`
}

type enturStopRef struct {
	ID        string   `json:"id"`
	Name      string   `json:"name"`
	Latitude  *float64 `json:"latitude"`
	Longitude *float64 `json:"longitude"`
}

func (d *Disruptions) norway() ([]Disruption, error) {
	key := "no"
	if hit, ok := d.cache.Get(key); ok {
		return hit, nil
	}
	v, err := d.flights.Do(key, func() (any, error) {
		ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
		defer cancel()
		var data struct {
			Situations []struct {
				ID             string    `json:"id"`
				Number         string    `json:"situationNumber"`
				Severity       string    `json:"severity"`
				ReportType     string    `json:"reportType"`
				Summary        enturText `json:"summary"`
				Description    enturText `json:"description"`
				ValidityPeriod *struct {
					Start *string `json:"startTime"`
					End   *string `json:"endTime"`
				} `json:"validityPeriod"`
				Affects []struct {
					Line           *enturLineRef `json:"line"`
					StopPlace      *enturStopRef `json:"stopPlace"`
					ServiceJourney *struct {
						Line *enturLineRef `json:"line"`
					} `json:"serviceJourney"`
				} `json:"affects"`
			} `json:"situations"`
		}
		if err := d.no.gql(ctx, situationsQ, nil, &data); err != nil {
			return nil, err
		}
		now := time.Now()
		out := []Disruption{}
		for _, s := range data.Situations {
			var start, end *string
			if vp := s.ValidityPeriod; vp != nil {
				start, end = vp.Start, vp.End
				if vp.End != nil {
					if t, err := time.Parse(time.RFC3339, *vp.End); err == nil && t.Before(now) {
						continue
					}
				}
				if vp.Start != nil {
					if t, err := time.Parse(time.RFC3339, *vp.Start); err == nil && t.After(now.Add(12*time.Hour)) {
						continue
					}
				}
			}
			sev := "info"
			switch s.Severity {
			case "severe", "verySevere":
				sev = "severe"
			case "normal":
				if s.ReportType == "incident" {
					sev = "warning"
				}
			}
			region := strings.SplitN(s.Number, ":", 2)[0]
			dis := Disruption{ID: "NO:" + s.ID, Country: "NO", Region: region, Title: s.Summary.pick(),
				Description: s.Description.pick(), Severity: sev, Start: start, End: end,
				Lines: []DisruptionLine{}, Stops: []DisruptionStop{}}
			seenL, seenS := map[string]bool{}, map[string]bool{}
			addLine := func(l *enturLineRef) {
				if l == nil || l.PublicCode == "" || seenL[l.ID] {
					return
				}
				seenL[l.ID] = true
				dis.Lines = append(dis.Lines, DisruptionLine{l.PublicCode, modeFromEntur(l.Mode, l.Submode)})
			}
			for _, a := range s.Affects {
				addLine(a.Line)
				if a.ServiceJourney != nil {
					addLine(a.ServiceJourney.Line)
				}
				if sp := a.StopPlace; sp != nil && !seenS[sp.ID] {
					seenS[sp.ID] = true
					dis.Stops = append(dis.Stops, DisruptionStop{ID: sp.ID, Name: sp.Name, Lat: sp.Latitude, Lon: sp.Longitude})
				}
			}
			if dis.Title == "" {
				dis.Title = firstLine(dis.Description, 80)
			}
			if dis.Title != "" {
				out = append(out, dis)
			}
		}
		d.cache.Put(key, out)
		return out, nil
	})
	if err != nil {
		return nil, err
	}
	return v.([]Disruption), nil
}

// WatchLine is a line the user follows, with where they follow it from, because line
// numbers repeat between regions (bus 1 exists in Uppsala and Stockholm).
type WatchLine struct {
	Country string  `json:"country"`
	Line    string  `json:"line"`
	Mode    string  `json:"mode"`
	Lat     float64 `json:"lat"`
	Lon     float64 `json:"lon"`
}

type WatchStop struct {
	Country string   `json:"country"`
	ID      string   `json:"id"`
	Name    string   `json:"name"`
	Lat     *float64 `json:"lat"`
	Lon     *float64 `json:"lon"`
}

// sameStop: same id, or (operators use their own ids) same name within 500 m.
func (w WatchStop) sameStop(s DisruptionStop) bool {
	if w.ID == s.ID {
		return true
	}
	return w.Name != "" && s.Name != "" && w.Lat != nil && s.Lat != nil && sameStopName(w.Name, s.Name) &&
		haversine(Pt{*w.Lat, *w.Lon}, Pt{*s.Lat, *s.Lon}) < 500
}

type DisruptionQuery struct {
	Lat     *float64    `json:"lat"`
	Lon     *float64    `json:"lon"`
	RadiusM float64     `json:"radius_m"`
	Lines   []WatchLine `json:"lines"`
	Stops   []WatchStop `json:"stops"`
}

func seOperatorsAt(lat, lon float64) []string {
	var ops []string
	for op, b := range seOperators {
		if b.contains(lat, lon) {
			ops = append(ops, op)
		}
	}
	return ops
}

func severityRank(s string) int {
	switch s {
	case "severe":
		return 0
	case "warning":
		return 1
	}
	return 2
}

// Find returns the active disruptions relevant to the query, most severe first.
func (d *Disruptions) Find(q DisruptionQuery) ([]Disruption, error) {
	// Which feeds do we need?
	ops := map[string]bool{}
	wantNO := false
	addPoint := func(lat, lon float64) {
		for _, op := range seOperatorsAt(lat, lon) {
			ops[op] = true
		}
		if inNorwayBBox(lat, lon) {
			wantNO = true
		}
	}
	if q.Lat != nil && q.Lon != nil {
		addPoint(*q.Lat, *q.Lon)
	}
	for _, l := range q.Lines {
		if l.Country == "NO" {
			wantNO = true
		} else {
			addPoint(l.Lat, l.Lon)
		}
	}
	for _, s := range q.Stops {
		if s.Country == "NO" {
			wantNO = true
		} else if st, ok := d.se.Get(s.ID); ok {
			addPoint(st.Lat, st.Lon)
		}
	}

	var pool []Disruption
	var firstErr error
	if d.cfg.GTFSRTKey != "" {
		for op := range ops {
			ds, err := d.sweden(op)
			if err != nil {
				log.Printf("disruptions %s: %v", op, err)
				firstErr = err
				continue
			}
			pool = append(pool, ds...)
		}
	}
	if wantNO {
		ds, err := d.norway()
		if err != nil {
			log.Printf("disruptions entur: %v", err)
			firstErr = err
		} else {
			pool = append(pool, ds...)
		}
	}
	if len(pool) == 0 && firstErr != nil {
		return nil, firstErr
	}

	radius := q.RadiusM
	if radius <= 0 {
		radius = 1500
	}
	for i, w := range q.Stops {
		if w.Country == "SE" && (w.Lat == nil || w.Name == "") {
			if st, ok := d.se.Get(w.ID); ok {
				q.Stops[i].Name, q.Stops[i].Lat, q.Stops[i].Lon = st.Name, f64p(st.Lat), f64p(st.Lon)
			}
		}
	}
	out := []Disruption{}
	dup := map[string]bool{}
	for _, dis := range pool {
		match := ""
		for _, w := range q.Lines {
			if w.Country != dis.Country {
				continue
			}
			if dis.Country == "SE" && !seOperators[dis.Region].contains(w.Lat, w.Lon) {
				continue // same number, different region
			}
			for _, l := range dis.Lines {
				if l.Line == w.Line && (w.Mode == "" || l.Mode == w.Mode || l.Mode == "OTHER") {
					// Norway: line numbers repeat between cities; require a nearby affected stop when we know any
					if dis.Country == "NO" && !nearAny(dis.Stops, w.Lat, w.Lon, 60_000) {
						continue
					}
					match = "line"
				}
			}
		}
		if match == "" {
		stops:
			for _, s := range dis.Stops {
				for _, w := range q.Stops {
					if w.Country == dis.Country && w.sameStop(s) {
						match = "stop"
						break stops
					}
				}
			}
		}
		// Network-wide notices touch hundreds of stops; they aren't news for "near you"
		if match == "" && q.Lat != nil && q.Lon != nil && len(dis.Stops) <= 25 && nearKnown(dis.Stops, *q.Lat, *q.Lon, radius) {
			match = "nearby"
		}
		if match != "" {
			dk := dis.Country + "|" + dis.Title
			if len(dis.Stops) > 0 {
				dk += "|" + dis.Stops[0].Name
			}
			if dup[dk] {
				continue // operators sometimes publish the same text per direction
			}
			dup[dk] = true
			dis.Match = match
			out = append(out, dis)
		}
	}
	sort.SliceStable(out, func(i, j int) bool {
		mi, mj := matchRank(out[i].Match), matchRank(out[j].Match)
		if mi != mj {
			return mi < mj
		}
		return severityRank(out[i].Severity) < severityRank(out[j].Severity)
	})
	if len(out) > 100 {
		out = out[:100]
	}
	return out, nil
}

func matchRank(m string) int {
	switch m {
	case "line":
		return 0
	case "stop":
		return 1
	}
	return 2
}

// nearAny is true if any stop with coordinates is within r metres (or no stop has coordinates).
func nearAny(stops []DisruptionStop, lat, lon, r float64) bool {
	known := false
	for _, s := range stops {
		if s.Lat == nil || s.Lon == nil {
			continue
		}
		known = true
		if haversine(Pt{lat, lon}, Pt{*s.Lat, *s.Lon}) <= r {
			return true
		}
	}
	return !known
}

// ForLegs attaches matching disruptions to each leg of each trip (by line + region, or by
// the stop where the leg starts or ends).
func (d *Disruptions) ForLegs(trips []*Trip) {
	q := DisruptionQuery{}
	for _, t := range trips {
		for _, l := range t.Legs {
			p, ok := l.From.pt()
			if !ok || l.Mode == "WALK" {
				continue
			}
			if l.Line != nil {
				q.Lines = append(q.Lines, WatchLine{Country: l.Country, Line: *l.Line, Mode: l.Mode, Lat: p[0], Lon: p[1]})
			}
		}
	}
	if len(q.Lines) == 0 {
		return
	}
	all, err := d.Find(q)
	if err != nil {
		return
	}
	for _, t := range trips {
		for _, l := range t.Legs {
			p, ok := l.From.pt()
			if !ok || l.Mode == "WALK" || l.Line == nil {
				continue
			}
			for _, dis := range all {
				if dis.Country != l.Country {
					continue
				}
				if dis.Country == "SE" && !seOperators[dis.Region].contains(p[0], p[1]) {
					continue
				}
				for _, dl := range dis.Lines {
					if dl.Line == *l.Line && (dl.Mode == l.Mode || dl.Mode == "OTHER") &&
						(dis.Country == "SE" || nearAny(dis.Stops, p[0], p[1], 60_000)) && dis.Severity != "info" {
						l.Disruptions = append(l.Disruptions, LegDisruption{ID: dis.ID, Title: dis.Title, Severity: dis.Severity})
						break
					}
				}
			}
		}
	}
}

type LegDisruption struct {
	ID       string `json:"id"`
	Title    string `json:"title"`
	Severity string `json:"severity"`
}

// avoidFilter drops trips that use any avoided line.
func avoidFilter(trips []*Trip, avoid []DisruptionLine) []*Trip {
	if len(avoid) == 0 {
		return trips
	}
	var out []*Trip
	for _, t := range trips {
		ok := true
		for _, l := range t.Legs {
			for _, a := range avoid {
				if l.Line != nil && *l.Line == a.Line && (a.Mode == "" || a.Mode == l.Mode) {
					ok = false
				}
			}
		}
		if ok {
			out = append(out, t)
		}
	}
	return out
}

// nearKnown is true only if a stop with known coordinates is within r metres.
func nearKnown(stops []DisruptionStop, lat, lon, r float64) bool {
	for _, s := range stops {
		if s.Lat != nil && s.Lon != nil && haversine(Pt{lat, lon}, Pt{*s.Lat, *s.Lon}) <= r {
			return true
		}
	}
	return false
}

func sameStopName(a, b string) bool {
	norm := func(x string) string {
		x = strings.ToLower(x)
		for _, suf := range []string{" station", " centralstation", " (", " t-bana"} {
			if i := strings.Index(x, suf); i > 0 {
				x = x[:i]
			}
		}
		return strings.TrimSpace(x)
	}
	na, nb := norm(a), norm(b)
	return na == nb || strings.HasPrefix(na, nb) || strings.HasPrefix(nb, na)
}

// internalNotice spots operator-internal texts (SL's "Skylt …" signage instructions) that
// end up in the public feed.
func internalNotice(title string) bool {
	return strings.HasPrefix(strings.TrimSpace(title), "Skylt ")
}

// readableTitle replaces SL's internal station-message headings ("Stn.medd. ALV-SEP mån-tors
// 17/8-17/12") with the first sentence of the description, which is written for travellers.
func readableTitle(title, desc string) string {
	t := strings.TrimSpace(title)
	if t == "" || strings.HasPrefix(t, "Stn.medd") {
		d := firstLine(desc, 200)
		if i := strings.Index(d, ". "); i > 0 {
			d = d[:i+1]
		}
		if r := []rune(d); len(r) > 90 {
			d = string(r[:90]) + "…"
		}
		if d != "" {
			return d
		}
	}
	return t
}
