"""Flask application exposing municipal routing API."""
from __future__ import annotations

import json
from pathlib import Path, PureWindowsPath
from typing import Dict, List, Optional

from flask import Flask, jsonify, request
from flask_cors import CORS
from shapely.geometry import Point

from config import CONFIG
from dispatch_api import register_dispatch_api, restrict_legacy_planning
from dispatch_planning import plan_assignments
from dispatch_roads import register_dispatch_roads
from exports import export_static_map_url, save_geojson, save_kml
from grid_builder import GridCell, build_grid
from kml_tools import parse_lines_kml, parse_polygon_kml
from routes_api import (
    AssignmentResult,
    RoadSegment,
    RouteSegment,
    RoutingError,
    assign_cells,
    build_routes_for_assignments,
    build_preview_route,
    select_router,
)
from utils import (
    DATA_DIR,
    SESSIONS_DIR,
    ensure_directories,
    error_response,
    haversine_length,
    logger,
)


app = Flask(__name__)
CORS(app, resources={r"^/health$": {"origins": "*"}})
app.before_request(restrict_legacy_planning)

ensure_directories()
register_dispatch_api(app, register_dispatch_roads, plan_assignments)


STATE: Dict[str, Optional[object]] = {
    "polygon": None,
    "grid": [],
    "lines": [],
    "assignments": None,
    "routes": [],
}


def load_polygon() -> Optional[object]:
    """Load polygon geometry from disk if not cached."""

    if STATE["polygon"] is None:
        geo_path = DATA_DIR / "GEO.kml"
        if not geo_path.exists():
            return None
        try:
            polygon = parse_polygon_kml(geo_path)
        except ValueError as exc:
            STATE["polygon"] = None
            raise
        STATE["polygon"] = polygon
    return STATE["polygon"]


def load_lines() -> List[RoadSegment]:
    """Load road lines from disk."""

    if not STATE["lines"]:
        road_path = DATA_DIR / "RoadCity.kml"
        if not road_path.exists():
            return []
        try:
            lines = parse_lines_kml(road_path)
        except ValueError as exc:
            raise
        STATE["lines"] = [
            RoadSegment(id=line_id, geometry=geometry, length_m=haversine_length(geometry))
            for line_id, geometry in lines
        ]
    return STATE["lines"]


@app.route("/health", methods=["GET"])
def health() -> object:
    """Return service status."""

    return jsonify({
        "ok": True,
        "version": "0.2.0",
        "services": {"osrm": "configured" if CONFIG.osrm_base_url else "unconfigured"},
    })


@app.route("/zones", methods=["GET"])
def zones() -> object:
    """Return polygon geometry as GeoJSON."""

    try:
        polygon = load_polygon()
    except ValueError as exc:
        return error_response(str(exc))
    if polygon is None:
        return error_response("Файл GEO.kml не найден. Поместите его в backend/data/.", 404)
    geojson_polygon = json.loads(json.dumps(polygon.__geo_interface__))
    return jsonify({"ok": True, "polygon": geojson_polygon})


@app.route("/roads", methods=["GET"])
def roads() -> object:
    """Return road lines as GeoJSON feature collection."""

    try:
        lines = load_lines()
    except ValueError as exc:
        return error_response(str(exc))
    if not lines:
        return error_response("Файл RoadCity.kml не найден. Поместите его в backend/data/.", 404)
    features = []
    for segment in lines:
        features.append(
            {
                "type": "Feature",
                "id": segment.id,
                "geometry": json.loads(json.dumps(segment.geometry.__geo_interface__)),
                "properties": {
                    "id": segment.id,
                    "name": segment.id,
                    "length_m": round(segment.length_m, 2),
                },
            }
        )
    return jsonify({"ok": True, "features": features})


@app.route("/grid", methods=["POST"])
def grid() -> object:
    """Generate a grid inside the polygon."""

    payload = request.get_json(force=True, silent=True)
    if not isinstance(payload, dict):
        return error_response("Ожидается объект JSON.")
    try:
        rows = int(payload.get("rows", CONFIG.grid_default_rows))
        cols = int(payload.get("cols", CONFIG.grid_default_cols))
    except (TypeError, ValueError, OverflowError):
        return error_response("Укажите положительное число строк и столбцов.")
    if rows < 1 or cols < 1:
        return error_response("Укажите положительное число строк и столбцов.")
    try:
        polygon = load_polygon()
    except ValueError as exc:
        return error_response(str(exc))
    if polygon is None:
        return error_response("Полигон не загружен. Добавьте GEO.kml и попробуйте снова.", 400)
    cells = build_grid(polygon, rows, cols)
    STATE["grid"] = cells
    STATE["assignments"] = None
    STATE["routes"] = []
    logger.info("Сформирована сетка %sx%s, активных клеток %s", rows, cols, len(cells))
    features = [cell.to_geojson() for cell in cells]
    return jsonify({"ok": True, "cells": features})


@app.route("/assign", methods=["POST"])
def assign() -> object:
    """Assign grid cells to tractors."""

    payload = request.get_json(force=True)
    tractors = int(payload.get("tractors", 1))
    strategy = payload.get("strategy", "compact")
    cells: List[GridCell] = STATE.get("grid", [])  # type: ignore
    try:
        result = assign_cells(cells, tractors, strategy)
    except ValueError as exc:
        return error_response(str(exc))
    STATE["assignments"] = result
    STATE["routes"] = []
    logger.info("Назначено %s зон", len(result.zones))
    return jsonify({"ok": True, "zones": result.zones, "colors": result.colors})


@app.route("/routes/preview", methods=["POST"])
def route_preview() -> object:
    """Build preview route for a tractor."""

    payload = request.get_json(force=True)
    tractor_id = payload.get("tractorId")
    line_ids = payload.get("lineIds", [])
    base = payload.get("base", [])
    router_name = payload.get("router", CONFIG.default_router)
    return_to_base = payload.get("return_to_base", CONFIG.return_to_base_default)
    if not base:
        return error_response("Укажите базовую точку вида [широта, долгота].")
    base_point = Point(base[1], base[0])
    router = select_router(router_name)
    try:
        segments = load_lines()
    except ValueError as exc:
        return error_response(str(exc))
    filtered_segments = [seg for seg in segments if seg.id in line_ids]
    if not filtered_segments:
        return error_response("Не найдены линии для предварительного маршрута.")
    route_segments = [
        RouteSegment(line_id=segment.id, geometry=segment.geometry, length_m=segment.length_m)
        for segment in filtered_segments
    ]
    try:
        geojson_route, distance_km = build_preview_route(
            route_segments, base_point, router, return_to_base
        )
    except RoutingError as exc:
        return error_response(str(exc), 502)
    return jsonify(
        {
            "ok": True,
            "tractorId": tractor_id,
            "route": geojson_route,
            "distance_km": distance_km,
        }
    )


@app.route("/routes/build_all", methods=["POST"])
def routes_build_all() -> object:
    """Build routes for all tractors."""

    payload = request.get_json(force=True)
    assignments_data = payload.get("assignments")
    if not assignments_data:
        assignment_result: AssignmentResult = STATE.get("assignments")  # type: ignore
        if not assignment_result:
            return error_response("Сначала выполните /assign.")
        assignments_data = assignment_result.zones
        colors = assignment_result.colors
    else:
        colors = {int(item["tractorId"]): item.get("color", "#1E88E5") for item in assignments_data}
    base = payload.get("base", [])
    router_name = payload.get("router", CONFIG.default_router)
    return_to_base = payload.get("return_to_base", CONFIG.return_to_base_default)
    limit_km = float(payload.get("limit_km", CONFIG.route_distance_limit_km))
    if not base:
        return error_response("Укажите координаты базы.")
    base_point = Point(base[1], base[0])
    router = select_router(router_name)
    try:
        segments = load_lines()
    except ValueError as exc:
        return error_response(str(exc))
    grid_cells: List[GridCell] = STATE.get("grid", [])  # type: ignore
    if not grid_cells:
        return error_response("Сетка не построена. Выполните /grid перед маршрутизацией.")
    try:
        routes = build_routes_for_assignments(
            segments, grid_cells, assignments_data, colors, base_point, router, return_to_base
        )
    except RoutingError as exc:
        return error_response(str(exc), 502)
    filtered_routes = [route for route in routes if route.distance_km <= limit_km]
    logger.info("Построено %s маршрутов", len(filtered_routes))
    STATE["routes"] = filtered_routes
    response_routes = [
        {
            "tractorId": route.tractor_id,
            "color": route.color,
            "distance_km": route.distance_km,
            "line_count": len(route.lines),
            "route_geojson": route.route_geojson,
        }
        for route in filtered_routes
    ]
    return jsonify({"ok": True, "routes": response_routes})


@app.route("/export/kml", methods=["GET"])
def export_kml() -> object:
    """Export routes to a KML file."""

    routes: List = STATE.get("routes", [])  # type: ignore
    if not routes:
        return error_response("Маршруты не построены. Выполните /routes/build_all.")
    path = save_kml(routes)
    return jsonify({"ok": True, "path": str(path)})


@app.route("/export/geojson", methods=["GET"])
def export_geojson() -> object:
    """Export routes to GeoJSON."""

    routes: List = STATE.get("routes", [])  # type: ignore
    if not routes:
        return error_response("Маршруты не построены. Выполните /routes/build_all.")
    path = save_geojson(routes)
    return jsonify({"ok": True, "path": str(path)})


@app.route("/export/static", methods=["GET"])
def export_static() -> object:
    """Return static map URL for the current polygon."""

    try:
        polygon = load_polygon()
    except ValueError as exc:
        return error_response(str(exc))
    if polygon is None:
        return error_response("Полигон не загружен.")
    minx, miny, maxx, maxy = polygon.bounds
    center = polygon.centroid
    url = export_static_map_url(
        {"lat": center.y, "lon": center.x},
        [minx, miny, maxx, maxy],
    )
    return jsonify({"ok": True, "url": url})


def session_path(name: object) -> Path:
    """Resolve a session name or listed filename to a local JSON path."""

    if not isinstance(name, str) or not name or name != name.strip():
        raise ValueError("Укажите имя сессии.")
    if not name.endswith(".json"):
        name += ".json"
    stem = name.removesuffix(".json")
    if (
        not stem
        or stem.endswith((".", " "))
        or any(char in '<>:"/\\|?*' or ord(char) < 32 for char in name)
        or PureWindowsPath(name).is_reserved()
    ):
        raise ValueError("Недопустимое имя сессии.")
    directory = SESSIONS_DIR.resolve()
    path = directory / name
    if path.is_symlink() or path.resolve().parent != directory:
        raise ValueError("Недопустимое имя сессии.")
    return path


@app.route("/sessions/save", methods=["POST"])
def sessions_save() -> object:
    """Persist current session to disk."""

    payload = request.get_json(force=True, silent=True)
    if not isinstance(payload, dict):
        return error_response("Ожидается объект JSON.")
    try:
        path = session_path(payload.get("name", "session"))
    except ValueError as exc:
        return error_response(str(exc))
    session_data = {
        "assignments": getattr(STATE.get("assignments"), "zones", []),
        "colors": getattr(STATE.get("assignments"), "colors", {}),
        "routes": [
            {
                "tractorId": route.tractor_id,
                "color": route.color,
                "distance_km": route.distance_km,
                "route_geojson": route.route_geojson,
            }
            for route in STATE.get("routes", [])
        ],
    }
    with path.open("w", encoding="utf-8") as handle:
        json.dump(session_data, handle, ensure_ascii=False, indent=2)
    logger.info("Сессия сохранена: %s", path)
    return jsonify({"ok": True, "path": str(path)})


@app.route("/sessions/list", methods=["GET"])
def sessions_list() -> object:
    """List available sessions."""

    sessions = sorted(
        file.name for file in SESSIONS_DIR.glob("*.json")
        if file.is_file() and not file.is_symlink()
    )
    return jsonify({"ok": True, "sessions": sessions})


@app.route("/sessions/load", methods=["POST"])
def sessions_load() -> object:
    """Load a session from disk."""

    payload = request.get_json(force=True, silent=True)
    if not isinstance(payload, dict):
        return error_response("Ожидается объект JSON.")
    try:
        path = session_path(payload.get("name"))
    except ValueError as exc:
        return error_response(str(exc))
    if not path.is_file():
        return error_response("Сессия не найдена.", 404)
    with path.open("r", encoding="utf-8") as handle:
        data = json.load(handle)
    STATE["assignments"] = AssignmentResult(
        zones=data.get("assignments", []),
        colors=data.get("colors", {}),
    )
    STATE["routes"] = []
    logger.info("Сессия %s загружена", path.name)
    return jsonify({"ok": True, "data": data})


if __name__ == "__main__":
    logger.info("Запуск Flask сервера на %s:%s", CONFIG.flask_host, CONFIG.flask_port)
    app.run(host=CONFIG.flask_host, port=CONFIG.flask_port)
