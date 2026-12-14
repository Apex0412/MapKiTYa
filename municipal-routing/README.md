# MapKiTYa

MapKiTYa is a local dispatch system for municipal field work. It includes the MapKiTYa dispatcher website, a mobile worker portal, the RoadMap Android worker app, and a Flask API with sample KML files.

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

Set `MAPKITYA_DISPATCH_PASSWORD` in `.env` or in the server environment. When no password is configured, the first startup generates one in `backend/data/dispatch/dispatcher-password.txt`. Read the file on the server computer. The default dispatcher username is `dispatcher`. Set `MAPKITYA_DISPATCH_USERNAME` to choose a different username. For an HTTPS deployment, set `MAPKITYA_DISPATCH_SECURE_COOKIE=1`.

By default, `backend/data/dispatch/` holds the generated password file, `dispatch.sqlite3`, and the session secret. Keep the directory private and include it in backups. Use `MAPKITYA_DISPATCH_STATE_DIR` to move the state directory or `MAPKITYA_DISPATCH_DB` to set a custom database path.

To test from another device on a trusted local network, bind `FLASK_HOST` to the computer's LAN address and use that address in the phone's browser or in RoadMap. The route-planning API uses shared process memory and is intended for a trusted local environment.

## Dispatcher website

1. Open the [dispatcher workspace](http://127.0.0.1:5000/dispatch/) and sign in with the dispatcher username and password. The map fills the workspace, with task controls in the side panel. On a narrow screen, open the assignment panel using the button at the bottom of the map.
2. Add a worker with a display name and a unique username. Set a password or leave it blank to generate a temporary password, which is shown once. Share the credentials privately. The worker can use the same account in the mobile browser and RoadMap.
3. Find the area of work on the map. Zoom to a neighborhood and load roads for the visible area. Select road segments, draw work lines, or combine the two methods. Use the time estimate to review work, travel between sections, and the total.
4. Enter a title and field instructions. Turn on **Round trip** when the worker should retrace the outbound route, then choose the worker and issue the assignment. The worker receives the work lines, the round-trip setting, and the task details.

Search for a street by name after loading roads. Choosing a result zooms to the matching sections and briefly highlights them. The selection stays unchanged. On desktop, collapse the assignment panel with its chevron to free up the map while keeping the draft.

Use **Enter** or **Space** on a focused road to toggle its selection. In drawing mode, focus the map and press **Enter** to add a point at the center, **Shift+Enter** to finish, **Backspace** or **Delete** to undo the last point, or **Esc** to cancel.

Open **Workers** from the dispatcher header to add workers, edit their accounts, reset passwords, or remove access. To manage accounts on Android, choose **Dispatcher** on the RoadMap sign-in screen and use the same dispatcher credentials. Resetting a worker's password ends their existing sessions and preserves their task history. Removal also preserves completed work. If the worker still has open tasks, choose an active replacement to reissue those tasks in the same operation.

Usernames are case-insensitive. Use 3–64 characters from ASCII letters, digits, periods, underscores, and hyphens, starting with a letter or digit. Passwords are 8–128 characters.

For automatic distribution, select the workers and review the proposed groups before issuing the tasks together. The planner keeps nearby work together where practical and balances the groups by work length. Use the dispatcher workspace to review assigned sections and track task status.

The estimate starts at the first work line and follows the selection order. OSRM estimates travel between sections and supplies driving times where its route closely follows a work line. Other work lines use the configured working speed (`MAPKITYA_WORK_SPEED_KMH`, 8 km/h by default). A round trip counts both traversals. Set `OSRM_BASE_URL` to choose the OSRM provider. If a required connection is unavailable, retry when the provider can reach it.

Open **Analytics** to review assigned, in-progress, and completed task counts by executor, along with the GPS work coverage for each task. When several executors are listed, use the search box to filter by name. Completion status and measured coverage can differ. For example, a completed task can show less than 100% coverage.

Road selection loads OpenStreetMap data for the visible area, up to 3 km per side. Zoom in if the area is too large or the result is cut off. Drawing remains available if the road-data service is busy. Set `DISPATCH_OVERPASS_URL` to use a different Overpass endpoint. Set `DISPATCH_ROADS_SNAPSHOT` to a local OpenStreetMap GeoJSON file containing a `FeatureCollection`, its WGS84 `bbox`, and `LineString` road features. The site labels sections loaded from this snapshot.

## Mobile worker portal

Open the [worker portal](http://127.0.0.1:5000/worker/) using the server address that the phone can reach. Sign in with your username and password. Choose **Sign in with a code** for an existing account that still uses an access code.

Open **Profile** to edit your display name or credentials. Changing your username or password requires your current password. Workers who still sign in with a code can enter their current code, choose a username, and set a password in the profile. Setting a password replaces code sign-in. When you change your own password, the current session stays active and other sessions using the old credentials end.

Open an assignment to see the instructions, work lines, and current status. The portal lets workers start work, mark the return leg on a round trip, and complete the assignment. Keep the portal open for live updates. Use RoadMap on Android to build and follow the driving route.

## RoadMap for Android

1. Open the `app` directory in Android Studio with JDK 17 and Android SDK 35.
2. Set `YANDEX_MAPKIT_KEY` in the local `app/local.properties` file or as a Gradle property. Use a valid Yandex MapKit key with driving route access enabled. The build embeds the key in RoadMap.
3. Keep the default address `http://10.0.2.2:5000/` for the emulator. To use another address, set `BACKEND_BASE_URL` in the same place. Use HTTPS for `release` builds.
4. Run the debug build from Android Studio. Choose **Worker** and sign in with your username and password or use **Sign in with a code** for an existing code-based account. Open an assignment and allow precise location access while using the app to build the approach and measure work coverage. Use **Profile** to edit your display name or credentials.

Tap **Start work** to build the outbound driving route in the app with Yandex MapKit. MapKit routes through points along the assigned work lines and builds road connections between sections. When a fresh, precise location fix is available, a separate approach leads from that position to the first work section. Use the map's fit control to bring the route into view. Use **My location** to move the map to the phone's position.

Swipe down on the gray handle at the top of the assignment sheet to collapse it and make more room for the map. Swipe up on the same handle to reopen the sheet.

For a round trip, tap **Start return leg** after finishing the outbound task route. The app reverses the task geometry locally, including the connections between work sections. The return ends at the first work section. Tap **Complete work** after the last required leg. If a road match fails, the app keeps the assigned lines visible and offers a retry. Check the phone's internet connection and the MapKit key's driving route access if route requests keep failing.

### OpenStreetMap navigation in RoadMap

Set `OSM_ROUTER_URL` in `app/local.properties` or as a Gradle property to the address of an OSRM driving service on a road graph covering your work area. The endpoint must be reachable from the phone. A release build uses HTTPS. The Android debug build also works with a router on a trusted local network or behind `adb reverse`.

Open an active assignment and tap **Navigation** in the assignment sheet. The screen shows the next turn, the street name when available, current speed, remaining travel time and distance, and an estimated arrival for a complete route. **Follow** turns the map with the driving heading when available. **Overview** shows the route north-up. Spoken prompts use Android's installed Russian text-to-speech engine.

A gray arrow marks a proposed start while GPS accuracy is low, or the last known position if a live fix expires. The preview can use an approximate position for the approach. Live guidance starts with a fresh fix accurate to 30 meters or better. When the approach starts on a road away from the worker, the app previews the road entrance and displays the distance to it. The preview leaves route progress unchanged and pauses spoken prompts until the phone's position matches the route.

RoadMap checks that driving legs join continuously. Guidance stops at the first unverified leg or connection, and the assigned work lines stay visible. The remaining-time estimate uses the travel time for each leg, including the unfinished portion of the current leg, up to the first gap. A sustained departure from the route triggers a new connection to the current work leg and preserves the order of the remaining work. On round trips, the router verifies that the work geometry and transfers can be driven in reverse. The navigator credits [OpenStreetMap contributors](https://www.openstreetmap.org/copyright).

The GPS work percentage measures travel along assigned work lines separately from navigation progress. Approaches and transfers are outside the measured work. Repeated coverage counts once per leg. On round trips, the outbound and return legs each contribute half of the total percentage. RoadMap sends only derived coverage ranges to the MapKiTYa server. The Yandex route preview and the OpenStreetMap navigator each send location coordinates to their respective routing services when requesting an approach.

Keep RoadMap open with precise location enabled during active work. The app can reuse a verified work route. New approaches and reroutes require a reachable router, and loading new map tiles requires access to the tile service. Assignment updates and coverage synchronization require a reachable MapKiTYa server.

For a phone connected by USB, enable and authorize USB debugging, set the debug build's `BACKEND_BASE_URL` to `http://127.0.0.1:5000/`, and run `adb reverse tcp:5000 tcp:5000` with the server running. You can also use `http://127.0.0.1:5000/worker/` in the phone's browser through the same USB connection. Use the same port in the app and the reverse command if you change `FLASK_PORT`.

## Dispatcher KML route-planning API and export

These endpoints require a dispatcher session and support the separate KML workflow. RoadMap builds the driving routes for issued assignments.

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
