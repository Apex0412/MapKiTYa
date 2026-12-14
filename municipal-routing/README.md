# MapKiTYa

MapKiTYa is a local dispatch system for planning routes for municipal service vehicles. It includes a Flask server, an Android client, and sample KML files.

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

The server listens on `127.0.0.1:5000` by default. Open the [API health check](http://127.0.0.1:5000/health), [sample zone](http://127.0.0.1:5000/zones), and [KML road lines](http://127.0.0.1:5000/roads). To configure the routing service, copy `.env.example` to `.env` and update the relevant settings.

The server is intended for local use. It stores calculations in shared process memory and has no per-user access controls. To test over a trusted local network, use the computer's LAN address in `FLASK_HOST` and the client settings.

## Android client

1. Open the `app` directory in Android Studio with JDK 17 and Android SDK 34.
2. Set `YANDEX_MAPKIT_KEY` in the local `app/local.properties` file or as a Gradle property. Use a key from the Yandex MapKit developer dashboard. The build embeds the key in the Android app.
3. Keep the default address `http://10.0.2.2:5000/` for the emulator. To use another address, set `BACKEND_BASE_URL` in the same place. Use HTTPS for `release` builds.
4. Run the debug build from Android Studio. Load the data, create the grid, assign the zones, enter the base coordinates in latitude–longitude order, and build the routes.

For a phone connected by USB, enable and authorize USB debugging, set the debug build's `BACKEND_BASE_URL` to `http://127.0.0.1:5000/`, and run `adb reverse tcp:5000 tcp:5000` with the server running. Use the same port in the app and in the reverse command if you change `FLASK_PORT`.

## Route planning and export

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

MapKiTYa's code, documentation, and sample data are licensed under the [MIT License](../LICENSE). The bundled Gradle Wrapper is distributed under the [Apache License 2.0](app/gradle/wrapper/LICENSE).

Yandex MapKit, maps, and routing services are subject to their providers' terms. See the [Yandex Maps terms](https://yandex.ru/legal/maps_api/ru/), the [OSRM demo server usage policy](https://github.com/Project-OSRM/osrm-backend/wiki/Api-usage-policy), and the [OpenStreetMap attribution requirements](https://www.openstreetmap.org/copyright).
