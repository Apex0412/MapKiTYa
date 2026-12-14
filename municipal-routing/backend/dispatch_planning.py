"""Geographic grouping for dispatcher previews."""

from dataclasses import dataclass
from itertools import accumulate
from math import cos, isfinite, radians

from shapely.errors import ShapelyError
from shapely.geometry import shape

from utils import GEOD


@dataclass(frozen=True)
class WorkItem:
    feature: dict
    center: tuple[float, float]
    length_m: float


def measure(feature: dict) -> WorkItem:
    if not isinstance(feature, dict) or feature.get("type") != "Feature":
        raise ValueError("Choose valid GeoJSON features to distribute.")

    geometry_data = feature.get("geometry")
    if not isinstance(geometry_data, dict) or geometry_data.get("type") not in (
        "LineString", "MultiLineString", "Polygon", "MultiPolygon",
    ):
        raise ValueError("Automatic distribution requires lines or polygons.")

    try:
        geometry = shape(geometry_data)
        west, south, east, north = geometry.bounds
        if (
            geometry.is_empty
            or not (-180 <= west <= east <= 180 and -90 <= south <= north <= 90)
            or not geometry.is_valid
        ):
            raise ValueError("Automatic distribution requires valid WGS84 geometry.")
        paths = geometry.boundary if geometry.geom_type.endswith("Polygon") else geometry
        length_m = GEOD.geometry_length(paths)
        center = geometry.centroid
    except (ShapelyError, TypeError, KeyError, IndexError, OverflowError) as exc:
        raise ValueError("Automatic distribution requires valid WGS84 geometry.") from exc

    if not isfinite(length_m) or length_m <= 0:
        raise ValueError("Automatic distribution requires nonzero work lengths.")
    return WorkItem(feature, (center.x, center.y), length_m)


def partition(items: list[WorkItem], group_count: int) -> list[list[WorkItem]]:
    if group_count == 1:
        return [items]

    longitudes, latitudes = zip(*(item.center for item in items))
    south, north = min(latitudes), max(latitudes)
    longitude_scale = cos(radians((south + north) / 2))
    width = (max(longitudes) - min(longitudes)) * longitude_scale
    axis = 0 if width >= north - south else 1
    ordered = sorted(items, key=lambda item: (item.center[axis], item.center[1 - axis]))

    left_count = group_count // 2
    right_count = group_count - left_count
    totals = list(accumulate(item.length_m for item in ordered))
    target = totals[-1] * left_count / group_count
    split = min(
        range(left_count, len(ordered) - right_count + 1),
        key=lambda index: (
            abs(totals[index - 1] - target),
            ordered[index - 1].center[axis] - ordered[index].center[axis],
        ),
    )
    return partition(ordered[:split], left_count) + partition(ordered[split:], right_count)


def plan_assignments(features: list[dict], executor_ids: list[int]) -> list[dict]:
    """Split work along its wider geographic axis while balancing estimated length.

    Length is geodesic road length for lines and perimeter for polygons.
    A split keeps enough items on each side to give every executor work.
    Each original feature goes to exactly one executor in the preview.
    """
    if not isinstance(features, list) or not features:
        raise ValueError("Choose road segments or work areas to distribute.")
    if (
        not isinstance(executor_ids, list)
        or not executor_ids
        or any(type(executor_id) is not int or executor_id <= 0 for executor_id in executor_ids)
    ):
        raise ValueError("Choose executors to share the work.")
    if len(set(executor_ids)) != len(executor_ids):
        raise ValueError("Choose each executor only once.")
    if len(executor_ids) > len(features):
        raise ValueError("Choose at least one work item per executor.")

    groups = partition([measure(feature) for feature in features], len(executor_ids))
    return [
        {
            "executor_id": executor_id,
            "features": [item.feature for item in group],
            "work_length_m": round(sum(item.length_m for item in group), 1),
        }
        for executor_id, group in zip(executor_ids, groups)
    ]
