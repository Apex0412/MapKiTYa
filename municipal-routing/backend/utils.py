"""Utility helpers for logging, responses, and geospatial calculations."""
from __future__ import annotations

import json
import logging
import math
import os
from datetime import datetime
from pathlib import Path
from typing import Any, Dict, Iterable, List, Tuple

from shapely.geometry import LineString, Point
from shapely.ops import nearest_points
from pyproj import Geod


LOG_FORMAT = "[%(asctime)s] %(levelname)s: %(message)s"
logging.basicConfig(level=logging.INFO, format=LOG_FORMAT, datefmt="%H:%M:%S")
logger = logging.getLogger("municipal-routing")

GEOD = Geod(ellps="WGS84")

BASE_DIR = Path(__file__).resolve().parent
DATA_DIR = BASE_DIR / "data"
SESSIONS_DIR = DATA_DIR / "sessions"
EXPORTS_DIR = BASE_DIR / "exports"


class JSONEncoder(json.JSONEncoder):
    """Custom JSON encoder able to serialize shapely and datetime objects."""

    def default(self, obj: Any) -> Any:  # noqa: D401
        if isinstance(obj, datetime):
            return obj.isoformat()
        if hasattr(obj, "__geo_interface__"):
            return obj.__geo_interface__
        return super().default(obj)


def ensure_directories() -> None:
    """Ensure that data directories exist."""

    for directory in (DATA_DIR, SESSIONS_DIR, EXPORTS_DIR):
        directory.mkdir(parents=True, exist_ok=True)


def error_response(message: str, status: int = 400) -> Tuple[Dict[str, Any], int]:
    """Return a JSON error response tuple."""

    logger.warning("Error response: %s (status %s)", message, status)
    return {"ok": False, "error": message}, status


def success_response(payload: Dict[str, Any], status: int = 200) -> Tuple[Dict[str, Any], int]:
    """Return a JSON success response tuple."""

    response = {"ok": True}
    response.update(payload)
    return response, status


def read_json_file(path: Path) -> Dict[str, Any]:
    """Load JSON data from a file."""

    with path.open("r", encoding="utf-8") as handle:
        return json.load(handle)


def write_json_file(path: Path, data: Dict[str, Any]) -> None:
    """Write JSON data to a file."""

    with path.open("w", encoding="utf-8") as handle:
        json.dump(data, handle, indent=2, ensure_ascii=False, cls=JSONEncoder)


def haversine_length(line: LineString) -> float:
    """Calculate geodesic length of a line string in meters."""

    length = 0.0
    coords = [coordinate[:2] for coordinate in line.coords]
    if len(coords) < 2:
        return 0.0
    for (lon1, lat1), (lon2, lat2) in zip(coords[:-1], coords[1:]):
        segment_length = GEOD.line_length([lon1, lon2], [lat1, lat2])
        length += segment_length
    return length


def centroid_distance(p1: Point, p2: Point) -> float:
    """Return geodesic distance between two points in meters."""

    _, _, distance = GEOD.inv(p1.x, p1.y, p2.x, p2.y)
    return distance


def nearest_neighbor_order(lines: List[LineString], start_point: Point) -> List[int]:
    """Return indices representing an approximate nearest neighbor traversal order."""

    if not lines:
        return []
    remaining = set(range(len(lines)))
    current_point = start_point
    order: List[int] = []
    while remaining:
        best_index = min(
            remaining,
            key=lambda idx: centroid_distance(current_point, lines[idx].centroid),
        )
        order.append(best_index)
        current_point = lines[best_index].centroid
        remaining.remove(best_index)
    return order


def line_to_feature(idx: int, line: LineString, properties: Dict[str, Any]) -> Dict[str, Any]:
    """Convert a line into a GeoJSON feature with properties."""

    feature = {
        "type": "Feature",
        "id": properties.get("id", idx),
        "geometry": {
            "type": "LineString",
            "coordinates": list(map(list, line.coords)),
        },
        "properties": properties,
    }
    return feature


def build_feature_collection(features: Iterable[Dict[str, Any]]) -> Dict[str, Any]:
    """Wrap features into a GeoJSON FeatureCollection."""

    return {"type": "FeatureCollection", "features": list(features)}


def make_router_headers(router: str, api_keys: Dict[str, str]) -> Dict[str, str]:
    """Return HTTP headers for the selected router."""

    if router == "ors" and api_keys.get("ors"):
        return {"Authorization": api_keys["ors"]}
    if router == "graphhopper" and api_keys.get("graphhopper"):
        return {}
    return {}


def find_nearest_point(line: LineString, point: Point) -> Point:
    """Return the nearest point on a line for a given point."""

    nearest = nearest_points(line, point)[0]
    return nearest


def format_distance_km(distance_m: float) -> float:
    """Convert meters to kilometers with one decimal precision."""

    return round(distance_m / 1000.0, 2)


def validate_file_size(path: Path, max_size_mb: int) -> None:
    """Validate that the file size does not exceed the configured limit."""

    size_mb = path.stat().st_size / (1024 * 1024)
    if size_mb > max_size_mb:
        raise ValueError(
            f"Размер файла {path.name} составляет {size_mb:.1f} МБ и превышает лимит {max_size_mb} МБ."
        )
