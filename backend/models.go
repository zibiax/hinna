package main

// Provider-agnostic models returned to the app.
// Modes: BUS, METRO, TRAM, COMMUTER_RAIL, TRAIN, FERRY, OTHER (+ WALK in trips).

type Stop struct {
	ID        string   `json:"id"`
	Name      string   `json:"name"`
	Lat       float64  `json:"lat"`
	Lon       float64  `json:"lon"`
	Country   string   `json:"country"` // SE | NO
	Modes     []string `json:"modes"`
	DistanceM *int     `json:"distance_m,omitempty"` // straight line
	WalkM     *int     `json:"walk_m,omitempty"`     // on foot, from the pedestrian router
	WalkS     *int     `json:"walk_s,omitempty"`
}

type Departure struct {
	ID          string   `json:"id"`
	Line        string   `json:"line"`
	Destination string   `json:"destination"`
	Mode        string   `json:"mode"`
	Scheduled   string   `json:"scheduled"` // RFC 3339 with offset
	Expected    *string  `json:"expected"`  // null = no real-time data
	Platform    *string  `json:"platform"`
	Cancelled   bool     `json:"cancelled"`
	Realtime    bool     `json:"realtime"`
	StopLat     *float64 `json:"stop_lat,omitempty"` // the platform/quay the departure uses
	StopLon     *float64 `json:"stop_lon,omitempty"`
	Alerts      []string `json:"alerts"`
	JourneyID   string   `json:"journey_id,omitempty"`
}

type Place struct {
	Kind    string   `json:"kind"` // stop | address
	ID      *string  `json:"id"`
	Name    string   `json:"name"`
	Lat     float64  `json:"lat"`
	Lon     float64  `json:"lon"`
	Country string   `json:"country"`
	Modes   []string `json:"modes"`
}

type LegPlace struct {
	Name     string   `json:"name"`
	Lat      *float64 `json:"lat"`
	Lon      *float64 `json:"lon"`
	StopID   *string  `json:"stop_id"`
	QuayID   *string  `json:"quay_id,omitempty"`
	Platform *string  `json:"platform"`
}

func (p LegPlace) pt() (Pt, bool) {
	if p.Lat == nil || p.Lon == nil {
		return Pt{}, false
	}
	return Pt{*p.Lat, *p.Lon}, true
}

type Leg struct {
	Mode        string          `json:"mode"`
	Line        *string         `json:"line"`
	Direction   *string         `json:"direction"`
	From        LegPlace        `json:"from"`
	To          LegPlace        `json:"to"`
	Start       *string         `json:"start"`
	End         *string         `json:"end"`
	Path        []Pt            `json:"path"`
	Country     string          `json:"country"`
	Boarding    *Boarding       `json:"boarding"`
	Cancelled   bool            `json:"cancelled"`
	Disruptions []LegDisruption `json:"disruptions"`
	Operator    string          `json:"operator,omitempty"`
	Stops       []LegStop       `json:"stops"`                // stops between From and To
	JourneyID   string          `json:"journey_id,omitempty"` // NO: Entur serviceJourney; SE: resolved on demand
	OwnTicket   bool            `json:"own_ticket"`           // not valid with the regional ticket (SJ, Arlanda Express…)
}

// LegStop is a stop the vehicle calls at between boarding and getting off.
type LegStop struct {
	Name string   `json:"name"`
	Time *string  `json:"time"` // expected arrival (departure if no arrival)
	Lat  *float64 `json:"lat,omitempty"`
	Lon  *float64 `json:"lon,omitempty"`
}

type Trip struct {
	Fastest bool    `json:"fastest"` // shortest travel time among the results
	Legs    []*Leg  `json:"legs"`
	Start   *string `json:"start"`
	End     *string `json:"end"`
}

// Boarding is the "where to stand on the platform" advice for one rail leg.
type Boarding struct {
	StopKey     string   `json:"stop_key"`
	Platform    *string  `json:"platform"`
	Line        *string  `json:"line"`
	HeadingDeg  *float64 `json:"heading_deg"`
	Target      Pt       `json:"target"`
	Part        string   `json:"part"` // FRONT | MIDDLE | BACK | ANY
	Car         *int     `json:"car"`
	Cars        *int     `json:"cars"`
	Reason      string   `json:"reason"`
	Source      string   `json:"source"` // curated | osm | osm-exit-carriages
	Connector   string   `json:"connector,omitempty"`
	PlatformOSM string   `json:"platform_osm,omitempty"`
}

func strp(s string) *string {
	if s == "" {
		return nil
	}
	return &s
}

func f64p(f float64) *float64 { return &f }
func intp(i int) *int         { return &i }

func deref(s *string) string {
	if s == nil {
		return ""
	}
	return *s
}
