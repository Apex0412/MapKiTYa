"use strict";

const byId = (id) => document.getElementById(id);
const usernamePattern = /^[a-z0-9][a-z0-9._-]{2,63}$/;
const expiredSession = "Сеанс завершился. Войдите снова.";
const statusLabels = {
  assigned: "Назначено",
  in_progress: "В работе",
  completed: "Завершено",
};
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
let pendingTaskUpdate;
let pendingLogout;
let loginMode = "password";
let profile;
let profileRevision = 0;
let savingProfile = false;
let map;
let mapKey;

class RequestError extends Error {
  constructor(message, status, code) {
    super(message);
    this.status = status;
    this.code = code;
  }
}

async function request(path, method = "GET", body) {
  const controller = new AbortController();
  const timeout = window.setTimeout(() => controller.abort(), 10000);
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
      throw new RequestError(message, response.status, data?.error_code);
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

function setPasswordVisibility(button, visible) {
  byId(button.dataset.passwordToggle).type = visible ? "text" : "password";
  button.querySelector(".toggle-label").textContent = visible ? "Скрыть" : "Показать";
}

function clearInput(id) {
  const input = byId(id);
  input.value = "";
  const toggle = document.querySelector(`[data-password-toggle="${id}"]`);
  if (toggle) setPasswordVisibility(toggle, false);
}

function fieldError(messageId, fieldId, message) {
  setText(messageId, message);
  byId(fieldId).setAttribute("aria-invalid", "true");
  byId(fieldId).focus();
}

function clearErrors(formId, ...messages) {
  for (const field of byId(formId).querySelectorAll("[aria-invalid]")) {
    field.removeAttribute("aria-invalid");
  }
  for (const id of messages) setText(id, "");
}

function setLoginMode(mode, focus = false) {
  loginMode = mode;
  const codeMode = mode === "code";
  byId("login-credentials").hidden = codeMode;
  byId("login-username").disabled = codeMode;
  byId("login-password").disabled = codeMode;
  byId("login-code-field").hidden = !codeMode;
  byId("code").disabled = !codeMode;
  byId("login-switch").textContent = codeMode ? "Войти с логином и паролем" : "Войти по коду доступа";
  byId("login-description").textContent = codeMode
    ? "Введите код доступа, который вы получили от диспетчера."
    : "Войдите, чтобы открыть свои задания.";
  clearErrors("login-form", "login-error");
  clearInput("login-password");
  clearInput("code");
  if (focus) byId(codeMode ? "code" : "login-username").focus();
}

function resetWorker() {
  state.session += 1;
  state.authenticated = false;
  state.tasks = [];
  state.selectedId = null;
  state.filter = "active";
  state.listPhase = "loading";
  state.updating = false;
  pendingRefresh = null;
  pendingTaskUpdate = null;
  closeProfile();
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
  byId("login-username").value = "";
  setLoginMode("password");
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
  const button = byId("login-submit");
  if (button.disabled) return;
  clearErrors("login-form", "login-error");
  const codeMode = loginMode === "code";
  let credentials;
  if (codeMode) {
    const code = byId("code").value.trim();
    if (!code) return fieldError("login-error", "code", "Введите код доступа.");
    credentials = { code };
  } else {
    const username = byId("login-username").value.trim().toLowerCase();
    const password = byId("login-password").value;
    if (!username) return fieldError("login-error", "login-username", "Введите логин.");
    if (!password) return fieldError("login-error", "login-password", "Введите пароль.");
    credentials = { username, password };
  }
  button.disabled = true;
  button.textContent = "Входим…";
  byId("login-switch").disabled = true;
  try {
    await request("/login", "POST", credentials);
    clearInput("login-password");
    clearInput("code");
    await restoreSession(true);
  } catch (error) {
    if (error.status === 401) {
      const field = codeMode ? "code" : "login-password";
      fieldError("login-error", field, codeMode ? "Неверный код доступа." : "Неверный логин или пароль.");
    } else {
      setText("login-error", error.message);
    }
  } finally {
    button.disabled = false;
    button.textContent = "Войти";
    byId("login-switch").disabled = false;
  }
}

function closeProfile() {
  profileRevision += 1;
  profile = null;
  const dialog = byId("profile-dialog");
  if (dialog.open) dialog.close();
  setProfileBusy(false);
  byId("profile-form").reset();
  clearInput("profile-password");
  clearInput("profile-current");
}

async function loadProfile() {
  const revision = ++profileRevision;
  byId("profile-form").hidden = true;
  byId("profile-retry").hidden = true;
  setText("profile-load-error", "");
  setText("profile-loading", "Загружаем профиль…");
  try {
    const data = await request("/profile");
    if (profileRevision !== revision) return;
    renderProfile(data.profile);
    byId("profile-form").hidden = false;
  } catch (error) {
    if (profileRevision !== revision) return;
    if (error.status === 401 || error.status === 403) {
      showLogin(expiredSession);
      return;
    }
    setText("profile-load-error", error.message);
    byId("profile-retry").hidden = false;
  } finally {
    if (profileRevision === revision) setText("profile-loading", "");
  }
}

function renderProfile(updated) {
  profile = updated;
  byId("profile-name").value = updated.name;
  byId("profile-username").value = updated.username ?? "";
  const codeMode = updated.credential_mode === "code";
  byId("profile-proof-label").textContent = codeMode ? "Текущий код доступа" : "Текущий пароль";
  byId("profile-current").autocomplete = codeMode ? "one-time-code" : "current-password";
  byId("profile-current-toggle-label").textContent = codeMode ? " текущий код доступа" : " текущий пароль";
  clearInput("profile-password");
  clearInput("profile-current");
  clearErrors("profile-form", "profile-error", "profile-saved");
  updateProfileProof();
}

function profileChanges() {
  const name = byId("profile-name").value.trim();
  const username = byId("profile-username").value.trim().toLowerCase();
  const password = byId("profile-password").value;
  return {
    ...(name === profile.name ? {} : { name }),
    ...(username === (profile.username ?? "") ? {} : { username }),
    ...(password ? { password } : {}),
  };
}

function updateProfileProof() {
  const changes = profileChanges();
  const requiresProof = "username" in changes || "password" in changes;
  byId("profile-proof").hidden = !requiresProof;
  byId("profile-current").required = requiresProof;
  byId("profile-code-hint").hidden = !(changes.password && profile.credential_mode === "code");
  if (!requiresProof) clearInput("profile-current");
}

function setProfileBusy(busy) {
  savingProfile = busy;
  byId("profile-save").disabled = busy;
  byId("profile-save").textContent = busy ? "Сохраняем…" : "Сохранить";
  byId("profile-close").disabled = busy;
  const dialog = byId("profile-dialog");
  for (const input of dialog.querySelectorAll("input")) input.readOnly = busy;
  for (const button of dialog.querySelectorAll("[data-password-toggle]")) button.disabled = busy;
}

async function saveProfile(event) {
  event.preventDefault();
  if (!profile || savingProfile) return;
  clearErrors("profile-form", "profile-error", "profile-saved");
  const changes = profileChanges();
  const username = changes.username ?? profile.username;
  if (changes.name === "") {
    return fieldError("profile-error", "profile-name", "Введите имя.");
  }
  if (changes.name && Array.from(changes.name).length > 100) {
    return fieldError("profile-error", "profile-name", "Имя может содержать до 100 знаков.");
  }
  if (("username" in changes || changes.password) && !usernamePattern.test(username ?? "")) {
    return fieldError("profile-error", "profile-username", "Введите логин по указанным правилам.");
  }
  if (changes.password) {
    const length = Array.from(changes.password).length;
    if (length < 8 || length > 128) {
      return fieldError("profile-error", "profile-password", "Пароль должен содержать от 8 до 128 знаков.");
    }
  }
  if (!Object.keys(changes).length) {
    setText("profile-saved", "Изменений нет.");
    return;
  }
  const codeMode = profile.credential_mode === "code";
  if ("username" in changes || changes.password) {
    const proof = byId("profile-current").value;
    if (codeMode ? !proof.trim() : !proof) {
      return fieldError("profile-error", "profile-current",
        codeMode ? "Введите текущий код доступа." : "Введите текущий пароль.");
    }
    changes[codeMode ? "current_code" : "current_password"] = codeMode ? proof.trim() : proof;
  }
  const revision = profileRevision;
  setProfileBusy(true);
  try {
    // A password change refreshes the session cookie. Drain requests using the old cookie first.
    await Promise.allSettled([pendingRefresh, pendingTaskUpdate]);
    if (profileRevision !== revision) return;
    const data = await request("/profile", "PATCH", changes);
    if (profileRevision !== revision) return;
    renderProfile(data.profile);
    setText("worker-name", profile.name);
    setText("profile-saved", "Профиль сохранён.");
  } catch (error) {
    if (profileRevision !== revision) return;
    if (error.code === "current_credential_incorrect") {
      fieldError("profile-error", "profile-current", codeMode ? "Неверный код доступа." : "Неверный текущий пароль.");
    } else if (error.status === 401 || error.status === 403) {
      showLogin(expiredSession);
    } else if (error.status === 409) {
      fieldError("profile-error", "profile-username", "Этот логин уже занят.");
    } else {
      setText("profile-error", error.message);
    }
  } finally {
    if (profileRevision === revision) {
      setProfileBusy(false);
      refreshTasks();
    }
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
    byId("login-username").focus();
  } catch (error) {
    if (error.status === 401) showLogin();
    else setText("app-notice", error.message);
  } finally {
    pendingLogout = null;
    button.disabled = false;
  }
}

function refreshTasks() {
  if (!state.authenticated || state.updating || savingProfile || pendingLogout || pendingRefresh) return;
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
        clearList();
      }
      state.listPhase = "ready";
      renderViews();
    } catch (error) {
      if (!appliesToCurrentList()) return;
      if (error.status === 401) {
        showLogin(expiredSession);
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
  byId("work-stage").hidden = task.status !== "in_progress";
  const phase = byId("work-phase");
  const returning = task.route_leg === "return";
  phase.dataset.leg = returning ? "return" : "outbound";
  setText("work-phase", task.round_trip ? (returning ? "Обратный путь" : "Путь туда") : "");
  drawMap(task);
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
  if (!next || state.updating || savingProfile) return;
  const session = state.session;
  state.updating = true;
  state.listRevision += 1;
  setText("action-error", "");
  renderDetail(task);
  pendingTaskUpdate = request("/tasks/" + encodeURIComponent(task.id) + "/" + next.path, "POST", next.body);
  try {
    const data = await pendingTaskUpdate;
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
      pendingTaskUpdate = null;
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

function drawMap(task) {
  const features = (Array.isArray(task.features) ? task.features : [])
    .filter((feature) => feature?.type === "Feature" && typeof feature.geometry?.type === "string");
  const nextKey = JSON.stringify([task.id, features]);
  if (mapKey === nextKey) return;
  closeMap();
  mapKey = nextKey;
  const container = byId("task-map");
  container.hidden = !features.length || !window.L;
  if (!features.length || !window.L) {
    setText("map-note", features.length ? "Карта сейчас недоступна." : "К заданию не приложены координаты.");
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
    const workGeometry = window.L.geoJSON(features, {
      style: (feature) => feature.geometry.type.includes("Polygon")
        ? { color: "#1c6649", weight: 3, fillColor: "#65a857", fillOpacity: .2 }
        : { color: "#075b47", weight: 5, opacity: .86 },
      pointToLayer: (_, latLng) => window.L.circleMarker(latLng, {
        radius: 7, color: "#fff", weight: 2, fillColor: "#17664f", fillOpacity: 1,
      }),
    }).addTo(localMap);
    const bounds = workGeometry.getBounds();
    if (!bounds.isValid()) throw new Error("Empty map geometry");
    localMap.fitBounds(bounds, { padding: [26, 26], maxZoom: 17, animate: false });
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
byId("login-form").addEventListener("input", () => clearErrors("login-form", "login-error"));
byId("login-switch").addEventListener("click", () => {
  setLoginMode(loginMode === "code" ? "password" : "code", true);
});
for (const button of document.querySelectorAll("[data-password-toggle]")) {
  const input = byId(button.dataset.passwordToggle);
  button.addEventListener("click", () => setPasswordVisibility(button, input.type === "password"));
}
byId("profile-open").addEventListener("click", () => {
  if (!state.authenticated || pendingLogout) return;
  byId("profile-dialog").showModal();
  loadProfile();
});
byId("profile-close").addEventListener("click", closeProfile);
byId("profile-dialog").addEventListener("cancel", (event) => {
  event.preventDefault();
  if (!savingProfile) closeProfile();
});
byId("profile-retry").addEventListener("click", loadProfile);
byId("profile-form").addEventListener("input", () => {
  clearErrors("profile-form", "profile-error", "profile-saved");
  updateProfileProof();
});
byId("profile-form").addEventListener("submit", saveProfile);
byId("sign-out").addEventListener("click", logout);
byId("list-retry").addEventListener("click", refreshTasks);
byId("list-refresh").addEventListener("click", refreshTasks);
byId("task-back").addEventListener("click", () => history.back());
byId("action-button").addEventListener("click", updateTask);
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
