package main

// Västtrafik (Västra Götaland): live vehicle positions and journey tracking via Västtrafik's own
// Planera Resa v4 API, because Västtrafik publishes no real-time feeds through Trafiklab.
//
// Auth: OAuth client credentials (VASTTRAFIK_CLIENT_ID / VASTTRAFIK_CLIENT_SECRET), token cached
// until shortly before it expires. Positions are shared per ~5 km box for 5 s, like SL's feed.
// A departure's detailsReference is the same journey id the positions carry, which is how a trip
// leg is matched to "your" tram.

import (
	"context"
	"fmt"
	"math"
	"net/http"
	"net/url"
	"strings"
	"sync"
	"time"
)

const vtAPI = "https://ext-api.vasttrafik.se/pr/v4"

// Rough Västra Götaland area: where Västtrafik vehicles are looked for.
var vtArea = BBox{57.10, 11.00, 59.30, 14.50}

type Vasttrafik struct {
	id, secret string

	mu       sync.Mutex
	token    string
	tokenExp time.Time

	positions *ttlCache[[]vtPosition]
	deps      *ttlCache[[]vtDeparture]
	areaMu    sync.Mutex
	areas     map[string]string // rounded lat,lon -> stop area gid (stops don't move)
	flights   flightGroup
}

func NewVasttrafik(id, secret string) *Vasttrafik {
	return &Vasttrafik{id: id, secret: secret, positions: newTTLCache[[]vtPosition](5*time.Second, 500),
		deps: newTTLCache[[]vtDeparture](30*time.Second, 2000), areas: map[string]string{}}
}

func (v *Vasttrafik) Enabled() bool { return v != nil && v.id != "" && v.secret != "" }

type vtLine struct {
	Name            string `json:"name"`
	ShortName       string `json:"shortName"`
	Designation     string `json:"designation"`
	BackgroundColor string `json:"backgroundColor"`
	ForegroundColor string `json:"foregroundColor"`
	TransportMode   string `json:"transportMode"`
}

func (l vtLine) number() string {
	for _, s := range []string{l.Designation, l.ShortName} {
		if s != "" {
			return s
		}
	}
	// positions give e.g. "Spårvagn 9" or "510"
	n := l.Name
	for _, p := range []string{"Spårvagn ", "Buss ", "Båt ", "Tåg "} {
		n = strings.TrimPrefix(n, p)
	}
	return n
}

func (l vtLine) mode() string {
	switch strings.ToLower(l.TransportMode) {
	case "tram":
		return "TRAM"
	case "bus":
		return "BUS"
	case "ferry", "boat":
		return "FERRY"
	case "train":
		return "TRAIN"
	}
	return "OTHER"
}

type vtDirection struct {
	ShortDirection string `json:"shortDirection"`
}

type vtPosition struct {
	DetailsReference string      `json:"detailsReference"`
	Line             vtLine      `json:"line"`
	Direction        string      `json:"direction"`
	DirectionDetails vtDirection `json:"directionDetails"`
	Latitude         float64     `json:"latitude"`
	Longitude        float64     `json:"longitude"`
}

func (p vtPosition) vehicle() Vehicle {
	dest := p.DirectionDetails.ShortDirection
	if dest == "" {
		dest = p.Direction
	}
	return Vehicle{ID: "VT:" + p.DetailsReference, Lat: p.Latitude, Lon: p.Longitude, Mode: p.Line.mode(),
		Line: p.Line.number(), Destination: dest, Country: "SE", JourneyID: "VT:" + p.DetailsReference,
		Color: p.Line.BackgroundColor, TextColor: p.Line.ForegroundColor}
}

type vtDeparture struct {
	DetailsReference string `json:"detailsReference"`
	StopPoint        struct {
		Platform string `json:"platform"`
	} `json:"stopPoint"`
	PlannedTime    string `json:"plannedTime"`
	EstimatedTime  string `json:"estimatedTime"`
	ServiceJourney struct {
		Line             vtLine      `json:"line"`
		Direction        string      `json:"direction"`
		DirectionDetails vtDirection `json:"directionDetails"`
	} `json:"serviceJourney"`
}

func (v *Vasttrafik) accessToken(ctx context.Context) (string, error) {
	v.mu.Lock()
	defer v.mu.Unlock()
	if v.token != "" && time.Now().Before(v.tokenExp) {
		return v.token, nil
	}
	req, _ := http.NewRequestWithContext(ctx, "POST", "https://ext-api.vasttrafik.se/token",
		strings.NewReader("grant_type=client_credentials"))
	req.SetBasicAuth(v.id, v.secret)
	req.Header.Set("Content-Type", "application/x-www-form-urlencoded")
	var tok struct {
		AccessToken string `json:"access_token"`
		ExpiresIn   int    `json:"expires_in"`
	}
	if err := doJSON(ctx, "vasttrafik", req, &tok); err != nil {
		return "", err
	}
	v.token = tok.AccessToken
	v.tokenExp = time.Now().Add(time.Duration(tok.ExpiresIn-120) * time.Second)
	return v.token, nil
}

func (v *Vasttrafik) get(ctx context.Context, path string, q url.Values, out any) error {
	tok, err := v.accessToken(ctx)
	if err != nil {
		return err
	}
	err = getJSON(ctx, "vasttrafik", vtAPI+path, q, map[string]string{"Authorization": "Bearer " + tok}, out)
	if ue, ok := err.(*UpstreamError); ok && strings.Contains(ue.Detail, "HTTP 401") {
		v.mu.Lock()
		v.token = "" // expired early: fetch a new one next time
		v.mu.Unlock()
	}
	return err
}

func fmtCoord(f float64) string { return fmt.Sprintf("%.5f", f) }

// Positions returns live vehicles in a box, snapped to a 0.05° grid so nearby viewers share it.
func (v *Vasttrafik) Positions(b BBox) ([]Vehicle, error) {
	snap := func(x float64, up bool) float64 {
		if up {
			return math.Ceil(x*20) / 20
		}
		return math.Floor(x*20) / 20
	}
	sb := BBox{snap(b.MinLat, false), snap(b.MinLon, false), snap(b.MaxLat, true), snap(b.MaxLon, true)}
	key := fmt.Sprintf("%.2f|%.2f|%.2f|%.2f", sb.MinLat, sb.MinLon, sb.MaxLat, sb.MaxLon)
	ps, ok := v.positions.Get(key)
	if !ok {
		r, err := v.flights.Do("pos|"+key, func() (any, error) {
			ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
			defer cancel()
			out, err := v.fetchPositions(ctx, sb, 0)
			if err != nil {
				return nil, err
			}
			v.positions.Put(key, out)
			return out, nil
		})
		if err != nil {
			return nil, err
		}
		ps = r.([]vtPosition)
	}
	vs := make([]Vehicle, 0, len(ps))
	for _, p := range ps {
		if p.Latitude != 0 {
			vs = append(vs, p.vehicle())
		}
	}
	return vs, nil
}

// stopArea maps a stop's coordinates to Västtrafik's stop area gid (Trafiklab ids differ).
func (v *Vasttrafik) stopArea(ctx context.Context, lat, lon float64) (string, error) {
	k := fmt.Sprintf("%.4f,%.4f", lat, lon)
	v.areaMu.Lock()
	gid, ok := v.areas[k]
	v.areaMu.Unlock()
	if ok {
		return gid, nil
	}
	var resp struct {
		Results []struct {
			Gid string `json:"gid"`
		} `json:"results"`
	}
	if err := v.get(ctx, "/locations/by-coordinates", url.Values{"latitude": {fmtCoord(lat)}, "longitude": {fmtCoord(lon)},
		"radiusInMeters": {"300"}, "types": {"stoparea"}, "limit": {"1"}}, &resp); err != nil {
		return "", err
	}
	if len(resp.Results) == 0 {
		return "", nil
	}
	gid = resp.Results[0].Gid
	v.areaMu.Lock()
	v.areas[k] = gid
	v.areaMu.Unlock()
	return gid, nil
}

func (v *Vasttrafik) departures(ctx context.Context, gid string) ([]vtDeparture, error) {
	if hit, ok := v.deps.Get(gid); ok {
		return hit, nil
	}
	var resp struct {
		Results []vtDeparture `json:"results"`
	}
	if err := v.get(ctx, "/stop-areas/"+url.PathEscape(gid)+"/departures", url.Values{"limit": {"60"}, "timeSpanInMinutes": {"90"}}, &resp); err != nil {
		return nil, err
	}
	v.deps.Put(gid, resp.Results)
	return resp.Results, nil
}

// Journey finds "your" vehicle for a leg boarding at (lat, lon): the departure on that stop's
// board with the same line and time gives the journey reference the positions carry. Returns the
// vehicle (nil if not out yet), the journey id to reuse, and the expected time at the stop.
func (v *Vasttrafik) Journey(ctx context.Context, jid, line, dest, platform string, at time.Time, lat, lon float64) (*Vehicle, string, string, error) {
	ref := strings.TrimPrefix(jid, "VT:")
	gid, err := v.stopArea(ctx, lat, lon)
	if err != nil || gid == "" {
		return nil, jid, "", err
	}
	deps, err := v.departures(ctx, gid)
	if err != nil {
		return nil, jid, "", err
	}
	atStop := ""
	best := time.Duration(1 << 62)
	for _, d := range deps {
		t := d.EstimatedTime
		if t == "" {
			t = d.PlannedTime
		}
		if ref != "" {
			if d.DetailsReference == ref {
				atStop = t
			}
			continue
		}
		if d.ServiceJourney.Line.number() != line {
			continue
		}
		// The board lists both directions of a line; keep the one heading where the leg goes
		// Same platform (e.g. "B1") settles it; otherwise compare direction names, which can differ
		// between sources ("Doktor Sydows gata" vs "Guldheden")
		samePlatform := platform != "" && strings.EqualFold(platform, d.StopPoint.Platform)
		if !samePlatform && dest != "" && !sameDirection(dest, d.ServiceJourney.DirectionDetails.ShortDirection+" "+d.ServiceJourney.Direction) {
			continue
		}
		if platform != "" && d.StopPoint.Platform != "" && !samePlatform {
			continue
		}
		for _, ts := range []string{d.EstimatedTime, d.PlannedTime} {
			if tt, err := time.Parse(time.RFC3339Nano, ts); err == nil {
				diff := tt.Sub(at)
				if diff < 0 {
					diff = -diff
				}
				if diff <= 3*time.Minute && diff < best {
					best, ref, atStop = diff, d.DetailsReference, t
				}
			}
		}
	}
	if ref == "" {
		return nil, "", "", nil
	}
	// Look for the vehicle around the stop (it is approaching or already on its way)
	vs, err := v.Positions(BBox{lat - 0.15, lon - 0.3, lat + 0.15, lon + 0.3})
	if err != nil {
		return nil, "VT:" + ref, atStop, err
	}
	for i := range vs {
		if vs[i].JourneyID == "VT:"+ref {
			return &vs[i], "VT:" + ref, atStop, nil
		}
	}
	return nil, "VT:" + ref, atStop, nil
}

// vtMaxPositions is Västtrafik's per-request cap ("The limit parameter must not exceed 200").
const vtMaxPositions = 200

// fetchPositions gets a box's vehicles; a full answer means some were cut off, so the box is
// split in four and each quarter fetched (twice at most, i.e. up to 16 requests for a huge view).
func (v *Vasttrafik) fetchPositions(ctx context.Context, b BBox, depth int) ([]vtPosition, error) {
	var out []vtPosition
	err := v.get(ctx, "/positions", url.Values{
		"lowerLeftLat": {fmtCoord(b.MinLat)}, "lowerLeftLong": {fmtCoord(b.MinLon)},
		"upperRightLat": {fmtCoord(b.MaxLat)}, "upperRightLong": {fmtCoord(b.MaxLon)},
		"limit": {fmt.Sprint(vtMaxPositions)}}, &out)
	if err != nil || len(out) < vtMaxPositions || depth >= 2 {
		return out, err
	}
	midLat, midLon := (b.MinLat+b.MaxLat)/2, (b.MinLon+b.MaxLon)/2
	seen := map[string]bool{}
	var all []vtPosition
	for _, q := range []BBox{{b.MinLat, b.MinLon, midLat, midLon}, {b.MinLat, midLon, midLat, b.MaxLon},
		{midLat, b.MinLon, b.MaxLat, midLon}, {midLat, midLon, b.MaxLat, b.MaxLon}} {
		part, err := v.fetchPositions(ctx, q, depth+1)
		if err != nil {
			return out, nil // keep what we have rather than nothing
		}
		for _, p := range part {
			if !seen[p.DetailsReference] {
				seen[p.DetailsReference] = true
				all = append(all, p)
			}
		}
	}
	return all, nil
}

// sameDirection: does a departure's direction text name the leg's destination? Compares the
// first significant word without accents ("Tynnered Opaltorget" ~ "Tynnered").
func sameDirection(legDest, depDirection string) bool {
	lw, dw := words(legDest), words(depDirection)
	if len(lw) == 0 || len(dw) == 0 {
		return true
	}
	first := lw[0]
	if first == "goteborg" && len(lw) > 1 { // ResRobot prefixes the city
		first = lw[1]
	}
	for _, w := range dw {
		if strings.HasPrefix(w, first) || strings.HasPrefix(first, w) && len(w) >= 4 {
			return true
		}
	}
	return false
}
