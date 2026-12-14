# MapKiTYa

MapKiTYa is a local dispatch system for municipal field work. It includes a dispatcher website, a mobile worker portal, a native Android worker app, and a Flask API with sample KML files.

## Server

Use Python 3.11 for the initial setup. Run this command from the `municipal-routing` directory.

~~~sh
python -m venv .venv
~~~

On Windows, activate the environment in PowerShell with `.\.venv\Scripts\Activate.ps1`. On Linux or macOS, run `source .venv/bin/activate`. Then install the dependencies and start the server.

~~~sh
python -m pip install -r backend/requirements.txt
python backend/server.py
~~~

The server listens on `127.0.0.1:5000` by default. Open the [API health check](http://127.0.0.1:5000/health) to verify startup. Copy `.env.example` to `.env` to configure the routing service.

Set `MAPKITYA_DISPATCH_PASSWORD` in `.env` or in the server environment. When no password is configured, the first startup generates one in `backend/data/dispatch/dispatcher-password.txt`. Read the file on the server computer. The same directory holds `dispatch.sqlite3` and the session secret. Keep the directory private and include it in backups. Use `MAPKITYA_DISPATCH_STATE_DIR` to move the state directory or `MAPKITYA_DISPATCH_DB` to set a custom database path.

To test from another device on a trusted local network, bind `FLASK_HOST` to the computer's LAN address and use that address in the phone's browser or Android client. The route-planning API uses shared process memory and is intended for a trusted local environment.

## Dispatcher website

1. Open the [dispatcher workspace](http://127.0.0.1:5000/dispatch/) and sign in with the dispatcher password. The map fills the workspace, with task controls in the side panel. On a narrow screen, open the assignment panel using the button at the bottom of the map.
2. Add a worker and copy the access code shown at creation. Share it privately. The worker can reuse this code to sign in from the mobile browser or Android app.
3. Find the area of work on the map. Zoom to a neighborhood and load roads for the visible area. Select road segments, draw work lines, or combine the two methods. Use the time estimate to review work, travel between sections, and the total.
4. Enter a title and field instructions. Turn on **Round trip** when the worker should retrace the outbound route, then choose the worker and issue the assignment. The worker receives the work lines, the round-trip setting, and the task details.

Open **Workers** from the dispatcher header to add, rename, or remove a worker. Removal revokes the access code and preserves completed work in the history. If the worker still has open tasks, choose an active replacement to reissue those tasks in the same operation.

For automatic distribution, select the workers and review the proposed groups before issuing the tasks together. The planner keeps nearby work together where practical and balances the groups by work length. Use the dispatcher workspace to review assigned sections and track task status.

The estimate starts at the first work line and follows the selection order. OSRM estimates travel between sections and supplies driving times where its route closely follows a work line. Other work lines use the configured working speed (`MAPKITYA_WORK_SPEED_KMH`, 8 km/h by default). A round trip counts both traversals. Set `OSRM_BASE_URL` to choose the OSRM provider. If a required connection is unavailable, retry when the provider can reach it.

Open **Analytics** to review assigned, in-progress, and completed task counts by executor, along with the GPS work coverage for each task. Completion status and measured coverage can differ. For example, a completed task can show less than 100% coverage.

Road selection loads OpenStreetMap data for the visible area, up to 3 km per side. Zoom in if the area is too large or the result is cut off. Drawing remains available if the road-data service is busy. Set `DISPATCH_OVERPASS_URL` to use a different Overpass endpoint. Set `DISPATCH_ROADS_SNAPSHOT` to a local OpenStreetMap GeoJSON file containing a `FeatureCollection`, its WGS84 `bbox`, and `LineString` road features. The site labels sections loaded from this snapshot.

## Mobile worker portal

Open the [worker portal](http://127.0.0.1:5000/worker/) using the server address that the phone can reach. Sign in with the access code and open an assignment to see the instructions, work lines, and current status. The portal lets workers start work, mark the return leg on a round trip, and complete the assignment. Use the Android app to build and follow the driving route.

## Android client

1. Open the `app` directory in Android Studio with JDK 17 and Android SDK 35.
2. Set `YANDEX_MAPKIT_KEY` in the local `app/local.properties` file or as a Gradle property. Use a valid Yandex MapKit key with driving route access enabled. The build embeds the key in the Android app.
3. Keep the default address `http://10.0.2.2:5000/` for the emulator. To use another address, set `BACKEND_BASE_URL` in the same place. Use HTTPS for `release` builds.
4. Run the debug build from Android Studio. Sign in with the worker access code and open an assignment. Allow precise location access while using the app to build the approach and measure work coverage.

Tap **Start work** to build the outbound driving route in the app with Yandex MapKit. MapKit routes through points along the assigned work lines and builds road connections between sections. When a fresh, precise location fix is available, a separate approach leads from that position to the first work section. Use the map's fit control to bring the route into view. Use **My location** to move the map to the phone's position.

For a round trip, tap **Start return leg** after finishing the outbound task route. The app reverses the task geometry locally, including the connections between work sections. The return ends at the first work section. Tap **Complete work** after the last required leg. If a road match fails, the app keeps the assigned lines visible and offers a retry. Check the phone's internet connection and the MapKit key's driving route access if route requests keep failing.

Keep the Android app visible during active work to record GPS coverage. The app counts travel along assigned work lines. It counts repeated coverage on the same leg once. For a round trip, the outbound and return legs are measured separately and each contributes half of the total percentage. The app shares the phone's current position with the Yandex MapKit SDK to calculate the approach. For GPS progress, it syncs only the derived work-coverage ranges to the MapKiTYa server.

The phone also needs a connection to the MapKiTYa server to receive assignments and sync status. Keep the portal or Android app open for live updates.

For a phone connected by USB, enable and authorize USB debugging, set the debug build's `BACKEND_BASE_URL` to `http://127.0.0.1:5000/`, and run `adb reverse tcp:5000 tcp:5000` with the server running. You can also use `http://127.0.0.1:5000/worker/` in the phone's browser through the same USB connection. Use the same port in the app and the reverse command if you change `FLASK_PORT`.

## Dispatcher KML route-planning API and export

These endpoints require a dispatcher session and support the separate KML workflow. Driving routes for issued assignments are built in the Android app.

| Step | Request |
| --- | --- |
| Check the boundary and road lines | `GET /zones` and `GET /roads` |
| Create the grid | `POST /grid` with JSON `{"rows":8,"cols":8}` |
| Assign the zones | `POST /assign` with JSON `{"tractors":3}` |
| Build the routes | `POST /routes/build_all` with JSON `{"base":[54.954,37.42],"router":"osrm","return_to_base":true}` |
| Save the results | `GET /export/kml` and `GET /export/geojson` |

The server saves exports in `backend/exports/` and sessions in `backend/data/sessions/`. To load your own polygon and road lines, replace `GEO.kml` and `RoadCity.kml` in `backend/data/` and restart the server.

The sample boundary and line segments are synthetic geometry intended for import testing only. Use actual road data for route planning. If you enable an external routing service, it receives the coordinates you submit. Choose an appropriate routing instance for operational data.

## License and external services

MapKiTYa's code, documentation, and sample data are licensed under the [MIT License](../LICENSE). The bundled Gradle Wrapper uses the [Apache License 2.0](app/gradle/wrapper/LICENSE). Leaflet 1.9.4 is distributed under the [BSD 2-Clause License](backend/static/vendor/leaflet/LICENSE).

The dispatcher site and worker portal use OpenStreetMap for the basemap, and the dispatcher loads selectable road data from OpenStreetMap. Road data is available under the ODbL 1.0 license. [OpenStreetMap copyright and attribution](https://www.openstreetmap.org/copyright) · [OpenStreetMap tile usage policy](https://operations.osmfoundation.org/policies/tiles/)

Yandex MapKit and external routing services are subject to their providers' terms. [Yandex Maps terms](https://yandex.ru/legal/maps_api/ru/) · [OSRM demo server usage policy](https://github.com/Project-OSRM/osrm-backend/wiki/Api-usage-policy)
