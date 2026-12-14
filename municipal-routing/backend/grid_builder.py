"""Builds a grid inside a target polygon."""
from __future__ import annotations

from dataclasses import dataclass
from typing import Dict, List

from shapely import get_parts
from shapely.geometry import Polygon, box


@dataclass
class GridCell:
    """A single grid cell represented by a polygon and metadata."""

    id: int
    polygon: Polygon
    row: int
    col: int

    def to_geojson(self) -> Dict:
        """Return GeoJSON representation of the cell."""

        return {
            "type": "Feature",
            "id": self.id,
            "properties": {"row": self.row, "col": self.col},
            "geometry": self.polygon.__geo_interface__,
        }


def build_grid(polygon: Polygon, rows: int, cols: int) -> List[GridCell]:
    """Subdivide a polygon into a grid and return intersecting cells."""

    minx, miny, maxx, maxy = polygon.bounds
    cell_width = (maxx - minx) / cols
    cell_height = (maxy - miny) / rows
    cells: List[GridCell] = []
    cell_id = 1
    for row in range(rows):
        for col in range(cols):
            cell_polygon = box(
                minx + col * cell_width,
                miny + row * cell_height,
                minx + (col + 1) * cell_width,
                miny + (row + 1) * cell_height,
            )
            intersection = cell_polygon.intersection(polygon)
            for part in get_parts(intersection):
                if part.geom_type == "Polygon" and not part.is_empty:
                    cells.append(GridCell(id=cell_id, polygon=part, row=row, col=col))
                    cell_id += 1
    return cells
