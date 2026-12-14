"use strict";

const map = L.map("map", {
  zoomControl: false,
  minZoom: 3,
  maxZoom: 19,
  worldCopyJump: true,
}).setView([54.9155, 37.416], 15);
map.attributionControl.setPrefix(false);
const tileStatus = document.getElementById("tile-status");
const tiles = L.tileLayer("https://tile.openstreetmap.org/{z}/{x}/{y}.png", {
  maxNativeZoom: 19,
  updateWhenIdle: true,
  keepBuffer: 1,
  attribution: '© <a href="https://www.openstreetmap.org/copyright">OpenStreetMap contributors</a>',
});
tiles.on("tileerror", () => { tileStatus.hidden = false; });
tiles.on("tileload", () => { tileStatus.hidden = true; });

const transferStyle = { color: "#40566f", weight: 3, dashArray: "5 8", opacity: .95, interactive: false };
const workStyle = { color: "#08ac76", weight: 3.5, opacity: .95, interactive: false };
const casing = L.polyline([], { color: "#fff", weight: 11, opacity: .98, interactive: false }).addTo(map);
const routeLine = L.polyline([], { color: "#126deb", weight: 7, opacity: 1, interactive: false }).addTo(map);
const transferLines = L.polyline([], transferStyle).addTo(map);
const workLines = L.polyline([], workStyle).addTo(map);
const puck = document.createElement("span");
puck.className = "gps-puck";
const gpsIcon = L.divIcon({ html: puck, className: "gps-icon", iconSize: [38, 38], iconAnchor: [19, 19] });
let marker = null;
let following = true;
let paddingTop = 0;
let paddingBottom = 0;

function positionCamera() {
  if (!marker) return;
  const target = marker.getLatLng();
  const zoom = Math.max(map.getZoom(), 16);
  const projection = map.project(target, zoom);
  const desiredPuckOffset = Math.min(Math.round(map.getSize().y * .14), 90) + (paddingTop - paddingBottom) / 2;
  const center = map.unproject(projection.subtract([0, desiredPuckOffset]), zoom);
  map.setView(center, zoom, { animate: false });
}

function fitVisible(includeLocation = true) {
  const bounds = L.latLngBounds([]);
  for (const layer of [routeLine, transferLines, workLines]) {
    if (layer.getBounds().isValid()) bounds.extend(layer.getBounds());
  }
  if (includeLocation && marker) bounds.extend(marker.getLatLng());
  if (!bounds.isValid() || map.getSize().y < paddingTop + paddingBottom + 50) return;
  map.fitBounds(bounds, {
    paddingTopLeft: [20, 24 + paddingTop],
    paddingBottomRight: [20, 24 + paddingBottom],
    maxZoom: 16.5,
    animate: false,
  });
}

function stopFollowing() {
  following = false;
}

map.on("dragstart", stopFollowing);
map.on("dblclick", stopFollowing);
map.getContainer().addEventListener("touchstart", (event) => {
  if (event.touches.length > 1) stopFollowing();
}, { passive: true });
map.getContainer().addEventListener("wheel", stopFollowing, { passive: true });
map.getContainer().addEventListener("keydown", (event) => {
  if (["ArrowUp", "ArrowDown", "ArrowLeft", "ArrowRight", "+", "-"].includes(event.key)) stopFollowing();
});

window.RoadMapNavigation = {
  loadBasemap() {
    if (!map.hasLayer(tiles)) tiles.addTo(map);
  },
  setRoute(paths) {
    casing.setLatLngs(paths.route ?? []);
    routeLine.setLatLngs(paths.route ?? []);
    transferLines.setLatLngs(paths.transfers ?? []);
    workLines.setLatLngs(paths.work ?? []);
    if (following && !marker) fitVisible(false);
  },
  showLocation(fix) {
    if (marker) {
      marker.setLatLng(fix.position);
    } else {
      marker = L.marker(fix.position, {
        icon: gpsIcon,
        interactive: false,
        keyboard: false,
        zIndexOffset: 150,
      }).addTo(map);
    }
    puck.classList.toggle("has-bearing", Number.isFinite(fix.bearing));
    puck.style.setProperty("--gps-bearing", `${fix.bearing ?? 0}deg`);
    if (following) positionCamera();
  },
  clearLocation() {
    if (!marker) return;
    marker.remove();
    marker = null;
  },
  follow() {
    following = true;
    if (marker) positionCamera();
    else fitVisible(false);
  },
  overview() {
    following = false;
    fitVisible();
  },
  setViewportPadding(padding) {
    const mapHeight = map.getSize().y;
    paddingTop = Math.min(padding[0], mapHeight / 3);
    paddingBottom = Math.min(padding[1], mapHeight / 3);
    document.documentElement.style.setProperty("--map-bottom", `${paddingBottom}px`);
    if (following && marker) positionCamera();
  },
  isFollowing() {
    return following;
  },
};

map.on("resize", () => {
  if (!following) return;
  if (marker) positionCamera();
  else fitVisible(false);
});
