"""Configuration utilities for the municipal routing backend."""
from __future__ import annotations

import os
from dataclasses import dataclass
from typing import Optional

from dotenv import load_dotenv


load_dotenv()


@dataclass
class ServiceConfig:
    """Dataclass storing configuration values loaded from the environment."""

    yandex_js_key: Optional[str] = os.getenv("YANDEX_JS_API_KEY")
    yandex_geocoder_key: Optional[str] = os.getenv("YANDEX_GEOCODER_KEY")
    yandex_static_key: Optional[str] = os.getenv("YANDEX_STATIC_KEY")
    yandex_mapkit_key: Optional[str] = os.getenv("YANDEX_MAPKIT_KEY")
    yandex_tiles_key: Optional[str] = os.getenv("YANDEX_TILES_KEY")
    yandex_locator_key: Optional[str] = os.getenv("YANDEX_LOCATOR_KEY")
    yandex_suggest_key: Optional[str] = os.getenv("YANDEX_SUGGEST_KEY")

    osrm_base_url: str = os.getenv("OSRM_BASE_URL", "https://router.project-osrm.org")
    ors_base_url: str = os.getenv("ORS_BASE_URL", "https://api.openrouteservice.org")
    graphhopper_base_url: str = os.getenv(
        "GRAPHHOPPER_BASE_URL", "https://graphhopper.com/api/1"
    )
    ors_api_key: Optional[str] = os.getenv("ORS_API_KEY")
    graphhopper_api_key: Optional[str] = os.getenv("GRAPHHOPPER_API_KEY")

    flask_host: str = os.getenv("FLASK_HOST", "127.0.0.1")
    flask_port: int = int(os.getenv("FLASK_PORT", "5000"))

    grid_default_rows: int = int(os.getenv("GRID_DEFAULT_ROWS", "8"))
    grid_default_cols: int = int(os.getenv("GRID_DEFAULT_COLS", "8"))
    max_kml_size_mb: int = int(os.getenv("MAX_KML_SIZE_MB", "50"))
    default_router: str = os.getenv("DEFAULT_ROUTER", "osrm")
    route_distance_limit_km: float = float(
        os.getenv("ROUTE_DISTANCE_LIMIT_KM", "30")
    )
    return_to_base_default: bool = os.getenv(
        "RETURN_TO_BASE_DEFAULT", "false"
    ).lower() in {"1", "true", "yes"}


CONFIG = ServiceConfig()
