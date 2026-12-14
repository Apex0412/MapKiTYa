# MapKiTYa

MapKiTYa lets municipal fleet dispatchers select or draw road sections on a full-screen map, estimate work and travel time, and issue assignments individually or through automatic distribution. The assignment carries the work lines, instructions, and round-trip setting. Dispatchers manage worker accounts on the website or in RoadMap's separate dispatcher view.

After the worker starts the assignment, RoadMap, the Android worker app, uses Yandex MapKit to route through the assigned sections and connect them by road. RoadMap also builds a separate approach from the phone's current location to the first section. For a round trip, the worker follows the task route in reverse and returns to the first work section. The app measures GPS coverage along the assigned work lines. Dispatchers can review coverage by executor, and workers can view assignments and update their status in the mobile web portal.

The Flask API also supports importing work boundaries and roads from KML, dividing a service area into zones, planning vehicle routes, and exporting results in KML or GeoJSON.

[Setup and user guide](municipal-routing/README.md) · [MIT license](LICENSE)
