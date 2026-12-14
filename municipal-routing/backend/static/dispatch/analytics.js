(() => {
  "use strict";

  const byId = (id) => document.getElementById(id);
  const dialog = byId("analytics-dialog");
  const trigger = byId("show-analytics");
  const refreshButton = byId("refresh-analytics");
  const feedback = byId("analytics-feedback");
  const timestamp = byId("analytics-time");
  const content = byId("analytics-content");
  const totalsList = byId("analytics-totals");
  const executorsList = byId("analytics-executors");
  const statuses = {
    assigned: "Назначено",
    in_progress: "В работе",
    completed: "Завершено",
  };
  const workOrder = { in_progress: 0, assigned: 1, completed: 2 };
  const timeFormat = new Intl.DateTimeFormat("ru-RU", { hour: "2-digit", minute: "2-digit" });
  const numberFormat = new Intl.NumberFormat("ru-RU", { maximumFractionDigits: 2, roundingMode: "floor" });
  const names = new Intl.Collator("ru");
  const distribution = element("div", "analytics-distribution");
  distribution.setAttribute("aria-hidden", "true");
  const directory = element("div", "analytics-directory");
  const directoryTitle = element("h3", "analytics-directory-title", "Исполнители");
  directoryTitle.setAttribute("aria-live", "polite");
  const search = element("label", "analytics-search");
  const searchField = element("input");
  searchField.type = "search";
  searchField.placeholder = "Найти исполнителя";
  searchField.autocomplete = "off";
  search.append(element("span", "accessible-only", "Найти исполнителя"), searchField);
  directory.append(directoryTitle, search);
  content.insertBefore(distribution, executorsList);
  content.insertBefore(directory, executorsList);

  const disclosureStates = new Map();
  let activeRequest;
  let refreshTimer;
  let activeAnalytics;
  let renderedSnapshot = null;

  function element(tag, className, text) {
    const item = document.createElement(tag);
    if (className) item.className = className;
    if (text !== undefined) item.textContent = text;
    return item;
  }

  function showFeedback(text, error = false) {
    if (feedback.textContent !== text) feedback.textContent = text;
    feedback.hidden = !text;
    feedback.classList.toggle("is-error", error);
  }

  function clearData() {
    renderedSnapshot = null;
    activeAnalytics = null;
    disclosureStates.clear();
    searchField.value = "";
    content.hidden = true;
    timestamp.hidden = true;
    totalsList.replaceChildren();
    distribution.replaceChildren();
    executorsList.replaceChildren();
  }

  function emptyCounts() {
    return { assigned: 0, in_progress: 0, completed: 0 };
  }

  function prepareAnalytics(executors, tasks) {
    const groups = new Map();
    for (const executor of executors) {
      if (executor?.id == null) continue;
      const id = String(executor.id);
      groups.set(id, { id, name: executor.name || "Исполнитель", counts: emptyCounts(), tasks: [] });
    }
    const totals = emptyCounts();
    for (const task of tasks) {
      if (task?.executor_id == null || !Object.hasOwn(statuses, task.status)) continue;
      const id = String(task.executor_id);
      if (!groups.has(id)) {
        groups.set(id, { id, name: task.executor_name || "Исполнитель", counts: emptyCounts(), tasks: [] });
      }
      const group = groups.get(id);
      totals[task.status] += 1;
      group.counts[task.status] += 1;
      group.tasks.push({
        id: task.id,
        title: task.title || "Задание",
        status: task.status,
        percent: Number.isFinite(task.progress_percent) &&
          task.progress_percent >= 0 && task.progress_percent <= 100 ? task.progress_percent : null,
      });
    }
    const orderedGroups = [...groups.values()];
    orderedGroups.sort((first, second) =>
      second.counts.in_progress - first.counts.in_progress ||
      second.counts.assigned - first.counts.assigned || names.compare(first.name, second.name));
    for (const group of orderedGroups) {
      group.tasks.sort((first, second) => workOrder[first.status] - workOrder[second.status] ||
        Number(second.id) - Number(first.id));
    }
    return { totals, groups: orderedGroups };
  }

  function renderTask(task) {
    const row = element("li", "analytics-task");
    const top = element("div", "analytics-task-heading");
    const status = element("span", "analytics-task-status", statuses[task.status]);
    status.dataset.status = task.status;
    top.append(element("span", "analytics-task-title", task.title), status);
    row.append(top);
    if (task.percent === null) {
      row.append(element("p", "analytics-no-progress", "Нет данных о покрытии по GPS"));
      return row;
    }
    const progressLine = element("div", "analytics-progress");
    const bar = element("progress");
    bar.max = 100;
    bar.value = task.percent;
    bar.setAttribute("aria-label", "Покрытие по GPS: " + task.title);
    const displayPercent = numberFormat.format(task.percent) + "%";
    bar.setAttribute("aria-valuetext", displayPercent);
    const percent = element("span", "analytics-percent", displayPercent);
    percent.setAttribute("aria-hidden", "true");
    progressLine.append(bar, percent);
    row.append(progressLine);
    return row;
  }

  function renderAnalytics(analytics) {
    const snapshot = JSON.stringify(analytics);
    if (snapshot === renderedSnapshot) return;
    renderedSnapshot = snapshot;
    activeAnalytics = analytics;
    const totals = document.createDocumentFragment();
    const segments = document.createDocumentFragment();
    for (const [key, label] of Object.entries(statuses)) {
      const count = analytics.totals[key];
      const metric = element("div", "analytics-metric");
      metric.dataset.status = key;
      metric.append(element("dt", null, label), element("dd", null, numberFormat.format(count)));
      totals.append(metric);

      if (count > 0) {
        const segment = element("span");
        segment.dataset.status = key;
        segment.style.flexGrow = String(count);
        segments.append(segment);
      }
    }
    totalsList.replaceChildren(totals);
    distribution.replaceChildren(segments);
    distribution.hidden = !distribution.childElementCount;
    content.hidden = false;
    renderExecutors();
  }

  function renderExecutors() {
    if (!activeAnalytics) return;
    const { groups } = activeAnalytics;
    for (const disclosure of executorsList.querySelectorAll("details")) {
      disclosureStates.set(disclosure.dataset.executorId, disclosure.open);
    }
    const focusedGroupId = document.activeElement?.closest("summary")?.parentElement.dataset.executorId;
    const query = searchField.value.toLocaleLowerCase("ru").trim().replaceAll("ё", "е");
    const matches = groups.filter((group) => group.name.toLocaleLowerCase("ru").replaceAll("ё", "е").includes(query));
    directory.hidden = !groups.length;
    search.hidden = groups.length < 2 && !query;
    const count = numberFormat.format(groups.length);
    const heading = query ? "Исполнители · " + numberFormat.format(matches.length) + " из " + count :
      "Исполнители · " + count;
    if (directoryTitle.textContent !== heading) directoryTitle.textContent = heading;
    const cards = document.createDocumentFragment();
    let focusedSummary;
    for (const group of matches) {
      const card = renderExecutor(group, groups.length);
      if (group.id === focusedGroupId) focusedSummary = card.querySelector("summary");
      cards.append(card);
    }
    if (!matches.length) {
      const empty = element("div", "analytics-empty");
      empty.append(
        element("p", "analytics-empty-title", query ? "Нет совпадений" : "Исполнителей пока нет."),
        element("p", "analytics-missing-copy", query
          ? "По этому имени ничего не найдено."
          : "Когда вы добавите исполнителей и выдадите задания, здесь появится ход работ."),
      );
      if (query) {
        const clear = element("button", "analytics-empty-reset", "Очистить поиск");
        clear.type = "button";
        clear.addEventListener("click", () => {
          searchField.value = "";
          renderExecutors();
          searchField.focus();
        });
        empty.append(clear);
      }
      cards.append(empty);
    }
    executorsList.replaceChildren(cards);
    focusedSummary?.focus({ preventScroll: true });
  }

  function renderExecutor(group, groupCount) {
    const hasTasks = group.tasks.length > 0;
    const card = element(hasTasks ? "details" : "article", "analytics-executor");
    card.dataset.executorId = group.id;
    const summary = element(hasTasks ? "summary" : "div", "analytics-executor-heading");
    const info = element("span", "analytics-executor-main");
    info.append(element("span", "analytics-person-name", group.name));
    if (!hasTasks) {
      info.append(element("span", "analytics-no-progress", "Заданий пока нет."));
      summary.append(info);
      card.append(summary);
      return card;
    }

    card.open = disclosureStates.get(group.id) ??
      (groupCount === 1 || group.counts.in_progress + group.counts.assigned > 0);
    const counts = element("span", "analytics-counts");
    for (const [key, label] of Object.entries(statuses)) {
      const item = element("span", "analytics-count");
      item.dataset.status = key;
      item.append(element("strong", null, numberFormat.format(group.counts[key])), document.createTextNode(" " + label.toLocaleLowerCase("ru")));
      counts.append(item);
    }
    info.append(counts);
    summary.append(info);
    const rows = element("ul", "analytics-task-list");
    for (const task of group.tasks) rows.append(renderTask(task));
    card.append(summary, rows);
    return card;
  }

  async function getList(resource, signal) {
    const response = await fetch("/api/dispatch/" + resource, {
      credentials: "same-origin",
      cache: "no-store",
      signal,
    });
    if (!response.ok) throw Object.assign(new Error("Не удалось загрузить данные."), { status: response.status });
    const data = await response.json();
    if (!data.ok || !Array.isArray(data[resource])) throw new Error("Некорректный ответ сервера.");
    return data[resource];
  }

  async function refresh() {
    window.clearTimeout(refreshTimer);
    if (!dialog.open || document.hidden || activeRequest) return;
    const controller = new AbortController();
    activeRequest = controller;
    const timeout = window.setTimeout(() => controller.abort(), 10000);
    refreshButton.disabled = true;
    let pollAgain = true;
    if (renderedSnapshot === null) showFeedback("Загружаем данные…");

    try {
      const [executors, tasks] = await Promise.all([
        getList("executors", controller.signal),
        getList("tasks", controller.signal),
      ]);
      if (activeRequest !== controller) return;
      renderAnalytics(prepareAnalytics(executors, tasks));
      timestamp.hidden = false;
      timestamp.textContent = "Обновлено в " + timeFormat.format(new Date());
      showFeedback("");
    } catch (error) {
      if (activeRequest !== controller) return;
      if (error.status === 401 || error.status === 403) {
        pollAgain = false;
        clearData();
        showFeedback("Сеанс диспетчера недоступен. Закройте окно и войдите снова.", true);
      } else {
        showFeedback(renderedSnapshot === null
          ? "Не удалось загрузить аналитику. Нажмите «Обновить», чтобы повторить."
          : "Не удалось обновить аналитику. Показаны последние полученные данные.", true);
      }
    } finally {
      window.clearTimeout(timeout);
      controller.abort();
      if (activeRequest === controller) {
        activeRequest = null;
        refreshButton.disabled = false;
        if (pollAgain && dialog.open && !document.hidden) refreshTimer = window.setTimeout(refresh, 15000);
      }
    }
  }

  trigger.addEventListener("click", () => {
    if (byId("dispatch-view").hidden || dialog.open) return;
    clearData();
    dialog.showModal();
    refresh();
  });
  byId("close-analytics").addEventListener("click", () => dialog.close());
  refreshButton.addEventListener("click", refresh);
  searchField.addEventListener("input", renderExecutors);
  dialog.addEventListener("close", () => {
    window.clearTimeout(refreshTimer);
    activeRequest?.abort();
    activeRequest = null;
    refreshButton.disabled = false;
    clearData();
    showFeedback("");
  });
  document.addEventListener("visibilitychange", () => {
    if (document.hidden) window.clearTimeout(refreshTimer);
    else refresh();
  });
  window.addEventListener("online", refresh);
})();
