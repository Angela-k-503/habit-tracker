(function () {
  "use strict";

  const $ = selector => document.querySelector(selector);
  const $$ = selector => Array.from(document.querySelectorAll(selector));
  const list = $("#habitList");
  const dateInput = $("#focusDate");
  const today = Store.today();
  const state = {date: today, habits: [], timer: null, optionsId: null, editId: null, deleteId: null, timeHabitId: null, timeDate: today, toastTimer: null, deleteTimer: null, notificationExpanded: false};
  const reduceMotion = window.matchMedia("(prefers-reduced-motion: reduce)").matches;
  const isAndroid = Boolean(window.Android);

  function setRadioValue(form, name, value) {
    form.querySelectorAll('input[type="radio"][name="' + name + '"]').forEach(input => {
      input.checked = input.value === String(value);
    });
  }

  function radioValue(form, name) {
    return form.querySelector('input[type="radio"][name="' + name + '"]:checked')?.value || "";
  }

  function syncFormControls(form) {
    const trackingSource = radioValue(form, "trackingSource");
    const trackBy = radioValue(form, "trackBy");
    form.classList.toggle("is-automatic", trackingSource === "automatic");
    form.classList.toggle("tracks-timer", trackBy === "timer");
    form.classList.toggle("tracks-cumulative", trackBy === "cumulative");
    form.classList.toggle("tracks-checkoff", trackBy === "checkoff");
    form.querySelectorAll('.tracking-fields input[name="trackBy"]').forEach(input => {
      input.disabled = trackingSource === "automatic" && input.value === "timer";
      input.closest("label").classList.toggle("disabled-option", input.disabled);
    });
    form.querySelectorAll('input[name="trackingSource"]').forEach(input => {
      input.disabled = false;
      input.closest("label").classList.toggle("disabled-option", input.disabled);
    });
    form.querySelectorAll(".segmented input, .frequency-options input, .custom-days input").forEach(input => {
      input.closest("label").classList.toggle("selected-option", input.checked);
    });
  }

  function localDate(value) {
    const [year, month, day] = value.split("-").map(Number);
    return new Date(year, month - 1, day, 12);
  }

  function isoDate(date) {
    return [date.getFullYear(), String(date.getMonth() + 1).padStart(2, "0"), String(date.getDate()).padStart(2, "0")].join("-");
  }

  function relativeLabel(value) {
    const distance = Math.round((localDate(today) - localDate(value)) / 86400000);
    if (distance === 0) return "Today";
    if (distance === 1) return "Yesterday";
    return distance + " days ago";
  }

  function timerText(seconds) {
    const total = Math.max(0, Math.floor(Number(seconds) || 0));
    const hours = Math.floor(total / 3600);
    const minutes = Math.floor((total % 3600) / 60);
    const secs = total % 60;
    return [hours, minutes, secs].map(value => String(value).padStart(2, "0")).join(":");
  }

  function formatDate(value, options) {
    return new Intl.DateTimeFormat(undefined, options || {weekday: "short", month: "short", day: "numeric", year: "numeric"}).format(localDate(value));
  }

  function setNotice(element, text, isError) {
    element.textContent = text || "";
    element.classList.toggle("error", Boolean(isError));
  }

  function notify(message, undo) {
    const host = $("#toast");
    host.replaceChildren();
    const text = document.createElement("span");
    text.textContent = message;
    host.append(text);
    if (undo) {
      const button = document.createElement("button");
      button.type = "button";
      button.textContent = "Undo";
      button.addEventListener("click", () => {
        window.clearTimeout(state.toastTimer);
        host.classList.remove("visible");
        Promise.resolve(undo()).then(render).catch(error => notify(error.message));
      });
      host.append(button);
    }
    host.classList.add("visible");
    window.clearTimeout(state.toastTimer);
    state.toastTimer = window.setTimeout(() => host.classList.remove("visible"), 6000);
  }

  function currentHabit(id) {
    return state.habits.find(habit => habit.id === id);
  }

  function makeButton(text, className, label) {
    const button = document.createElement("button");
    button.type = "button";
    button.className = className;
    button.textContent = text;
    if (label) button.setAttribute("aria-label", label);
    return button;
  }

  function createRow(habit) {
    const shell = document.createElement("li");
    shell.className = "habit-row-shell";
    shell.dataset.id = habit.id;
    const archiveBackground = document.createElement("span");
    archiveBackground.className = "swipe-action archive-action";
    archiveBackground.textContent = "Archive";
    const editBackground = document.createElement("span");
    editBackground.className = "swipe-action edit-action";
    editBackground.textContent = "Edit";
    const row = document.createElement("article");
    row.className = "habit-row " + (habit.type === "quit" ? "is-quit" : "is-build");
    row.dataset.id = habit.id;

    const handle = makeButton("::", "drag-handle", "Reorder " + habit.name);
    handle.dataset.dragHandle = "true";
    handle.draggable = true;
    const main = document.createElement("div");
    main.className = "habit-main";
    const titleLine = document.createElement("div");
    titleLine.className = "habit-title-line";
    const name = makeButton(habit.name, "habit-name", "Options for " + habit.name);
    name.dataset.action = "habit-options";
    name.dataset.id = habit.id;
    titleLine.append(name);
    if (habit.tag) {
      const tag = document.createElement("span");
      tag.className = "habit-tag";
      tag.textContent = habit.tag;
      titleLine.append(tag);
    }
    if (habit.tracking_source === "automatic") {
      const badge = document.createElement("span");
      badge.className = "auto-badge";
      badge.textContent = "Auto";
      titleLine.append(badge);
    }
    const subtitle = document.createElement("p");
    subtitle.className = "habit-subtitle";
    const controls = document.createElement("div");
    controls.className = "habit-controls";
    const isTimer = habit.track_by === "timer";
    const isCumulative = habit.track_by === "cumulative";
    const activeTimer = state.timer && state.timer.id === habit.id && state.timer.date === state.date ? state.timer : null;
    const value = Number(habit.value || 0);
    const goal = Number(habit.goal ?? habit.target ?? 1);
    const overLimit = habit.type === "quit" && value > goal;

    if (habit.tracking_source === "automatic") {
      subtitle.textContent = "Waiting for " + habit.app;
    } else if (isTimer) {
      const elapsed = activeTimer ? activeTimer.seconds : value;
      const timerGoal = goal;
      if (habit.type === "quit" && activeTimer && activeTimer.running) {
        const shown = Math.min(elapsed, timerGoal);
        subtitle.textContent = timerText(shown) + " / " + timerText(timerGoal) + (elapsed >= timerGoal ? " · stop now" : "");
        if (elapsed >= timerGoal) row.classList.add("stop-now");
        if (elapsed > timerGoal + 60) {
          subtitle.textContent = timerText(elapsed) + " / " + timerText(timerGoal) + " · over limit";
          row.classList.remove("stop-now");
          row.classList.add("over-limit");
        }
      } else {
        subtitle.textContent = timerText(elapsed) + " / " + timerText(timerGoal);
        if (habit.type === "quit" && elapsed > timerGoal) row.classList.add("over-limit");
      }
      if (activeTimer && activeTimer.running) {
        controls.append(makeButton("Ⅱ", "control-button running", "Pause " + habit.name));
        controls.lastChild.dataset.action = "pause-timer";
        controls.lastChild.dataset.id = habit.id;
      } else if (activeTimer && activeTimer.finished) {
        controls.append(makeButton("✎", "control-button", "Edit time for " + habit.name));
        controls.lastChild.dataset.action = "edit-finished-time";
        controls.lastChild.dataset.id = habit.id;
      } else {
        controls.append(makeButton("▶", "control-button primary-control", (state.date < today ? "Enter time for " : "Start ") + habit.name));
        controls.lastChild.dataset.action = state.date < today ? "enter-time" : "start-timer";
        controls.lastChild.dataset.id = habit.id;
      }
    } else if (isCumulative) {
      subtitle.textContent = value + "/" + goal + " " + (habit.unit || "times");
      if (habit.type === "quit" && overLimit) row.classList.add("over-limit");
      if (habit.tracking_source !== "automatic") {
        if (value > 0) {
          controls.append(makeButton("−", "control-button", "Remove one " + (habit.unit || "unit") + " from " + habit.name));
          controls.lastChild.dataset.action = "add-unit";
          controls.lastChild.dataset.delta = "-1";
          controls.lastChild.dataset.id = habit.id;
        }
        controls.append(makeButton("+", "control-button primary-control", "Add one " + (habit.unit || "unit") + " to " + habit.name));
        controls.lastChild.dataset.action = "add-unit";
        controls.lastChild.dataset.delta = "1";
        controls.lastChild.dataset.id = habit.id;
      }
    } else {
      const done = value > 0 || habit.closed;
      subtitle.textContent = done ? "Done" : "Not done";
      if (habit.type === "quit" && overLimit) row.classList.add("over-limit");
      if (habit.tracking_source !== "automatic") {
        const label = document.createElement("label");
        label.className = "check-control";
        const checkbox = document.createElement("input");
        checkbox.type = "checkbox";
        checkbox.checked = done;
        checkbox.setAttribute("aria-label", "Mark " + habit.name + (done ? " not done" : " done"));
        checkbox.dataset.action = "set-done";
        checkbox.dataset.id = habit.id;
        const box = document.createElement("span");
        label.append(checkbox, box);
        controls.append(label);
      }
    }
    main.append(titleLine, subtitle);
    row.append(handle, main, controls);
    shell.append(archiveBackground, editBackground, row);
    return shell;
  }

  async function renderHome() {
    dateInput.value = formatHomeDate(state.date);
    const [year, month, day] = state.date.split("-").map(Number);
    $("#dateRelative").textContent = new Date(year, month - 1, day).toLocaleDateString("en-US", { weekday: "long" });
    try {
      state.habits = await Store.getHabits(state.date);
      state.timer = await Store.getTimer();
      paintHome();
      setNotice($("#homeNotice"), "", false);
    } catch (error) {
      setNotice($("#homeNotice"), error.message, true);
    }
  }

  function paintHome() {
    const visible = state.habits.filter(habit => !habit.deleted && (!habit.archived_at || state.date < habit.archived_at));
    const fragment = document.createDocumentFragment();
    visible.forEach(habit => fragment.append(createRow(habit)));
    list.replaceChildren(fragment);
    $("#emptyHabits").classList.toggle("hidden", visible.length > 0);
  }

  function setRoute() {
    const route = location.hash.slice(1) || "home";
    const active = ["home", "analytics", "settings"].includes(route) ? route : "home";
    $$(".screen").forEach(screen => screen.classList.toggle("hidden", screen.id !== active));
    $$("[data-route]").forEach(link => {
      if (link.dataset.route === active) link.setAttribute("aria-current", "page");
      else link.removeAttribute("aria-current");
    });
    if (active === "home") renderHome();
    if (active === "analytics") renderAnalytics();
    if (active === "settings") renderSettings();
  }

  function appendMetric(parent, label, value) {
    const line = document.createElement("div");
    const title = document.createElement("strong");
    title.textContent = label + ": ";
    const text = document.createElement("span");
    text.textContent = value;
    line.append(title, text);
    parent.append(line);
  }

  async function renderAnalytics() {
    try {
      const recentStart = isoDate(new Date(localDate(today).getTime() - 29 * 86400000));
      const [allTime, recent, rewards] = await Promise.all([
        Store.getSummary(),
        Store.getSummary(recentStart, today),
        Store.getRewards()
      ]);
      $("#allTimeSessions").textContent = String(allTime.sessions || 0);
      $("#rewardPoints").textContent = String(rewards.points || 0);
      const total = Number(recent.sessions || 0);
      const mix = $("#activityMix");
      mix.replaceChildren();
      (recent.categories || []).forEach(category => {
        const row = document.createElement("div");
        row.className = "mix-line";
        const label = document.createElement("span");
        label.textContent = category.category;
        const track = document.createElement("span");
        track.className = "mix-track";
        const fill = document.createElement("progress");
        fill.className = "mix-progress";
        fill.max = total || 1;
        fill.value = category.sessions;
        fill.setAttribute("aria-label", category.category + " activity share");
        track.append(fill);
        const count = document.createElement("strong");
        count.textContent = String(category.sessions);
        row.append(label, track, count);
        mix.append(row);
      });
      $("#mixSummary").textContent = total + " sessions across " + (recent.categories || []).length + " activity groups.";
      const details = $("#allTimeDetails");
      details.replaceChildren();
      (allTime.categories || []).forEach(category => {
        appendMetric(details, category.category, category.sessions + " sessions · " + category.hours + " hours");
      });
      const week = allTime.most_active_week;
      const weekHost = $("#mostActiveWeek");
      weekHost.replaceChildren();
      if (week) {
        appendMetric(weekHost, "Week", formatDate(week.start, {month: "short", day: "numeric"}) + " – " + formatDate(week.end, {month: "short", day: "numeric", year: "numeric"}));
        appendMetric(weekHost, "Active days", String(week.active_days));
        appendMetric(weekHost, "Sessions", String(week.sessions));
      } else {
        weekHost.textContent = "No activity yet.";
      }
      renderRewards(rewards);
      await renderYearSummary();
    } catch (error) {
      notify(error.message);
    }
  }

  function renderRewards(rewards) {
    const host = $("#rewardList");
    host.replaceChildren();
    const available = (rewards.credits || []).filter(item => item.status === "available");
    if (!available.length) {
      const empty = document.createElement("p");
      empty.className = "muted";
      empty.textContent = "No Half-Day credits yet.";
      host.append(empty);
    }
    available.forEach(reward => {
      const row = document.createElement("div");
      row.className = "reward-row";
      const label = document.createElement("span");
      label.textContent = "Half-Day credit · " + formatDate(reward.earned_at.slice(0, 10));
      const button = makeButton("Take reward", "primary-button", "Take Zero-Expectation Half-Day reward");
      button.addEventListener("click", async () => {
        try {
          await Store.claimReward(reward.id);
          await renderAnalytics();
        } catch (error) {
          notify(error.message);
        }
      });
      row.append(label, button);
      host.append(row);
    });
  }

  async function renderYearSummary() {
    const year = $("#summaryYear").value || String(new Date().getFullYear());
    const summary = await Store.getSummary(year + "-01-01", year + "-12-31");
    const host = $("#yearSummary");
    host.replaceChildren();
    appendMetric(host, "Sessions", String(summary.sessions || 0));
    (summary.categories || []).forEach(category => appendMetric(host, category.category, category.sessions + " sessions · " + category.hours + " hours"));
  }

  async function renderSettings() {
    try {
      const settings = await Store.getSyncSettings();
      $("#serverUrl").value = settings.url || "";
      $("#serverToken").value = settings.token || "";
      $("#pendingCount").textContent = (await Store.pendingCount()) + " changes waiting";
      $("#archivedCount").textContent = String((await Store.getArchived()).length);
      setNotice($("#syncNotice"), "", false);
    } catch (error) {
      setNotice($("#syncNotice"), error.message, true);
    }
  }

  function setNotificationCount(count) {
    const badge = $("#reminderCount");
    const unread = Math.max(0, Number(count || 0));
    badge.textContent = unread > 99 ? "99+" : String(unread);
    badge.classList.toggle("hidden", unread === 0);
    $("#reminderBell").setAttribute(
      "aria-label",
      unread ? "Habit reminders, " + unread + " unread" : "Habit reminders"
    );
    $("#notificationUnreadSummary").textContent = unread
      ? unread + " unread " + (unread === 1 ? "reminder" : "reminders")
      : "No unread reminders";
  }

  function appendNotification(parent, item, upcoming) {
    const row = upcoming
      ? document.createElement("article")
      : makeButton("", "notification-item", "Mark reminder read");
    row.className = "notification-item" + (item.status === "unread" ? " unread" : "") + (upcoming ? " upcoming-item" : "");
    const title = document.createElement("strong");
    title.textContent = item.title || "Reminder";
    const message = document.createElement("span");
    message.className = "notification-message";
    message.textContent = item.message || "";
    row.append(title, message);
    const timeLabel = document.createElement("time");
    const scheduled = item.scheduled_for || item.delivered_at || item.created_at;
    if (scheduled) {
      timeLabel.dateTime = scheduled;
      timeLabel.textContent = new Intl.DateTimeFormat(undefined, upcoming
        ? {weekday: "short", month: "short", day: "numeric", hour: "numeric", minute: "2-digit"}
        : {month: "short", day: "numeric", hour: "numeric", minute: "2-digit"}
      ).format(new Date(scheduled));
      row.append(timeLabel);
    }
    if (!upcoming) {
      row.setAttribute("aria-label", title.textContent + ". " + message.textContent);
      row.addEventListener("click", async () => {
        try {
          await Store.markNotificationRead(item.id);
          await renderNotifications();
        } catch (error) {
          showNotificationError(error.message);
        }
      });
    }
    parent.append(row);
  }

  function showNotificationError(message) {
    const host = $("#notificationError");
    host.textContent = message;
    host.classList.remove("hidden");
  }

  async function renderNotifications() {
    try {
      const data = await Store.getNotifications();
      const notifications = data.notifications || [];
      const upcoming = data.upcoming || [];
      const unreadCount = Number(data.unread_count || 0);
      setNotificationCount(unreadCount);

      const shown = state.notificationExpanded ? notifications : notifications.slice(0, 3);
      const listHost = $("#notificationList");
      listHost.replaceChildren();
      shown.forEach(item => appendNotification(listHost, item, false));

      const expand = $("#notificationExpand");
      expand.classList.toggle("hidden", notifications.length <= 3);
      expand.textContent = state.notificationExpanded ? "Show less" : "View all";
      expand.setAttribute("aria-expanded", String(state.notificationExpanded));

      const upcomingHost = $("#upcomingList");
      upcomingHost.replaceChildren();
      const upcomingSection = $("#upcomingSection");
      upcomingSection.classList.toggle("hidden", upcoming.length === 0);
      upcoming.forEach(item => appendNotification(upcomingHost, item, true));

      $("#notificationEmpty").classList.toggle("hidden", notifications.length > 0 || upcoming.length > 0);
      $("#notificationError").classList.add("hidden");
    } catch (error) {
      showNotificationError(error.message);
    }
  }

  async function toggleNotificationInbox() {
    const bell = $("#reminderBell");
    const inbox = $("#reminderInbox");
    const open = inbox.classList.contains("hidden");
    inbox.classList.toggle("hidden", !open);
    bell.setAttribute("aria-expanded", String(open));
    if (open) {
      state.notificationExpanded = false;
      await renderNotifications();
    }
  }

  function closeNotificationInbox() {
    $("#reminderInbox").classList.add("hidden");
    $("#reminderBell").setAttribute("aria-expanded", "false");
  }

  function showDialog(id) {
    const dialog = $("#" + id);

    if (id === "habitDialog") {
      $("#habitCalendar").classList.add("hidden");
      $("#homeCalendar").classList.add("hidden");
    }

    if (dialog && !dialog.open) {
      dialog.showModal();
    }
  }

  function closeDialog(id) {
    const dialog = $("#" + id);
    if (dialog && dialog.open) dialog.close();
  }

  let calendarView = new Date();

function formatStartDate(value) {
  if (!value) return "";
  const [year, month, day] = value.split("-").map(Number);
  return new Date(year, month - 1, day).toLocaleDateString("en-US", {
    month: "long",
    day: "numeric",
    year: "numeric"
  });
}

function formatHomeDate(value) {
  if (!value) return "";
  const [year, month, day] = value.split("-").map(Number);
  return new Date(year, month - 1, day).toLocaleDateString("en-US", {
    month: "short",
    day: "2-digit",
    year: "numeric"
  });
}

function renderCalendar(monthElement, gridElement, selected, minDate, maxDate) {
  const year = calendarView.getFullYear();
  const month = calendarView.getMonth();

  $(monthElement).textContent = calendarView.toLocaleDateString("en-US", {
    month: "long",
    year: "numeric"
  });

  const grid = $(gridElement);
  grid.replaceChildren();

  const firstDay = new Date(year, month, 1);
  const offset = (firstDay.getDay() + 6) % 7;

  for (let i = 0; i < 42; i++) {
    const date = new Date(year, month, 1 - offset + i);

    const value = [
      date.getFullYear(),
      String(date.getMonth() + 1).padStart(2, "0"),
      String(date.getDate()).padStart(2, "0")
    ].join("-");

    const button = document.createElement("button");
    button.type = "button";
    button.textContent = date.getDate();
    button.dataset.date = value;

    if (date.getMonth() !== month) {
      button.classList.add("outside-month");
    }

    if (value === selected) {
      button.classList.add("selected");
    }

    button.disabled =
      (minDate && value < minDate) ||
      (maxDate && value > maxDate);

    grid.append(button);
  }
}

function renderStartCalendar() {
  renderCalendar(
    "#calendarMonth",
    "#calendarDays",
    $("#habitStart").value,
    today,
    null
  );
}

function renderHomeCalendar() {
  renderCalendar(
    "#homeCalendarMonth",
    "#homeCalendarDays",
    state.date,
    null,
    today
  );

  $("#homeCalendarToday").disabled = state.date === today;
}

function toggleStartCalendar() {
  const calendar = $("#habitCalendar");
  const opening = calendar.classList.contains("hidden");

  if (opening) {
    const value = $("#habitStart").value || today;
    const [year, month] = value.split("-").map(Number);
    calendarView = new Date(year, month - 1, 1);
    renderStartCalendar();
    calendar.classList.remove("hidden");
  } else {
    calendar.classList.add("hidden");
  }
}

let homeCalendarHistoryEntry = false;

function closeHomeCalendar() {
  const calendar = $("#homeCalendar");

  if (calendar.classList.contains("hidden")) return;

  calendar.classList.add("hidden");

  if (homeCalendarHistoryEntry) {
    homeCalendarHistoryEntry = false;
    history.back();
  }
}

function toggleHomeCalendar() {
  const calendar = $("#homeCalendar");
  const opening = calendar.classList.contains("hidden");

  $("#habitCalendar").classList.add("hidden");

  if (opening) {
    const [year, month] = state.date.split("-").map(Number);
    calendarView = new Date(year, month - 1, 1);
    renderHomeCalendar();
    calendar.classList.remove("hidden");

    history.pushState({ homeCalendarOpen: true }, "", location.href);
    homeCalendarHistoryEntry = true;
  } else {
    closeHomeCalendar();
  }
}

  function setFormHabit(habit) {
    const form = $("#habitForm");
    const history = Boolean(habit && habit.history_count > 0);
    $("#habitDialogTitle").textContent = habit ? "Edit habit" : "Add habit";
    $("#habitSubmit").textContent = habit ? "Save changes" : "Add habit";
    form.elements.namedItem("name").value = habit ? habit.name : "";
    form.elements.namedItem("tag").value = habit ? habit.tag || "" : "";
    setRadioValue(form, "habitType", habit ? habit.type : "build");
    setRadioValue(form, "trackingSource", habit ? habit.tracking_source : "manual");
    form.elements.namedItem("app").value = habit ? habit.app || "" : "";
    setRadioValue(form, "trackBy", habit ? habit.track_by : "checkoff");
    form.elements.namedItem("target").value = habit ? habit.target : "1";
    $("#habitUnit").value = habit ? habit.unit || "times" : "times";
    $("#timerTarget").value = habit ? Math.floor(Number(habit.target || 0) / 60) : 30;
    $("#timerUnit").value = "minutes";
    const startInput = form.elements.namedItem("start_date");
    startInput.min = today;
    startInput.value = habit && (history || habit.start_date >= today) ? habit.start_date : today;
    const frequency = habit ? habit.frequency : {type: "daily", days: []};
    setRadioValue(form, "frequencyType", frequency.type);
    $$('input[name="frequencyDay"]').forEach(input => { input.checked = (frequency.days || []).includes(Number(input.value)); });
    setRadioValue(form, "reminderEnabled", habit && habit.reminder && habit.reminder.enabled ? "true" : "false");
    $("#reminderTime").value = habit && habit.reminder && habit.reminder.time || "09:00";
    $("#reminderHours").value = habit && habit.reminder && habit.reminder.hours || "3";
    startInput.disabled = history;
    form.dataset.trackLocked = String(history);
    form.dataset.lockedTrackBy = history ? habit.track_by : "";
    $("#habitFormError").textContent = "";
    syncFormControls(form);
    updatePreview();
    showDialog("habitDialog");
  }

  function formPayload() {
    const form = $("#habitForm");
    const trackBy = radioValue(form, "trackBy");
    const source = radioValue(form, "trackingSource");
    const isTimer = trackBy === "timer";
    const durationUnit = $("#timerUnit").value;
    const target = isTimer
      ? Number($("#timerTarget").value) * (durationUnit === "hours" ? 3600 : 60)
      : trackBy === "checkoff" ? 1 : Number($("#habitTarget").value);
    const frequencyType = radioValue(form, "frequencyType");
    const reminderOn = radioValue(form, "reminderEnabled") === "true";
    let reminder = null;
    if (reminderOn) {
      reminder = trackBy === "cumulative"
        ? {enabled: true, kind: "interval", hours: Number($("#reminderHours").value), from: "08:00", to: "20:00"}
        : {enabled: true, kind: "at", time: $("#reminderTime").value};
    }
    return {
      name: form.elements.namedItem("name").value.trim(),
      tag: form.elements.namedItem("tag").value.trim() || null,
      type: radioValue(form, "habitType"),
      tracking_source: source,
      app: source === "automatic" ? $("#habitApp").value : null,
      track_by: trackBy,
      target,
      unit: isTimer ? "seconds" : trackBy === "checkoff" ? "times" : $("#habitUnit").value.trim(),
      duration_unit: isTimer ? durationUnit : null,
      start_date: form.elements.namedItem("start_date").value,
      frequency: {
        type: frequencyType,
        days: frequencyType === "custom" ? $$('input[name="frequencyDay"]:checked').map(input => Number(input.value)) : []
      },
      reminder
    };
  }

  function updatePreview() {
    const form = $("#habitForm");
    syncFormControls(form);
    const data = formPayload();
    form.classList.toggle("frequency-custom", data.frequency.type === "custom");
    form.classList.toggle("reminder-enabled", Boolean(data.reminder && data.reminder.enabled));
    form.classList.toggle("is-quit", data.type === "quit");
    $("#habitPreview").replaceChildren();
    const name = document.createElement("span");
    name.className = "preview-name";
    name.textContent = data.name || "Your habit";
    $("#habitPreview").append(name);
    if (data.tag) {
      const tag = document.createElement("span");
      tag.className = "habit-tag";
      tag.textContent = data.tag;
      $("#habitPreview").append(tag);
    }
    const control = document.createElement("span");
    control.className = "preview-control";
    control.textContent = data.track_by === "timer" ? "▶" : data.track_by === "cumulative" ? "−  +" : "□";
    $("#habitPreview").append(control);
  }

  async function submitHabit(event) {
    event.preventDefault();
    const payload = formPayload();
    const errorHost = $("#habitFormError");
    if (payload.tracking_source === "automatic" && !payload.app) {
      setNotice(errorHost, "Choose an app for automatic tracking.", true);
      return;
    }
    if (payload.start_date < today) {
      setNotice(errorHost, "Start date must be today or later.", true);
      return;
    }
    if (payload.frequency.type === "custom" && !payload.frequency.days.length) {
      setNotice(errorHost, "Choose at least one day.", true);
      return;
    }
    try {
      if (state.editId) await Store.updateHabit(state.editId, payload);
      else await Store.addHabit(payload);
      closeDialog("habitDialog");
      state.editId = null;
      await render();
    } catch (error) {
      setNotice(errorHost, error.message, true);
    }
  }

  async function openOptions(id) {
    const habit = currentHabit(id);
    if (!habit) return;
    state.optionsId = id;
    $("#optionsTitle").textContent = habit.name;
    $("#optionsHabitName").textContent = habit.tag || "";
    showDialog("habitOptionsDialog");
  }

  async function archive(id, toast) {
    const habit = currentHabit(id);
    if (!habit) return;
    await Store.archiveHabit(id);
    closeDialog("habitOptionsDialog");
    if (toast) notify("Archived " + habit.name + " · Undo", () => Store.restoreHabit(id));
    await render();
  }

  async function startTimer(id) {
    try {
      await Store.startTimer(id);
      await render();
    } catch (error) {
      notify(error.message);
    }
  }

  async function pauseTimer(id) {
    try {
      const timer = await Store.pauseTimer();
      const habit = currentHabit(id);
      $("#pausedTimerName").textContent = (habit ? habit.name : "Timer") + " · " + timerText(timer.seconds);
      showDialog("timerPauseDialog");
      await renderHome();
    } catch (error) {
      notify(error.message);
    }
  }

  async function finishTimer() {
    try {
      await Store.finishTimer();
      closeDialog("timerPauseDialog");
      await render();
    } catch (error) {
      notify(error.message);
    }
  }

  function openTimeEditor(id, day, seconds) {
    state.timeHabitId = id;
    state.timeDate = day;
    state.timeMode = state.timer && state.timer.id === id && !state.timer.finished ? "finish" : "edit";
    $("#editHours").value = Math.floor(seconds / 3600);
    $("#editMinutes").value = Math.floor((seconds % 3600) / 60);
    $("#editTimeError").textContent = "";
    showDialog("editTimeDialog");
  }

  async function submitTime(event) {
    event.preventDefault();
    const hours = Number($("#editHours").value);
    const minutes = Number($("#editMinutes").value);
    if (!Number.isInteger(hours) || hours < 0 || !Number.isInteger(minutes) || minutes < 0 || minutes > 59) {
      setNotice($("#editTimeError"), "Enter non-negative hours and 0–59 minutes.", true);
      return;
    }
    try {
      const seconds = hours * 3600 + minutes * 60;
      if (state.timeMode === "finish" && state.timeDate === today) await Store.finishTimer(seconds);
      else await Store.saveTime(state.timeHabitId, state.timeDate, seconds);
      closeDialog("editTimeDialog");
      await render();
    } catch (error) {
      setNotice($("#editTimeError"), error.message, true);
    }
  }

  async function renderArchived() {
    const host = $("#archivedList");
    host.replaceChildren();
    const habits = await Store.getArchived();
    $("#archivedCount").textContent = String(habits.length);
    if (!habits.length) {
      const empty = document.createElement("p");
      empty.className = "muted";
      empty.textContent = "Nothing archived.";
      host.append(empty);
      return;
    }
    habits.forEach(habit => {
      const row = document.createElement("div");
      row.className = "archived-row";
      const details = document.createElement("div");
      const name = document.createElement("strong");
      name.textContent = habit.name;
      const meta = document.createElement("small");
      meta.textContent = [habit.tag, "Archived " + habit.archived_at].filter(Boolean).join(" · ");
      details.append(name, meta);
      const actions = document.createElement("div");
      actions.className = "archived-actions";
      const restore = makeButton("Restore", "", "Restore " + habit.name);
      restore.addEventListener("click", async () => {
        try { await Store.restoreHabit(habit.id); await renderArchived(); await render(); }
        catch (error) { notify(error.message); }
      });
      const remove = makeButton("Delete", "danger-button", "Delete " + habit.name);
      remove.addEventListener("click", () => openDelete(habit));
      actions.append(restore, remove);
      row.append(details, actions);
      host.append(row);
    });
  }

  async function openDelete(habit) {
    const days = await Store.historyDays(habit.id);
    state.deleteId = habit.id;
    $("#deleteConfirmMessage").textContent = "Delete " + habit.name + "? This erases the habit and its " + days + " days of history. It can't be undone.";
    const button = $("#confirmDeleteButton");
    let seconds = 10;
    button.disabled = true;
    button.textContent = "Delete (" + seconds + ")";
    window.clearInterval(state.deleteTimer);
    state.deleteTimer = window.setInterval(() => {
      seconds -= 1;
      if (seconds <= 0) {
        window.clearInterval(state.deleteTimer);
        button.disabled = false;
        button.textContent = "Delete";
      } else button.textContent = "Delete (" + seconds + ")";
    }, 1000);
    showDialog("deleteConfirmDialog");
  }

  async function doSync() {
    const settings = {url: $("#serverUrl").value.trim(), token: $("#serverToken").value};
    try {
      await Store.saveSyncSettings(settings);
      setNotice($("#syncNotice"), "Syncing…", false);
      await Store.sync();
      setNotice($("#syncNotice"), "Synced.", false);
      await render();
      await renderNotifications();
    } catch (error) {
      setNotice($("#syncNotice"), error.message, true);
      await renderNotifications();
    }
  }

  async function render() {
    const route = location.hash.slice(1) || "home";
    if (route === "analytics") await renderAnalytics();
    else if (route === "settings") await renderSettings();
    else await renderHome();
  }

  async function actionClick(event) {
    const button = event.target.closest("button[data-action]");
    if (!button) return;
    const id = button.dataset.id;
    try {
      switch (button.dataset.action) {
        case "add-habit":
          state.editId = null;
          setFormHabit(null);
          break;
        case "habit-options":
          await openOptions(id);
          break;
        case "start-timer":
          await startTimer(id);
          break;
        case "pause-timer":
          await pauseTimer(id);
          break;
        case "edit-finished-time":
        case "enter-time":
          openTimeEditor(id, state.date, Number(currentHabit(id).value || 0));
          break;
        case "add-unit":
          {
            const pending = Store.addUnit(id, state.date, Number(button.dataset.delta));
            await renderHome();
            await pending;
            await renderHome();
          }
          break;
      }
    } catch (error) {
      notify(error.message);
    }
  }

  async function onListChange(event) {
    const checkbox = event.target.closest('input[data-action="set-done"]');
    if (!checkbox) return;
    try {
      const pending = Store.setDone(checkbox.dataset.id, state.date, checkbox.checked);
      await renderHome();
      await pending;
      await renderHome();
    } catch (error) {
      notify(error.message);
      await render();
    }
  }

  let swipe = null;
  let pointerDrag = null;
  function pointerDown(event) {
    const handle = event.target.closest(".drag-handle");
    if (handle) {
      pointerDrag = {id: handle.closest(".habit-row").dataset.id, pointerId: event.pointerId};
      handle.setPointerCapture(event.pointerId);
      event.preventDefault();
      return;
    }
    const row = event.target.closest(".habit-row");
    if (!row || event.target.closest(".drag-handle, .habit-controls, button, input, label")) return;
    swipe = {row, x: event.clientX, y: event.clientY, dx: 0};
  }

  function pointerMove(event) {
    if (pointerDrag) {
      event.preventDefault();
      const target = document.elementFromPoint(event.clientX, event.clientY)?.closest(".habit-row");
      $$(".habit-row").forEach(row => row.classList.toggle("drag-target", Boolean(target && row === target)));
      return;
    }
    if (!swipe) return;
    const dx = event.clientX - swipe.x;
    const dy = event.clientY - swipe.y;
    if (Math.abs(dy) > Math.abs(dx) + 4) {
      swipe = null;
      return;
    }
    swipe.dx = dx;
    swipe.row.classList.add("swiping");
    swipe.row.classList.toggle("swipe-left", dx < -swipe.row.getBoundingClientRect().width / 3);
    swipe.row.classList.toggle("swipe-right", dx > swipe.row.getBoundingClientRect().width / 3);
  }

  async function commitReorder(source, target) {
    if (!target || target.dataset.id === source) return;
    const visibleIds = state.habits.slice().sort((a, b) => a.position - b.position).map(habit => habit.id);
    const from = visibleIds.indexOf(source), to = visibleIds.indexOf(target.dataset.id);
    if (from < 0 || to < 0) return;
    visibleIds.splice(from, 1);
    visibleIds.splice(to, 0, source);
    try { await Store.reorder(visibleIds); await renderHome(); }
    catch (error) { notify(error.message); }
  }

  async function pointerUp(event) {
    if (pointerDrag) {
      const source = pointerDrag.id;
      pointerDrag = null;
      $$(".habit-row").forEach(row => row.classList.remove("drag-target"));
      await commitReorder(source, document.elementFromPoint(event.clientX, event.clientY)?.closest(".habit-row"));
      return;
    }
    if (!swipe) return;
    const {row, dx} = swipe;
    swipe = null;
    row.classList.remove("swiping");
    row.classList.remove("swipe-left", "swipe-right");
    const width = row.getBoundingClientRect().width;
    if (Math.abs(dx) < width / 3) return;
    try {
      const editSwipe = isAndroid ? dx > 0 : dx < 0;
      if (editSwipe) {
        state.editId = row.dataset.id;
        const habit = currentHabit(state.editId);
        if (habit) {
          habit.history_count = await Store.historyDays(habit.id);
          setFormHabit(habit);
        }
      } else {
        await archive(row.dataset.id, true);
      }
    } catch (error) { notify(error.message); }
  }

  function moveWithKeyboard(event) {
    const handle = event.target.closest(".drag-handle");
    if (!handle || !["ArrowUp", "ArrowDown"].includes(event.key)) return;
    const rows = $$(".habit-row");
    const current = handle.closest(".habit-row");
    const index = rows.indexOf(current);
    const target = rows[index + (event.key === "ArrowUp" ? -1 : 1)];
    if (!target) return;
    event.preventDefault();
    commitReorder(current.dataset.id, target);
  }

  function configureDate() {
    dateInput.value = formatHomeDate(today);
    $("#habitStart").min = today;

    $("#focusDateToggle").addEventListener("click", toggleHomeCalendar);
    dateInput.addEventListener("click", toggleHomeCalendar);

    $("#homeCalendarPrev").addEventListener("click", () => {
      calendarView.setMonth(calendarView.getMonth() - 1);
      renderHomeCalendar();
    });

    $("#homeCalendarNext").addEventListener("click", () => {
      calendarView.setMonth(calendarView.getMonth() + 1);
      renderHomeCalendar();
    });

    $("#homeCalendarDays").addEventListener("click", async event => {
      const button = event.target.closest("[data-date]");

      if (!button || button.disabled) return;

      state.date = button.dataset.date;
      renderHomeCalendar();

      await renderHome();
    });

    $("#homeCalendarToday").addEventListener("click", () => {
      state.date = today;
      closeHomeCalendar();
      window.scrollTo({ top: 0, behavior: reduceMotion ? "auto" : "smooth" });
      renderHome();
    });
    document.addEventListener("click", event => {
      if (
        !$("#homeCalendar").classList.contains("hidden") &&
        !event.target.closest(".home-date-wrap")
      ) {
        closeHomeCalendar();
      }
    });

    document.addEventListener("keydown", event => {
      if (
        !$("#homeCalendar").classList.contains("hidden") &&
        (event.key === "Escape" || (isAndroid && event.key === "Backspace"))
      ) {
        event.preventDefault();
        closeHomeCalendar();
      }
    });

    window.addEventListener("popstate", () => {
      if (!$("#homeCalendar").classList.contains("hidden")) {
        homeCalendarHistoryEntry = false;
        $("#homeCalendar").classList.add("hidden");
      }
    });
  }
  async function init() {
    const yearSelect = $("#summaryYear");
    const thisYear = new Date().getFullYear();
    for (let year = thisYear; year >= thisYear - 10; year -= 1) {
      const option = document.createElement("option");
      option.value = String(year);
      option.textContent = String(year);
      yearSelect.append(option);
    }
    try {
      await Store.init();
      configureDate();
      setRoute();
      await renderNotifications();
    } catch (error) {
      setNotice($("#homeNotice"), error.message, true);
    }
    window.addEventListener("hashchange", setRoute);
    $("#habitForm").addEventListener("submit", submitHabit);
    $("#editTimeForm").addEventListener("submit", submitTime);
    $("#habitForm").addEventListener("input", updatePreview);
    $("#habitForm").addEventListener("change", event => {
      if (event.target.name === "trackingSource") {
        const timer = $('input[name="trackBy"][value="timer"]');
        if (event.target.value === "automatic" && timer.checked) {
          setRadioValue($("#habitForm"), "trackBy", "checkoff");
        }
      }
      updatePreview();
    });
    $("#timerPauseDialog").addEventListener("cancel", event => event.preventDefault());
    document.addEventListener("click", actionClick);
    list.addEventListener("change", onListChange);
    list.addEventListener("pointerdown", pointerDown);
    list.addEventListener("pointermove", pointerMove);
    list.addEventListener("pointerup", pointerUp);
    list.addEventListener("pointercancel", () => { swipe = null; pointerDrag = null; $$(".habit-row").forEach(row => row.classList.remove("drag-target")); });
    list.addEventListener("keydown", moveWithKeyboard);
    $$("[data-close]").forEach(button => button.addEventListener("click", () => closeDialog(button.dataset.close)));
    $$("[data-action='add-habit']").forEach(button => button.addEventListener("click", () => { state.editId = null; setFormHabit(null); }));
    $("#editHabitButton").addEventListener("click", async () => {
      const habit = currentHabit(state.optionsId);
      if (!habit) return;
      habit.history_count = await Store.historyDays(habit.id);
      closeDialog("habitOptionsDialog");
      state.editId = habit.id;
      setFormHabit(habit);
    });
    $("#archiveHabitButton").addEventListener("click", () => archive(state.optionsId, false).catch(error => notify(error.message)));
    $("#saveTimerButton").addEventListener("click", finishTimer);
    $("#editTimerButton").addEventListener("click", async () => {
      const timer = await Store.getTimer();
      if (!timer) return;
      closeDialog("timerPauseDialog");
      openTimeEditor(timer.id, timer.date, timer.seconds);
    });
    $("#resumeTimerButton").addEventListener("click", async () => {
      try { await Store.resumeTimer(); closeDialog("timerPauseDialog"); await render(); }
      catch (error) { notify(error.message); }
    });
    $("#discardTimerButton").addEventListener("click", async () => {
      await Store.discardTimer();
      closeDialog("timerPauseDialog");
      await render();
    });
    $("#openArchived").addEventListener("click", async () => { await renderArchived(); showDialog("archivedDialog"); });
    $("#confirmDeleteButton").addEventListener("click", async () => {
      try {
        await Store.deleteHabit(state.deleteId);
        closeDialog("deleteConfirmDialog");
        await renderArchived();
        await renderSettings();
      } catch (error) { notify(error.message); }
    });
    $("#syncButton").addEventListener("click", doSync);
    $("#summaryYear").addEventListener("change", () => renderYearSummary().catch(error => notify(error.message)));
    $("#reminderBell").addEventListener("click", toggleNotificationInbox);
    $("#markAllNotificationsRead").addEventListener("click", async () => {
      try {
        await Store.markAllNotificationsRead();
        await renderNotifications();
      } catch (error) {
        showNotificationError(error.message);
      }
    });
    $("#notificationExpand").addEventListener("click", async () => {
      state.notificationExpanded = !state.notificationExpanded;
      await renderNotifications();
    });
    document.addEventListener("click", event => {
      if (!event.target.closest(".reminder-menu")) closeNotificationInbox();
    });
    document.addEventListener("keydown", event => {
      if (event.key === "Escape" && !$("#reminderInbox").classList.contains("hidden")) {
        closeNotificationInbox();
      }
    });
    window.setInterval(async () => {
      if (location.hash && location.hash !== "#home") return;
      const timer = await Store.getTimer().catch(() => null);
      if (timer && timer.running) {
        state.timer = timer;
        paintHome();
      }
    }, 1000);
    window.setInterval(renderNotifications, 60000);
    $$('[data-route="home"]').forEach(link => link.addEventListener("click", event => {
      if (state.date < today) {
        state.date = today;
        if (location.hash === "" || location.hash === "#home") {
          event.preventDefault();
          renderHome();
        }
      } else if (location.hash === "" || location.hash === "#home") {
        event.preventDefault();
        window.scrollTo({top: 0, behavior: reduceMotion ? "auto" : "smooth"});
      }
    }));
    window.addEventListener("scroll", () => {
      if ((location.hash === "" || location.hash === "#home") && window.scrollY < 1 && state.date < today) {
        state.date = today;
        renderHome();
      }
    }, {passive: true});

    $("#habitStartToggle").addEventListener("click", toggleStartCalendar);

    $("#habitStartDisplay").addEventListener("click", () => {
      if (!$("#habitStartDisplay").disabled) toggleStartCalendar();
    });

    $("#calendarPrev").addEventListener("click", () => {
      calendarView.setMonth(calendarView.getMonth() - 1);
      renderStartCalendar();
    });

    $("#calendarNext").addEventListener("click", () => {
      calendarView.setMonth(calendarView.getMonth() + 1);
      renderStartCalendar();
    });

    $("#calendarDays").addEventListener("click", event => {
      const button = event.target.closest("[data-date]");
      if (!button || button.disabled) return;

      $("#habitStart").value = button.dataset.date;
      $("#habitStartDisplay").value = formatStartDate(button.dataset.date);
      $("#habitCalendar").classList.add("hidden");
    });
  }

  window.enableAndroidHomeLogo = function () {
    const logo = $("#androidHomeLogo");
    if (!logo) return;
    document.documentElement.classList.add("android-webview");
    logo.src = "logo.png";
    logo.hidden = false;
  };

  init();
})();
