"""Routing and assignment utilities."""
from __future__ import annotations

import random
from dataclasses import dataclass
from typing import Dict, List, Optional, Tuple

import requests
from shapely.geometry import LineString, Point
from shapely.ops import unary_union

from config import CONFIG
from grid_builder import GridCell
from utils import (
    build_feature_collection,
    centroid_distance,
    format_distance_km,
    haversine_length,
    logger,
    nearest_neighbor_order,
)


@dataclass
class RoadSegment:
    """Container for a road line segment."""

    id: str
    geometry: LineString
    length_m: float


COLOR_PALETTE = [
    "#1E88E5",
    "#E53935",
    "#8E24AA",
    "#43A047",
    "#FB8C00",
    "#00ACC1",
    "#FDD835",
    "#6D4C41",
    "#3949AB",
    "#C0CA33",
    "#5E35B1",
    "#00897B",
]


@dataclass
class AssignmentResult:
    """Result of assigning grid cells to tractors."""

    zones: List[Dict[str, int]]
    colors: Dict[int, str]


def compact_assignment(cells: List[GridCell], tractors: int) -> AssignmentResult:
    """Assign cells sequentially to keep compact clusters."""

    sorted_cells = sorted(cells, key=lambda c: (c.row, c.col))
    zones: List[Dict[str, int]] = []
    colors = {idx + 1: COLOR_PALETTE[idx % len(COLOR_PALETTE)] for idx in range(tractors)}
    for index, cell in enumerate(sorted_cells):
        tractor_id = (index % tractors) + 1
        zones.append({"zoneId": cell.id, "tractorId": tractor_id})
    return AssignmentResult(zones=zones, colors=colors)


def random_assignment(cells: List[GridCell], tractors: int) -> AssignmentResult:
    """Assign cells randomly."""

    shuffled_cells = cells[:]
    random.shuffle(shuffled_cells)
    zones: List[Dict[str, int]] = []
    colors = {idx + 1: COLOR_PALETTE[idx % len(COLOR_PALETTE)] for idx in range(tractors)}
    for index, cell in enumerate(shuffled_cells):
        tractor_id = (index % tractors) + 1
        zones.append({"zoneId": cell.id, "tractorId": tractor_id})
    return AssignmentResult(zones=zones, colors=colors)


def assign_cells(cells: List[GridCell], tractors: int, strategy: str) -> AssignmentResult:
    """Dispatch assignment strategy."""

    logger.info("Назначаем %s клеток на %s тракторов (стратегия %s)", len(cells), tractors, strategy)
    if tractors <= 0:
        raise ValueError("Количество тракторов должно быть больше нуля")
    if not cells:
        raise ValueError("Сетка пустая. Сформируйте сетку перед назначением.")
    if strategy == "random":
        return random_assignment(cells, tractors)
    return compact_assignment(cells, tractors)


@dataclass
class RouteSegment:
    """Represents a segment in a tractor route."""

    line_id: str
    geometry: LineString
    length_m: float


@dataclass
class TractorRoute:
    """Represents a built route for a tractor."""

    tractor_id: int
    color: str
    distance_km: float
    lines: List[RouteSegment]
    route_geojson: Dict


@dataclass(frozen=True)
class Router:
    name: str
    base_url: str
    api_key: Optional[str] = None


class RoutingError(ValueError):
    """A required transfer could not be routed."""


def select_router(router: Optional[str]) -> Router:
    """Return the selected provider and its configured endpoint."""

    router = (router or CONFIG.default_router).lower()
    if router == "ors":
        return Router(router, CONFIG.ors_base_url, CONFIG.ors_api_key)
    if router == "graphhopper":
        return Router(router, CONFIG.graphhopper_base_url, CONFIG.graphhopper_api_key)
    return Router("osrm", CONFIG.osrm_base_url)


def fetch_route_segment(
    start: Point,
    end: Point,
    router: Router,
) -> Optional[Dict]:
    """Call an external routing service and return a GeoJSON line."""

    base_url = router.base_url.rstrip("/")
    headers = {}
    if router.name == "ors":
        request_url = f"{base_url}/v2/directions/driving-car"
        params = {
            "start": f"{start.x},{start.y}",
            "end": f"{end.x},{end.y}",
        }
        if router.api_key:
            headers["Authorization"] = router.api_key
        routes_key, geometry_key = "features", "geometry"
    elif router.name == "graphhopper":
        request_url = f"{base_url}/route"
        params = {
            "point": [f"{start.y},{start.x}", f"{end.y},{end.x}"],
            "profile": "car",
            "points_encoded": "false",
        }
        if router.api_key:
            params["key"] = router.api_key
        routes_key, geometry_key = "paths", "points"
    else:
        request_url = f"{base_url}/route/v1/driving/{start.x},{start.y};{end.x},{end.y}"
        params = {"overview": "full", "geometries": "geojson"}
        routes_key, geometry_key = "routes", "geometry"
    try:
        response = requests.get(request_url, params=params, headers=headers, timeout=10)
        response.raise_for_status()
        routes = response.json().get(routes_key) or []
        geometry = routes[0].get(geometry_key) if routes else None
        if geometry and geometry.get("type") == "LineString" and len(geometry.get("coordinates", [])) >= 2:
            return geometry
    except (requests.RequestException, ValueError, AttributeError, TypeError) as exc:
        logger.warning("Роутер %s не вернул маршрут: %s", router.name, type(exc).__name__)
    return None


def build_preview_route(
    segments: List[RouteSegment],
    base_point: Point,
    router: Router,
    return_to_base: bool,
) -> Tuple[Dict, float]:
    """Build a preview route as a GeoJSON FeatureCollection."""

    ordered_indices = nearest_neighbor_order([seg.geometry for seg in segments], base_point)
    ordered_lines = [segments[idx] for idx in ordered_indices]
    features = []
    current_point = base_point
    total_distance = 0.0

    def append_movement(start: Point, end: Point, properties: Dict) -> float:
        if start.equals(end):
            return 0.0
        geometry = fetch_route_segment(start, end, router)
        if geometry is None:
            raise RoutingError(f"Роутер {router.name} не построил переезд между участками.")
        features.append({"type": "Feature", "properties": properties, "geometry": geometry})
        return haversine_length(LineString(geometry["coordinates"]))

    for segment in ordered_lines:
        coordinates = list(segment.geometry.coords)
        start, end = Point(coordinates[0]), Point(coordinates[-1])
        if centroid_distance(current_point, end) < centroid_distance(current_point, start):
            coordinates.reverse()
            start, end = end, start
        total_distance += append_movement(
            current_point, start, {"type": "transfer", "lineId": segment.line_id}
        )
        features.append(
            {
                "type": "Feature",
                "properties": {
                    "type": "work",
                    "lineId": segment.line_id,
                    "length_km": format_distance_km(segment.length_m),
                },
                "geometry": {
                    "type": "LineString",
                    "coordinates": coordinates,
                },
            }
        )
        current_point = end
        total_distance += segment.length_m
    if return_to_base:
        total_distance += append_movement(current_point, base_point, {"type": "return"})
    return build_feature_collection(features), format_distance_km(total_distance)


def segments_for_zones(
    segments: List[RoadSegment],
    zones: List[GridCell],
) -> List[RouteSegment]:
    """Filter segments that fall within the provided zones."""

    zone_union = unary_union([zone.polygon for zone in zones])
    filtered = []
    for segment in segments:
        if zone_union.contains(segment.geometry.centroid):
            filtered.append(
                RouteSegment(
                    line_id=segment.id,
                    geometry=segment.geometry,
                    length_m=segment.length_m,
                )
            )
    logger.info("В зоне найдено %s дорожных линий", len(filtered))
    return filtered


def build_routes_for_assignments(
    segments: List[RoadSegment],
    grid_cells: List[GridCell],
    assignments: List[Dict[str, int]],
    colors: Dict[int, str],
    base_point: Point,
    router: Router,
    return_to_base: bool,
) -> List[TractorRoute]:
    """Construct routes for all tractors based on assignments."""

    cell_map = {cell.id: cell for cell in grid_cells}
    grouped: Dict[int, List[GridCell]] = {}
    for assignment in assignments:
        zone_id = assignment["zoneId"]
        tractor_id = assignment["tractorId"]
        grouped.setdefault(tractor_id, []).append(cell_map[zone_id])
    routes: List[TractorRoute] = []
    for tractor_id, zones in grouped.items():
        logger.info("Строим маршрут для трактора %s", tractor_id)
        segments_subset = segments_for_zones(segments, zones)
        if not segments_subset:
            logger.warning("Для трактора %s не найдено дорожных линий", tractor_id)
            continue
        geojson, distance_km = build_preview_route(
            segments_subset,
            base_point,
            router,
            return_to_base,
        )
        route = TractorRoute(
            tractor_id=tractor_id,
            color=colors.get(tractor_id, COLOR_PALETTE[tractor_id % len(COLOR_PALETTE)]),
            distance_km=distance_km,
            lines=segments_subset,
            route_geojson=geojson,
        )
        routes.append(route)
    return routes
