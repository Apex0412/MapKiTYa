"""Export helpers for routes."""
from __future__ import annotations

import json
from pathlib import Path
from typing import Dict, List

import simplekml
from routes_api import TractorRoute
from utils import EXPORTS_DIR, logger


def _hex_to_kml(color: str) -> str:
    """Convert a #RRGGBB color to simplekml format."""

    color = color.lstrip("#")
    r = int(color[0:2], 16)
    g = int(color[2:4], 16)
    b = int(color[4:6], 16)
    return simplekml.Color.rgb(r, g, b, 255)


def export_routes_to_geojson(routes: List[TractorRoute]) -> Dict:
    """Combine routes into a single GeoJSON FeatureCollection."""

    features = [
        {
            **feature,
            "properties": {
                **feature["properties"],
                "tractorId": route.tractor_id,
                "color": route.color,
                "distance_km": route.distance_km,
            },
        }
        for route in routes
        for feature in route.route_geojson["features"]
    ]
    return {"type": "FeatureCollection", "features": features}


def save_geojson(routes: List[TractorRoute], filename: str = "routes.geojson") -> Path:
    """Serialize routes to GeoJSON file."""

    EXPORTS_DIR.mkdir(parents=True, exist_ok=True)
    path = EXPORTS_DIR / filename
    with path.open("w", encoding="utf-8") as handle:
        json.dump(export_routes_to_geojson(routes), handle, ensure_ascii=False)
    logger.info("GeoJSON сохранён: %s", path)
    return path


def save_kml(routes: List[TractorRoute], filename: str = "routes.kml") -> Path:
    """Serialize routes to a KML file."""

    EXPORTS_DIR.mkdir(parents=True, exist_ok=True)
    path = EXPORTS_DIR / filename
    kml = simplekml.Kml()
    for route in routes:
        folder = kml.newfolder(name=f"Трактор {route.tractor_id}")
        for feature in route.route_geojson["features"]:
            properties = feature["properties"]
            kind = properties["type"]
            label = {
                "work": "Рабочий участок",
                "transfer": "Переезд",
                "return": "Возврат на базу",
            }[kind]
            if "lineId" in properties:
                label = f"{label} {properties['lineId']}"
            placemark = folder.newlinestring(name=label)
            placemark.coords = feature["geometry"]["coordinates"]
            placemark.style.linestyle.color = _hex_to_kml(route.color if kind == "work" else "#808080")
            placemark.style.linestyle.width = 4 if kind == "work" else 2
    kml.save(path)
    logger.info("KML сохранён: %s", path)
    return path


def export_static_map_url(center: Dict[str, float], bbox: List[float], zoom: int = 13) -> str:
    """Construct a Yandex Static Map URL for the given bounding box."""

    params = {
        "l": "map",
        "lang": "ru_RU",
        "z": zoom,
        "bbox": ",".join(map(str, bbox)),
        "size": "650,450",
        "pt": f"{center['lon']},{center['lat']},pm2rdm",
    }
    query = "&".join(f"{key}={value}" for key, value in params.items())
    return f"https://static-maps.yandex.ru/1.x/?{query}"
