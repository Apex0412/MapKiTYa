"""Estimate work and transfer time from a dispatcher's draft lines."""
from __future__ import annotations

import json
import math
import os
import time
from threading import Lock

import requests
from shapely.errors import ShapelyError
from shapely.geometry import LineString

from config import CONFIG
from utils import GEOD, haversine_length, logger


MAX_WORK_LINES = 32
MAX_OSRM_BYTES = 4 * 1024 * 1024
WORK_MATCH_TOLERANCE_M = 12
SNAP_RADIUS_M = 35
DEFAULT_WORK_SPEED_KMH = 8.0
OSRM_USER_AGENT = "MapKiTYa dispatcher estimate (https://github.com/Apex0412/MapKiTYa)"
OSRM_REQUEST_LOCK = Lock()
next_osrm_request = 0.0


class InvalidEstimate(ValueError):
    """The submitted work cannot be estimated."""


class EstimateUnavailable(Exception):
    """A required provider estimate could not be obtained."""


def work_lines(features: list[dict]) -> list[LineString]:
    lines = []
    for feature in features:
        geometry = feature["geometry"]
        coordinates = geometry["coordinates"]
        if geometry["type"] == "LineString":
            parts = [coordinates]
        elif geometry["type"] == "MultiLineString":
            parts = coordinates
        else:
            raise InvalidEstimate("Select or draw work lines to estimate time.")
        for part in parts:
            if len(lines) == MAX_WORK_LINES:
                raise InvalidEstimate(f"Estimate up to {MAX_WORK_LINES} work lines at a time.")
            lines.append(LineString([position[:2] for position in part]))
    if not lines:
        raise InvalidEstimate("Select or draw work lines to estimate time.")
    return lines


def work_speed() -> float:
    try:
        speed = float(os.getenv("MAPKITYA_WORK_SPEED_KMH", str(DEFAULT_WORK_SPEED_KMH)))
    except ValueError as exc:
        raise EstimateUnavailable("The configured fallback work speed is invalid.") from exc
    if not 0 < speed <= 100:
        raise EstimateUnavailable("The configured fallback work speed is invalid.")
    return speed


def coordinate_text(position: tuple[float, float]) -> str:
    return f"{position[0]:.7f},{position[1]:.7f}"


def draft_waypoints(lines: list[LineString]) -> tuple[list[str], list[int | None]]:
    """Return ordered OSRM waypoints and work-line indices, with None for transfers."""

    points = [coordinate_text(lines[0].coords[0])]
    legs = []
    for index, line in enumerate(lines):
        start, end = coordinate_text(line.coords[0]), coordinate_text(line.coords[-1])
        if start != points[-1]:
            points.append(start)
            legs.append(None)
        if end != start:
            points.append(end)
            legs.append(index)
    return points, legs


def await_osrm_slot() -> None:
    global next_osrm_request

    with OSRM_REQUEST_LOCK:
        delay = next_osrm_request - time.monotonic()
        if delay > 0:
            time.sleep(delay)
        next_osrm_request = time.monotonic() + 1.05


def temporary_connection_failure(error: requests.RequestException) -> bool:
    if isinstance(error, requests.exceptions.SSLError):
        detail = str(error).upper()
        if "CERTIFICATE_VERIFY_FAILED" in detail or "CERTIFICATE VERIFY FAILED" in detail:
            return False
        return any(reason in detail for reason in (
            "UNEXPECTED_EOF", "EOF OCCURRED", "CONNECTION RESET", "CONNECTION ABORTED",
        ))
    return isinstance(error, requests.exceptions.ConnectionError)


def osrm_json(service: str, points: list[str], params: dict) -> dict:
    base_url = CONFIG.osrm_base_url.rstrip("/")
    if not base_url:
        raise EstimateUnavailable("OSRM is not configured.")
    parameters = {
        **params,
        "radiuses": ";".join(str(SNAP_RADIUS_M) for _ in points),
        "generate_hints": "false",
    }
    url = f"{base_url}/{service}/v1/driving/{';'.join(points)}"
    for attempt in (1, 2):
        await_osrm_slot()
        try:
            with requests.get(
                url, params=parameters, headers={"User-Agent": OSRM_USER_AGENT},
                timeout=(3, 8), stream=True, allow_redirects=False,
            ) as response:
                if 300 <= response.status_code < 400:
                    logger.warning("OSRM %s rejected redirect HTTP %s", service, response.status_code)
                    raise EstimateUnavailable("The configured OSRM URL redirects to a different endpoint.")
                response.raise_for_status()
                body = bytearray()
                for chunk in response.iter_content(chunk_size=64 * 1024):
                    if len(body) + len(chunk) > MAX_OSRM_BYTES:
                        raise EstimateUnavailable("OSRM returned too much route data.")
                    body.extend(chunk)
            break
        except requests.HTTPError as exc:
            status = exc.response.status_code if exc.response is not None else "unknown"
            logger.warning("OSRM %s failed with HTTP %s", service, status)
            raise EstimateUnavailable("OSRM could not connect the requested locations.") from exc
        except requests.RequestException as exc:
            logger.warning("OSRM %s transport failure on attempt %s (%s)", service, attempt, type(exc).__name__)
            if attempt == 2 or not temporary_connection_failure(exc):
                raise EstimateUnavailable("OSRM is temporarily unavailable.") from exc
    try:
        result = json.loads(body)
    except ValueError as exc:
        logger.warning("OSRM %s returned invalid JSON", service)
        raise EstimateUnavailable("OSRM returned an invalid response.") from exc
    if not isinstance(result, dict) or result.get("code") != "Ok":
        code = result.get("code") if isinstance(result, dict) else None
        known_code = code if code in ("NoRoute", "NoSegment", "NoTable") else "unknown"
        logger.warning("OSRM %s did not return a route (%s)", service, known_code)
        raise EstimateUnavailable("OSRM could not connect the requested locations.")
    return result


def route_legs(points: list[str]) -> list[dict]:
    data = osrm_json("route", points, {
        "overview": "false", "geometries": "geojson", "steps": "true", "continue_straight": "false",
    })
    try:
        legs = data["routes"][0]["legs"]
        if len(legs) == len(points) - 1 and all(isinstance(leg, dict) for leg in legs):
            return legs
    except (IndexError, KeyError, TypeError):
        pass
    raise EstimateUnavailable("OSRM returned an incomplete route.")


def measurement(value) -> float:
    if type(value) in {float, int} and 0 <= value < 10**9:
        return float(value)
    raise EstimateUnavailable("OSRM did not return a travel duration and distance.")


def transfer_measurement(seconds, meters) -> tuple[float, float]:
    duration, distance = measurement(seconds), measurement(meters)
    if distance == 0:
        raise EstimateUnavailable("OSRM snapped distinct transfer endpoints to the same location.")
    return duration, distance


def work_duration(line: LineString, meters: float, leg: dict) -> float | None:
    """Keep OSRM times only when its travel path follows the submitted line."""

    try:
        seconds = measurement(leg["duration"])
        route_meters = measurement(leg["distance"])
        if seconds == 0 or abs(meters - route_meters) > max(4, 0.12 * meters):
            return None
        coordinates = [coordinate for step in leg["steps"] for coordinate in step["geometry"]["coordinates"]]
        route = LineString(coordinates)
    except (EstimateUnavailable, IndexError, KeyError, ShapelyError, TypeError, ValueError):
        return None
    if route.is_empty:
        return None

    checks = min(256, max(8, math.ceil(meters / 20)))
    for step in range(checks + 1):
        fraction = step / checks
        expected = line.interpolate(fraction, normalized=True)
        actual = route.interpolate(fraction, normalized=True)
        _, _, difference = GEOD.inv(expected.x, expected.y, actual.x, actual.y)
        if not math.isfinite(difference) or difference > WORK_MATCH_TOLERANCE_M:
            return None
    return seconds


def transfer_table(points: list[str], categories: list[int | None]) -> tuple[float, float]:
    """Estimate isolated transfers when a draft work line breaks the continuous route."""

    pairs = [(points[index], points[index + 1]) for index, kind in enumerate(categories) if kind is None]
    if not pairs:
        return 0.0, 0.0
    stops = [position for pair in pairs for position in pair]
    try:
        table = osrm_json("table", stops, {
            "annotations": "duration,distance",
            "sources": ";".join(str(index * 2) for index in range(len(pairs))),
            "destinations": ";".join(str(index * 2 + 1) for index in range(len(pairs))),
        })
        measurements = [
            transfer_measurement(table["durations"][index][index], table["distances"][index][index])
            for index in range(len(pairs))
        ]
    except (EstimateUnavailable, IndexError, KeyError, TypeError) as exc:
        raise EstimateUnavailable("OSRM could not estimate every transfer. Try again or adjust the work lines.") from exc
    return sum(seconds for seconds, _ in measurements), sum(meters for _, meters in measurements)


def estimate_time(features: list[dict], round_trip: bool) -> dict:
    lines = work_lines(features)
    lengths = [haversine_length(line) for line in lines]
    if any(length <= 0 or not math.isfinite(length) for length in lengths):
        raise InvalidEstimate("Each work line must have a nonzero length.")

    points, categories = draft_waypoints(lines)
    times = [None] * len(lines)
    transfer_seconds = transfer_meters = 0.0
    if categories:
        try:
            legs = route_legs(points)
            for work_index, leg in zip(categories, legs):
                if work_index is not None:
                    times[work_index] = work_duration(lines[work_index], lengths[work_index], leg)
            transfers = [
                transfer_measurement(leg.get("duration"), leg.get("distance"))
                for kind, leg in zip(categories, legs) if kind is None
            ]
            transfer_seconds = sum(seconds for seconds, _ in transfers)
            transfer_meters = sum(meters for _, meters in transfers)
        except EstimateUnavailable:
            transfer_seconds, transfer_meters = transfer_table(points, categories)

    matched = sum(time is not None for time in times)
    factor = 2 if round_trip else 1
    parts = {
        "work_meters": round(sum(lengths) * factor),
        "transfer_seconds": round(transfer_seconds * factor),
        "transfer_meters": round(transfer_meters * factor),
        "round_trip": round_trip,
    }
    if matched < len(lines):
        speed = work_speed()
        parts["work_speed_kmh"] = speed
        parts["work_basis"] = "mixed" if matched else "working_speed"
        seconds = sum(time if time is not None else meters * 3.6 / speed for time, meters in zip(times, lengths))
    else:
        parts["work_basis"] = "osrm"
        seconds = sum(times)
    parts["work_seconds"] = round(seconds * factor)
    parts["total_seconds"] = parts["work_seconds"] + parts["transfer_seconds"]
    parts["total_meters"] = parts["work_meters"] + parts["transfer_meters"]
    return parts
