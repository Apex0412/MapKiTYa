"""Build an executor's route from the dispatcher's assigned geometry."""

import json
from concurrent.futures import ThreadPoolExecutor, TimeoutError, wait
from time import monotonic

import requests
from shapely.geometry import Point

from routes_api import Router, RoutingError, fetch_route_segment, select_router
from utils import build_feature_collection, centroid_distance


MAX_OSRM_TRANSFERS = 32
MAX_OTHER_TRANSFERS = 4
MAX_ROUTER_BYTES = 2 * 1024 * 1024
ROUTER_DEADLINE_SECONDS = 11


class WorkerRouteError(RoutingError):
    """A required road transfer could not be calculated."""


def line_coordinates(coordinates: list) -> list:
    if not isinstance(coordinates, list) or len(coordinates) < 2:
        raise ValueError("A route line needs at least two positions.")
    for position in coordinates:
        if (
            not isinstance(position, (list, tuple))
            or len(position) not in (2, 3)
            or any(type(value) not in (int, float) for value in position)
            or not (-180 <= position[0] <= 180 and -90 <= position[1] <= 90)
        ):
            raise ValueError("Route positions must use valid longitude and latitude.")
    return coordinates


def assigned_lines(features: list[dict]):
    for source in features:
        geometry = source.get("geometry") or {}
        kind = geometry.get("type")
        positions = geometry.get("coordinates")
        if kind == "LineString":
            lines = [positions]
        elif kind == "MultiLineString":
            lines = positions
        elif kind == "Polygon":
            lines = positions[:1]
        elif kind == "MultiPolygon":
            lines = [polygon[0] for polygon in positions]
        else:
            continue

        properties = dict(source.get("properties") or {})
        if "id" in source:
            properties["source_id"] = source["id"]
        for coordinates in lines:
            yield line_coordinates(coordinates), properties


def orient_line(coordinates: list, previous: Point | None) -> list:
    if previous is None:
        return coordinates
    start = Point(coordinates[0][:2])
    end = Point(coordinates[-1][:2])
    if centroid_distance(previous, end) < centroid_distance(previous, start):
        return coordinates[::-1]
    return coordinates


def route_feature(coordinates: list, kind: str, properties: dict | None = None) -> dict:
    return {
        "type": "Feature",
        "properties": {**(properties or {}), "direction": "outbound", "kind": kind, "type": kind},
        "geometry": {"type": "LineString", "coordinates": coordinates},
    }


def osrm_leg_coordinates(leg: dict) -> list:
    coordinates = []
    for step in leg["steps"]:
        geometry = step["geometry"]
        if geometry["type"] != "LineString":
            raise ValueError("Unexpected road transfer geometry.")
        points = line_coordinates(geometry["coordinates"])
        coordinates.extend(points[1:] if coordinates and coordinates[-1] == points[0] else points)
    return line_coordinates(coordinates)


def osrm_transfers(pairs: list[tuple[Point, Point]], router: Router) -> list[list]:
    """Fetch all road transfers in one request, selecting their individual route legs."""
    if len(pairs) > MAX_OSRM_TRANSFERS:
        raise ValueError("Split this assignment into smaller groups of connected sections.")

    locations = ";".join(f"{point.x:.8f},{point.y:.8f}" for pair in pairs for point in pair)
    url = f"{router.base_url.rstrip('/')}/route/v1/driving/{locations}"
    params = {
        "steps": "true",
        "overview": "false",
        "geometries": "geojson",
        "continue_straight": "false",
        "generate_hints": "false",
    }
    deadline = monotonic() + ROUTER_DEADLINE_SECONDS
    try:
        with requests.get(url, params=params, timeout=(3, 8), stream=True) as response:
            response.raise_for_status()
            body = bytearray()
            for chunk in response.iter_content(chunk_size=64 * 1024):
                body.extend(chunk)
                if len(body) > MAX_ROUTER_BYTES or monotonic() >= deadline:
                    raise ValueError("The road router response exceeded its limit.")
        legs = json.loads(body)["routes"][0]["legs"]
        if len(legs) != len(pairs) * 2 - 1:
            raise ValueError("The road router returned an unexpected number of legs.")
        return [osrm_leg_coordinates(leg) for leg in legs[::2]]
    except (requests.RequestException, ValueError, TypeError, KeyError, IndexError) as exc:
        raise WorkerRouteError("The road router could not connect the assigned sections.") from exc


def other_transfers(pairs: list[tuple[Point, Point]], router: Router) -> list[list]:
    if len(pairs) > MAX_OTHER_TRANSFERS:
        raise ValueError("Split this assignment into smaller groups of connected sections.")

    pool = ThreadPoolExecutor(max_workers=len(pairs))
    try:
        futures = [pool.submit(fetch_route_segment, start, end, router) for start, end in pairs]
        _, pending = wait(futures, timeout=ROUTER_DEADLINE_SECONDS)
        if pending:
            raise TimeoutError
        geometries = [result.result() for result in futures]
        return [line_coordinates((geometry or {}).get("coordinates")) for geometry in geometries]
    except (TimeoutError, ValueError) as exc:
        raise WorkerRouteError("The road router could not connect the assigned sections.") from exc
    finally:
        pool.shutdown(wait=False, cancel_futures=True)


def build_worker_route(features: list[dict], round_trip: bool) -> dict:
    """Return ordered work lines, actual road transfers and an optional exact reverse."""
    outbound = []
    gaps = []
    previous = None
    for coordinates, properties in assigned_lines(features):
        coordinates = orient_line(coordinates, previous)
        start = Point(coordinates[0][:2])
        if previous is not None and not previous.equals(start):
            gaps.append((len(outbound), (previous, start)))
        outbound.append(route_feature(coordinates, "work", properties))
        previous = Point(coordinates[-1][:2])

    if not outbound:
        raise ValueError("This assignment has no lines or area boundaries to follow.")

    if gaps:
        router = select_router(None)
        pairs = [pair for _, pair in gaps]
        transfers = osrm_transfers(pairs, router) if router.name == "osrm" else other_transfers(pairs, router)
        for (index, _), coordinates in reversed(list(zip(gaps, transfers))):
            outbound.insert(index, route_feature(coordinates, "transfer"))

    if not round_trip:
        return build_feature_collection(outbound)

    reverse = [
        {
            **feature,
            "properties": {**feature["properties"], "direction": "return"},
            "geometry": {**feature["geometry"], "coordinates": feature["geometry"]["coordinates"][::-1]},
        }
        for feature in reversed(outbound)
    ]
    return build_feature_collection(outbound + reverse)
