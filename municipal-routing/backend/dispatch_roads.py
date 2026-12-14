"""Load selectable OpenStreetMap road sections for the dispatcher map."""

from __future__ import annotations

import json
import math
import os
from collections import OrderedDict
from pathlib import Path
from threading import Lock
from time import monotonic

import requests
from flask import request
from shapely.geometry import LineString, box

from utils import GEOD, error_response, logger, success_response


DEFAULT_OVERPASS_URL = "https://overpass.private.coffee/api/interpreter"
ATTRIBUTION = "© OpenStreetMap contributors"
ATTRIBUTION_URL = "https://www.openstreetmap.org/copyright"
USER_AGENT = "MapKiTYa (+https://github.com/Apex0412/MapKiTYa)"
ROAD_TYPES = (
    "motorway", "trunk", "primary", "secondary", "tertiary", "motorway_link", "trunk_link",
    "primary_link", "secondary_link", "tertiary_link", "residential", "living_street",
    "unclassified", "service", "track", "road",
)
MAX_BBOX_METERS = 3_000
MAX_WAYS = 250
MAX_FEATURES = 500
MAX_RESPONSE_BYTES = 2 * 1024 * 1024
TARGET_SECTION_METERS = 160
MAX_SECTION_POINTS = 32
CACHE_ENTRIES = 24
CACHE_SECONDS = 300
RETRY_DELAY_SECONDS = 5
REQUEST_SECONDS = 16


class RoadsUnavailable(Exception):
    """The current road catalogue request could not be completed."""


def _validated_bounds(args):
    try:
        bounds = tuple(float(args[key]) for key in ("west", "south", "east", "north"))
    except (KeyError, TypeError, ValueError, OverflowError) as exc:
        raise ValueError("Supply numeric west, south, east, and north bounds.") from exc
    west, south, east, north = bounds
    if not all(map(math.isfinite, bounds)) or not (
        -180 <= west < east <= 180 and -90 <= south < north <= 90
    ):
        raise ValueError("Supply an ordered, non-empty WGS84 bounding box.")

    widest_lat = 0 if south <= 0 <= north else min((south, north), key=abs)
    width = GEOD.inv(west, widest_lat, east, widest_lat)[2]
    height = GEOD.inv(west, south, west, north)[2]
    if east - west > 0.15 or max(width, height) > MAX_BBOX_METERS:
        raise ValueError("Zoom in before loading OpenStreetMap roads (up to 3 km per side).")
    rounded = tuple(round(value, 6) for value in bounds)
    if rounded[0] == rounded[2] or rounded[1] == rounded[3]:
        raise ValueError("The bounding box is too small to query OpenStreetMap.")
    return rounded


def _overpass_elements(endpoint, bounds):
    west, south, east, north = bounds
    area = f"{south:.6f},{west:.6f},{north:.6f},{east:.6f}"
    road_filter = "|".join(ROAD_TYPES)
    query = (
        '[out:json][timeout:8][maxsize:16777216];'
        f'way["highway"~"^({road_filter})$"]({area});out body geom {MAX_WAYS + 1};'
    )
    deadline = monotonic() + REQUEST_SECONDS
    try:
        with requests.post(
            endpoint,
            data=query,
            headers={
                "User-Agent": USER_AGENT,
                "Accept": "application/json",
                "Content-Type": "text/plain",
            },
            timeout=(4, 12),
            stream=True,
            allow_redirects=False,
        ) as response:
            if response.status_code != 200:
                logger.warning("OpenStreetMap road query returned HTTP %s", response.status_code)
                raise RoadsUnavailable("OpenStreetMap roads are temporarily unavailable.")
            body = bytearray()
            for chunk in response.iter_content(chunk_size=32 * 1024):
                if monotonic() > deadline:
                    raise RoadsUnavailable("The OpenStreetMap road query timed out.")
                if len(body) + len(chunk) > MAX_RESPONSE_BYTES:
                    raise RoadsUnavailable("The road response was too large. Zoom in and try again.")
                body.extend(chunk)
        result = json.loads(body)
    except (requests.RequestException, ValueError) as exc:
        raise RoadsUnavailable("OpenStreetMap roads are temporarily unavailable.") from exc

    if not isinstance(result, dict) or result.get("remark") or not isinstance(result.get("elements"), list):
        raise RoadsUnavailable("The OpenStreetMap road query did not complete successfully.")
    return result["elements"]


def _way_coordinates(way):
    nodes = way.get("nodes")
    geometry = way.get("geometry")
    if not isinstance(nodes, list) or not isinstance(geometry, list) or len(nodes) != len(geometry):
        return []

    coordinates = []
    for node, point in zip(nodes, geometry):
        if type(node) is not int or not isinstance(point, dict):
            return []
        lon, lat = point.get("lon"), point.get("lat")
        if type(lon) not in (int, float) or type(lat) not in (int, float) or not (
            -180 <= lon <= 180 and -90 <= lat <= 90
        ):
            return []
        if not coordinates or (lon, lat) != coordinates[-1][1]:
            coordinates.append((node, (lon, lat)))
    return coordinates


def _way_sections(coordinates):
    # Full OSM ways make the section boundaries independent of the map viewport.
    start, length = 0, 0.0
    for end in range(1, len(coordinates)):
        previous, current = coordinates[end - 1][1], coordinates[end][1]
        if abs(current[0] - previous[0]) > 180:
            if end > start + 1:
                yield coordinates[start:end]
            start, length = end, 0.0
            continue
        edge_length = GEOD.inv(*previous, *current)[2]
        if end > start + 1 and (
            length + edge_length > TARGET_SECTION_METERS or end - start >= MAX_SECTION_POINTS
        ):
            yield coordinates[start:end]
            start, length = end - 1, 0.0
        length += edge_length
    if len(coordinates) > start + 1:
        yield coordinates[start:]


def _road_features(elements, bounds):
    viewport = box(*bounds)
    features = []
    seen = set()
    for way in elements[:MAX_WAYS]:
        if not isinstance(way, dict) or way.get("type") != "way" or type(way.get("id")) is not int:
            continue
        way_id = way["id"]
        tags = way.get("tags")
        if not isinstance(tags, dict) or tags.get("highway") not in ROAD_TYPES:
            continue
        label = next(
            (
                value.strip()[:160]
                for value in (tags.get("name"), tags.get("ref"))
                if isinstance(value, str) and value.strip()
            ),
            f"OSM road {way_id}",
        )
        for section in _way_sections(_way_coordinates(way)):
            feature_id = f"osm-way-{way_id}:{section[0][0]}:{section[-1][0]}"
            coordinates = [point for _, point in section]
            if feature_id in seen or not LineString(coordinates).intersects(viewport):
                continue
            if len(features) == MAX_FEATURES:
                return features, True
            seen.add(feature_id)
            features.append({
                "type": "Feature",
                "id": feature_id,
                "properties": {
                    "id": feature_id,
                    "name": label,
                    "source": "openstreetmap",
                    "osm_way_id": way_id,
                    "highway": tags["highway"],
                },
                "geometry": {"type": "LineString", "coordinates": coordinates},
            })
    return features, len(elements) > MAX_WAYS


def _read_snapshot(filename):
    if not filename:
        return None
    try:
        with Path(filename).open("rb") as handle:
            binary = handle.read(MAX_RESPONSE_BYTES + 1)
        if len(binary) > MAX_RESPONSE_BYTES:
            raise ValueError("Road snapshot is too large.")
        document = json.loads(binary)
        if document["type"] != "FeatureCollection" or not isinstance(document["features"], list):
            raise ValueError("Expected a road FeatureCollection.")
        west, south, east, north = document["bbox"]
        bounds = _validated_bounds(dict(west=west, south=south, east=east, north=north))
        records = []
        for feature in document["features"][:MAX_FEATURES]:
            geometry = feature["geometry"]
            if feature.get("type") != "Feature" or geometry["type"] != "LineString":
                continue
            line = LineString(geometry["coordinates"])
            if line.is_valid and not line.is_empty:
                records.append((feature, line))
        return (box(*bounds), records)
    except (KeyError, TypeError, ValueError, OSError) as exc:
        logger.warning("Configured road snapshot could not be loaded: %s", type(exc).__name__)
        return None


def _snapshot_payload(snapshot, viewport):
    if not snapshot or not snapshot[0].intersects(viewport):
        return None
    coverage, records = snapshot
    features = [feature for feature, line in records if line.intersects(viewport)]
    if not features and not coverage.covers(viewport):
        return None
    return {
        "features": features,
        "truncated": not coverage.covers(viewport),
        "attribution": ATTRIBUTION,
        "attribution_url": ATTRIBUTION_URL,
        "license": "ODbL-1.0",
        "source": "snapshot",
    }


def register_dispatch_roads(blueprint, require_dispatcher):
    """Register an authenticated neighbourhood road query on the dispatch API."""
    endpoint = os.getenv("DISPATCH_OVERPASS_URL") or DEFAULT_OVERPASS_URL
    snapshot = _read_snapshot(os.getenv("DISPATCH_ROADS_SNAPSHOT"))
    cache = OrderedDict()
    lock = Lock()
    loading = False
    retry_after = 0.0

    @blueprint.get("/roads")
    @require_dispatcher
    def dispatch_roads():
        nonlocal loading, retry_after
        try:
            bounds = _validated_bounds(request.args)
        except ValueError as exc:
            return error_response(str(exc))
        snapshot_payload = _snapshot_payload(snapshot, box(*bounds))
        if snapshot_payload and not snapshot_payload["truncated"]:
            return success_response(snapshot_payload)

        with lock:
            now = monotonic()
            cached = cache.get(bounds)
            if cached and cached[0] > now:
                cache.move_to_end(bounds)
                return success_response(cached[1])
            if loading or now < retry_after:
                if snapshot_payload:
                    return success_response(snapshot_payload)
                return error_response("The road provider is busy. Try again in a few seconds.", 503)
            loading = True

        try:
            elements = _overpass_elements(endpoint, bounds)
            features, truncated = _road_features(elements, bounds)
            payload = {
                "features": features,
                "truncated": truncated,
                "attribution": ATTRIBUTION,
                "attribution_url": ATTRIBUTION_URL,
                "license": "ODbL-1.0",
            }
            with lock:
                cache[bounds] = (monotonic() + CACHE_SECONDS, payload)
                cache.move_to_end(bounds)
                if len(cache) > CACHE_ENTRIES:
                    cache.popitem(last=False)
            return success_response(payload)
        except RoadsUnavailable as exc:
            with lock:
                retry_after = monotonic() + RETRY_DELAY_SECONDS
            if snapshot_payload:
                return success_response(snapshot_payload)
            return error_response(str(exc), 503)
        finally:
            with lock:
                loading = False
