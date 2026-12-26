# Hinna

Real-time departures, trip planning, live vehicles on an OpenStreetMap map, and
**where to stand on the platform** for Sweden and Norway. Android app (Kotlin + Compose)
with **no Google Play Services**, plus a small Go backend in Docker that keeps the API keys
and stores platform data in SQLite.

```
hinna/
├── backend/            Go service (Docker) – API keys, caching, SQLite
├── android/            Android app (Kotlin, Jetpack Compose, MapLibre, Glance widgets)
├── docker-compose.yml
└── .env.example        copy to .env and fill in keys
```

## Backend

```sh
cp .env.example .env        # add Trafiklab keys, set ADMIN_TOKEN
docker compose up -d --build
curl localhost:8090/api/health
```

| Key (Trafiklab project) | Used for |
|---|---|
| `TRAFIKLAB_REALTIME_KEY` – Trafiklab Realtime APIs | Swedish stops, nearby, departures |
| `RESROBOT_KEY` – ResRobot v2.1 | Swedish trip planning |
| `TRAFIKLAB_GTFS_RT_KEY` – GTFS Regional Realtime | Live Swedish vehicles on the map |
| `TRAFIKLAB_GTFS_STATIC_KEY` – GTFS Regional Static | Line numbers for those vehicles |

Norway (Entur) needs no key. Everything works for Norway with an empty `.env`.

**Why Go:** the workload is I/O (proxying + caching). One static ~15 MB binary, ~15 MB RAM,
goroutines for thousands of concurrent requests. Scaling features built in: shared TTL caches,
request coalescing (100 users at one station = 1 upstream call), an in-memory grid index for
nearby stops, WAL-mode SQLite with concurrent readers.

### Deploying (Docker Hub + Raspberry Pi)

`.github/workflows/backend-image.yml` vets the Go code, then builds `linux/amd64` and
`linux/arm64` images (cross-compiled, no emulation for the Go build) and pushes
`<user>/hinna-backend:latest` plus a `sha-…` tag on every push to `master` that touches `backend/`.

One-time setup:

```sh
gh secret set DOCKERHUB_USERNAME     # your Docker Hub user name
gh secret set DOCKERHUB_TOKEN        # Docker Hub → Account settings → Personal access tokens (Read & Write)
```

On the Pi (`~/hinna` holds `docker-compose.yml` and `.env`):

```sh
# .env: HINNA_IMAGE=<user>/hinna-backend:latest
docker compose pull && docker compose up -d
```

Watchtower on the Pi then picks up new images by itself (it polls every 15 min).

### API (all under `/api`, rate-limited per IP: `RATE_LIMIT_PER_MINUTE`, default 300)

| Endpoint | |
|---|---|
| `GET /stops/nearby?lat&lon&radius&limit` | SE (local index) + NO (Entur) merged by distance |
| `GET /stops/search?q` | SE + NO stops |
| `GET /places/search?q&lat&lon` | stops + addresses (Photon) for the trip planner |
| `GET /departures?stop_id&country=SE\|NO` | normalised departures, cached 30 s |
| `POST /trips` | `{from, to, time?, arrive_by, step_free}` → trips, with boarding advice per rail leg |
| `GET /vehicles?min_lat&min_lon&max_lat&max_lon` | live vehicles in the map viewport |
| `POST /boarding` | boarding advice for one arrival |
| `POST /feedback` | 👍/👎 on a piece of advice |
| `GET /layouts?stop_id&lat&lon` | the OSM station layout (debugging) |
| `/admin/*` (header `X-Admin-Token`) | feedback summary, curated overrides CRUD, stop-list refresh |

### Where to stand on the platform (SQLite)

Tables in `/data/hinna.sqlite` (Docker volume `hinna-data`):

- `station_layouts` – OSM platforms, stairs, lifts, escalators, entrances, platform sections per station
- `boarding_overrides` – curated answers that beat the computed ones (also seeded from `backend/seed/overrides.json`)
- `train_specs` – train length / cars / front-or-centre stopping per mode or line
- `boarding_feedback` – votes from the app
- `se_stops` – Swedish stop list (refreshed weekly)

Order of preference: curated override → OSM `exit:carriages:*` → OSM geometry (platform
centre line + the stairs/lift nearest the next platform or the exit toward your destination).

Layouts are fetched from Overpass on first use and cached. Public Overpass mirrors are
slow and unreliable, so for production bulk-import Geofabrik extracts instead:

```sh
curl -LO https://download.geofabrik.de/europe/sweden-latest.osm.pbf
curl -LO https://download.geofabrik.de/europe/norway-latest.osm.pbf
docker compose run --rm -v "$PWD:/pbf" hinna-backend import-pbf /pbf/sweden-latest.osm.pbf /pbf/norway-latest.osm.pbf
```

Add a curated override (e.g. after reading `/api/admin/feedback`):

```sh
curl -X POST localhost:8090/api/admin/overrides -H "X-Admin-Token: $ADMIN_TOKEN" -d '{
  "stop_key":"740000001","platform":"3","heading_deg":180,"part":"FRONT",
  "reason":"Stairs to the Green line at the front end"}'
```

## Android app

Needs the Android SDK (`ANDROID_HOME`) and JDK 17.

```sh
cd android
# local.properties: sdk.dir, optionally hinna.backendUrl (default https://hinna.evenbom.se)
./gradlew assembleDebug            # also runs checkNoGms: fails if Play Services/Firebase sneak in
adb reverse tcp:8090 tcp:8090      # phone on USB reaches the backend at 127.0.0.1:8090
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Release builds are `se.evenbom.hinna`; debug builds install as `se.evenbom.hinna.debug`, next to it.
(The Kotlin package is still `se.martin.hinna`.)

**Releases:** `.github/workflows/android.yml` builds a signed, minified APK on every push to
`master` that touches `android/` (download it from the workflow run), and publishes a GitHub
Release with the APK and an AAB (for Google Play) when you push a tag matching `versionName`
in `android/app/build.gradle.kts`:

```sh
git tag v0.3.0 && git push origin v0.3.0
```

Store listings and how to publish on F-Droid, IzzyOnDroid and Google Play: `fdroid/README.md`.

Secrets: `HINNA_KEYSTORE_BASE64`, `HINNA_KEYSTORE_PASSWORD`, `HINNA_BACKEND_URL`, `HINNA_ADMIN_TOKEN`.
Local release builds read the same values from `local.properties` (`hinna.keystore`,
`hinna.keystorePassword`, `hinna.keyAlias`). The keystore lives in `~/.config/hinna/release.jks`:
back it up, because every future update must be signed with the same key.

The backend URL (and an optional token) can be changed in the app under Settings (gear on Nearby).
For use away from home, put the backend behind HTTPS (Caddy, Cloudflare Tunnel, Tailscale).

Features: Nearby (closest stop per mode, filter chips, favorites, 45 s auto-refresh),
Map (OpenFreeMap/OSM tiles, stops, **live vehicles**, mode filters), Search, Trip planner
(route on the map, boarding position with train bar, 👍/👎 feedback), stop detail,
three Glance widgets (favorite stop, nearby, commute with boarding position).

GrapheneOS-safe: platform `LocationManager` only, MapLibre, no GMS/Firebase, `geo:` intents.

## Attribution

Map data © OpenStreetMap contributors (ODbL), tiles by OpenFreeMap. Transit data from
Trafiklab.se (CC-BY 4.0) and Entur (NLOD). Address search by Photon (komoot).

## License

GPL-3.0-only. See `LICENSE`.
