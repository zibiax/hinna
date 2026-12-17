package main

// Live vehicle positions for the map.
//
// Norway: Entur Vehicle Positions GraphQL (no key), filtered by bounding box upstream.
// Sweden: Trafiklab GTFS Regional Realtime VehiclePositions.pb per operator (county). Line
// numbers and modes come from the operator's static GTFS (routes.txt + trips.txt), which is
// cached on disk because the static-download quota is tiny (Bronze: 50/month).
//
// Everything is fetched on demand and shared: N users looking at Stockholm cost one SL feed
// download per vehiclesTTL, and nothing is fetched while nobody is looking.

import (
	"archive/zip"
	"context"
	"encoding/csv"
	"fmt"
	"io"
	"log"
	"math"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/MobilityData/gtfs-realtime-bindings/golang/gtfs"
	"google.golang.org/protobuf/proto"
)

type Vehicle struct {
	ID          string   `json:"id"`
	Lat         float64  `json:"lat"`
	Lon         float64  `json:"lon"`
	Bearing     *float64 `json:"bearing"`
	Mode        string   `json:"mode"`
	Line        string   `json:"line"`
	Destination string   `json:"destination"`
	DelayS      *float64 `json:"delay_s"`
	Updated     string   `json:"updated"`
	Country     string   `json:"country"`
	JourneyID   string   `json:"journey_id,omitempty"` // GTFS trip_id (SE) / Entur serviceJourney id (NO)
	Color       string   `json:"color,omitempty"`      // the line's own colours when the source has them (Västtrafik)
	TextColor   string   `json:"text_color,omitempty"`
}

type BBox struct{ MinLat, MinLon, MaxLat, MaxLon float64 }

func (b BBox) contains(lat, lon float64) bool {
	return lat >= b.MinLat && lat <= b.MaxLat && lon >= b.MinLon && lon <= b.MaxLon
}

func (b BBox) intersects(o BBox) bool {
	return b.MinLat <= o.MaxLat && b.MaxLat >= o.MinLat && b.MinLon <= o.MaxLon && b.MaxLon >= o.MinLon
}

// Regional operators that publish VehiclePositions, with rough county bounds so a map view
// only pulls the feeds it can see.
var seOperators = map[string]BBox{
	"sl":          {58.7, 17.2, 60.2, 19.6},
	"ul":          {59.3, 16.7, 60.8, 18.9},
	"otraf":       {57.7, 14.4, 58.9, 16.9},
	"jlt":         {56.9, 13.5, 58.2, 15.6},
	"krono":       {56.3, 13.4, 57.2, 16.0},
	"klt":         {56.2, 15.4, 58.0, 17.2},
	"gotland":     {56.9, 18.0, 58.0, 19.4},
	"blekinge":    {56.0, 14.4, 56.6, 16.0},
	"skane":       {55.3, 12.4, 56.5, 14.6},
	"halland":     {56.3, 11.9, 57.6, 13.6},
	"varm":        {59.0, 11.8, 61.1, 14.5},
	"orebro":      {58.7, 14.2, 60.1, 15.7},
	"vastmanland": {59.2, 15.4, 60.2, 16.9},
	"dt":          {59.8, 12.1, 62.3, 16.8},
	"xt":          {60.2, 14.9, 62.4, 17.7},
	"dintur":      {62.0, 15.5, 64.0, 19.3},
}

const (
	vehiclesTTL       = 5 * time.Second
	gtfsStaticMaxAge  = 3 * 24 * time.Hour
	maxVehicleSpanDeg = 1.5 // refuse continent-sized views; the app asks the user to zoom in
)

type tripInfo struct {
	route    int32
	headsign string
}

type routeInfo struct {
	short string
	mode  string
}

type stopInfo struct {
	name     string
	lat, lon float64
	parent   string
}

type staticGTFS struct {
	stops    map[string]stopInfo
	routes   []routeInfo
	routeIdx map[string]int32
	trips    map[string]tripInfo
	loadedAt time.Time
}

type Vehicles struct {
	vt      *Vasttrafik
	cfg     Config
	dataDir string
	no      *Norway

	feeds   *ttlCache[[]Vehicle]
	flights flightGroup

	smu    sync.Mutex
	static map[string]*staticGTFS
	sload  flightGroup
}

func NewVehicles(cfg Config, no *Norway) *Vehicles {
	return &Vehicles{cfg: cfg, dataDir: filepath.Join(filepath.Dir(cfg.DBPath), "gtfs"), no: no,
		feeds: newTTLCache[[]Vehicle](vehiclesTTL, 200), static: map[string]*staticGTFS{}}
}

func gtfsRouteMode(t int) string {
	switch {
	case t == 109:
		return "COMMUTER_RAIL"
	case t == 2 || (t >= 100 && t < 200):
		return "TRAIN"
	case t == 1 || (t >= 400 && t < 500):
		return "METRO"
	case t == 0 || (t >= 900 && t < 1000):
		return "TRAM"
	case t == 3 || (t >= 700 && t < 800) || (t >= 200 && t < 300):
		return "BUS"
	case t == 4 || (t >= 1000 && t < 1300):
		return "FERRY"
	}
	return "OTHER"
}

func (v *Vehicles) In(ctx context.Context, b BBox) ([]Vehicle, []string, error) {
	if b.MaxLat-b.MinLat > maxVehicleSpanDeg || b.MaxLon-b.MinLon > 2*maxVehicleSpanDeg {
		return nil, nil, upstream("vehicles", 400, "zoom in to see vehicles")
	}
	type res struct {
		v   []Vehicle
		err error
		src string
	}
	var jobs []func() res
	if v.cfg.GTFSRTKey != "" {
		for op, area := range seOperators {
			if area.intersects(b) {
				op := op
				jobs = append(jobs, func() res { vs, err := v.sweden(op); return res{vs, err, op} })
			}
		}
	}
	if b.intersects(BBox{57.9, 4.5, 71.3, 31.2}) {
		jobs = append(jobs, func() res { vs, err := v.norway(ctx, b); return res{vs, err, "entur"} })
	}
	if v.vt.Enabled() && b.intersects(vtArea) {
		jobs = append(jobs, func() res { vs, err := v.vt.Positions(b); return res{vs, err, "vasttrafik"} })
	}
	ch := make(chan res, len(jobs))
	for _, j := range jobs {
		go func(j func() res) { ch <- j() }(j)
	}
	out := []Vehicle{}
	var sources []string
	var firstErr error
	for range jobs {
		r := <-ch
		if r.err != nil {
			log.Printf("vehicles %s: %v", r.src, r.err)
			if firstErr == nil {
				firstErr = r.err
			}
			continue
		}
		sources = append(sources, r.src)
		for _, x := range r.v {
			if b.contains(x.Lat, x.Lon) {
				out = append(out, x)
			}
		}
	}
	if len(sources) == 0 && firstErr != nil {
		return nil, nil, firstErr
	}
	return out, sources, nil
}

// ------------------------------------------------------------ Norway

const enturVehiclesURL = "https://api.entur.io/realtime/v2/vehicles/graphql"

const enturVehiclesQ = `
query($bb: BoundingBox!) {
  vehicles(boundingBox: $bb, maxDataAge: "PT3M") {
    vehicleId mode destinationName bearing lastUpdated delay serviceJourney { id }
    line { publicCode lineName }
    location { latitude longitude }
  }
}`

func (v *Vehicles) norway(ctx context.Context, b BBox) ([]Vehicle, error) {
	// Snap the box to a 0.05° grid so nearby viewers share cache entries
	snap := func(x float64, up bool) float64 {
		if up {
			return math.Ceil(x*20) / 20
		}
		return math.Floor(x*20) / 20
	}
	sb := BBox{snap(b.MinLat, false), snap(b.MinLon, false), snap(b.MaxLat, true), snap(b.MaxLon, true)}
	key := fmt.Sprintf("no|%.2f|%.2f|%.2f|%.2f", sb.MinLat, sb.MinLon, sb.MaxLat, sb.MaxLon)
	if hit, ok := v.feeds.Get(key); ok {
		return hit, nil
	}
	r, err := v.flights.Do(key, func() (any, error) {
		var resp struct {
			Data struct {
				Vehicles []struct {
					VehicleID      string `json:"vehicleId"`
					ServiceJourney *struct {
						ID string `json:"id"`
					} `json:"serviceJourney"`
					Mode            string   `json:"mode"`
					DestinationName string   `json:"destinationName"`
					Bearing         *float64 `json:"bearing"`
					LastUpdated     string   `json:"lastUpdated"`
					Delay           *float64 `json:"delay"`
					Line            *struct {
						PublicCode string `json:"publicCode"`
						LineName   string `json:"lineName"`
					} `json:"line"`
					Location *struct {
						Latitude  float64 `json:"latitude"`
						Longitude float64 `json:"longitude"`
					} `json:"location"`
				} `json:"vehicles"`
			} `json:"data"`
		}
		cctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
		defer cancel()
		err := postJSON(cctx, "entur-vehicles", enturVehiclesURL, map[string]any{"query": enturVehiclesQ,
			"variables": map[string]any{"bb": map[string]float64{"minLat": sb.MinLat, "minLon": sb.MinLon,
				"maxLat": sb.MaxLat, "maxLon": sb.MaxLon}}}, v.no.headers(), &resp)
		if err != nil {
			return nil, err
		}
		out := make([]Vehicle, 0, len(resp.Data.Vehicles))
		for _, x := range resp.Data.Vehicles {
			if x.Location == nil {
				continue
			}
			line := ""
			if x.Line != nil {
				line = x.Line.PublicCode
			}
			mode := modeFromEntur(x.Mode, "")
			if mode == "TRAIN" && strings.HasPrefix(line, "L") {
				mode = "COMMUTER_RAIL" // Vy L1, L2, L12… are local trains
			}
			out = append(out, Vehicle{ID: "NO:" + x.VehicleID, Lat: x.Location.Latitude, Lon: x.Location.Longitude,
				Bearing: x.Bearing, Mode: mode, Line: line, Destination: x.DestinationName, DelayS: x.Delay,
				Updated: x.LastUpdated, Country: "NO", JourneyID: func() string {
					if x.ServiceJourney != nil {
						return x.ServiceJourney.ID
					}
					return ""
				}()})
		}
		v.feeds.Put(key, out)
		return out, nil
	})
	if err != nil {
		return nil, err
	}
	return r.([]Vehicle), nil
}

// ------------------------------------------------------------ Sweden

func (v *Vehicles) sweden(op string) ([]Vehicle, error) {
	key := "se|" + op
	if hit, ok := v.feeds.Get(key); ok {
		return hit, nil
	}
	r, err := v.flights.Do(key, func() (any, error) {
		ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
		defer cancel()
		u := fmt.Sprintf("https://opendata.samtrafiken.se/gtfs-rt/%s/VehiclePositions.pb?key=%s", op, url.QueryEscape(v.cfg.GTFSRTKey))
		req, _ := http.NewRequestWithContext(ctx, "GET", u, nil)
		req.Header.Set("User-Agent", userAgent)
		// No manual Accept-Encoding: Go's transport then asks for gzip and decompresses transparently
		countCall("gtfs-rt")
		resp, err := httpClient.Do(req)
		if err != nil {
			return nil, upstream("gtfs-rt/"+op, 502, "request failed: %v", err)
		}
		defer resp.Body.Close()
		if resp.StatusCode != 200 {
			return nil, upstream("gtfs-rt/"+op, 502, "HTTP %d", resp.StatusCode)
		}
		body, err := io.ReadAll(io.LimitReader(resp.Body, 64<<20))
		if err != nil {
			return nil, upstream("gtfs-rt/"+op, 502, "read: %v", err)
		}
		var feed gtfs.FeedMessage
		if err := proto.Unmarshal(body, &feed); err != nil {
			return nil, upstream("gtfs-rt/"+op, 502, "protobuf: %v", err)
		}
		st := v.staticFor(op) // may be nil: vehicles still show, just without line numbers
		out := make([]Vehicle, 0, len(feed.Entity))
		for _, e := range feed.Entity {
			vp := e.GetVehicle()
			if vp == nil || vp.Position == nil {
				continue
			}
			pos := vp.Position
			veh := Vehicle{ID: "SE:" + op + ":" + e.GetId(), Lat: float64(pos.GetLatitude()), Lon: float64(pos.GetLongitude()),
				Mode: "OTHER", Country: "SE"}
			if pos.Bearing != nil {
				veh.Bearing = f64p(float64(pos.GetBearing()))
			}
			if vp.Timestamp != nil {
				veh.Updated = time.Unix(int64(vp.GetTimestamp()), 0).Format(time.RFC3339)
			}
			if vp.Trip != nil {
				veh.JourneyID = vp.Trip.GetTripId()
			}
			if st != nil && vp.Trip != nil {
				ti, ok := st.trips[vp.Trip.GetTripId()]
				ri := int32(-1)
				if ok {
					ri = ti.route
					veh.Destination = ti.headsign
				} else if idx, ok := st.routeIdx[vp.Trip.GetRouteId()]; ok {
					ri = idx
				}
				if ri >= 0 {
					veh.Line, veh.Mode = st.routes[ri].short, st.routes[ri].mode
				}
			}
			if veh.Line == "" && vp.Vehicle != nil {
				veh.Line = vp.Vehicle.GetLabel()
			}
			if veh.Lat == 0 && veh.Lon == 0 {
				continue
			}
			out = append(out, veh)
		}
		v.feeds.Put(key, out)
		return out, nil
	})
	if err != nil {
		return nil, err
	}
	return r.([]Vehicle), nil
}

// staticFor returns the parsed static GTFS for an operator, loading it in the background
// on first use so the first vehicle request isn't blocked by a large zip download.
func (v *Vehicles) staticFor(op string) *staticGTFS {
	v.smu.Lock()
	st := v.static[op]
	v.smu.Unlock()
	if st != nil && time.Since(st.loadedAt) < gtfsStaticMaxAge {
		return st
	}
	if v.cfg.GTFSStaticKey == "" {
		return st
	}
	go v.sload.Do(op, func() (any, error) {
		ns, err := v.loadStatic(op)
		if err != nil {
			log.Printf("static gtfs %s: %v", op, err)
			return nil, err
		}
		v.smu.Lock()
		v.static[op] = ns
		v.smu.Unlock()
		return nil, nil
	})
	return st
}

// staticWait is staticFor, but waits (up to d) for a first load: disruption text is useless
// without line numbers, unlike a vehicle dot.
func (v *Vehicles) staticWait(op string, d time.Duration) *staticGTFS {
	if st := v.staticFor(op); st != nil {
		return st
	}
	if v.cfg.GTFSStaticKey == "" {
		return nil
	}
	deadline := time.Now().Add(d)
	for time.Now().Before(deadline) {
		time.Sleep(250 * time.Millisecond)
		v.smu.Lock()
		st := v.static[op]
		v.smu.Unlock()
		if st != nil {
			return st
		}
	}
	return nil
}

func (v *Vehicles) loadStatic(op string) (*staticGTFS, error) {
	os.MkdirAll(v.dataDir, 0o755)
	path := filepath.Join(v.dataDir, op+".zip")
	fi, err := os.Stat(path)
	if err != nil || time.Since(fi.ModTime()) > gtfsStaticMaxAge {
		log.Printf("downloading static GTFS for %s", op)
		u := fmt.Sprintf("https://opendata.samtrafiken.se/gtfs/%s/%s.zip?key=%s", op, op, url.QueryEscape(v.cfg.GTFSStaticKey))
		req, _ := http.NewRequest("GET", u, nil)
		req.Header.Set("User-Agent", userAgent)
		client := &http.Client{Timeout: 10 * time.Minute}
		countCall("gtfs-static")
		resp, err := client.Do(req)
		if err != nil {
			return nil, err
		}
		defer resp.Body.Close()
		if resp.StatusCode != 200 {
			if fi != nil { // keep using the old file rather than nothing
				log.Printf("static gtfs %s: HTTP %d, using cached copy", op, resp.StatusCode)
			} else {
				return nil, fmt.Errorf("HTTP %d", resp.StatusCode)
			}
		} else {
			tmp := path + ".tmp"
			f, err := os.Create(tmp)
			if err != nil {
				return nil, err
			}
			if _, err := io.Copy(f, resp.Body); err != nil {
				f.Close()
				os.Remove(tmp)
				return nil, err
			}
			f.Close()
			if err := os.Rename(tmp, path); err != nil {
				return nil, err
			}
		}
	}
	zr, err := zip.OpenReader(path)
	if err != nil {
		return nil, err
	}
	defer zr.Close()
	st := &staticGTFS{stops: map[string]stopInfo{}, routeIdx: map[string]int32{}, trips: map[string]tripInfo{}, loadedAt: time.Now()}
	_ = readCSV(&zr.Reader, "stops.txt", func(get func(string) string) {
		la, _ := strconv.ParseFloat(get("stop_lat"), 64)
		lo, _ := strconv.ParseFloat(get("stop_lon"), 64)
		st.stops[get("stop_id")] = stopInfo{name: get("stop_name"), lat: la, lon: lo, parent: get("parent_station")}
	})
	err = readCSV(&zr.Reader, "routes.txt", func(get func(string) string) {
		t, _ := strconv.Atoi(get("route_type"))
		short := get("route_short_name")
		if short == "" {
			short = get("route_long_name")
		}
		st.routeIdx[get("route_id")] = int32(len(st.routes))
		st.routes = append(st.routes, routeInfo{short: short, mode: gtfsRouteMode(t)})
	})
	if err != nil {
		return nil, err
	}
	err = readCSV(&zr.Reader, "trips.txt", func(get func(string) string) {
		if ri, ok := st.routeIdx[get("route_id")]; ok {
			st.trips[get("trip_id")] = tripInfo{route: ri, headsign: get("trip_headsign")}
		}
	})
	if err != nil {
		return nil, err
	}
	log.Printf("static gtfs %s: %d routes, %d trips", op, len(st.routes), len(st.trips))
	return st, nil
}

func readCSV(zr *zip.Reader, name string, row func(get func(string) string)) error {
	for _, f := range zr.File {
		if f.Name != name {
			continue
		}
		rc, err := f.Open()
		if err != nil {
			return err
		}
		defer rc.Close()
		r := csv.NewReader(rc)
		r.FieldsPerRecord = -1
		r.ReuseRecord = true
		header, err := r.Read()
		if err != nil {
			return err
		}
		idx := map[string]int{}
		for i, h := range header {
			idx[strings.TrimPrefix(strings.TrimSpace(h), "\ufeff")] = i
		}
		var rec []string
		get := func(k string) string {
			if i, ok := idx[k]; ok && i < len(rec) {
				return rec[i]
			}
			return ""
		}
		for {
			rec, err = r.Read()
			if err == io.EOF {
				return nil
			}
			if err != nil {
				return err
			}
			row(get)
		}
	}
	return fmt.Errorf("%s missing", name)
}

var journeyCache = newTTLCache[*Vehicle](3*time.Second, 5000)

// norwayJourney finds the vehicle running one Entur service journey (shared 3 s cache, so
// many people tracking the same bus cost one Entur call).
func (v *Vehicles) norwayJourney(ctx context.Context, id string) (*Vehicle, error) {
	if hit, ok := journeyCache.Get(id); ok {
		return hit, nil
	}
	r, err := v.flights.Do("nj|"+id, func() (any, error) { return v.norwayJourneyFetch(ctx, id) })
	if err != nil {
		return nil, err
	}
	veh, _ := r.(*Vehicle)
	journeyCache.Put(id, veh)
	return veh, nil
}

func (v *Vehicles) norwayJourneyFetch(ctx context.Context, id string) (*Vehicle, error) {
	var resp struct {
		Data struct {
			Vehicles []struct {
				VehicleID       string   `json:"vehicleId"`
				Mode            string   `json:"mode"`
				DestinationName string   `json:"destinationName"`
				Bearing         *float64 `json:"bearing"`
				LastUpdated     string   `json:"lastUpdated"`
				Delay           *float64 `json:"delay"`
				Line            *struct {
					PublicCode string `json:"publicCode"`
				} `json:"line"`
				Location *struct {
					Latitude  float64 `json:"latitude"`
					Longitude float64 `json:"longitude"`
				} `json:"location"`
			} `json:"vehicles"`
		} `json:"data"`
	}
	q := `query($id: String) { vehicles(serviceJourneyId: $id) {
	    vehicleId mode destinationName bearing lastUpdated delay line { publicCode } location { latitude longitude } } }`
	if err := postJSON(ctx, "entur-vehicles", enturVehiclesURL, map[string]any{"query": q, "variables": map[string]any{"id": id}},
		v.no.headers(), &resp); err != nil {
		return nil, err
	}
	for _, x := range resp.Data.Vehicles {
		if x.Location == nil {
			continue
		}
		line := ""
		if x.Line != nil {
			line = x.Line.PublicCode
		}
		return &Vehicle{ID: "NO:" + x.VehicleID, Lat: x.Location.Latitude, Lon: x.Location.Longitude, Bearing: x.Bearing,
			Mode: modeFromEntur(x.Mode, ""), Line: line, Destination: x.DestinationName, DelayS: x.Delay,
			Updated: x.LastUpdated, Country: "NO", JourneyID: id}, nil
	}
	return nil, nil
}

// swedenJourney finds the vehicle running a GTFS trip, in the regions around (lat, lon).
func (v *Vehicles) swedenJourney(tripID string, lat, lon float64) (*Vehicle, error) {
	var firstErr error
	for _, op := range seOperatorsAt(lat, lon) {
		vs, err := v.sweden(op)
		if err != nil {
			firstErr = err
			continue
		}
		for i := range vs {
			if vs[i].JourneyID == tripID {
				return &vs[i], nil
			}
		}
	}
	return nil, firstErr
}
