"""Tools for working with KML assets."""
from __future__ import annotations

import xml.etree.ElementTree as ET
from pathlib import Path
from typing import Dict, List, Tuple

from shapely.geometry import LineString, Polygon, shape

from config import CONFIG
from utils import logger, validate_file_size


KML_NAMESPACE = {"kml": "http://www.opengis.net/kml/2.2"}


def parse_polygon_kml(path: Path) -> Polygon:
    """Parse polygon geometry from a KML file and return a shapely polygon."""

    logger.info("Читаем геозону из %s", path)
    validate_file_size(path, CONFIG.max_kml_size_mb)
    tree = ET.parse(path)
    root = tree.getroot()
    polygon_elements = root.findall(
        ".//kml:Polygon/kml:outerBoundaryIs/kml:LinearRing/kml:coordinates",
        namespaces=KML_NAMESPACE,
    )
    if not polygon_elements:
        multi_elements = root.findall(
            ".//kml:MultiGeometry/kml:Polygon/kml:outerBoundaryIs/kml:LinearRing/kml:coordinates",
            namespaces=KML_NAMESPACE,
        )
        polygon_elements.extend(multi_elements)
    if not polygon_elements:
        raise ValueError(
            "No Polygon found in GEO.kml. Загрузите корректный GEO.kml с <Polygon> или <MultiGeometry>."
        )
    coords = [
        [tuple(map(float, coord.strip().split(",")[:2])) for coord in elem.text.strip().split()
         if coord.strip()]
        for elem in polygon_elements
    ]
    exterior = coords[0]
    polygon = Polygon(exterior)
    if not polygon.is_valid:
        polygon = polygon.buffer(0)
    logger.info("Полигон загружен, площадь %.2f кв.км", polygon.area * 111**2)
    return polygon


def parse_lines_kml(path: Path) -> List[Tuple[str, LineString]]:
    """Parse line strings from a KML file and return identifier-geometry pairs."""

    logger.info("Читаем дорожные линии из %s", path)
    validate_file_size(path, CONFIG.max_kml_size_mb)
    tree = ET.parse(path)
    root = tree.getroot()
    placemarks = root.findall(".//kml:Placemark", namespaces=KML_NAMESPACE)
    lines: List[Tuple[str, LineString]] = []
    for idx, placemark in enumerate(placemarks, start=1):
        name_elem = placemark.find("kml:name", namespaces=KML_NAMESPACE)
        line_elem = placemark.find(
            "kml:LineString/kml:coordinates", namespaces=KML_NAMESPACE
        )
        if line_elem is None or not line_elem.text:
            continue
        coords = [
            tuple(map(float, coord.strip().split(",")[:2]))
            for coord in line_elem.text.strip().split()
            if coord.strip()
        ]
        if len(coords) < 2:
            continue
        line = LineString(coords)
        line_id = name_elem.text if name_elem is not None else f"segment-{idx}"
        lines.append((line_id, line))
    if not lines:
        raise ValueError(
            "No LineString in RoadCity.kml. Добавьте линии дорог с элементом <LineString>."
        )
    logger.info("Загружено %s дорожных сегментов", len(lines))
    return lines


def polygon_to_geojson(polygon: Polygon) -> Dict:
    """Convert a polygon to GeoJSON format."""

    return shape(polygon).__geo_interface__


