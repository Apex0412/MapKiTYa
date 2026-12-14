# MapKiTYa

MapKiTYa lets municipal fleet dispatchers select or draw road sections on a full-screen map, estimate work and travel time, and issue assignments individually or through automatic distribution. The assignment carries the work lines, instructions, and round-trip setting. Dispatchers manage worker accounts on the website or in RoadMap's separate dispatcher view.

RoadMap, the Android worker app, uses Yandex MapKit on the assignment map and offers OpenStreetMap turn-by-turn navigation for active jobs. The navigator previews the road entrance, follows the driving heading, checks connections between legs, and estimates remaining travel time leg by leg. RoadMap reports GPS coverage of the assigned work separately from navigation progress. Dispatchers can review coverage by worker, and workers can also view assignments and update their status in the mobile web portal.

The Flask API also supports importing work boundaries and roads from KML, dividing a service area into zones, planning vehicle routes, and exporting results in KML or GeoJSON.

[Setup and user guide](municipal-routing/README.md) · [MIT license](LICENSE)
