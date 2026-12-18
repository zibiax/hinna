package main

// Norway: Entur Journey Planner v3 (GraphQL) + Entur Geocoder. No key, only ET-Client-Name.

import (
	"context"
	"encoding/json"
	"math"
	"net/url"
	"sort"
	"strings"
	"time"
)

type Norway struct{ cfg Config }

func inNorwayBBox(lat, lon float64) bool {
	return lat >= 57.9 && lat <= 71.3 && lon >= 4.5 && lon <= 31.2
}

func (n *Norway) headers() map[string]string {
	return map[string]string{"ET-Client-Name": n.cfg.EnturClientName}
}

func modeFromEntur(mode, submode string) string {
	switch strings.ToLower(mode) {
	case "rail":
		switch strings.ToLower(submode) {
		case "local", "suburbanrailway":
			return "COMMUTER_RAIL"
		}
		return "TRAIN"
	case "bus", "coach":
		return "BUS"
	case "metro":
		return "METRO"
	case "tram":
		return "TRAM"
	case "water":
		return "FERRY"
	case "foot":
		return "WALK"
	}
	return "OTHER"
}

func (n *Norway) gql(ctx context.Context, query string, vars map[string]any, out any) error {
	var resp struct {
		Data   json.RawMessage `json:"data"`
		Errors []struct {
			Message string `json:"message"`
		} `json:"errors"`
	}
	if err := postJSON(ctx, "entur", enturJP, map[string]any{"query": query, "variables": vars}, n.headers(), &resp); err != nil {
		return err
	}
	if len(resp.Errors) > 0 && (len(resp.Data) == 0 || string(resp.Data) == "null") {
		return upstream("entur", 502, "%s", resp.Errors[0].Message)
	}
	return json.Unmarshal(resp.Data, out)
}

// transportMode is a single value or a list depending on the schema version.
func enturModes(raw json.RawMessage) []string {
	var list []string
	if json.Unmarshal(raw, &list) != nil {
		var one string
		if json.Unmarshal(raw, &one) == nil && one != "" {
			list = []string{one}
		}
	}
	set := map[string]bool{}
	for _, m := range list {
		if mm := modeFromEntur(m, ""); mm != "OTHER" && mm != "WALK" {
			set[mm] = true
		}
	}
	return setToSorted(set)
}

const nearestQ = `
query($lat: Float!, $lon: Float!, $dist: Float!, $first: Int!) {
  nearest(latitude: $lat, longitude: $lon, maximumDistance: $dist,
          filterByPlaceTypes: [stopPlace], filterByInUse: true, first: $first) {
    edges { node { distance place { ... on StopPlace { id name latitude longitude transportMode } } } }
  }
}`

func (n *Norway) Nearby(ctx context.Context, lat, lon float64, radiusM, limit int) ([]Stop, error) {
	var data struct {
		Nearest struct {
			Edges []struct {
				Node struct {
					Distance float64 `json:"distance"`
					Place    struct {
						ID            string          `json:"id"`
						Name          string          `json:"name"`
						Latitude      float64         `json:"latitude"`
						Longitude     float64         `json:"longitude"`
						TransportMode json.RawMessage `json:"transportMode"`
					} `json:"place"`
				} `json:"node"`
			} `json:"edges"`
		} `json:"nearest"`
	}
	if err := n.gql(ctx, nearestQ, map[string]any{"lat": lat, "lon": lon, "dist": float64(radiusM), "first": limit}, &data); err != nil {
		return nil, err
	}
	var out []Stop
	for _, e := range data.Nearest.Edges {
		p := e.Node.Place
		if p.ID == "" {
			continue
		}
		out = append(out, Stop{ID: p.ID, Name: p.Name, Lat: p.Latitude, Lon: p.Longitude, Country: "NO",
			Modes: enturModes(p.TransportMode), DistanceM: intp(int(math.Round(e.Node.Distance)))})
	}
	return out, nil
}

var enturCategory = map[string]string{"onstreetBus": "BUS", "busStation": "BUS", "coachStation": "BUS",
	"metroStation": "METRO", "onstreetTram": "TRAM", "tramStation": "TRAM", "railStation": "TRAIN",
	"ferryStop": "FERRY", "harbourPort": "FERRY"}

// Search returns stops (layers=venue) or stops + addresses (layers=venue,address).
func (n *Norway) Search(ctx context.Context, q, layers string) ([]Place, error) {
	var resp struct {
		Features []struct {
			Geometry struct {
				Coordinates []float64 `json:"coordinates"`
			} `json:"geometry"`
			Properties struct {
				ID       string   `json:"id"`
				Name     string   `json:"name"`
				Label    string   `json:"label"`
				Category []string `json:"category"`
			} `json:"properties"`
		} `json:"features"`
	}
	err := getJSON(ctx, "entur-geocoder", enturGeocoder,
		url.Values{"text": {q}, "lang": {"no"}, "layers": {layers}, "size": {"15"}, "boundary.country": {"NOR"}},
		n.headers(), &resp)
	if err != nil {
		return nil, err
	}
	var out []Place
	for _, f := range resp.Features {
		if len(f.Geometry.Coordinates) < 2 {
			continue
		}
		pr := f.Properties
		name := pr.Name
		if name == "" {
			name = pr.Label
		}
		p := Place{Name: name, Lat: f.Geometry.Coordinates[1], Lon: f.Geometry.Coordinates[0], Country: "NO", Modes: []string{}}
		if strings.HasPrefix(pr.ID, "NSR:StopPlace:") {
			p.Kind, p.ID = "stop", strp(pr.ID)
			set := map[string]bool{}
			for _, c := range pr.Category {
				if m, ok := enturCategory[c]; ok {
					set[m] = true
				}
			}
			p.Modes = setToSorted(set)
		} else {
			p.Kind, p.Name = "address", pr.Label
		}
		out = append(out, p)
	}
	return out, nil
}

const departuresQ = `
query($id: String!) {
  stopPlace(id: $id) {
    id name
    estimatedCalls(numberOfDepartures: 30, timeRange: 7200) {
      aimedDepartureTime expectedDepartureTime realtime cancellation
      quay { id publicCode latitude longitude }
      destinationDisplay { frontText }
      serviceJourney { id line { publicCode name transportMode transportSubmode } }
      situations { summary { value } }
    }
  }
}`

func (n *Norway) Departures(ctx context.Context, id string) ([]Departure, error) {
	var data struct {
		StopPlace *struct {
			EstimatedCalls []struct {
				Aimed        string `json:"aimedDepartureTime"`
				Expected     string `json:"expectedDepartureTime"`
				Realtime     bool   `json:"realtime"`
				Cancellation bool   `json:"cancellation"`
				Quay         struct {
					PublicCode string   `json:"publicCode"`
					Latitude   *float64 `json:"latitude"`
					Longitude  *float64 `json:"longitude"`
				} `json:"quay"`
				DestinationDisplay struct {
					FrontText string `json:"frontText"`
				} `json:"destinationDisplay"`
				ServiceJourney struct {
					ID   string `json:"id"`
					Line struct {
						PublicCode string `json:"publicCode"`
						Name       string `json:"name"`
						Mode       string `json:"transportMode"`
						Submode    string `json:"transportSubmode"`
					} `json:"line"`
				} `json:"serviceJourney"`
				Situations []struct {
					Summary []struct {
						Value string `json:"value"`
					} `json:"summary"`
				} `json:"situations"`
			} `json:"estimatedCalls"`
		} `json:"stopPlace"`
	}
	if err := n.gql(ctx, departuresQ, map[string]any{"id": id}, &data); err != nil {
		return nil, err
	}
	if data.StopPlace == nil {
		return nil, upstream("entur", 404, "unknown stop %s", id)
	}
	out := []Departure{}
	for _, c := range data.StopPlace.EstimatedCalls {
		l := c.ServiceJourney.Line
		line := l.PublicCode
		if line == "" {
			line = l.Name
		}
		d := Departure{
			ID: c.ServiceJourney.ID + ":" + c.Aimed, Line: line, Destination: c.DestinationDisplay.FrontText,
			Mode: modeFromEntur(l.Mode, l.Submode), Scheduled: c.Aimed, Platform: strp(c.Quay.PublicCode),
			Cancelled: c.Cancellation, Realtime: c.Realtime, StopLat: c.Quay.Latitude, StopLon: c.Quay.Longitude,
			Alerts: []string{}, JourneyID: c.ServiceJourney.ID,
		}
		if c.Realtime {
			d.Expected = strp(c.Expected)
		}
		for _, s := range c.Situations {
			if len(s.Summary) > 0 {
				d.Alerts = append(d.Alerts, s.Summary[0].Value)
			}
		}
		out = append(out, d)
	}
	sort.SliceStable(out, func(i, j int) bool { return depTime(out[i]) < depTime(out[j]) })
	return out, nil
}

func depTime(d Departure) string {
	if d.Expected != nil {
		return *d.Expected
	}
	return d.Scheduled
}

const tripQ = `
query($from: Location!, $to: Location!, $dt: DateTime, $arriveBy: Boolean, $banned: InputBanned, $n: Int, $transferPenalty: Int) {
  trip(from: $from, to: $to, dateTime: $dt, arriveBy: $arriveBy, numTripPatterns: $n, banned: $banned, transferPenalty: $transferPenalty) {
    tripPatterns {
      expectedStartTime expectedEndTime duration
      legs {
        mode transportSubmode
        line { publicCode name }
        serviceJourney { id }
        fromEstimatedCall { destinationDisplay { frontText } cancellation }
        fromPlace { name latitude longitude quay { id publicCode latitude longitude stopPlace { id } } }
        toPlace   { name latitude longitude quay { id publicCode latitude longitude stopPlace { id } } }
        expectedStartTime expectedEndTime
        pointsOnLink { points }
        intermediateEstimatedCalls { quay { name latitude longitude } expectedArrivalTime expectedDepartureTime }
      }
    }
  }
}`

type enturPlace struct {
	Name      string   `json:"name"`
	Latitude  *float64 `json:"latitude"`
	Longitude *float64 `json:"longitude"`
	Quay      *struct {
		ID         string   `json:"id"`
		PublicCode string   `json:"publicCode"`
		Latitude   *float64 `json:"latitude"`
		Longitude  *float64 `json:"longitude"`
		StopPlace  *struct {
			ID string `json:"id"`
		} `json:"stopPlace"`
	} `json:"quay"`
}

func (p enturPlace) place() LegPlace {
	lp := LegPlace{Name: p.Name, Lat: p.Latitude, Lon: p.Longitude}
	if q := p.Quay; q != nil {
		if q.Latitude != nil && q.Longitude != nil {
			lp.Lat, lp.Lon = q.Latitude, q.Longitude
		}
		lp.QuayID, lp.Platform = strp(q.ID), strp(q.PublicCode)
		if q.StopPlace != nil {
			lp.StopID = strp(q.StopPlace.ID)
		}
	}
	return lp
}

func enturLocation(p TripPlace) map[string]any {
	if strings.HasPrefix(p.ID, "NSR:") {
		return map[string]any{"place": p.ID, "name": p.Name}
	}
	return map[string]any{"coordinates": map[string]float64{"latitude": p.Lat, "longitude": p.Lon}, "name": p.Name}
}

// lineIDs resolves public line codes ("2", "L1") to Entur line ids for banning.
func (n *Norway) lineIDs(ctx context.Context, avoid []DisruptionLine) []string {
	var ids []string
	for _, a := range avoid {
		var data struct {
			Lines []struct {
				ID   string `json:"id"`
				Mode string `json:"transportMode"`
			} `json:"lines"`
		}
		if n.gql(ctx, `query($c: [String]) { lines(publicCodes: $c) { id transportMode } }`,
			map[string]any{"c": []string{a.Line}}, &data) != nil {
			continue
		}
		for _, l := range data.Lines {
			m := modeFromEntur(l.Mode, "")
			if a.Mode == "" || m == a.Mode || (a.Mode == "COMMUTER_RAIL" && m == "TRAIN") {
				ids = append(ids, l.ID)
			}
		}
	}
	return ids
}

// fewestTransfers makes Entur weigh each change like 15 extra minutes of travel.
func (n *Norway) Trips(ctx context.Context, from, to TripPlace, when *time.Time, arriveBy bool, avoid []DisruptionLine, fewestTransfers bool) ([]*Trip, error) {
	vars := map[string]any{"from": enturLocation(from), "to": enturLocation(to), "arriveBy": arriveBy, "n": 5}
	if fewestTransfers {
		vars["transferPenalty"] = 900
	}
	if ids := n.lineIDs(ctx, avoid); len(ids) > 0 {
		vars["banned"] = map[string]any{"lines": ids}
		vars["n"] = 6
	}
	if when != nil {
		vars["dt"] = when.Format(time.RFC3339)
	}
	var data struct {
		Trip struct {
			TripPatterns []struct {
				Start string `json:"expectedStartTime"`
				End   string `json:"expectedEndTime"`
				Legs  []struct {
					Mode           string `json:"mode"`
					Submode        string `json:"transportSubmode"`
					ServiceJourney *struct {
						ID string `json:"id"`
					} `json:"serviceJourney"`
					Line *struct {
						PublicCode string `json:"publicCode"`
						Name       string `json:"name"`
					} `json:"line"`
					FromEstimatedCall *struct {
						DestinationDisplay struct {
							FrontText string `json:"frontText"`
						} `json:"destinationDisplay"`
						Cancellation bool `json:"cancellation"`
					} `json:"fromEstimatedCall"`
					FromPlace    enturPlace `json:"fromPlace"`
					ToPlace      enturPlace `json:"toPlace"`
					Start        string     `json:"expectedStartTime"`
					End          string     `json:"expectedEndTime"`
					PointsOnLink *struct {
						Points string `json:"points"`
					} `json:"pointsOnLink"`
					Intermediate []struct {
						Quay struct {
							Name      string   `json:"name"`
							Latitude  *float64 `json:"latitude"`
							Longitude *float64 `json:"longitude"`
						} `json:"quay"`
						Arr string `json:"expectedArrivalTime"`
						Dep string `json:"expectedDepartureTime"`
					} `json:"intermediateEstimatedCalls"`
				} `json:"legs"`
			} `json:"tripPatterns"`
		} `json:"trip"`
	}
	if err := n.gql(ctx, tripQ, vars, &data); err != nil {
		return nil, err
	}
	var out []*Trip
	for _, tp := range data.Trip.TripPatterns {
		trip := &Trip{Start: strp(tp.Start), End: strp(tp.End)}
		for _, l := range tp.Legs {
			leg := &Leg{Mode: modeFromEntur(l.Mode, l.Submode), From: l.FromPlace.place(), To: l.ToPlace.place(),
				Start: strp(l.Start), End: strp(l.End), Country: "NO", Path: []Pt{}}
			if l.Line != nil && leg.Mode != "WALK" {
				leg.Line = strp(l.Line.PublicCode)
				if leg.Line == nil {
					leg.Line = strp(l.Line.Name)
				}
			}
			if l.ServiceJourney != nil {
				leg.JourneyID = l.ServiceJourney.ID
			}
			if l.FromEstimatedCall != nil {
				leg.Direction = strp(l.FromEstimatedCall.DestinationDisplay.FrontText)
				leg.Cancelled = l.FromEstimatedCall.Cancellation
			}
			leg.Stops = []LegStop{}
			for _, c := range l.Intermediate {
				t := c.Arr
				if t == "" {
					t = c.Dep
				}
				leg.Stops = append(leg.Stops, LegStop{Name: c.Quay.Name, Time: strp(t), Lat: c.Quay.Latitude, Lon: c.Quay.Longitude})
			}
			if l.PointsOnLink != nil && l.PointsOnLink.Points != "" {
				leg.Path = decodePolyline(l.PointsOnLink.Points)
			}
			trip.Legs = append(trip.Legs, leg)
		}
		if len(trip.Legs) > 0 {
			out = append(out, trip)
		}
	}
	return out, nil
}
