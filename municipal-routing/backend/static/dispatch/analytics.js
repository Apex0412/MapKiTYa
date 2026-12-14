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
  const names = new Intl.Collator("ru");
  let activeRequest;
  let refreshTimer;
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
    content.hidden = true;
    timestamp.hidden = true;
    totalsList.replaceChildren();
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
        percent: Number.isFinite(task.progress_percent)
          ? Math.round(Math.min(100, Math.max(0, task.progress_percent)))
          : null,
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
    const percent = element("span", "analytics-percent", task.percent + "%");
    percent.setAttribute("aria-hidden", "true");
    progressLine.append(bar, percent);
    row.append(progressLine);
    return row;
  }

  function renderAnalytics(analytics) {
    const snapshot = JSON.stringify(analytics);
    if (snapshot === renderedSnapshot) return;
    renderedSnapshot = snapshot;

    const groupStates = new Map([...executorsList.querySelectorAll("details")]
      .map((group) => [group.dataset.executorId, group.open]));
    const focusedGroupId = document.activeElement?.closest("summary")?.parentElement.dataset.executorId;
    const totals = document.createDocumentFragment();
    for (const [key, label] of Object.entries(statuses)) {
      const metric = element("div", "analytics-metric");
      metric.dataset.status = key;
      metric.append(element("dt", null, label), element("dd", null, analytics.totals[key]));
      totals.append(metric);
    }

    const cards = document.createDocumentFragment();
    let focusedSummary;
    for (const group of analytics.groups) {
      const details = element("details", "analytics-executor");
      details.dataset.executorId = group.id;
      details.open = groupStates.get(group.id) ??
        (analytics.groups.length === 1 || group.counts.in_progress + group.counts.assigned > 0);
      const summary = element("summary");
      if (group.id === focusedGroupId) focusedSummary = summary;
      const info = element("span", "analytics-executor-main");
      const counts = element("span", "analytics-counts");
      for (const [key, label] of Object.entries(statuses)) {
        const item = element("span");
        item.append(element("strong", null, group.counts[key]), document.createTextNode(" " + label));
        counts.append(item);
      }
      info.append(element("span", "analytics-person-name", group.name), counts);
      summary.append(info);
      details.append(summary);

      if (group.tasks.length) {
        const rows = element("ul", "analytics-task-list");
        for (const task of group.tasks) rows.append(renderTask(task));
        details.append(rows);
      } else {
        details.append(element("p", "analytics-empty", "Заданий пока нет."));
      }
      cards.append(details);
    }
    if (!analytics.groups.length) {
      cards.append(element("p", "analytics-empty", "Исполнителей пока нет."));
    }
    totalsList.replaceChildren(totals);
    executorsList.replaceChildren(cards);
    content.hidden = false;
    focusedSummary?.focus({ preventScroll: true });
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
