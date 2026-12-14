# MapKiTYa

MapKiTYa lets municipal fleet dispatchers select or draw road sections on a full-screen map, estimate work and travel time, and issue assignments individually or through automatic distribution. The assignment carries the work lines, instructions, and round-trip setting.

After the worker starts the assignment, the Android app builds the driving route using Yandex MapKit. A round trip follows the same route geometry in reverse. The app uses precise GPS to measure coverage along assigned work lines. Dispatchers can review that progress by executor, and workers can view assignments and update their status in the mobile web portal.

The Flask API also supports importing work boundaries and roads from KML, dividing a service area into zones, planning vehicle routes, and exporting results in KML or GeoJSON.

[Setup and user guide](municipal-routing/README.md) · [MIT license](LICENSE)
