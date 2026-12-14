"use strict";

const byId = (id) => document.getElementById(id);
const statusNames = {
  assigned: "Назначено",
  in_progress: "В работе",
  completed: "Выполнено",
};
const apiMessages = {
  "Sign in to continue.": "Войдите в диспетчерскую.",
  "The dispatcher password is incorrect.": "Неверный пароль диспетчера.",
  "Too many attempts. Try again in a few minutes.": "Слишком много попыток. Повторите через несколько минут.",
  "Executor not found.": "Исполнитель не найден. Обновите страницу и выберите его снова.",
  "One or more executors were not found.": "Не все исполнители найдены. Обновите страницу и выберите исполнителей снова.",
  "OpenStreetMap roads are temporarily unavailable.": "Дорожные данные OpenStreetMap временно недоступны.",
  "The OpenStreetMap road query timed out.": "OpenStreetMap не ответил вовремя. Попробуйте ещё раз.",
  "Name must use at most 100 characters.": "Имя не может быть длиннее 100 символов.",
  "Enter name.": "Введите имя исполнителя.",
};
const roadStyle = { color: "#325785", weight: 5, opacity: .73, className: "road-segment" };
const selectedRoadStyle = { color: "#2455ec", fillColor: "#527bfa", weight: 6, opacity: 1, fillOpacity: .2 };
const issuedRoadStyle = { color: "#007f91", fillColor: "#06a7ab", weight: 6, opacity: 1, fillOpacity: .18, dashArray: "9 5" };
const casingStyle = { color: "#fff", weight: 11, opacity: .96, fill: false };
const drawingStyle = { pane: "dispatch-drawing", interactive: false, color: "#008792", weight: 4, fillColor: "#18b9ac", fillOpacity: .21 };
const selectionRules = new Intl.PluralRules("ru");
const defaultMapHelp = "Загрузите дороги для текущей области и нажмите на нужные участки.";
const state = {
  map: null,
  mode: "select",
  view: "compose",
  roads: null,
  selection: new Map(),
  selectionLayer: null,
  selectionCasing: null,
  drawingLayer: null,
  drawingPreview: null,
  roadSearch: null,
  roadHighlight: null,
  roadHighlightCasing: null,
  roadHighlightTimer: null,
  inspectionLayer: null,
  inspectionCasing: null,
  points: [],
  executors: [],
  executorRevision: 0,
  tasks: [],
  inspectedTask: null,
  roadLoading: false,
  sessionGeneration: 0,
  planRevision: 0,
  plan: null,
  savingPlan: false,
  managedExecutor: null,
  savingExecutor: false,
  needsReplacement: false,
  estimateRequested: false,
  estimateKey: null,
  estimateTimer: null,
  estimateController: null,
};

async function request(path, payload, method = "POST", signal) {
  const options = { headers: { Accept: "application/json" }, signal };
  if (payload !== undefined) {
    options.method = method;
    options.headers["Content-Type"] = "application/json";
    options.body = JSON.stringify(payload);
  }
  const response = await fetch(path, options).catch(() => {
    throw new Error("Нет связи с сервером. Проверьте подключение.");
  });
  const data = await response.json().catch(() => ({}));
  if (!response.ok || data.ok === false) {
    const detail = [data.error, data.message].find((item) => typeof item === "string");
    throw Object.assign(new Error(apiMessages[detail] || detail || `Ошибка сервера (${response.status})`), {
      status: response.status,
      data,
    });
  }
  return data;
}

function message(element, value, isError = false) {
  element.textContent = value;
  element.dataset.error = String(isError);
}

const mapMessage = (value, isError) => message(byId("map-message"), value, isError);

function button(text, className, onClick) {
  const element = document.createElement("button");
  element.type = "button";
  element.textContent = text;
  element.className = className;
  element.addEventListener("click", onClick);
  return element;
}

function initializeMap() {
  if (!window.L) {
    mapMessage("Карта недоступна. Не удалось загрузить Leaflet.", true);
    for (const control of byId("map-toolbar").querySelectorAll("button")) {
      control.disabled = true;
    }
    return;
  }
  state.map = L.map("map", { zoomControl: false, worldCopyJump: true }).setView([54.9155, 37.416], 18);
  L.control.zoom({ position: "bottomright", zoomInTitle: "Приблизить", zoomOutTitle: "Отдалить" })
    .addTo(state.map);
  L.tileLayer("https://tile.openstreetmap.org/{z}/{x}/{y}.png", {
    maxZoom: 19,
    attribution: '&copy; <a href="https://www.openstreetmap.org/copyright">OpenStreetMap contributors</a>',
  }).addTo(state.map);
  for (const [name, order] of Object.entries({
    "dispatch-roads": 410, "dispatch-found-casing": 413, "dispatch-found": 414,
    "dispatch-selection-casing": 419, "dispatch-selection": 420,
    "dispatch-drawing": 430, "dispatch-inspection-casing": 439, "dispatch-inspection": 440,
  })) state.map.createPane(name).style.zIndex = order;
  state.roads = L.geoJSON(null, {
    pane: "dispatch-roads",
    style: roadStyle,
    onEachFeature: bindRoad,
  }).addTo(state.map);
  state.roadHighlightCasing = L.geoJSON(null, {
    pane: "dispatch-found-casing", interactive: false,
    style: { color: "#b6fff5", weight: 17, opacity: .91 },
  }).addTo(state.map);
  state.roadHighlight = L.geoJSON(null, {
    pane: "dispatch-found", interactive: false,
    style: { color: "#007d8c", weight: 8, opacity: 1 },
  }).addTo(state.map);
  state.selectionCasing = L.geoJSON(null, {
    pane: "dispatch-selection-casing", interactive: false, style: casingStyle,
  }).addTo(state.map);
  state.selectionLayer = L.geoJSON(null, {
    pane: "dispatch-selection", interactive: false, style: selectedRoadStyle,
  }).addTo(state.map);
  state.drawingPreview = L.polyline([], {
    ...drawingStyle, weight: 3, opacity: .72, dashArray: "5 7",
  }).addTo(state.map);
  state.drawingLayer = L.layerGroup().addTo(state.map);
  state.inspectionCasing = L.geoJSON(null, {
    pane: "dispatch-inspection-casing", interactive: false, style: casingStyle,
    filter: (feature) => !["Point", "MultiPoint"].includes(feature.geometry?.type),
  }).addTo(state.map);
  state.inspectionLayer = L.geoJSON(null, {
    pane: "dispatch-inspection", interactive: false, style: issuedRoadStyle,
  }).addTo(state.map);
  state.map.on("click", (event) => {
    if (state.view === "compose" && state.mode !== "select") addPoint(event.latlng);
  });
  state.map.on("mousemove", (event) => updateDrawingPreview(event.latlng));
  state.map.on("mouseout", () => updateDrawingPreview());
  state.roadSearch = createRoadSearch();
  byId("map").addEventListener("keydown", drawingKeyboard);
  new ResizeObserver(() => state.map.invalidateSize({ pan: false })).observe(byId("map"));
}

function roadName(feature) {
  const properties = feature.properties || {};
  return properties.name || (properties.ref && `Дорога ${properties.ref}`) || "Дорожный участок";
}

function roadKey(feature) {
  return String(feature.id ?? feature.properties?.id ?? JSON.stringify(feature.geometry));
}

function canSelectRoads() {
  return state.mode === "select" && state.view === "compose";
}

function streetKey(value) {
  return value.normalize("NFKC").toLocaleLowerCase("ru").replace(/ё/g, "е").replace(/[.,]/g, " ").trim().replace(/\s+/g, " ");
}

function clearRoadHighlight() {
  clearTimeout(state.roadHighlightTimer);
  state.roadHighlightTimer = null;
  state.roadHighlight?.clearLayers();
  state.roadHighlightCasing?.clearLayers();
}

function showFoundStreet(street) {
  clearRoadHighlight();
  state.roadHighlightCasing.addData(street.features);
  state.roadHighlight.addData(street.features);
  fitBounds(state.roadHighlight.getBounds(), 18);
  state.roadHighlightTimer = setTimeout(clearRoadHighlight, 9000);
  mapMessage(`Найдена улица «${street.name}».`);
}

function createRoadSearch() {
  const wrapper = document.createElement("div");
  wrapper.className = "road-search";
  wrapper.hidden = true;
  const toggle = button("", "road-search-toggle", () => {
    if (wrapper.dataset.expanded === "true") close();
    else {
      setExpanded(true);
      input.focus();
    }
  });
  toggle.setAttribute("aria-label", "Найти улицу");
  toggle.title = "Найти улицу";
  toggle.setAttribute("aria-controls", "road-search-field");
  toggle.setAttribute("aria-expanded", "false");
  const field = document.createElement("div");
  field.className = "road-search-field";
  field.id = "road-search-field";
  const icon = document.createElement("span");
  icon.className = "road-search-icon";
  icon.setAttribute("aria-hidden", "true");
  const input = document.createElement("input");
  input.type = "search";
  input.id = "road-search-input";
  input.placeholder = "Найти улицу";
  input.maxLength = 160;
  input.autocomplete = "off";
  input.setAttribute("aria-label", "Поиск среди загруженных улиц");
  input.setAttribute("role", "combobox");
  input.setAttribute("aria-autocomplete", "list");
  input.setAttribute("aria-expanded", "false");
  input.setAttribute("aria-controls", "road-search-results");
  const popup = document.createElement("div");
  popup.className = "road-search-popup";
  popup.hidden = true;
  const list = document.createElement("ul");
  list.id = "road-search-results";
  list.setAttribute("role", "listbox");
  list.setAttribute("aria-label", "Загруженные улицы");
  const empty = document.createElement("p");
  empty.setAttribute("role", "status");
  empty.textContent = "Улица не найдена среди загруженных дорог.";
  popup.append(list, empty);
  field.append(icon, input, popup);
  wrapper.append(toggle, field);
  const controls = byId("load-controls");
  const fileButton = byId("load-local");
  controls.insertBefore(wrapper, fileButton?.parentElement === controls ? fileButton : null);

  let streets = [];
  let matches = [];
  let active = -1;
  const collator = new Intl.Collator("ru", { numeric: true });

  function setExpanded(value) {
    wrapper.dataset.expanded = String(value);
    toggle.setAttribute("aria-expanded", String(value));
  }

  function highlight(index) {
    active = index;
    for (const [position, option] of Array.from(list.children).entries()) {
      option.setAttribute("aria-selected", String(position === active));
    }
    if (active < 0) input.removeAttribute("aria-activedescendant");
    else input.setAttribute("aria-activedescendant", list.children[active].id);
  }

  function close() {
    popup.hidden = true;
    input.setAttribute("aria-expanded", "false");
    highlight(-1);
    setExpanded(false);
  }

  function choose(index) {
    const street = matches[index];
    if (!street || !canSelectRoads()) return;
    input.value = street.name;
    close();
    showFoundStreet(street);
    if (toggle.getClientRects().length) toggle.focus();
    else input.select();
  }

  function search() {
    const query = streetKey(input.value);
    if (!query) {
      matches = [];
      popup.hidden = true;
      input.setAttribute("aria-expanded", "false");
      highlight(-1);
      return;
    }
    const tokens = query.split(" ");
    const rank = (key) => key === query ? 0 : key.startsWith(query) ? 1 : 2;
    matches = streets.filter((street) => tokens.every((token) => street.key.includes(token)))
      .sort((a, b) => rank(a.key) - rank(b.key) || collator.compare(a.name, b.name)).slice(0, 6);
    list.replaceChildren();
    for (const [index, street] of matches.entries()) {
      const option = document.createElement("li");
      option.id = `road-search-option-${index}`;
      option.setAttribute("role", "option");
      option.textContent = street.name;
      option.addEventListener("click", () => choose(index));
      option.addEventListener("mousedown", (event) => event.preventDefault());
      list.appendChild(option);
    }
    popup.hidden = false;
    list.hidden = matches.length === 0;
    empty.hidden = matches.length > 0;
    input.setAttribute("aria-expanded", String(matches.length > 0));
    highlight(matches.length ? 0 : -1);
    const box = field.getBoundingClientRect();
    popup.dataset.above = String(box.bottom + popup.offsetHeight + 12 > window.innerHeight && box.top > popup.offsetHeight);
  }

  input.addEventListener("input", search);
  input.addEventListener("focus", search);
  input.addEventListener("keydown", (event) => {
    if (event.isComposing) return;
    if (event.key === "Escape") {
      event.preventDefault();
      close();
      if (toggle.getClientRects().length) toggle.focus();
    } else if (event.key === "ArrowDown" || event.key === "ArrowUp") {
      const wasClosed = popup.hidden;
      if (wasClosed) search();
      if (!matches.length) return;
      event.preventDefault();
      const delta = event.key === "ArrowUp" ? -1 : 1;
      if (!wasClosed || delta < 0) highlight((active + delta + matches.length) % matches.length);
      list.children[active].scrollIntoView({ block: "nearest" });
    } else if (event.key === "Enter" && !popup.hidden && active >= 0) {
      event.preventDefault();
      choose(active);
    }
  });
  wrapper.addEventListener("focusout", (event) => {
    if (event.relatedTarget && !wrapper.contains(event.relatedTarget)) close();
  });
  document.addEventListener("pointerdown", (event) => {
    if (!wrapper.contains(event.target)) close();
  });

  function refreshVisibility() {
    wrapper.hidden = streets.length === 0 || !canSelectRoads();
    if (wrapper.hidden) close();
  }

  return {
    refreshVisibility,
    replaceRoads(features) {
      const byName = new Map();
      for (const feature of features) {
        const name = feature.properties?.name;
        if (typeof name !== "string" || !name.trim() || /^OSM road \d+$/i.test(name.trim())) continue;
        const key = streetKey(name);
        if (!byName.has(key)) byName.set(key, { key, name: name.trim(), features: [] });
        byName.get(key).features.push(feature);
      }
      streets = Array.from(byName.values());
      input.value = "";
      close();
      clearRoadHighlight();
      refreshVisibility();
    },
  };
}

function roadTooltip(feature, key) {
  const label = document.createElement("div");
  const title = document.createElement("strong");
  title.textContent = roadName(feature);
  const instruction = document.createElement("span");
  instruction.textContent = state.selection.has(key) ? "Нажмите, чтобы убрать" : "Нажмите, чтобы добавить";
  label.append(title, instruction);
  return label;
}

function selectedCountText() {
  const count = state.selection.size;
  const unit = { one: "участок", few: "участка", many: "участков" }[selectionRules.select(count)] ?? "участка";
  return `${unit === "участок" ? "Выбран" : "Выбрано"} ${count} ${unit}.`;
}

function bindRoad(feature, layer) {
  const key = `road:${roadKey(feature)}`;
  const highlight = () => {
    if (!canSelectRoads()) return;
    layer.setStyle({ color: "#2455ec", weight: 8, opacity: .94 });
    layer.setTooltipContent(roadTooltip(feature, key));
    if (!layer.isTooltipOpen()) layer.openTooltip();
  };
  const unhighlight = () => {
    layer.setStyle(canSelectRoads() ? roadStyle : { ...roadStyle, opacity: .26 });
    layer.closeTooltip();
  };
  layer.bindTooltip(() => roadTooltip(feature, key), { sticky: true, className: "dispatch-road-tooltip" });
  const toggle = () => {
    if (!canSelectRoads()) return;
    if (state.selection.has(key)) {
      state.selection.delete(key);
    } else {
      state.selection.set(key, { feature, label: roadName(feature) });
    }
    renderSelection();
    if (layer.isTooltipOpen()) highlight();
    mapMessage(selectedCountText());
  };
  layer.on("click", toggle);
  layer.on("mouseover", highlight);
  layer.on("mouseout", unhighlight);
  layer.on("add", () => {
    const path = layer.getElement();
    if (!path) return;
    path.setAttribute("tabindex", "0");
    path.setAttribute("role", "button");
    path.setAttribute("aria-label", roadName(feature));
    path.onfocus = highlight;
    path.onblur = unhighlight;
    path.onkeydown = (event) => {
      if (event.key !== "Enter" && event.key !== " ") return;
      event.preventDefault();
      event.stopPropagation();
      toggle();
    };
  });
}

function unobstructedMapPadding() {
  const canvas = byId("map").getBoundingClientRect();
  let left = 20, right = 20, top = 26, bottom = 28;
  const controls = [
    [document.querySelector(".topbar"), "top"],
    [document.querySelector(".map-chrome"), "left"],
    [byId(state.view === "compose" ? "compose-panel" : "tasks-panel"), "right"],
    [document.querySelector(".map-footer"), "bottom"],
  ];
  for (const [element, edge] of controls) {
    const rect = element?.getBoundingClientRect();
    if (!rect?.width || !rect.height || rect.left >= canvas.right || rect.right <= canvas.left
      || rect.top >= canvas.bottom || rect.bottom <= canvas.top) continue;
    let side = edge;
    if (edge === "top" && rect.height > canvas.height * .45 && rect.width < canvas.width * .52) side = "left";
    if (edge === "right" && rect.width > canvas.width * .52 && rect.bottom > canvas.top + canvas.height * .65) side = "bottom";
    if (side === "left") left = Math.max(left, rect.right - canvas.left + 22);
    if (side === "right") right = Math.max(right, canvas.right - rect.left + 22);
    if (side === "top") top = Math.max(top, rect.bottom - canvas.top + 14);
    if (side === "bottom") bottom = Math.max(bottom, canvas.bottom - rect.top + 18);
  }
  // Leave a workable viewport even when optional panels are expanded on a narrow display.
  const horizontalScale = Math.min(1, Math.max(0, canvas.width - 112) / (left + right));
  const verticalScale = Math.min(1, Math.max(0, canvas.height - 112) / (top + bottom));
  return {
    paddingTopLeft: [left * horizontalScale, top * verticalScale],
    paddingBottomRight: [right * horizontalScale, bottom * verticalScale],
  };
}

function fitBounds(bounds, maxZoom = 17) {
  if (!state.map || !bounds?.isValid()) return;
  state.map.fitBounds(bounds, {
    ...unobstructedMapPadding(), maxZoom,
    animate: !window.matchMedia("(prefers-reduced-motion: reduce)").matches,
  });
}

function updateRoadAccessibility() {
  const active = canSelectRoads();
  state.roads?.eachLayer((layer) => {
    const path = layer.getElement();
    if (!path) return;
    const tabIndex = active ? "0" : "-1";
    const pressed = String(state.selection.has(`road:${roadKey(layer.feature)}`));
    if (path.getAttribute("tabindex") !== tabIndex) path.setAttribute("tabindex", tabIndex);
    if (path.getAttribute("aria-pressed") !== pressed) path.setAttribute("aria-pressed", pressed);
    if (path.classList.contains("road-segment-muted") !== !active) {
      path.classList.toggle("road-segment-muted", !active);
      layer.setStyle(active ? roadStyle : { ...roadStyle, opacity: .26 });
      if (!active) layer.closeTooltip();
    }
  });
}

function renderSelection() {
  const list = byId("selection-list");
  list.replaceChildren();
  state.selectionCasing?.clearLayers();
  state.selectionLayer?.clearLayers();
  for (const [key, entry] of state.selection) {
    state.selectionCasing?.addData(entry.feature);
    state.selectionLayer?.addData(entry.feature);
    const row = document.createElement("li");
    const show = button(entry.label, "text-button", () => {
      fitBounds(L.geoJSON(entry.feature).getBounds());
    });
    show.title = entry.label;
    show.setAttribute("aria-label", `Показать на карте: ${entry.label}`);
    const remove = button("×", "icon-button", () => {
      state.selection.delete(key);
      renderSelection();
      mapMessage(selectedCountText());
      (list.querySelector(".icon-button") || byId("executor")).focus();
    });
    remove.setAttribute("aria-label", `Убрать из задания: ${entry.label}`);
    row.append(show, remove);
    list.appendChild(row);
  }
  const noSelection = state.selection.size === 0;
  byId("selection-count").textContent = state.selection.size;
  byId("fold-count").textContent = state.selection.size;
  byId("empty-selection").hidden = !noSelection;
  byId("clear-selection").hidden = noSelection;
  byId("fit-selection").hidden = noSelection || state.view !== "compose";
  byId("submit-task").disabled = noSelection || byId("task-form").dataset.sending === "true";
  byId("open-plan").disabled = noSelection || byId("task-form").dataset.sending === "true";
  updateRoadAccessibility();
  refreshEstimate();
}

function cancelPendingEstimate() {
  clearTimeout(state.estimateTimer);
  state.estimateTimer = null;
  state.estimateController?.abort();
  state.estimateController = null;
}

function estimatedDuration(seconds) {
  if (seconds <= 0) return "0 мин";
  if (seconds < 60) return "Менее 1 мин";
  const minutes = Math.round(seconds / 60);
  const hours = Math.floor(minutes / 60);
  const remainder = minutes % 60;
  if (!hours) return `${minutes} мин`;
  return remainder ? `${hours} ч ${remainder} мин` : `${hours} ч`;
}

function showEstimate(estimate) {
  byId("estimate-work").textContent = estimatedDuration(estimate.work_seconds);
  byId("estimate-transfers").textContent = estimatedDuration(estimate.transfer_seconds);
  byId("estimate-total").textContent = estimatedDuration(estimate.total_seconds);
  byId("estimate-metrics").hidden = false;
  byId("estimate-source").hidden = false;
  byId("estimate-time").hidden = true;
  const speed = new Intl.NumberFormat("ru-RU").format(estimate.work_speed_kmh ?? 0);
  const basis = {
    osrm: "Работа и переезды по дорожной сети.",
    working_speed: `Работа со скоростью ${speed} км/ч. Переезды по дорожной сети.`,
    mixed: `Часть работ по дорожной сети, остальные из расчёта ${speed} км/ч.`,
  };
  const trip = estimate.round_trip ? " С учётом возврата." : "";
  message(byId("estimate-message"), `${basis[estimate.work_basis] ?? "Приблизительное время."}${trip}`);
}

function refreshEstimate(immediate = false) {
  const features = Array.from(state.selection.values(), (entry) => entry.feature);
  const button = byId("estimate-time");
  const feedback = byId("estimate-message");
  const onlyLines = features.length && features.every((feature) => ["LineString", "MultiLineString"].includes(feature.geometry?.type));
  if (!onlyLines) {
    cancelPendingEstimate();
    state.estimateKey = null;
    if (!features.length) state.estimateRequested = false;
    button.hidden = false;
    button.disabled = true;
    byId("estimate-metrics").hidden = true;
    byId("estimate-source").hidden = true;
    message(feedback, features.length ? "Оценка доступна для линий и дорожных участков. Уберите зоны." : "");
    return;
  }
  if (immediate) state.estimateRequested = true;
  if (!state.estimateRequested) {
    button.disabled = false;
    message(feedback, "");
    return;
  }
  const draft = { features, round_trip: byId("round-trip").checked };
  const key = JSON.stringify(draft);
  if (!immediate && key === state.estimateKey) return;
  cancelPendingEstimate();
  state.estimateKey = key;
  button.hidden = false;
  button.disabled = true;
  byId("estimate-metrics").hidden = true;
  byId("estimate-source").hidden = true;
  message(feedback, "Рассчитываем время работы и переездов…");
  state.estimateTimer = setTimeout(async () => {
    state.estimateTimer = null;
    const controller = new AbortController();
    state.estimateController = controller;
    try {
      const { estimate } = await request("/api/dispatch/estimate", draft, "POST", controller.signal);
      if (state.estimateController === controller) showEstimate(estimate);
    } catch (error) {
      if (state.estimateController !== controller) return;
      const detail = error.status === 503
        ? "Дорожный сервис временно недоступен. Повторите расчёт."
        : "Не удалось оценить время. Проверьте участки или повторите расчёт.";
      message(feedback, detail, true);
      button.disabled = false;
    } finally {
      if (state.estimateController === controller) state.estimateController = null;
    }
  }, immediate ? 0 : 550);
}

byId("estimate-time").addEventListener("click", () => refreshEstimate(true));
byId("round-trip").addEventListener("change", () => refreshEstimate());
byId("task-form").addEventListener("reset", () => {
  byId("selection-review").open = false;
  byId("compose-instructions").open = false;
});

function setMode(mode) {
  if (state.mode === mode) return;
  state.mode = mode;
  state.points = [];
  const drawing = mode !== "select";
  for (const control of document.querySelectorAll("[data-mode]")) {
    control.setAttribute("aria-pressed", String(control.dataset.mode === mode));
  }
  byId("map").classList.toggle("drawing", drawing);
  byId("map").dataset.drawingMode = drawing ? mode : "";
  byId("draw-controls").hidden = !drawing;
  byId("load-controls").hidden = drawing;
  state.roadSearch?.refreshVisibility();
  if (drawing) clearRoadHighlight();
  if (drawing) state.map?.doubleClickZoom.disable();
  else state.map?.doubleClickZoom.enable();
  byId("map-help").textContent = drawing
    ? "Нажимайте на карту для добавления точек. Enter ставит точку в центре, Shift + Enter завершает, Esc отменяет."
    : defaultMapHelp;
  updateRoadAccessibility();
  renderDrawing();
}

function drawingKeyboard(event) {
  if (event.target !== byId("map") || canSelectRoads() || state.view !== "compose") return;
  if (event.key === "Enter") {
    event.preventDefault();
    if (event.shiftKey) finishDrawing();
    else addPoint(state.map.getCenter());
  } else if (event.key === "Escape") {
    event.preventDefault();
    cancelDrawing();
  } else if (event.key === "Backspace" || event.key === "Delete") {
    event.preventDefault();
    undoDrawingPoint();
  }
}

function updateDrawingPreview(point) {
  if (!point || state.mode === "select" || state.view !== "compose" || state.points.length === 0) {
    state.drawingPreview?.setLatLngs([]);
    return;
  }
  const preview = [state.points.at(-1), point];
  if (state.mode === "area" && state.points.length > 1) preview.push(state.points[0]);
  state.drawingPreview?.setLatLngs(preview);
}

function addPoint(point) {
  const last = state.points.at(-1);
  if (!last || !last.equals(point)) {
    state.points.push(point);
    renderDrawing();
  }
}

function undoDrawingPoint() {
  if (state.points.length) {
    state.points.pop();
    renderDrawing();
    if (!state.points.length && document.activeElement === byId("undo-point")) byId("map").focus();
  }
}

function cancelDrawing() {
  const hadPoints = state.points.length > 0;
  setMode("select");
  if (hadPoints) mapMessage("Черновик рисунка отменён.");
  byId("map-toolbar").querySelector('[data-mode="select"]')?.focus();
}

function renderDrawing() {
  updateDrawingPreview();
  state.drawingLayer?.clearLayers();
  const area = state.mode === "area";
  const minimum = area ? 3 : 2;
  byId("finish-drawing").disabled = state.points.length < minimum;
  byId("undo-point").disabled = state.points.length === 0;
  if (state.mode === "select") {
    mapMessage("");
    return;
  }
  if (state.points.length >= minimum && area) {
    L.polygon(state.points, drawingStyle).addTo(state.drawingLayer);
  } else if (state.points.length > 1) {
    L.polyline(state.points, drawingStyle).addTo(state.drawingLayer);
  }
  for (const [index, point] of state.points.entries()) {
    const current = index === state.points.length - 1;
    L.circleMarker(point, {
      ...drawingStyle, radius: current ? 6 : 4.5, weight: current ? 2.5 : 2,
      color: current ? "#fff" : "#008792", fillOpacity: 1, fillColor: current ? "#008792" : "#fff",
    })
      .addTo(state.drawingLayer);
  }
  const count = state.points.length;
  const instruction = count < minimum
    ? (area ? "Укажите минимум три точки границы." : "Укажите минимум две точки линии.")
    : (area ? "Добавьте точки или завершите зону." : "Продолжите линию или завершите участок.");
  const unit = { one: "точка", few: "точки", many: "точек" }[selectionRules.select(count)] ?? "точки";
  mapMessage(count === 0 ? instruction : `${count} ${unit}. ${instruction}`);
}

function finishDrawing() {
  const area = state.mode === "area";
  if (state.points.length < (area ? 3 : 2)) return;
  const points = state.points.map((point) => [point.lng, point.lat]);
  const label = area ? "Нарисованная зона" : "Нарисованный участок";
  const feature = {
    type: "Feature",
    geometry: area
      ? { type: "Polygon", coordinates: [[...points, points[0]]] }
      : { type: "LineString", coordinates: points },
    properties: { name: label },
  };
  state.selection.set(Symbol(label), { feature, label });
  setMode("select");
  renderSelection();
  mapMessage(area ? "Зона добавлена в задание." : "Линия добавлена в задание.");
  byId("map-toolbar").querySelector('[data-mode="select"]')?.focus();
}

async function loadRoads(fromFile = false) {
  if (!state.map || state.roadLoading) return;
  const bounds = state.map.getBounds();
  if (!fromFile && !canLoadBounds(bounds)) {
    mapMessage("Приблизьте карту. Загрузить можно область до 3 км по каждой стороне.", true);
    return;
  }
  const generation = state.sessionGeneration;
  state.roadLoading = true;
  byId("load-roads").disabled = true;
  byId("load-local").disabled = true;
  mapMessage(fromFile ? "Загружаем дороги из файла…" : "Загружаем дороги для выбранной области…");
  try {
    const query = new URLSearchParams({
      west: bounds.getWest(),
      south: bounds.getSouth(),
      east: bounds.getEast(),
      north: bounds.getNorth(),
    });
    const { features = [], truncated, source } = await request(fromFile ? "/roads" : `/api/dispatch/roads?${query}`);
    if (state.sessionGeneration !== generation) return;
    const lines = features.filter((feature) => feature.geometry && ["LineString", "MultiLineString"].includes(feature.geometry.type));
    state.roads.clearLayers();
    state.roads.addData(lines);
    state.roadSearch?.replaceRoads(lines);
    updateRoadAccessibility();
    if (fromFile) fitBounds(state.roads.getBounds());
    if (!lines.length) {
      mapMessage("В этой области участки не найдены. Переместите карту или нарисуйте свой участок.");
    } else {
      const detail = truncated ? "Показана часть видимой области." : "Выберите нужные.";
      const origin = source === "snapshot" ? " из локальной выгрузки OpenStreetMap" : "";
      mapMessage(`Загружено${origin}: ${lines.length} дорожных участков. ${detail}`);
    }
  } catch (error) {
    if (state.sessionGeneration === generation) {
      mapMessage(`Не удалось загрузить дороги. ${error.message}`, true);
    }
  } finally {
    state.roadLoading = false;
    byId("load-roads").disabled = false;
    byId("load-local").disabled = false;
  }
}

function canLoadBounds(bounds) {
  const { map } = state;
  const { lat, lng } = bounds.getCenter();
  const width = map.distance([lat, bounds.getWest()], [lat, bounds.getEast()]);
  const height = map.distance([bounds.getSouth(), lng], [bounds.getNorth(), lng]);
  return Math.max(width, height) < 2950 && bounds.getEast() - bounds.getWest() <= .15;
}

function renderExecutors(preferred) {
  const select = byId("executor");
  const selected = String(preferred ?? select.value);
  select.replaceChildren(new Option("Выберите исполнителя", ""));
  for (const executor of state.executors) {
    select.appendChild(new Option(executor.name, executor.id));
  }
  if (Array.from(select.options).some((option) => option.value === selected)) {
    select.value = selected;
  }
}

async function refreshExecutors() {
  const generation = state.sessionGeneration;
  const revision = state.executorRevision;
  try {
    const { executors = [] } = await request("/api/dispatch/executors");
    if (state.sessionGeneration !== generation || state.executorRevision !== revision) return;
    state.executors = executors;
    renderExecutors();
    if (!byId("manage-executor-overview").hidden) renderManagedExecutors();
  } catch (error) {
    if (state.sessionGeneration === generation && state.executorRevision === revision) {
      const id = byId("manage-executor-dialog").open ? "manage-executor-message" : "task-message";
      message(byId(id), error.message, true);
    }
  }
}

function renderTasks() {
  const list = byId("task-list");
  list.replaceChildren();
  for (const task of state.tasks) {
    const row = document.createElement("li");
    const show = button(task.title, "", () => selectTask(task, true));
    show.dataset.task = String(task.id);
    show.setAttribute("aria-pressed", String(String(task.id) === state.inspectedTask));
    const details = document.createElement("span");
    const routeMode = task.round_trip ? " · Туда и обратно" : "";
    details.textContent = `${statusNames[task.status] ?? task.status} · ${task.executor_name ?? "Исполнитель"}${routeMode}`;
    show.dataset.status = task.status;
    show.appendChild(details);
    if (task.status === "in_progress" && Number.isFinite(task.progress_percent)) {
      const progress = Math.min(100, Math.max(0, task.progress_percent));
      const coverage = document.createElement("span");
      coverage.className = "list-coverage";
      const bar = document.createElement("progress");
      bar.value = progress;
      bar.max = 100;
      bar.setAttribute("aria-label", "Выполнено по GPS");
      coverage.append(bar, document.createTextNode(`${progress}%`));
      show.append(coverage);
    }
    row.appendChild(show);
    list.appendChild(row);
  }
}

function selectTask(task, zoom = false) {
  state.inspectedTask = task ? String(task.id) : null;
  const details = byId("task-details");
  const layer = state.inspectionLayer;
  layer?.clearLayers();
  state.inspectionCasing?.clearLayers();
  details.replaceChildren();
  details.hidden = !task;
  if (task) {
    const title = document.createElement("strong");
    title.textContent = task.title;
    const instructions = document.createElement("p");
    instructions.textContent = task.instructions || "Дополнительных указаний нет.";
    details.append(title, instructions);
    if (task.round_trip) {
      const routeMode = document.createElement("p");
      routeMode.textContent = "Маршрут с возвратом к месту начала работы.";
      details.appendChild(routeMode);
    }
    if (task.features?.length) {
      state.inspectionCasing?.addData(task.features);
      layer?.addData(task.features);
      if (zoom && layer) fitBounds(layer.getBounds());
      details.appendChild(button("Скачать GeoJSON", "geojson-button", () => downloadTask(task)));
    }
  }
  for (const row of byId("task-list").querySelectorAll("button")) {
    row.setAttribute("aria-pressed", String(row.dataset.task === state.inspectedTask));
  }
}

function downloadTask(task) {
  const geojson = JSON.stringify({ type: "FeatureCollection", features: task.features }, null, 2);
  const url = URL.createObjectURL(new Blob([geojson], { type: "application/geo+json" }));
  const link = document.createElement("a");
  link.href = url;
  link.download = `mapkitya-task-${task.id}.geojson`;
  document.body.appendChild(link);
  link.click();
  link.remove();
  setTimeout(() => URL.revokeObjectURL(url), 1000);
}

async function refreshTasks() {
  const generation = state.sessionGeneration;
  byId("refresh-tasks").disabled = true;
  try {
    const { tasks = [] } = await request("/api/dispatch/tasks");
    if (state.sessionGeneration !== generation) return;
    state.tasks = tasks;
    renderTasks();
    message(byId("tasks-message"), tasks.length ? "" : "Задания ещё не выданы.");
    if (state.view === "tasks") {
      selectTask(tasks.find((task) => String(task.id) === state.inspectedTask));
    }
  } catch (error) {
    if (state.sessionGeneration === generation) message(byId("tasks-message"), error.message, true);
  } finally {
    byId("refresh-tasks").disabled = false;
  }
}

function foldPanel(panel, folded) {
  const toggle = panel.querySelector(".fold-panel");
  const label = panel.id === "tasks-panel" ? "список" : "форму";
  const action = folded ? "Развернуть" : "Свернуть";
  panel.classList.toggle("is-folded", folded);
  toggle.setAttribute("aria-expanded", String(!folded));
  toggle.title = `${action} ${label}`;
  toggle.setAttribute("aria-label", toggle.title);
}

for (const toggle of document.querySelectorAll(".fold-panel")) {
  const panel = toggle.closest(".inspector");
  toggle.addEventListener("click", () => foldPanel(panel, !panel.classList.contains("is-folded")));
}

function openView(view) {
  state.view = view;
  const composing = view === "compose";
  foldPanel(byId(composing ? "compose-panel" : "tasks-panel"), false);
  byId("compose-panel").hidden = !composing;
  byId("tasks-panel").hidden = composing;
  byId("map-toolbar").hidden = !composing;
  state.roadSearch?.refreshVisibility();
  if (!composing) clearRoadHighlight();
  byId("show-compose").setAttribute("aria-pressed", String(composing));
  byId("show-tasks").setAttribute("aria-pressed", String(!composing));
  byId("fit-selection").hidden = !composing || state.selection.size === 0;
  for (const layer of [state.selectionCasing, state.selectionLayer]) {
    if (!layer) continue;
    if (composing) layer.addTo(state.map);
    else layer.remove();
  }
  byId("map-help").textContent = composing
    ? defaultMapHelp
    : "Выберите выданное задание, чтобы увидеть его участки.";
  updateRoadAccessibility();
  if (composing) {
    selectTask(null);
  } else {
    setMode("select");
    byId("map-help").textContent = "Выберите выданное задание, чтобы увидеть его участки.";
    mapMessage("");
    refreshTasks();
  }
}

async function activate() {
  state.sessionGeneration++;
  byId("login-view").hidden = true;
  byId("dispatch-view").hidden = false;
  byId("logout").hidden = false;
  if (!state.map) initializeMap();
  state.map?.invalidateSize();
  openView("compose");
  renderSelection();
  await refreshExecutors();
}

function revealPassword(control, visible) {
  byId(control.dataset.reveal).type = visible ? "text" : "password";
  control.dataset.visible = String(visible);
  const label = visible ? "Скрыть пароль" : "Показать пароль";
  control.setAttribute("aria-label", label);
  control.title = label;
}

for (const control of document.querySelectorAll("[data-reveal]")) {
  control.setAttribute("aria-controls", control.dataset.reveal);
  control.addEventListener("click", () => revealPassword(control, control.dataset.visible !== "true"));
}

function hidePasswords(form) {
  for (const toggle of form.querySelectorAll("[data-reveal]")) revealPassword(toggle, false);
}

function accountUsername(input, feedback, required) {
  const username = input.value.trim();
  if ((!username && !required) || /^[A-Za-z0-9][A-Za-z0-9._-]{2,63}$/.test(username)) return username;
  message(feedback, "Введите логин из 3–64 символов. Начните с латинской буквы или цифры.", true);
  input.focus();
  return null;
}

byId("login-form").addEventListener("submit", async (event) => {
  event.preventDefault();
  const form = event.currentTarget;
  const submit = event.submitter;
  const feedback = byId("login-message");
  const username = accountUsername(byId("dispatcher-username"), feedback, false);
  if (username === null) return;
  submit.disabled = true;
  form.setAttribute("aria-busy", "true");
  message(feedback, "Входим…");
  try {
    await request("/api/dispatch/login", { password: byId("password").value, ...(username && { username }) });
    form.reset();
    hidePasswords(form);
    message(feedback, "");
    await activate();
  } catch (error) {
    const label = {
      401: "Проверьте логин и пароль диспетчера.",
      403: "Вход доступен с адреса диспетчерской. Откройте страницу напрямую.",
      429: "Слишком много попыток. Повторите вход через несколько минут.",
    }[error.status];
    message(feedback, label ?? error.message, true);
  } finally {
    submit.disabled = false;
    form.removeAttribute("aria-busy");
  }
});

byId("logout").addEventListener("click", async () => {
  const logout = byId("logout");
  logout.disabled = true;
  try {
    await request("/api/dispatch/logout", {});
    state.sessionGeneration++;
    state.executors = [];
    state.tasks = [];
    state.selection.clear();
    state.roads?.clearLayers();
    state.roadSearch?.replaceRoads([]);
    byId("task-form").reset();
    byId("task-message").textContent = "";
    byId("tasks-message").textContent = "";
    setMode("select");
    openView("compose");
    renderSelection();
    renderTasks();
    renderExecutors();
    mapMessage("");
    byId("dispatch-view").hidden = true;
    byId("login-view").hidden = false;
    logout.hidden = true;
    byId("password").focus();
  } catch (error) {
    mapMessage(`Не удалось выйти. ${error.message}`, true);
  } finally {
    logout.disabled = false;
  }
});

byId("load-roads").addEventListener("click", () => loadRoads());
byId("load-local").addEventListener("click", () => loadRoads(true));
for (const control of document.querySelectorAll("[data-mode]")) {
  control.addEventListener("click", () => setMode(control.dataset.mode));
}
byId("finish-drawing").addEventListener("click", finishDrawing);
byId("finish-drawing").setAttribute("aria-keyshortcuts", "Shift+Enter");
byId("undo-point").addEventListener("click", undoDrawingPoint);
byId("undo-point").setAttribute("aria-keyshortcuts", "Backspace Delete");
byId("cancel-drawing").addEventListener("click", cancelDrawing);
byId("cancel-drawing").setAttribute("aria-keyshortcuts", "Escape");
byId("clear-selection").addEventListener("click", () => {
  state.selection.clear();
  renderSelection();
  mapMessage("Выбор очищен.");
  byId("executor").focus();
});
byId("fit-selection").addEventListener("click", () => fitBounds(state.selectionLayer?.getBounds()));
byId("show-compose").addEventListener("click", () => openView("compose"));
byId("show-tasks").addEventListener("click", () => openView("tasks"));
byId("refresh-tasks").addEventListener("click", refreshTasks);

function openExecutorForm() {
  const form = byId("executor-form");
  form.reset();
  hidePasswords(form);
  form.hidden = false;
  byId("executor-heading").textContent = "Добавить исполнителя";
  byId("executor-result").hidden = true;
  message(byId("copy-password-message"), "");
  message(byId("executor-message"), "");
  byId("executor-dialog").showModal();
  byId("executor-name").focus();
}

function showExecutorCredentials(executor, temporaryPassword, reset = false) {
  const form = byId("executor-form");
  form.reset();
  hidePasswords(form);
  form.hidden = true;
  byId("executor-result").hidden = false;
  byId("executor-heading").textContent = reset ? "Пароль сброшен" : "Учётная запись создана";
  byId("executor-issued-username").textContent = executor.username;
  byId("executor-issued-password").textContent = temporaryPassword || "";
  byId("temporary-password-row").hidden = !temporaryPassword;
  byId("copy-executor-password").hidden = !temporaryPassword;
  byId("executor-result-message").textContent = temporaryPassword
    ? "Передайте логин и пароль исполнителю. Пароль можно посмотреть только сейчас."
    : "Исполнитель может войти в RoadMap с указанным логином и паролем.";
  message(byId("copy-password-message"), "");
  const dialog = byId("executor-dialog");
  if (!dialog.open) dialog.showModal();
  byId(temporaryPassword ? "copy-executor-password" : "done-executor").focus();
}

byId("open-executor").addEventListener("click", openExecutorForm);
byId("manage-executor-add").addEventListener("click", openExecutorForm);
for (const id of ["close-executor", "done-executor"]) {
  byId(id).addEventListener("click", () => byId("executor-dialog").close());
}
byId("executor-form").addEventListener("submit", async (event) => {
  event.preventDefault();
  const name = byId("executor-name").value.trim();
  const feedback = byId("executor-message");
  if (!name) {
    message(feedback, "Введите имя исполнителя.", true);
    return;
  }
  const username = accountUsername(byId("executor-username"), feedback, true);
  if (username === null) return;
  const password = byId("executor-password").value;
  const submit = event.submitter;
  const close = byId("close-executor");
  submit.disabled = true;
  close.disabled = true;
  try {
    const { executor, temporary_password } = await request("/api/dispatch/executors", { name, username, ...(password && { password }) });
    state.executorRevision++;
    state.executors.push(executor);
    renderExecutors(executor.id);
    renderManagedExecutors();
    clearPlan();
    showExecutorCredentials(executor, temporary_password);
  } catch (error) {
    message(feedback, error.status === 409 ? "Этот логин уже занят." : error.message, true);
  } finally {
    submit.disabled = false;
    close.disabled = false;
  }
});

byId("copy-executor-password").addEventListener("click", async () => {
  const code = byId("executor-issued-password");
  if (!code.textContent) return;
  try {
    await navigator.clipboard.writeText(code.textContent);
    if (code.textContent) message(byId("copy-password-message"), "Пароль скопирован.");
  } catch {
    if (!code.textContent) return;
    const selection = window.getSelection();
    const range = document.createRange();
    range.selectNodeContents(code);
    selection.removeAllRanges();
    selection.addRange(range);
    message(byId("copy-password-message"), "Пароль выделен. Скопируйте его вручную.");
  }
});

byId("executor-dialog").addEventListener("close", () => {
  const form = byId("executor-form");
  form.reset();
  hidePasswords(form);
  byId("executor-issued-password").textContent = "";
  byId("executor-issued-username").textContent = "";
  message(byId("copy-password-message"), "");
});
byId("executor-dialog").addEventListener("cancel", (event) => {
  if (byId("close-executor").disabled) event.preventDefault();
});

function renderManagedExecutors() {
  const list = byId("managed-executor-list");
  list.replaceChildren();
  byId("executor-count").textContent = state.executors.length;
  byId("managed-executor-empty").hidden = state.executors.length !== 0;
  for (const executor of state.executors) {
    const row = document.createElement("li");
    const identity = document.createElement("div");
    identity.className = "executor-identity";
    const name = document.createElement("strong");
    name.textContent = executor.name;
    const login = document.createElement("span");
    login.className = "executor-login";
    login.textContent = executor.username || "Логин не задан";
    const mode = document.createElement("span");
    mode.className = "credential-mode";
    mode.textContent = executor.credential_mode === "password" ? "По паролю" : "По коду";
    identity.append(name, login, mode);
    const controls = document.createElement("div");
    controls.className = "executor-row-actions";
    const rename = button("Изменить", "text-button", () => openExecutorAction("rename", executor));
    rename.setAttribute("aria-label", `Изменить: ${executor.name}`);
    const archive = button("Удалить", "text-button remove-executor", () => openExecutorAction("archive", executor));
    archive.setAttribute("aria-label", `Удалить: ${executor.name}`);
    controls.append(rename, archive);
    row.append(identity, controls);
    list.appendChild(row);
  }
}

function showExecutorOverview() {
  state.managedExecutor = null;
  state.needsReplacement = false;
  byId("manage-executor-overview").hidden = false;
  byId("rename-executor-form").hidden = true;
  byId("reset-executor-form").hidden = true;
  byId("rename-executor-form").reset();
  hidePasswords(byId("rename-executor-form"));
  byId("manage-executor-heading").textContent = "Исполнители";
  byId("archive-executor-form").hidden = true;
  renderManagedExecutors();
}

function openExecutorAction(action, executor) {
  state.managedExecutor = executor;
  byId("manage-executor-overview").hidden = true;
  message(byId("manage-executor-message"), "");
  if (action === "rename") {
    byId("rename-executor-form").hidden = false;
    byId("manage-executor-heading").textContent = "Учётная запись исполнителя";
    byId("renamed-executor").value = executor.name;
    byId("edited-executor-username").value = executor.username || "";
    byId("renamed-executor").focus();
    return;
  }
  byId("manage-executor-heading").textContent = "Отзыв доступа";
  byId("archive-executor-form").hidden = false;
  byId("replacement-controls").hidden = true;
  byId("executor-replacement").required = false;
  byId("executor-replacement").value = "";
  byId("archive-executor-button").disabled = false;
  byId("archive-executor-note").textContent = `Закрыть доступ для «${executor.name}»? Завершённые задания сохранятся в истории.`;
  byId("archive-executor-form").querySelector("[data-management-cancel]").focus();
}

function showReplacement(count) {
  state.needsReplacement = true;
  const select = byId("executor-replacement");
  const candidates = state.executors.filter((executor) => executor.id !== state.managedExecutor.id);
  select.replaceChildren(new Option("Выберите исполнителя", ""));
  for (const executor of candidates) select.appendChild(new Option(executor.name, executor.id));
  byId("archive-executor-note").textContent = `Незавершённых заданий: ${count}. Передайте их другому исполнителю, чтобы закрыть доступ.`;
  if (candidates.length) {
    byId("replacement-controls").hidden = false;
    select.required = true;
  } else {
    message(byId("manage-executor-message"), "Сначала добавьте другого исполнителя для этих заданий.", true);
  }
}

function setExecutorBusy(busy) {
  state.savingExecutor = busy;
  const dialog = byId("manage-executor-dialog");
  for (const control of dialog.querySelectorAll("form button, form input, form select, #close-executor-manager")) {
    control.disabled = busy;
  }
  if (!busy && state.needsReplacement && !byId("executor-replacement").value) {
    byId("archive-executor-button").disabled = true;
  }
}

async function changeExecutor(method, payload) {
  if (!state.managedExecutor || state.savingExecutor) return;
  setExecutorBusy(true);
  const id = state.managedExecutor.id;
  const route = `/api/dispatch/executors/${id}`;
  const archiving = method === "DELETE";
  const resetting = payload.reset_password === true;
  const feedback = byId("manage-executor-message");
  message(feedback, archiving ? "Закрываем доступ…" : resetting ? "Сбрасываем пароль…" : "Сохраняем изменения…");
  try {
    const result = await request(route, payload, method);
    state.executorRevision++;
    state.executors = archiving
      ? state.executors.filter((executor) => executor.id !== id)
      : state.executors.map((executor) => executor.id === id ? result.executor : executor);
    renderExecutors();
    clearPlan();
    showExecutorOverview();
    const reassigned = result.reassigned_count ? ` Передано заданий: ${result.reassigned_count}.` : "";
    message(feedback, archiving ? `Доступ закрыт.${reassigned}` : "Учётная запись обновлена.");
    byId("manage-executor-add").focus();
    refreshTasks();
    if (resetting) showExecutorCredentials(result.executor, result.temporary_password, true);
  } catch (error) {
    if (archiving && error.status === 409 && Number.isInteger(error.data?.unfinished_count)) {
      message(feedback, "");
      showReplacement(error.data.unfinished_count);
    } else {
      message(feedback, !archiving && error.status === 409 ? "Этот логин уже занят." : error.message, true);
    }
  } finally {
    setExecutorBusy(false);
    if (state.needsReplacement && !byId("replacement-controls").hidden) byId("executor-replacement").focus();
  }
}

byId("manage-executors").addEventListener("click", () => {
  showExecutorOverview();
  message(byId("manage-executor-message"), "");
  byId("manage-executor-dialog").showModal();
  byId("manage-executor-add").focus();
  refreshExecutors();
});
byId("close-executor-manager").addEventListener("click", () => byId("manage-executor-dialog").close());
byId("manage-executor-dialog").addEventListener("close", showExecutorOverview);
byId("manage-executor-dialog").addEventListener("cancel", (event) => {
  if (state.savingExecutor) event.preventDefault();
});
for (const cancel of document.querySelectorAll("[data-management-cancel]")) {
  cancel.addEventListener("click", () => {
    showExecutorOverview();
    message(byId("manage-executor-message"), "");
    byId("manage-executor-add").focus();
  });
}
byId("rename-executor-form").addEventListener("submit", (event) => {
  event.preventDefault();
  const name = byId("renamed-executor").value.trim();
  const feedback = byId("manage-executor-message");
  if (!name) {
    message(feedback, "Введите имя исполнителя.", true);
    return;
  }
  const password = byId("edited-executor-password").value;
  const username = accountUsername(byId("edited-executor-username"), feedback, Boolean(password || state.managedExecutor.username));
  if (username === null) return;
  changeExecutor("PATCH", { name, ...(username && { username }), ...(password && { password }) });
});
byId("open-executor-reset").addEventListener("click", () => {
  const feedback = byId("manage-executor-message");
  const username = accountUsername(byId("edited-executor-username"), feedback, true);
  if (username === null) return;
  byId("reset-executor-note").textContent = `Выдать временный пароль для «${username}»? Прежний пароль или код перестанет работать, открытые сеансы завершатся.`;
  byId("rename-executor-form").hidden = true;
  byId("reset-executor-form").hidden = false;
  byId("manage-executor-heading").textContent = "Сброс пароля";
  message(feedback, "");
  byId("cancel-executor-reset").focus();
});
byId("cancel-executor-reset").addEventListener("click", () => {
  byId("reset-executor-form").hidden = true;
  byId("rename-executor-form").hidden = false;
  byId("manage-executor-heading").textContent = "Учётная запись исполнителя";
  message(byId("manage-executor-message"), "");
  byId("open-executor-reset").focus();
});
byId("reset-executor-form").addEventListener("submit", (event) => {
  event.preventDefault();
  changeExecutor("PATCH", { username: byId("edited-executor-username").value.trim(), reset_password: true });
});
byId("archive-executor-form").addEventListener("submit", (event) => {
  event.preventDefault();
  const replacement = byId("executor-replacement").value;
  if (state.needsReplacement && !replacement) return;
  changeExecutor("DELETE", replacement ? { replacement_id: Number(replacement) } : {});
});
byId("executor-replacement").addEventListener("change", (event) => {
  byId("archive-executor-button").disabled = !event.target.value;
});

function selectedPlanExecutors() {
  return Array.from(byId("plan-executor-options").querySelectorAll("input:checked"), (input) => Number(input.value));
}

function clearPlan() {
  state.planRevision++;
  state.plan = null;
  byId("plan-results").replaceChildren();
  byId("submit-plan").hidden = true;
  const count = selectedPlanExecutors().length;
  const tooMany = count > Math.min(state.selection.size, 64);
  byId("preview-plan").disabled = count === 0 || tooMany;
  message(byId("plan-message"), tooMany ? "Выберите не более 64 исполнителей. На каждого должен приходиться хотя бы один участок." : "", tooMany);
}

function currentJob() {
  return {
    title: byId("task-title").value.trim(),
    instructions: byId("instructions").value.trim(),
    round_trip: byId("round-trip").checked,
  };
}

byId("open-plan").addEventListener("click", () => {
  if (state.points.length) {
    message(byId("task-message"), "Завершите или отмените рисование текущего участка.", true);
    return;
  }
  if (!currentJob().title) {
    message(byId("task-message"), "Укажите название заданий.", true);
    byId("task-title").focus();
    return;
  }
  if (!state.executors.length) {
    message(byId("task-message"), "Сначала добавьте исполнителя.", true);
    byId("open-executor").focus();
    return;
  }
  message(byId("task-message"), "");
  const choices = byId("plan-executor-options");
  choices.replaceChildren();
  const preferred = byId("executor").value;
  for (const executor of state.executors) {
    const label = document.createElement("label");
    const checkbox = document.createElement("input");
    checkbox.type = "checkbox";
    checkbox.value = executor.id;
    checkbox.checked = preferred ? String(executor.id) === preferred : state.executors.length === 1;
    label.append(checkbox, document.createTextNode(executor.name));
    choices.appendChild(label);
  }
  clearPlan();
  byId("plan-dialog").showModal();
  choices.querySelector("input")?.focus();
});

byId("plan-executors").addEventListener("change", clearPlan);
byId("task-title").addEventListener("input", clearPlan);
byId("instructions").addEventListener("input", clearPlan);
byId("round-trip").addEventListener("change", clearPlan);
byId("close-plan").addEventListener("click", () => byId("plan-dialog").close());
byId("plan-dialog").addEventListener("cancel", (event) => {
  if (state.savingPlan) event.preventDefault();
});
byId("plan-dialog").addEventListener("close", clearPlan);

function showPlan(groups, roundTrip) {
  const list = byId("plan-results");
  for (const group of groups) {
    const item = document.createElement("li");
    const name = document.createElement("strong");
    name.textContent = group.executor_name;
    const details = document.createElement("span");
    const length = Number(group.work_length_m);
    const estimated = length > 0 ? ` · около ${new Intl.NumberFormat("ru-RU").format(Math.round(length))} м` : "";
    details.textContent = `Участков: ${group.features.length}${estimated}`;
    item.append(name, details);
    list.appendChild(item);
  }
  byId("submit-plan").hidden = false;
  message(byId("plan-message"), roundTrip ? "Все задания с возвратом к месту начала работы." : "Проверьте распределение перед выдачей.");
}

byId("preview-plan").addEventListener("click", async () => {
  clearPlan();
  const revision = state.planRevision;
  const executorIds = selectedPlanExecutors();
  const features = Array.from(state.selection.values(), (entry) => entry.feature);
  const job = currentJob();
  if (!executorIds.length || !features.length || !job.title) return;
  byId("preview-plan").disabled = true;
  message(byId("plan-message"), "Распределяем участки…");
  try {
    const { groups } = await request("/api/dispatch/auto-plan", { features, executor_ids: executorIds });
    if (state.planRevision !== revision || !byId("plan-dialog").open) return;
    const planned = (groups || []).filter((group) => group.features?.length);
    if (!planned.length) {
      message(byId("plan-message"), "Не удалось распределить выбранные участки.", true);
      return;
    }
    state.plan = planned.map((group) => ({ ...job, executor_id: Number(group.executor_id), features: group.features }));
    showPlan(planned, job.round_trip);
  } catch (error) {
    if (state.planRevision === revision) message(byId("plan-message"), error.message, true);
  } finally {
    if (state.planRevision === revision) byId("preview-plan").disabled = !selectedPlanExecutors().length;
  }
});

byId("submit-plan").addEventListener("click", async () => {
  if (!state.plan?.length || state.savingPlan) return;
  const jobs = state.plan;
  state.savingPlan = true;
  for (const id of ["plan-executors", "close-plan", "preview-plan", "submit-plan"]) byId(id).disabled = true;
  message(byId("plan-message"), "Назначаем задания…");
  try {
    const { tasks } = await request("/api/dispatch/tasks/batch", { tasks: jobs });
    byId("plan-dialog").close();
    state.selection.clear();
    byId("task-form").reset();
    renderSelection();
    message(byId("task-message"), `Заданий выдано: ${tasks?.length ?? jobs.length}.`);
  } catch (error) {
    message(byId("plan-message"), error.message, true);
  } finally {
    state.savingPlan = false;
    for (const id of ["plan-executors", "close-plan", "preview-plan", "submit-plan"]) byId(id).disabled = false;
  }
});

byId("task-form").addEventListener("submit", async (event) => {
  event.preventDefault();
  const form = event.currentTarget;
  const job = currentJob();
  if (!job.title || !state.selection.size || form.dataset.sending === "true") {
    message(byId("task-message"), "Укажите название и выберите участки.", true);
    return;
  }
  if (state.points.length) {
    message(byId("task-message"), "Завершите или отмените рисование текущего участка.", true);
    return;
  }
  const executorId = byId("executor").value;
  const selection = Array.from(state.selection.entries());
  const generation = state.sessionGeneration;
  form.dataset.sending = "true";
  byId("submit-task").disabled = true;
  byId("open-plan").disabled = true;
  message(byId("task-message"), "Выдаём задание…");
  try {
    await request("/api/dispatch/tasks", {
      ...job,
      executor_id: Number(executorId),
      features: selection.map(([, entry]) => entry.feature),
    });
    if (state.sessionGeneration !== generation) return;
    for (const [key] of selection) state.selection.delete(key);
    form.reset();
    byId("executor").value = executorId;
    message(byId("task-message"), "Задание выдано. Оно доступно исполнителю.");
    if (state.view === "tasks") refreshTasks();
  } catch (error) {
    if (state.sessionGeneration === generation) message(byId("task-message"), error.message, true);
  } finally {
    form.dataset.sending = "false";
    renderSelection();
  }
});

request("/api/dispatch/session")
  .then((session) => { if (session.authenticated) return activate(); })
  .catch((error) => message(byId("login-message"), error.message, true));
