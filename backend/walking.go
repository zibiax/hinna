package main

// Walking distances from an OpenStreetMap pedestrian router (Valhalla). Straight-line distance
// lies whenever water, rail or motorways are in the way (Stora Essingen is 700 m from Fredhäll
// as the crow flies and 2.1 km on foot). Only a handful of candidate stops per request are
// routed, and results are cached per ~50 m origin cell, so the router sees little traffic.
// WALK_ROUTER_URL points at the public FOSSGIS instance by default; self-host Valhalla for scale.

import (
	"context"
	"fmt"
	"log"
	"math"
	"sort"
	"time"
)

type walkResult struct {
	M, S int
}

type Walker struct {
	url   string
	cache *ttlCache[walkResult]
	sem   chan struct{}
}

func NewWalker(url string) *Walker {
	return &Walker{url: url, cache: newTTLCache[walkResult](6*time.Hour, 200_000), sem: make(chan struct{}, 4)}
}

func walkKey(lat, lon float64, stopID string) string {
	// ~50 m cells: walking distance barely changes inside one
	return fmt.Sprintf("%.0f|%.0f|%s", math.Round(lat*2000), math.Round(lon*1000), stopID)
}

// candidates picks the stops worth routing: the 4 nearest of each mode and the 6 nearest
// overall, at most 25.
func walkCandidates(stops []Stop) []int {
	pick := map[int]bool{}
	perMode := map[string]int{}
	for i, s := range stops { // stops are sorted by straight-line distance
		if i < 6 {
			pick[i] = true
		}
		for _, m := range s.Modes {
			if perMode[m] < 4 {
				perMode[m]++
				pick[i] = true
			}
		}
	}
	idx := make([]int, 0, len(pick))
	for i := range pick {
		idx = append(idx, i)
	}
	sort.Ints(idx)
	if len(idx) > 25 {
		idx = idx[:25]
	}
	return idx
}

// Annotate sets WalkM/WalkS on candidate stops. Failures leave straight-line distances only.
func (w *Walker) Annotate(ctx context.Context, lat, lon float64, stops []Stop) {
	if w.url == "" || len(stops) == 0 {
		return
	}
	var todo []int
	for _, i := range walkCandidates(stops) {
		if r, ok := w.cache.Get(walkKey(lat, lon, stops[i].ID)); ok {
			stops[i].WalkM, stops[i].WalkS = intp(r.M), intp(r.S)
		} else {
			todo = append(todo, i)
		}
	}
	if len(todo) == 0 {
		return
	}
	select {
	case w.sem <- struct{}{}:
		defer func() { <-w.sem }()
	case <-ctx.Done():
		return
	}
	targets := make([]map[string]float64, len(todo))
	for k, i := range todo {
		targets[k] = map[string]float64{"lat": stops[i].Lat, "lon": stops[i].Lon}
	}
	body := map[string]any{
		"sources": []map[string]float64{{"lat": lat, "lon": lon}},
		"targets": targets,
		"costing": "pedestrian",
		"units":   "kilometers",
	}
	var resp struct {
		Matrix [][]struct {
			Distance *float64 `json:"distance"`
			Time     *float64 `json:"time"`
		} `json:"sources_to_targets"`
	}
	cctx, cancel := context.WithTimeout(ctx, 5*time.Second)
	defer cancel()
	if err := postJSON(cctx, "walk-router", w.url+"/sources_to_targets", body, nil, &resp); err != nil {
		log.Printf("walking distances: %v", err)
		return
	}
	if len(resp.Matrix) == 0 {
		return
	}
	for k, c := range resp.Matrix[0] {
		if k >= len(todo) || c.Distance == nil || c.Time == nil {
			continue
		}
		i := todo[k]
		r := walkResult{M: int(math.Round(*c.Distance * 1000)), S: int(math.Round(*c.Time))}
		w.cache.Put(walkKey(lat, lon, stops[i].ID), r)
		stops[i].WalkM, stops[i].WalkS = intp(r.M), intp(r.S)
	}
}
