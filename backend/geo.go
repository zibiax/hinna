package main

// Small-distance geometry in metres. Points are [lat, lon].

import "math"

const earthR = 6_371_000.0

type Pt [2]float64

func rad(d float64) float64 { return d * math.Pi / 180 }
func deg(r float64) float64 { return r * 180 / math.Pi }

func haversine(a, b Pt) float64 {
	la1, lo1, la2, lo2 := rad(a[0]), rad(a[1]), rad(b[0]), rad(b[1])
	h := math.Pow(math.Sin((la2-la1)/2), 2) + math.Cos(la1)*math.Cos(la2)*math.Pow(math.Sin((lo2-lo1)/2), 2)
	return 2 * earthR * math.Asin(math.Min(1, math.Sqrt(h)))
}

func toXY(p, ref Pt) (float64, float64) {
	x := rad(p[1]-ref[1]) * earthR * math.Cos(rad(ref[0]))
	y := rad(p[0]-ref[0]) * earthR
	return x, y
}

func fromXY(x, y float64, ref Pt) Pt {
	return Pt{ref[0] + deg(y/earthR), ref[1] + deg(x/(earthR*math.Cos(rad(ref[0]))))}
}

// bearing from a to b in degrees, 0 = north.
func bearing(a, b Pt) float64 {
	x, y := toXY(b, a)
	return math.Mod(deg(math.Atan2(x, y))+360, 360)
}

// angleDiff is the smallest absolute difference between two bearings, 0..180.
func angleDiff(a, b float64) float64 {
	return math.Abs(math.Mod(a-b+540, 360) - 180)
}

func centroid(pts []Pt) Pt {
	var la, lo float64
	for _, p := range pts {
		la += p[0]
		lo += p[1]
	}
	n := float64(len(pts))
	return Pt{la / n, lo / n}
}

// principalAxis returns the centre line (end A, end B) of a platform, whether OSM maps it
// as a line or as an area: it fits the main axis through the vertices (PCA) and returns the
// extreme projections. End A is the end nearer the way's first node, so "forward" along the
// axis matches the OSM way direction (used by exit:carriages:forward/backward).
func principalAxis(pts []Pt) (Pt, Pt) {
	if len(pts) == 1 {
		return pts[0], pts[0]
	}
	ref := centroid(pts)
	var sxx, syy, sxy float64
	xs := make([][2]float64, len(pts))
	for i, p := range pts {
		x, y := toXY(p, ref)
		xs[i] = [2]float64{x, y}
		sxx += x * x
		syy += y * y
		sxy += x * y
	}
	theta := 0.5 * math.Atan2(2*sxy, sxx-syy)
	ux, uy := math.Cos(theta), math.Sin(theta)
	lo, hi := math.Inf(1), math.Inf(-1)
	for _, v := range xs {
		pr := v[0]*ux + v[1]*uy
		lo = math.Min(lo, pr)
		hi = math.Max(hi, pr)
	}
	a := fromXY(lo*ux, lo*uy, ref)
	b := fromXY(hi*ux, hi*uy, ref)
	closed := pts[0] == pts[len(pts)-1]
	if !closed && haversine(pts[0], b) < haversine(pts[0], a) {
		a, b = b, a
	}
	return a, b
}

// projectT is the position of p projected onto segment a→b: 0 at a, 1 at b (clamped).
func projectT(a, b, p Pt) float64 {
	bx, by := toXY(b, a)
	px, py := toXY(p, a)
	l2 := bx*bx + by*by
	if l2 == 0 {
		return 0
	}
	return math.Max(0, math.Min(1, (px*bx+py*by)/l2))
}

func segDist(p, a, b Pt) float64 {
	dx, dy := toXY(b, a)
	px, py := toXY(p, a)
	l2 := dx*dx + dy*dy
	u := 0.0
	if l2 > 0 {
		u = math.Max(0, math.Min(1, (px*dx+py*dy)/l2))
	}
	return math.Hypot(u*dx-px, u*dy-py)
}

func distToLine(p Pt, line []Pt) float64 {
	if len(line) == 1 {
		return haversine(p, line[0])
	}
	best := math.Inf(1)
	for i := 0; i+1 < len(line); i++ {
		best = math.Min(best, segDist(p, line[i], line[i+1]))
	}
	return best
}

func pointInPolygon(p Pt, poly []Pt) bool {
	inside := false
	j := len(poly) - 1
	for i := range poly {
		yi, xi := poly[i][0], poly[i][1]
		yj, xj := poly[j][0], poly[j][1]
		if (yi > p[0]) != (yj > p[0]) {
			den := yj - yi
			if den == 0 {
				den = 1e-12
			}
			if p[1] < (xj-xi)*(p[0]-yi)/den+xi {
				inside = !inside
			}
		}
		j = i
	}
	return inside
}

func distToShape(p Pt, geom []Pt, closed bool) float64 {
	if closed && len(geom) >= 4 && pointInPolygon(p, geom) {
		return 0
	}
	return distToLine(p, geom)
}

// decodePolyline decodes the encoded-polyline format used by Entur's pointsOnLink.
func decodePolyline(s string) []Pt {
	var out []Pt
	i, lat, lon := 0, 0, 0
	next := func() (int, bool) {
		shift, res := 0, 0
		for {
			if i >= len(s) {
				return 0, false
			}
			b := int(s[i]) - 63
			i++
			res |= (b & 0x1f) << shift
			shift += 5
			if b < 0x20 {
				break
			}
		}
		if res&1 != 0 {
			return ^(res >> 1), true
		}
		return res >> 1, true
	}
	for i < len(s) {
		dla, ok1 := next()
		dlo, ok2 := next()
		if !ok1 || !ok2 {
			break
		}
		lat += dla
		lon += dlo
		out = append(out, Pt{float64(lat) / 1e5, float64(lon) / 1e5})
	}
	return out
}
