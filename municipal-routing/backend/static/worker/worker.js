"use strict";

const byId = (id) => document.getElementById(id);
const statusLabels = {
  assigned: "Назначено",
  in_progress: "В работе",
  completed: "Завершено",
};
const routeEntries = new Map();
const dateFormat = new Intl.DateTimeFormat("ru-RU", {
  day: "numeric", month: "long", hour: "2-digit", minute: "2-digit",
});
const state = {
  session: 0,
  authenticated: false,
  tasks: [],
  filter: "active",
  selectedId: null,
  listPhase: "loading",
  listRevision: 0,
  updating: false,
};
let pendingSession;
let pendingRefresh;
let pendingLogout;
let map;
let mapKey;

class RequestError extends Error {
  constructor(message, status) {
    super(message);
    this.status = status;
  }
}

async function request(path, method = "GET", body, timeoutMs = 10000) {
  const controller = new AbortController();
  const timeout = window.setTimeout(() => controller.abort(), timeoutMs);
  try {
    const response = await fetch("/api/worker" + path, {
      method,
      credentials: "same-origin",
      cache: "no-store",
      signal: controller.signal,
      ...(body === undefined ? {} : {
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify(body),
      }),
    });
    const data = await response.json().catch(() => null);
    if (!response.ok || !data?.ok) {
      const message = typeof data?.error === "string" ? data.error : "Сервер не смог выполнить запрос.";
      throw new RequestError(message, response.status);
    }
    return data;
  } catch (error) {
    if (error instanceof RequestError) throw error;
    throw new RequestError("Не удалось связаться с сервером. Попробуйте ещё раз.");
  } finally {
    window.clearTimeout(timeout);
  }
}

function setText(id, message) {
  const item = byId(id);
  item.textContent = message;
  item.hidden = !message;
}

function resetWorker() {
  state.session += 1;
  state.authenticated = false;
  state.tasks = [];
  state.selectedId = null;
  state.filter = "active";
  state.listPhase = "loading";
  state.updating = false;
  routeEntries.clear();
  pendingRefresh = null;
  closeMap();
  clearList();
  history.replaceState(null, "");
  setText("app-notice", "");
  setText("action-error", "");
}

function showLogin(message = "") {
  resetWorker();
  document.body.classList.add("signed-out");
  byId("auth-stage").hidden = false;
  byId("worker-header").hidden = true;
  byId("session-loading").hidden = true;
  byId("worker-view").hidden = true;
  byId("sign-out").hidden = true;
  byId("login-view").hidden = false;
  setText("login-error", message);
}

async function restoreSession(keepLogin = false) {
  if (pendingSession) return pendingSession;
  if (!keepLogin) {
    byId("session-loading").hidden = false;
    byId("session-retry").hidden = true;
    setText("session-message", "Проверяем вход…");
  }
  pendingSession = (async () => {
    try {
      const session = await request("/session");
      if (!session.authenticated) {
        showLogin(keepLogin ? "Сеанс входа не создан. Проверьте, что браузер разрешает файлы cookie." : "");
        return;
      }
      resetWorker();
      state.authenticated = true;
      document.body.classList.remove("signed-out");
      byId("auth-stage").hidden = true;
      byId("worker-header").hidden = false;
      setText("worker-name", typeof session.name === "string" ? session.name : "");
      byId("session-loading").hidden = true;
      byId("login-view").hidden = true;
      byId("worker-view").hidden = false;
      byId("sign-out").hidden = false;
      renderViews(keepLogin);
      refreshTasks();
    } catch (error) {
      if (keepLogin) {
        setText("login-error", error.message);
      } else if (error.status === 401) {
        showLogin();
      } else {
        setText("session-message", error.message);
        byId("session-retry").hidden = false;
      }
    }
  })();
  try {
    await pendingSession;
  } finally {
    pendingSession = null;
  }
}

async function login(event) {
  event.preventDefault();
  const code = byId("code").value.trim();
  const button = byId("login-submit");
  if (button.disabled) return;
  if (!code) {
    setText("login-error", "Введите код доступа.");
    byId("code").focus();
    return;
  }
  button.disabled = true;
  button.textContent = "Входим…";
  setText("login-error", "");
  try {
    await request("/login", "POST", { code });
    byId("code").value = "";
    await restoreSession(true);
  } catch (error) {
    setText("login-error", error.message);
  } finally {
    button.disabled = false;
    button.textContent = "Войти";
  }
}

async function logout() {
  if (pendingLogout) return;
  const button = byId("sign-out");
  button.disabled = true;
  setText("app-notice", "");
  pendingLogout = request("/logout", "POST");
  try {
    await pendingLogout;
    showLogin();
    byId("code").focus();
  } catch (error) {
    if (error.status === 401) showLogin();
    else setText("app-notice", error.message);
  } finally {
    pendingLogout = null;
    button.disabled = false;
  }
}

function refreshTasks() {
  if (!state.authenticated || state.updating || pendingLogout || pendingRefresh) return;
  const session = state.session;
  const revision = state.listRevision;
  const appliesToCurrentList = () => state.session === session && state.listRevision === revision;
  const operation = (async () => {
    try {
      const data = await request("/tasks");
      if (!appliesToCurrentList()) return;
      const tasks = Array.isArray(data.tasks) ? data.tasks.filter((task) => task?.id != null) : [];
      if (JSON.stringify(state.tasks) !== JSON.stringify(tasks)) {
        state.tasks = tasks;
        const taskIds = new Set(tasks.map((task) => String(task.id)));
        for (const id of routeEntries.keys()) {
          if (!taskIds.has(id)) routeEntries.delete(id);
        }
        clearList();
      }
      state.listPhase = "ready";
      renderViews();
    } catch (error) {
      if (!appliesToCurrentList()) return;
      if (error.status === 401) {
        showLogin("Сеанс завершился. Войдите снова.");
      } else {
        state.listPhase = "error";
        renderViews();
      }
    }
  })();
  pendingRefresh = operation;
  operation.finally(() => {
    if (pendingRefresh === operation) pendingRefresh = null;
    if (state.authenticated && state.session === session && state.listRevision !== revision) refreshTasks();
  });
}

function clearList() {
  byId("task-list").removeAttribute("data-rendered");
}

function timestamp(task) {
  return task.completed_at || task.updated_at || task.created_at;
}

function displayDate(value) {
  const date = value && new Date(value);
  return date && !Number.isNaN(date.valueOf()) ? dateFormat.format(date) : "";
}

function showBadge(badge, task) {
  badge.textContent = statusLabels[task.status] || "Статус неизвестен";
  badge.dataset.status = task.status;
}

function renderList() {
  const active = state.tasks.filter((task) => task.status !== "completed");
  const completed = state.tasks.filter((task) => task.status === "completed");
  byId("active-count").textContent = active.length;
  byId("completed-count").textContent = completed.length;
  const connection = byId("connection");
  const connectionLabels = {
    loading: "Загружаем задания…",
    ready: "Задания обновляются автоматически",
    error: "Не удалось обновить задания",
  };
  if (connection.dataset.state !== state.listPhase) {
    connection.dataset.state = state.listPhase;
    connection.textContent = connectionLabels[state.listPhase];
  }
  const completedFilter = state.filter === "completed";
  const visibleTasks = completedFilter ? completed : active;
  byId("list-refresh").hidden = state.listPhase !== "error" || !visibleTasks.length;
  for (const button of document.querySelectorAll("[data-filter]")) {
    button.setAttribute("aria-pressed", String(button.dataset.filter === state.filter));
  }
  byId("list-message").hidden = visibleTasks.length > 0;
  if (!visibleTasks.length) {
    const error = state.listPhase === "error";
    const loading = state.listPhase === "loading";
    setText("list-message-title", error ? "Не удалось загрузить задания" :
      loading ? "" : completedFilter ? "Завершённых заданий пока нет" : "Текущих заданий пока нет");
    setText("list-message-body", error ? "Проверьте подключение и повторите попытку." :
      loading ? "Получаем список заданий." :
        completedFilter ? "" : "Новые задания появятся здесь, пока страница открыта.");
    byId("list-retry").hidden = !error;
  }

  const list = byId("task-list");
  if (list.dataset.rendered === state.filter) return;
  const focusedTaskId = document.activeElement?.dataset.taskId;
  const items = document.createDocumentFragment();
  let previousButton;
  visibleTasks
    .sort((a, b) => Number(b.status === "in_progress") - Number(a.status === "in_progress") ||
      (Date.parse(timestamp(b)) || 0) - (Date.parse(timestamp(a)) || 0))
    .forEach((task) => {
      const row = byId("task-template").content.cloneNode(true);
      const card = row.querySelector("button");
      card.dataset.taskId = String(task.id);
      if (card.dataset.taskId === focusedTaskId) previousButton = card;
      showBadge(row.querySelector(".badge"), task);
      row.querySelector(".task-card-title").textContent = task.title || "Задание";
      const summary = row.querySelector(".task-summary");
      summary.textContent = task.instructions || "";
      summary.hidden = !summary.textContent;
      const time = row.querySelector("time");
      time.textContent = displayDate(timestamp(task));
      time.hidden = !time.textContent;
      if (!time.hidden) time.dateTime = timestamp(task);
      card.addEventListener("click", () => {
        state.selectedId = String(task.id);
        history.pushState({ workerTask: state.selectedId }, "");
        setText("action-error", "");
        renderViews(true);
      });
      items.append(row);
    });
  list.replaceChildren(items);
  list.dataset.rendered = state.filter;
  previousButton?.focus({ preventScroll: true });
}

function selectedTask() {
  return state.tasks.find((task) => String(task.id) === state.selectedId);
}

function renderViews(focus = false) {
  const task = selectedTask();
  byId("task-list-view").hidden = Boolean(task);
  byId("task-detail").hidden = !task;
  if (task) {
    renderDetail(task);
  } else {
    closeMap();
    renderList();
  }
  if (focus) {
    window.scrollTo(0, 0);
    byId(task ? "task-title" : "list-title").focus({ preventScroll: true });
  }
}

function renderDetail(task) {
  showBadge(byId("task-status"), task);
  setText("task-title", task.title || "Задание");
  const date = task.completed_at || task.started_at || task.created_at;
  const label = task.completed_at ? "Завершено" : task.started_at ? "Начато" : "Назначено";
  const time = displayDate(date);
  setText("task-meta", time ? label + " " + time : "");
  setText("task-instructions", task.instructions || "");
  byId("instructions-card").hidden = !task.instructions;
  const action = nextTaskAction(task);
  byId("task-action").hidden = !action && byId("action-error").hidden;
  byId("action-button").hidden = !action;
  byId("action-button").disabled = state.updating;
  if (action) byId("action-button").textContent = state.updating ? "Сохраняем…" : action.label;
  const workFeatures = geoFeatures(task.features);
  const routeFeatures = renderRoutePanel(task, workFeatures.length > 0);
  drawMap(task, workFeatures, routeFeatures);
  if (isAccepted(task)) loadTaskRoute(task);
}

function nextTaskAction(task) {
  if (task.status === "assigned") {
    return { label: "Начать", path: "status", body: { status: "in_progress" }, change: { status: "in_progress" } };
  }
  if (task.status !== "in_progress") return null;
  if (task.round_trip && task.route_leg !== "return") {
    return { label: "Начать обратный путь", path: "leg", body: { leg: "return" }, change: { route_leg: "return" } };
  }
  return { label: "Завершить работу", path: "status", body: { status: "completed" }, change: { status: "completed" } };
}

async function updateTask() {
  const task = selectedTask();
  const next = task && nextTaskAction(task);
  if (!next || state.updating) return;
  const session = state.session;
  state.updating = true;
  state.listRevision += 1;
  setText("action-error", "");
  renderDetail(task);
  try {
    const data = await request("/tasks/" + encodeURIComponent(task.id) + "/" + next.path, "POST", next.body);
    if (session !== state.session) return;
    const updatedTask = { ...task, ...next.change, ...data.task };
    state.tasks = state.tasks.map((item) => item === task ? updatedTask : item);
    clearList();
  } catch (error) {
    if (session !== state.session) return;
    if (error.status === 401) showLogin("Сеанс завершился. Войдите снова.");
    else if (selectedTask() === task) setText("action-error", error.message);
  } finally {
    if (state.session === session) {
      state.updating = false;
      renderViews();
      refreshTasks();
    }
  }
}

function closeMap() {
  if (map) map.remove();
  map = null;
  mapKey = null;
}

function isAccepted(task) {
  return task.status === "in_progress" || task.status === "completed";
}

function geoFeatures(features) {
  return (Array.isArray(features) ? features : [])
    .filter((feature) => feature?.type === "Feature" && typeof feature.geometry?.type === "string");
}

function routeDirection(task) {
  return task.round_trip && task.route_leg === "return" ? "return" : "outbound";
}

function renderRoutePanel(task, hasWorkFeatures) {
  const accepted = isAccepted(task);
  byId("route-panel").hidden = !accepted;
  if (!accepted) return [];

  const direction = routeDirection(task);
  const entry = routeEntries.get(String(task.id));
  const active = entry?.features?.filter((feature) => feature.properties.direction === direction) || [];
  const loading = !entry || entry.state === "loading";
  const phase = byId("route-phase");
  phase.dataset.leg = direction;
  phase.dataset.ready = String(active.length > 0);
  phase.textContent = direction === "return" ? "Обратный путь" : task.round_trip ? "Путь туда" : "Рабочий маршрут";
  byId("route-retry").hidden = loading || active.length > 0;

  const fallback = hasWorkFeatures ? " На карте показаны участки задания." : "";
  setText("route-note", loading ? "Рассчитываем маршрут…" :
    active.length ? "" : "Маршрут недоступен." + fallback);
  return active;
}

async function loadTaskRoute(task, retry = false) {
  if (!state.authenticated || pendingLogout || !isAccepted(task)) return;
  const id = String(task.id);
  const existing = routeEntries.get(id);
  if (existing && (!retry || existing.state === "loading")) return;

  const session = state.session;
  const entry = { state: "loading", features: [] };
  routeEntries.set(id, entry);
  if (retry) renderViews();
  const isCurrent = () => state.session === session && routeEntries.get(id) === entry;
  try {
    const data = await request("/tasks/" + encodeURIComponent(id) + "/route", "POST", {}, 30000);
    if (!isCurrent()) return;
    const features = data.route?.type === "FeatureCollection" ? geoFeatures(data.route.features) : [];
    entry.features = features.filter((feature) =>
      (feature.geometry.type === "LineString" || feature.geometry.type === "MultiLineString") &&
      (feature.properties?.direction === "outbound" || feature.properties?.direction === "return"));
    entry.state = entry.features.length ? "ready" : "error";
  } catch (error) {
    if (!isCurrent()) return;
    if (error.status === 401) {
      showLogin("Сеанс завершился. Войдите снова.");
      return;
    }
    entry.state = "error";
  }
  if (state.selectedId === id) renderViews();
}

function coordinatesForDirections(geometry) {
  if (!geometry) return null;
  return {
    Point: () => geometry.coordinates,
    MultiPoint: () => geometry.coordinates?.[0],
    LineString: () => geometry.coordinates?.[0],
    MultiLineString: () => geometry.coordinates?.[0]?.[0],
    GeometryCollection: () => geometry.geometries.map(coordinatesForDirections).find(Boolean),
  }[geometry.type]?.() || null;
}

function drawMap(task, workFeatures, routeFeatures) {
  const accepted = isAccepted(task);
  const direction = routeDirection(task);
  const activeRoute = routeFeatures.length > 0;
  const featuresPresent = workFeatures.length > 0 || activeRoute;
  const nextKey = JSON.stringify([task.id, accepted, direction, workFeatures, routeFeatures]);
  if (mapKey === nextKey) return;
  closeMap();
  mapKey = nextKey;
  const container = byId("task-map");
  const directions = byId("directions");
  directions.hidden = true;
  container.hidden = !featuresPresent || !window.L;
  if (!featuresPresent || !window.L) {
    setText("map-note", featuresPresent ? "Карта сейчас недоступна." : "К заданию не приложены координаты.");
    return;
  }

  setText("map-note", "");
  try {
    const localMap = window.L.map(container, { scrollWheelZoom: false, zoomControl: false });
    map = localMap;
    localMap.attributionControl.setPrefix(false);
    window.L.control.zoom({ position: "bottomright", zoomInTitle: "Приблизить", zoomOutTitle: "Отдалить" }).addTo(localMap);
    const tiles = window.L.tileLayer("https://tile.openstreetmap.org/{z}/{x}/{y}.png", {
      maxZoom: 19,
      attribution: '&copy; <a href="https://www.openstreetmap.org/copyright">OpenStreetMap</a>',
    });
    let tilesVisible = false;
    tiles.on("tileerror", () => {
      if (!tilesVisible && map === localMap) setText("map-note", "Фон карты не загрузился. Геометрия задания доступна.");
    });
    tiles.on("tileload", () => {
      tilesVisible = true;
      if (map === localMap) setText("map-note", "");
    });
    tiles.addTo(localMap);
    const workGeometry = window.L.geoJSON(workFeatures, {
      style: (feature) => feature.geometry.type.includes("Polygon")
        ? { color: "#1c6649", weight: 3, fillColor: "#65a857", fillOpacity: .2 }
        : { color: activeRoute ? "#7a8981" : "#075b47", weight: activeRoute ? 3 : 5, opacity: .86 },
      pointToLayer: (_, latLng) => window.L.circleMarker(latLng, {
        radius: 7, color: "#fff", weight: 2, fillColor: "#17664f", fillOpacity: 1,
      }),
    }).addTo(localMap);
    const routeColor = direction === "return" ? "#604189" : "#17664f";
    const routeGeometry = window.L.geoJSON(routeFeatures, {
      style: (feature) => ({
        color: routeColor, weight: 6, opacity: .95,
        dashArray: feature.properties.kind === "transfer" ? "9 8" : null,
      }),
    }).addTo(localMap);
    const bounds = window.L.latLngBounds([]);
    for (const layer of [workGeometry, routeGeometry]) {
      const layerBounds = layer.getBounds();
      if (layerBounds.isValid()) bounds.extend(layerBounds);
    }
    if (!bounds.isValid()) throw new Error("Empty map geometry");
    localMap.fitBounds(bounds, { padding: [26, 26], maxZoom: 17, animate: false });
    const navigationFeatures = activeRoute ? routeFeatures : direction === "outbound" ? workFeatures : [];
    const start = accepted && navigationFeatures.map((feature) => coordinatesForDirections(feature.geometry))
      .find((position) => Array.isArray(position) && Number.isFinite(position[0]) && Number.isFinite(position[1]) &&
        Math.abs(position[0]) <= 180 && Math.abs(position[1]) <= 90);
    if (start) {
      const [longitude, latitude] = start;
      window.L.circleMarker([latitude, longitude], {
        radius: 6, color: "#fff", weight: 2, fillColor: routeColor, fillOpacity: 1, interactive: false,
      }).addTo(localMap);
      const link = new URL("https://www.google.com/maps/dir/");
      link.searchParams.set("api", "1");
      link.searchParams.set("destination", latitude + "," + longitude);
      directions.href = link.href;
      directions.hidden = false;
    }
    window.requestAnimationFrame(() => {
      if (map === localMap) localMap.invalidateSize({ pan: false });
    });
  } catch {
    closeMap();
    mapKey = nextKey;
    container.hidden = true;
    setText("map-note", "Не удалось отобразить геометрию задания.");
  }
}

byId("session-retry").addEventListener("click", () => restoreSession());
byId("login-form").addEventListener("submit", login);
byId("sign-out").addEventListener("click", logout);
byId("list-retry").addEventListener("click", refreshTasks);
byId("list-refresh").addEventListener("click", refreshTasks);
byId("task-back").addEventListener("click", () => history.back());
byId("action-button").addEventListener("click", updateTask);
byId("route-retry").addEventListener("click", () => {
  const task = selectedTask();
  if (task) loadTaskRoute(task, true);
});
for (const button of document.querySelectorAll("[data-filter]")) {
  button.addEventListener("click", () => {
    state.filter = button.dataset.filter;
    renderList();
  });
}
window.addEventListener("popstate", () => {
  if (!state.authenticated) return;
  state.selectedId = history.state?.workerTask ?? null;
  setText("action-error", "");
  renderViews(true);
});
window.addEventListener("online", () => {
  if (state.authenticated) refreshTasks();
  else if (!byId("session-loading").hidden) restoreSession();
});
document.addEventListener("visibilitychange", () => {
  if (!document.hidden) refreshTasks();
});
window.setInterval(() => {
  if (!document.hidden) refreshTasks();
}, 12000);

restoreSession();
