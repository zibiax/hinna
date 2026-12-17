package main

// import-pbf: bulk-load station layouts from Geofabrik extracts (sweden-latest.osm.pbf,
// norway-latest.osm.pbf) into station_layouts, so production never needs Overpass.
//
// Pass 1 collects matching ways and tagged nodes plus the node ids the ways need.
// Pass 2 resolves those node coordinates. Platforms within 120 m of each other are then
// clustered into one station, and every connector/entrance/section within 250 m of the
// cluster is attached to it.

import (
	"context"
	"database/sql"
	"fmt"
	"log"
	"os"
	"runtime"

	"github.com/paulmach/osm"
	"github.com/paulmach/osm/osmpbf"
)

type pendingWay struct {
	id    int64
	tags  map[string]string
	nodes []int64
}

func wantTags(t map[string]string) bool {
	if isPlatform(t) || connectorType(t) != "" {
		return true
	}
	if t["railway"] == "subway_entrance" || t["railway"] == "train_station_entrance" {
		return true
	}
	if t["entrance"] != "" && t["railway"] != "" {
		return true
	}
	_, sec := t["railway:platform:section"]
	return sec || t["public_transport"] == "platform_section_sign"
}

func scanPBF(path string, fn func(osm.Object)) error {
	f, err := os.Open(path)
	if err != nil {
		return err
	}
	defer f.Close()
	sc := osmpbf.New(context.Background(), f, runtime.GOMAXPROCS(-1))
	defer sc.Close()
	for sc.Scan() {
		fn(sc.Object())
	}
	return sc.Err()
}

func importPBF(db *sql.DB, path string) error {
	log.Printf("%s: pass 1 (ways + tagged nodes)", path)
	var ways []pendingWay
	need := map[int64]Pt{}
	all := emptyLayout()
	err := scanPBF(path, func(o osm.Object) {
		switch e := o.(type) {
		case *osm.Node:
			t := e.Tags.Map()
			if len(t) > 0 && wantTags(t) {
				all.Classify(fmt.Sprintf("n%d", e.ID), t, []Pt{{e.Lat, e.Lon}})
			}
		case *osm.Way:
			t := e.Tags.Map()
			if wantTags(t) {
				pw := pendingWay{id: int64(e.ID), tags: t}
				for _, n := range e.Nodes {
					pw.nodes = append(pw.nodes, int64(n.ID))
					need[int64(n.ID)] = Pt{}
				}
				ways = append(ways, pw)
			}
		}
	})
	if err != nil {
		return err
	}
	log.Printf("%s: pass 2 (resolving %d nodes for %d ways)", path, len(need), len(ways))
	err = scanPBF(path, func(o osm.Object) {
		if n, ok := o.(*osm.Node); ok {
			if _, want := need[int64(n.ID)]; want {
				need[int64(n.ID)] = Pt{n.Lat, n.Lon}
			}
		}
	})
	if err != nil {
		return err
	}
	for _, w := range ways {
		g := make([]Pt, 0, len(w.nodes))
		for _, id := range w.nodes {
			if p := need[id]; p != (Pt{}) {
				g = append(g, p)
			}
		}
		all.Classify(fmt.Sprintf("w%d", w.id), w.tags, g)
	}

	// Cluster platforms into stations (union-find on centroid distance)
	n := len(all.Platforms)
	parent := make([]int, n)
	for i := range parent {
		parent[i] = i
	}
	var find func(int) int
	find = func(i int) int {
		for parent[i] != i {
			parent[i] = parent[parent[i]]
			i = parent[i]
		}
		return i
	}
	cents := make([]Pt, n)
	grid := map[[2]int][]int{}
	for i, p := range all.Platforms {
		cents[i] = centroid(p.Geom)
		c := cell(cents[i][0], cents[i][1])
		grid[c] = append(grid[c], i)
	}
	for i := range all.Platforms {
		c := cell(cents[i][0], cents[i][1])
		for di := -1; di <= 1; di++ {
			for dj := -1; dj <= 1; dj++ {
				for _, j := range grid[[2]int{c[0] + di, c[1] + dj}] {
					if j > i && haversine(cents[i], cents[j]) < 120 {
						parent[find(i)] = find(j)
					}
				}
			}
		}
	}
	stations := map[int]*Layout{}
	for i, p := range all.Platforms {
		r := find(i)
		if stations[r] == nil {
			stations[r] = emptyLayout()
		}
		stations[r].Platforms = append(stations[r].Platforms, p)
	}

	// Attach features to stations by distance to the station centre
	type st struct {
		key    string
		centre Pt
		l      *Layout
	}
	var list []st
	sgrid := map[[2]int][]int{}
	for _, l := range stations {
		var pts []Pt
		for _, p := range l.Platforms {
			pts = append(pts, centroid(p.Geom))
		}
		c := centroid(pts)
		list = append(list, st{key: "osm:" + l.Platforms[0].OSM, centre: c, l: l})
		cc := cell(c[0], c[1])
		sgrid[cc] = append(sgrid[cc], len(list)-1)
	}
	attach := func(f Feature, add func(*Layout, Feature), radius float64) {
		p := f.Geom[0]
		c := cell(p[0], p[1])
		for di := -1; di <= 1; di++ {
			for dj := -1; dj <= 1; dj++ {
				for _, i := range sgrid[[2]int{c[0] + di, c[1] + dj}] {
					if haversine(p, list[i].centre) < radius {
						add(list[i].l, f)
					}
				}
			}
		}
	}
	for _, f := range all.Connectors {
		attach(f, func(l *Layout, f Feature) { l.Connectors = append(l.Connectors, f) }, 250)
	}
	for _, f := range all.Entrances {
		attach(f, func(l *Layout, f Feature) { l.Entrances = append(l.Entrances, f) }, 400)
	}
	for _, f := range all.Sections {
		attach(f, func(l *Layout, f Feature) { l.Sections = append(l.Sections, f) }, 250)
	}

	ls := &Layouts{db: db}
	for _, s := range list {
		if err := ls.Store(s.key, s.centre[0], s.centre[1], s.l, "pbf"); err != nil {
			return err
		}
	}
	log.Printf("%s: stored %d stations (%d platforms, %d connectors, %d entrances)",
		path, len(list), n, len(all.Connectors), len(all.Entrances))
	return nil
}
