"use strict";

const viewport = document.getElementById("map-viewport");
const stage = document.getElementById("map-stage");
const map = L.map("map", {
  zoomControl: false,
  attributionControl: false,
  zoomAnimation: false,
  minZoom: 3,
  maxZoom: 19,
  zoomSnap: .5,
  worldCopyJump: true,
}).setView([54.9155, 37.416], 15);
const tileStatus = document.getElementById("tile-status");
const tiles = L.tileLayer("https://tile.openstreetmap.org/{z}/{x}/{y}.png", {
  maxNativeZoom: 19,
  updateWhenIdle: true,
  keepBuffer: 0,
});
tiles.on("tileerror", () => { tileStatus.hidden = false; });
tiles.on("tileload", () => { tileStatus.hidden = true; });

function routeLayer(options) {
  return L.polyline([], { ...options, lineJoin: "round", lineCap: "round", interactive: false }).addTo(map);
}

const passed = routeLayer({ color: "#647687", weight: 5, opacity: .77 });
const aheadApproach = routeLayer({ color: "#3a76b8", weight: 5, opacity: .84 });
const aheadTransfer = routeLayer({ color: "#4c7295", weight: 5, dashArray: "8 7", opacity: .88 });
const aheadWork = routeLayer({ color: "#078271", weight: 5, opacity: .88 });
const unmatched = routeLayer({ color: "#866032", weight: 5, dashArray: "4 7", opacity: .88 });
const activePassed = routeLayer({ color: "#647687", weight: 5, opacity: .8 });
const activeOutline = routeLayer({ color: "#f9fdff", weight: 13, opacity: .98 });
const activeLine = routeLayer({ color: "#1465de", weight: 8, opacity: 1 });
const puck = document.createElement("span");
puck.className = "gps-puck";
const puckFace = document.createElement("span");
puckFace.className = "gps-puck-face";
puck.appendChild(puckFace);
const gpsIcon = L.divIcon({ html: puck, className: "gps-icon", iconSize: [48, 48], iconAnchor: [24, 24] });
const finishBadge = document.createElement("span");
finishBadge.className = "finish-badge";
const finishIcon = L.divIcon({ html: finishBadge, className: "finish-icon", iconSize: [30, 30], iconAnchor: [15, 15] });
const reducedMotion = window.matchMedia("(prefers-reduced-motion: reduce)");

let legs = [];
let wholeRouteBounds = L.latLngBounds([]);
let paintedLeg = -1;
let paintedFraction = -1;
let following = true;
let followZoom = 16.5;
let marker = null;
let finishMarker = null;
let requestedPoint = null;
let requestedBearing = null;
let displayedPoint = null;
let displayedHeading = null;
let stageRotated = false;
let stageWidth = 0;
let stageHeight = 0;
let paddingTop = 0;
let paddingBottom = 0;
let positionFrame = 0;

function drawingLeg(leg) {
  const points = (leg.points ?? []).map((point) => L.latLng(point));
  const distances = [0];
  for (let i = 1; i < points.length; i++) {
    distances.push(distances[i - 1] + points[i - 1].distanceTo(points[i]));
  }
  return { kind: leg.kind, routed: leg.routed, points, distances };
}

function interpolate(a, b, fraction) {
  return L.latLng(a.lat + (b.lat - a.lat) * fraction, a.lng + (b.lng - a.lng) * fraction);
}

function splitLeg(leg, fraction) {
  const { points, distances } = leg;
  if (fraction <= 0) return [[], points];
  if (fraction >= 1 || distances.at(-1) === 0) return [points, []];
  const distance = distances.at(-1) * fraction;
  let lo = 1;
  let hi = distances.length - 1;
  while (lo < hi) {
    const middle = Math.floor((lo + hi) / 2);
    if (distances[middle] < distance) lo = middle + 1;
    else hi = middle;
  }
  const length = distances[lo] - distances[lo - 1];
  const dividingPoint = interpolate(points[lo - 1], points[lo], length > 0 ? (distance - distances[lo - 1]) / length : 0);
  return [[...points.slice(0, lo), dividingPoint], [dividingPoint, ...points.slice(lo)]];
}

function paintProgress(nextLeg, fraction) {
  if (nextLeg === paintedLeg && fraction === paintedFraction) return;
  if (nextLeg !== paintedLeg) {
    const history = [];
    const approach = [];
    const transfer = [];
    const work = [];
    const gaps = [];
    for (const [index, leg] of legs.entries()) {
      if (leg.points.length < 2) continue;
      if (!leg.routed) {
        if (leg.kind === "UNMATCHED_WORK") gaps.push(leg.points);
      } else if (index < nextLeg) {
        history.push(leg.points);
      } else if (index > nextLeg) {
        if (leg.kind === "WORK") work.push(leg.points);
        else if (leg.kind === "TRANSFER") transfer.push(leg.points);
        else approach.push(leg.points);
      }
    }
    passed.setLatLngs(history);
    aheadApproach.setLatLngs(approach);
    aheadTransfer.setLatLngs(transfer);
    aheadWork.setLatLngs(work);
    unmatched.setLatLngs(gaps);
  }
  const current = legs[nextLeg];
  const [history, route] = current?.routed && current.points.length > 1 ? splitLeg(current, fraction) : [[], []];
  activePassed.setLatLngs(history);
  activeOutline.setLatLngs(route);
  activeLine.setLatLngs(route);
  paintedLeg = nextLeg;
  paintedFraction = fraction;
}

function syncStage(rotated) {
  const width = viewport.clientWidth;
  const height = viewport.clientHeight;
  // The square covers the viewport during rotation without showing unpainted corners.
  const diagonal = Math.ceil(Math.hypot(width, height)) + 4;
  const nextWidth = rotated ? diagonal : width;
  const nextHeight = rotated ? diagonal : height;
  stageRotated = rotated;
  if (nextWidth === stageWidth && nextHeight === stageHeight) return;
  const center = map.getCenter();
  stageWidth = nextWidth;
  stageHeight = nextHeight;
  stage.style.width = `${stageWidth}px`;
  stage.style.height = `${stageHeight}px`;
  map.invalidateSize({ pan: false, animate: false, debounceMoveend: true });
  map.setView(center, map.getZoom(), { animate: false });
}

function setMapBearing(heading) {
  stage.style.setProperty("--stage-bearing", `${-heading}deg`);
  stage.style.setProperty("--upright-bearing", `${heading}deg`);
}

function moveCamera() {
  if (!displayedPoint) return;
  const heading = displayedHeading ?? 0;
  syncStage(displayedHeading !== null);
  setMapBearing(heading);
  const radians = heading * Math.PI / 180;
  const openHeight = Math.max(1, viewport.clientHeight - paddingTop - paddingBottom);
  const offset = openHeight * .16 + (paddingTop - paddingBottom) / 2;
  const pan = L.point(-offset * Math.sin(radians), offset * Math.cos(radians));
  const screen = map.project(displayedPoint, followZoom);
  const center = map.unproject(screen.subtract(pan), followZoom);
  if (map.getZoom() === followZoom) map.panTo(center, { animate: false, noMoveStart: true });
  else map.setView(center, followZoom, { animate: false });
}

function fitVisible(includeLocation = true) {
  const bounds = L.latLngBounds([]);
  if (wholeRouteBounds.isValid()) bounds.extend(wholeRouteBounds);
  if (includeLocation && marker) bounds.extend(marker.getLatLng());
  if (!bounds.isValid() || viewport.clientHeight < paddingTop + paddingBottom + 50) return;
  const rightControls = viewport.clientWidth < viewport.clientHeight ? 74 : 0;
  map.fitBounds(bounds, {
    paddingTopLeft: [30, 30 + paddingTop],
    paddingBottomRight: [30 + rightControls, 30 + paddingBottom],
    maxZoom: 16.5,
    animate: false,
  });
}

function updateFinishVisibility() {
  if (!finishMarker) return;
  const zoom = map.getZoom();
  const overlapsLocation = displayedPoint && map.project(displayedPoint, zoom)
    .distanceTo(map.project(finishMarker.getLatLng(), zoom)) < 43;
  const opacity = overlapsLocation ? 0 : 1;
  if (finishMarker.options.opacity !== opacity) finishMarker.setOpacity(opacity);
}

function placeFinish(position) {
  if (!position) {
    finishMarker?.remove();
    finishMarker = null;
  } else if (finishMarker) {
    finishMarker.setLatLng(position);
  } else {
    finishMarker = L.marker(position, {
      icon: finishIcon,
      interactive: false,
      keyboard: false,
      zIndexOffset: 60,
    }).addTo(map);
  }
  updateFinishVisibility();
}

function stopFollowing() {
  if (!following) return;
  following = false;
  setMapBearing(0);
  syncStage(false);
}

function animateFix(fix) {
  const next = L.latLng(fix.position);
  const bearing = Number.isFinite(fix.bearing) ? fix.bearing : null;
  if (requestedPoint?.equals(next, 0) && requestedBearing === bearing) return;
  requestedPoint = next;
  requestedBearing = bearing;
  const from = displayedPoint ?? next;
  const fromHeading = displayedHeading ?? bearing ?? 0;
  const turn = bearing !== null ? ((bearing - fromHeading) % 360 + 540) % 360 - 180 : 0;
  const distance = from.distanceTo(next);
  const duration = displayedPoint && (distance > 0 || turn !== 0) && distance < 220 && !reducedMotion.matches ? 480 : 0;

  if (!marker) {
    marker = L.marker(from, { icon: gpsIcon, interactive: false, keyboard: false, zIndexOffset: 150 }).addTo(map);
  }
  puck.classList.toggle("has-bearing", bearing !== null);
  cancelAnimationFrame(positionFrame);
  const started = performance.now();
  function frame(now) {
    const fraction = duration ? Math.min(1, (now - started) / duration) : 1;
    const easedTurn = 1 - (1 - fraction) * (1 - fraction);
    displayedPoint = interpolate(from, next, fraction);
    if (bearing !== null) displayedHeading = fromHeading + turn * easedTurn;
    marker.setLatLng(displayedPoint);
    updateFinishVisibility();
    puck.style.setProperty("--gps-bearing", `${displayedHeading ?? 0}deg`);
    if (following) moveCamera();
    if (fraction < 1) positionFrame = requestAnimationFrame(frame);
  }
  frame(started);
}

const mapContainer = map.getContainer();
// Return to a north-up map before Leaflet handles a gesture in screen coordinates.
mapContainer.addEventListener("pointerdown", stopFollowing, { capture: true, passive: true });
mapContainer.addEventListener("touchstart", stopFollowing, { capture: true, passive: true });
mapContainer.addEventListener("wheel", stopFollowing, { capture: true, passive: true });
mapContainer.addEventListener("keydown", (event) => {
  if (["ArrowUp", "ArrowDown", "ArrowLeft", "ArrowRight", "+", "-"].includes(event.key)) stopFollowing();
}, { capture: true });
map.on("dragstart", stopFollowing);
map.on("zoomend", updateFinishVisibility);

new ResizeObserver(() => {
  syncStage(stageRotated);
  if (following && marker) moveCamera();
  else if (following) fitVisible(false);
}).observe(viewport);

window.RoadMapNavigation = {
  loadBasemap() {
    if (!map.hasLayer(tiles)) tiles.addTo(map);
  },
  setPlan(plan) {
    legs = (plan.legs ?? []).map(drawingLeg);
    wholeRouteBounds = L.latLngBounds([]);
    let finish = null;
    for (const leg of legs) {
      if (!leg.routed && leg.kind !== "UNMATCHED_WORK") continue;
      for (const point of leg.points) wholeRouteBounds.extend(point);
      if (leg.routed && leg.points.length >= 2) finish = leg.points.at(-1);
    }
    placeFinish(finish);
    paintedLeg = -1;
    paintProgress(0, 0);
    if (following && !marker) fitVisible(false);
  },
  setProgress([legIndex, fraction]) {
    if (!Number.isInteger(legIndex) || !Number.isFinite(fraction)) return;
    paintProgress(Math.max(0, Math.min(legIndex, legs.length)), Math.max(0, Math.min(fraction, 1)));
  },
  showLocation(fix) {
    animateFix(fix);
  },
  setLocationStale(stale) {
    puck.classList.toggle("is-stale", stale);
  },
  clearLocation() {
    cancelAnimationFrame(positionFrame);
    marker?.remove();
    marker = null;
    requestedPoint = null;
    requestedBearing = null;
    displayedPoint = null;
    displayedHeading = null;
    syncStage(false);
    setMapBearing(0);
    updateFinishVisibility();
  },
  follow() {
    following = true;
    if (marker) moveCamera();
    else fitVisible(false);
  },
  overview() {
    stopFollowing();
    fitVisible();
  },
  zoomBy(delta) {
    if (!Number.isFinite(delta)) return;
    if (following) {
      followZoom = Math.max(13, Math.min(19, followZoom + delta));
      if (marker) moveCamera();
      else map.setZoom(followZoom, { animate: false });
    } else {
      map.setZoom(map.getZoom() + delta, { animate: false });
    }
  },
  setViewportPadding(padding) {
    const limit = viewport.clientHeight / 3;
    paddingTop = Math.min(padding[0], limit);
    paddingBottom = Math.min(padding[1], limit);
    document.documentElement.style.setProperty("--map-bottom", `${paddingBottom}px`);
    if (following && marker) moveCamera();
  },
  isFollowing() {
    return following;
  },
};
