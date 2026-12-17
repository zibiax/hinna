package main

// Best boarding position: where to stand so you get off next to the stairs/lift you need.
//
// Order of preference
//  1. curated override in SQLite (boarding_overrides)
//  2. OSM exit:carriages:* tags on the arrival platform
//  3. OSM geometry: platform centre line + the connector that leads toward the target

import (
	"context"
	"database/sql"
	"fmt"
	"math"
	"strings"
	"sync"
	"time"
)

var railModes = map[string]bool{"METRO": true, "TRAIN": true, "COMMUTER_RAIL": true, "TRAM": true}

const (
	maxConnectorDistM = 20.0  // a connector further than this from the platform isn't "on" it
	maxPlatformDistM  = 250.0 // ignore platforms further than this from the arrival point
)

var connectorLabel = map[string]string{"steps": "Stairs", "escalator": "Escalator", "elevator": "Lift"}
var exitWords = map[string][]string{"steps": {"stairs"}, "escalator": {"escalator"}, "elevator": {"lift", "elevator"}}

type Advisor struct {
	db      *sql.DB
	layouts *Layouts
}

type AdviceInput struct {
	StopID, Country, Mode string
	Line                  *string
	Arrival               Pt
	Platform              *string
	Approach, Target      *Pt
	TargetPlatform        *string
	TargetLabel           string
	StepFree, AllowFetch  bool
}

type trainSpec struct {
	length  float64
	cars    int
	stopsAt string
}

func (a *Advisor) spec(country, mode string, line *string) *trainSpec {
	var s trainSpec
	err := a.db.QueryRow(`SELECT length_m, cars, stops_at FROM train_specs WHERE mode=?
	    AND (country IS NULL OR country=?) AND (line IS NULL OR line=?)
	    ORDER BY (line IS NULL), (country IS NULL) LIMIT 1`, mode, country, deref(line)).Scan(&s.length, &s.cars, &s.stopsAt)
	if err != nil {
		return nil
	}
	return &s
}

func partFor(rel float64) string {
	switch {
	case rel < 0.34:
		return "FRONT"
	case rel < 0.67:
		return "MIDDLE"
	}
	return "BACK"
}

func (a *Advisor) override(key string, platform, line *string, heading *float64, target Pt) *Boarding {
	rows, err := a.db.Query(`SELECT platform, line, heading_deg, heading_tol, target_lat, target_lon, target_radius_m,
	    part, car, cars, reason FROM boarding_overrides WHERE stop_key=? ORDER BY seed, created_at DESC`, key)
	if err != nil {
		return nil
	}
	defer rows.Close()
	for rows.Next() {
		var oPlat, oLine sql.NullString
		var oHead, oTLat, oTLon sql.NullFloat64
		var tol, radius float64
		var part, reason string
		var car, cars sql.NullInt64
		if rows.Scan(&oPlat, &oLine, &oHead, &tol, &oTLat, &oTLon, &radius, &part, &car, &cars, &reason) != nil {
			continue
		}
		if oPlat.Valid && !strings.EqualFold(oPlat.String, deref(platform)) {
			continue
		}
		if oLine.Valid && oLine.String != deref(line) {
			continue
		}
		if oHead.Valid && (heading == nil || angleDiff(*heading, oHead.Float64) > tol) {
			continue
		}
		if oTLat.Valid && haversine(target, Pt{oTLat.Float64, oTLon.Float64}) > radius {
			continue
		}
		b := &Boarding{Part: part, Reason: reason, Source: "curated"}
		if car.Valid {
			b.Car = intp(int(car.Int64))
		}
		if cars.Valid {
			b.Cars = intp(int(cars.Int64))
		}
		return b
	}
	return nil
}

// platformKinds maps a transit mode to the OSM platform kinds it can stop at.
var platformKinds = map[string][]string{
	"METRO":         {"subway"},
	"TRAM":          {"tram", "light_rail"},
	"TRAIN":         {"train"},
	"COMMUTER_RAIL": {"train"},
}

// forMode narrows a layout to the platforms the mode uses. A station like Alvik has metro and
// tram platforms side by side; picking the nearest of any kind gives advice for the wrong train.
func forMode(l *Layout, mode string) *Layout {
	kinds := platformKinds[mode]
	if len(kinds) == 0 {
		return l
	}
	var keep []Platform
	for _, p := range l.Platforms {
		for _, k := range kinds {
			if p.Kind == k {
				keep = append(keep, p)
				break
			}
		}
	}
	if len(keep) == 0 {
		if mode == "METRO" || mode == "TRAM" {
			// No metro/tram platform mapped: the others here belong to other lines (Fridhemsplan's
			// blue-line platform is not where the green line stops). No advice beats wrong advice.
			cp := *l
			cp.Platforms = nil
			return &cp
		}
		return l // trains: platforms are rarely tagged by kind, so use what OSM has
	}
	cp := *l
	cp.Platforms = keep
	return &cp
}

func platformFor(l *Layout, code *string, p Pt, refOnly bool) *Platform {
	if code != nil && *code != "" {
		c := strings.ToUpper(strings.TrimSpace(*code))
		var best *Platform
		bestD := math.Inf(1)
		for i := range l.Platforms {
			pl := &l.Platforms[i]
			for _, r := range pl.Refs {
				if r == c {
					if d := distToShape(p, pl.Geom, pl.Closed); d < bestD {
						best, bestD = pl, d
					}
				}
			}
		}
		if best != nil {
			return best
		}
	}
	if refOnly {
		return nil
	}
	var best *Platform
	bestD := maxPlatformDistM
	for i := range l.Platforms {
		pl := &l.Platforms[i]
		if d := distToShape(p, pl.Geom, pl.Closed); d <= bestD {
			best, bestD = pl, d
		}
	}
	return best
}

type onPlatform struct {
	Feature
	near, far Pt
}

func connectorsOn(l *Layout, pl *Platform) []onPlatform {
	var out []onPlatform
	for _, c := range l.Connectors {
		minD, maxD := math.Inf(1), -1.0
		var near, far Pt
		for _, p := range c.Geom {
			d := distToShape(p, pl.Geom, pl.Closed)
			if d < minD {
				minD, near = d, p
			}
			if d > maxD {
				maxD, far = d, p
			}
		}
		if minD > maxConnectorDistM {
			continue
		}
		// Level sanity: a single-level connector tagged on another floor is not on this platform
		if pl.Level != "" && c.Level != "" && !strings.Contains(c.Level, ";") && c.Level != pl.Level {
			continue
		}
		if len(c.Geom) == 1 {
			far = near
		}
		out = append(out, onPlatform{c, near, far})
	}
	return out
}

// exitCarriages reads exit:carriages:forward/backward ("no|stairs|lift;stairs|no", first = front car).
func exitCarriages(pl *Platform, forward bool, want string, geoCar *int) (int, int, bool) {
	tag := "exit:carriages:backward"
	if forward {
		tag = "exit:carriages:forward"
	}
	v := pl.ExitCarriages[tag]
	if v == "" {
		v = pl.ExitCarriages["exit:carriages"]
	}
	if v == "" {
		return 0, 0, false
	}
	cars := strings.Split(strings.ToLower(v), "|")
	var hits []int
	for i, c := range cars {
		for _, w := range exitWords[want] {
			if strings.Contains(c, w) {
				hits = append(hits, i)
				break
			}
		}
	}
	if len(hits) == 0 {
		for i, c := range cars {
			if c = strings.TrimSpace(c); c != "" && c != "no" && c != "none" {
				hits = append(hits, i)
			}
		}
	}
	if len(hits) == 0 {
		return 0, 0, false
	}
	best := hits[0]
	if geoCar != nil {
		for _, h := range hits {
			if math.Abs(float64(h+1-*geoCar)) < math.Abs(float64(best+1-*geoCar)) {
				best = h
			}
		}
	}
	return best + 1, len(cars), true
}

func (a *Advisor) Advise(ctx context.Context, in AdviceInput) *Boarding {
	if !railModes[in.Mode] || in.Approach == nil || in.Target == nil {
		return nil
	}
	target := *in.Target
	var heading *float64
	if haversine(*in.Approach, in.Arrival) > 30 {
		heading = f64p(math.Round(bearing(*in.Approach, in.Arrival)*10) / 10)
	}
	key := layoutKey(in.StopID, in.Arrival[0], in.Arrival[1])
	base := Boarding{StopKey: key, Platform: in.Platform, Line: in.Line, HeadingDeg: heading,
		Target: Pt{math.Round(target[0]*1e6) / 1e6, math.Round(target[1]*1e6) / 1e6}}
	with := func(b *Boarding) *Boarding {
		b.StopKey, b.Platform, b.Line, b.HeadingDeg, b.Target = base.StopKey, base.Platform, base.Line, base.HeadingDeg, base.Target
		return b
	}

	if ov := a.override(key, in.Platform, in.Line, heading, target); ov != nil {
		return with(ov)
	}
	if heading == nil {
		return nil
	}
	l := a.layouts.Get(ctx, in.StopID, in.Arrival[0], in.Arrival[1], in.AllowFetch)
	if l == nil || len(l.Platforms) == 0 {
		return nil
	}
	full := l
	l = forMode(l, in.Mode)
	pl := platformFor(l, in.Platform, in.Arrival, false)
	if pl == nil {
		return nil
	}

	aim := target
	label := in.TargetLabel
	if in.TargetPlatform != nil {
		// Same-station transfer: aim for the next platform itself when OSM knows it
		if tp := platformFor(full, in.TargetPlatform, target, true); tp != nil {
			if tp.OSM == pl.OSM {
				return with(&Boarding{Part: "ANY", Source: "osm", Reason: "Cross-platform transfer: any car works"})
			}
			aim = centroid(tp.Geom)
		}
	} else if haversine(in.Arrival, target) > 150 && len(l.Entrances) > 0 {
		// Final exit: aim for the station entrance nearest the destination
		best := l.Entrances[0]
		for _, e := range l.Entrances[1:] {
			if haversine(e.Geom[0], target) < haversine(best.Geom[0], target) {
				best = e
			}
		}
		aim = best.Geom[0]
		if label == "" && best.Name != "" {
			label = "exit " + best.Name
		}
	}

	conns := connectorsOn(l, pl)
	if in.StepFree {
		var lifts []onPlatform
		for _, c := range conns {
			if c.Type == "elevator" {
				lifts = append(lifts, c)
			}
		}
		conns = lifts
	}
	if len(conns) == 0 {
		return nil
	}
	// Closest connector toward the target, then the preferred kind among those at about the
	// same spot (within 40 m): escalator, then stairs, then lift. Step-free = lifts only (above).
	best := math.Inf(1)
	for _, c := range conns {
		best = math.Min(best, haversine(c.far, aim))
	}
	rank := map[string]int{"escalator": 0, "steps": 1, "elevator": 2}
	var conn onPlatform
	found := false
	for _, c := range conns {
		if haversine(c.far, aim) > best+40 {
			continue
		}
		if !found || rank[c.Type] < rank[conn.Type] ||
			(rank[c.Type] == rank[conn.Type] && haversine(c.far, aim) < haversine(conn.far, aim)) {
			conn, found = c, true
		}
	}

	ea, eb := principalAxis(pl.Geom)
	platLen := haversine(ea, eb)
	if platLen < 15 {
		return nil
	}
	t := projectT(ea, eb, conn.near)
	headsToB := angleDiff(*heading, bearing(ea, eb)) < 90
	fromFront := t // 0 = front end of the platform
	if headsToB {
		fromFront = 1 - t
	}

	rel := fromFront
	var car, cars *int
	if sp := a.spec(in.Country, in.Mode, in.Line); sp != nil {
		offset := 0.0
		if sp.stopsAt == "centre" && platLen > sp.length {
			offset = (platLen - sp.length) / 2
		}
		rel = math.Max(0, math.Min(1, (fromFront*platLen-offset)/sp.length))
		if sp.cars > 1 {
			cars = intp(sp.cars)
			car = intp(min(sp.cars, int(rel*float64(sp.cars))+1))
		}
	}
	part := partFor(rel)
	source := "osm"
	if c, n, ok := exitCarriages(pl, headsToB, conn.Type, car); ok {
		car, cars = intp(c), intp(n)
		part = partFor((float64(c) - 0.5) / float64(n))
		source = "osm-exit-carriages"
	}
	where := "at the " + strings.ToLower(part) + " end"
	if part == "MIDDLE" {
		where = "in the middle"
	}
	reason := connectorLabel[conn.Type] + " " + where
	if label != "" {
		reason += ", towards " + label
	}
	return with(&Boarding{Part: part, Car: car, Cars: cars, Reason: reason, Source: source,
		Connector: conn.Type, PlatformOSM: pl.OSM})
}

// AnnotateTrips adds boarding advice to every rail leg. Slow layout fetches are cut off at
// the deadline so a slow Overpass never holds up the trip list.
func (a *Advisor) AnnotateTrips(ctx context.Context, trips []*Trip, dest Pt, stepFree bool) {
	ctx, cancel := context.WithTimeout(ctx, 6*time.Second)
	defer cancel()
	var wg sync.WaitGroup
	for _, trip := range trips {
		for i, leg := range trip.Legs {
			in, ok := adviceInputForLeg(trip, i, dest)
			if !ok {
				continue
			}
			in.StepFree, in.AllowFetch = stepFree, true
			wg.Add(1)
			go func(leg *Leg, in AdviceInput) {
				defer wg.Done()
				done := make(chan *Boarding, 1)
				go func() { done <- a.Advise(ctx, in) }()
				select {
				case b := <-done:
					leg.Boarding = b
				case <-ctx.Done():
				}
			}(leg, in)
		}
	}
	wg.Wait()
}

func adviceInputForLeg(trip *Trip, i int, dest Pt) (AdviceInput, bool) {
	legs := trip.Legs
	leg := legs[i]
	arrival, ok := leg.To.pt()
	if !railModes[leg.Mode] || !ok {
		return AdviceInput{}, false
	}
	var approach *Pt
	for j := len(leg.Path) - 2; j >= 0; j-- {
		if haversine(leg.Path[j], arrival) > 50 {
			p := leg.Path[j]
			approach = &p
			break
		}
	}
	if approach == nil {
		if p, ok := leg.From.pt(); ok {
			approach = &p
		}
	}
	in := AdviceInput{StopID: deref(leg.To.StopID), Country: leg.Country, Mode: leg.Mode, Line: leg.Line,
		Arrival: arrival, Platform: leg.To.Platform, Approach: approach}

	var next, walkAfter *Leg
	for _, l := range legs[i+1:] {
		if l.Mode != "WALK" {
			next = l
			break
		}
	}
	if i+1 < len(legs) && legs[i+1].Mode == "WALK" {
		walkAfter = legs[i+1]
	}
	// Where you stand only matters when you change to another vehicle. On the last ride of the
	// trip you just get off at your station, so no advice.
	if next == nil {
		return AdviceInput{}, false
	}
	if np, ok := next.From.pt(); ok && (walkAfter == nil || haversine(arrival, np) < 400) {
		in.Target, in.TargetPlatform = &np, next.From.Platform
		what := deref(next.Line)
		if what == "" {
			what = strings.ToLower(next.Mode)
		}
		where := deref(next.From.Platform)
		if where != "" {
			where = "platform " + where
		} else {
			where = next.From.Name
		}
		in.TargetLabel = fmt.Sprintf("%s (%s)", what, where)
	} else if wp, ok := func() (Pt, bool) {
		if walkAfter == nil {
			return Pt{}, false
		}
		return walkAfter.To.pt()
	}(); ok {
		in.Target, in.TargetLabel = &wp, walkAfter.To.Name
	} else {
		d := dest
		in.Target = &d
	}
	return in, true
}
