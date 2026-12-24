package main

import (
	"sync"
	"time"
)

// fillBusStopPositions adds the stop position (läge) to Swedish bus legs. ResRobot leaves it
// out for buses, but at big stations it matters: Gullmarsplan has bus stops A–Z. The Trafiklab
// departure board for the same stop has it, so the leg's departure is matched there by line and
// time. Only legs leaving within the board's window (about an hour) can be matched.
func (s *Server) fillBusStopPositions(trips []*Trip) {
	const maxStops = 6
	now := time.Now()
	want := map[string][]*Leg{}
	for _, t := range trips {
		for _, l := range t.Legs {
			if l.Country != "SE" || l.Mode != "BUS" || l.From.Platform != nil || l.From.StopID == nil || l.Line == nil {
				continue
			}
			st := tripTime(l.Start)
			if st.IsZero() || st.Before(now.Add(-5*time.Minute)) || st.After(now.Add(70*time.Minute)) {
				continue
			}
			id := *l.From.StopID
			if _, ok := want[id]; !ok && len(want) >= maxStops {
				continue
			}
			want[id] = append(want[id], l)
		}
	}
	var wg sync.WaitGroup
	for id, legs := range want {
		wg.Add(1)
		go func(id string, legs []*Leg) {
			defer wg.Done()
			deps, err := s.getDepartures("SE", id)
			if err != nil {
				return
			}
			for _, l := range legs {
				if p := busStopFor(deps, *l.Line, tripTime(l.Start)); p != nil {
					l.From.Platform = p
				}
			}
		}(id, legs)
	}
	wg.Wait()
}

// busStopFor finds the departure of line leaving at start (scheduled or expected, ±2 min).
func busStopFor(deps []Departure, line string, start time.Time) *string {
	var best *string
	bestDiff := 2*time.Minute + 1
	for _, d := range deps {
		if d.Mode != "BUS" || d.Line != line || d.Platform == nil || *d.Platform == "" {
			continue
		}
		for _, at := range []*string{d.Expected, &d.Scheduled} {
			t := tripTime(at)
			if t.IsZero() {
				continue
			}
			diff := t.Sub(start).Abs()
			if diff < bestDiff {
				best, bestDiff = d.Platform, diff
			}
		}
	}
	return best
}
