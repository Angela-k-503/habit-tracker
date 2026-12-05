(function () {
  "use strict";

  const KEY = "whole-habits-v3";
  const SETTINGS_KEY = "whole-habits-sync-v1";
  const DAY = () => new Date().toLocaleDateString("en-CA");
  let state = {habits: [], values: {}, archived: [], queue: [], revision: 0, timer: null, rewards: {credits: [], points: 0}};
  let ready = false;

  function clone(value) {
    return JSON.parse(JSON.stringify(value));
  }

  function load() {
    try {
      const saved = JSON.parse(localStorage.getItem(KEY) || "null");
      if (saved && typeof saved === "object") state = {...state, ...saved};
    } catch (error) {
      throw new Error("Saved habit data could not be read.");
    }
  }

  function persist() {
    if (!window.Android) localStorage.setItem(KEY, JSON.stringify(state));
  }

  function android(method, payload) {
    if (!window.Android || typeof window.Android[method] !== "function") {
      return Promise.reject(new Error("Android storage method is unavailable: " + method));
    }
    try {
      const raw = window.Android[method](JSON.stringify(payload || {}));
      const result = typeof raw === "string" ? JSON.parse(raw) : raw;
      if (result && result.error) return Promise.reject(new Error(result.error));
      return Promise.resolve(result);
    } catch (error) {
      return Promise.reject(error);
    }
  }

  async function request(path, options) {
    const config = options || {};
    const response = await fetch(path, {
      method: config.method || "GET",
      headers: {
        "Content-Type": "application/json",
        "X-Requested-With": "XMLHttpRequest",
        ...(config.headers || {})
      },
      body: config.body === undefined ? undefined : JSON.stringify(config.body),
      cache: "no-store",
      credentials: "same-origin"
    });
    const data = await response.json().catch(() => ({}));
    if (!response.ok) throw new Error(data.error || "Request failed (" + response.status + ").");
    return data;
  }

  function valueKey(id, day) {
    return id + "|" + day;
  }

  function legacyStartDate(completions, habitId) {
    const prefix = habitId + "|";
    const days = Object.keys(completions || {})
      .filter(key => key.startsWith(prefix))
      .map(key => key.slice(prefix.length))
      .filter(day => /^\d{4}-\d{2}-\d{2}$/.test(day))
      .sort();
    return days[0] || DAY();
  }

  function stashHabit(habit) {
    const index = state.habits.findIndex(item => item.id === habit.id);
    if (index < 0) state.habits.push(habit);
    else state.habits[index] = {...state.habits[index], ...habit};
  }

  async function initializeBrowser() {
    load();
    const legacy = localStorage.getItem("whole-habits-v2");
    const bootstrap = await request("/api/bootstrap?date=" + encodeURIComponent(DAY()));
    if (Array.isArray(bootstrap.habits)) {
      state.habits = bootstrap.habits;
      state.values = {};
      for (const habit of bootstrap.habits) {
        for (const item of habit.history || []) state.values[valueKey(habit.id, item.date)] = item;
      }
    }
    state.rewards = bootstrap.rewards || state.rewards;
    state.revision = Number(bootstrap.revision || state.revision || 0);
    if (legacy && !state.legacyImported) {
      try {
        const old = JSON.parse(legacy);
        const known = new Set(state.habits.map(item => item.id));
        for (const habit of old.habits || []) {
          if (!known.has(habit.id) && !habit.deleted) {
            const migrated = {
              id: crypto.randomUUID(),
              name: habit.name,
              tag: habit.category || null,
              type: "build",
              tracking_source: "manual",
              track_by: "checkoff",
              target: 1,
              unit: habit.unit || "times",
              start_date: legacyStartDate(old.completions, habit.id),
              frequency: {type: "daily", days: []}
            };
            const created = await request("/api/habits", {method: "POST", body: migrated});
            stashHabit(created);
          }
        }
        state.legacyImported = true;
      } catch (error) {
        state.legacyImportError = error.message;
      }
    }
    persist();
  }

  async function init() {
    if (window.Android) {
      const legacy = localStorage.getItem("whole-habits-v2");
      const server = localStorage.getItem("phone-server") || "";
      const result = await android("init", {legacy, server});
      localStorage.removeItem("pc-token");
      localStorage.removeItem("phone-token");
      localStorage.removeItem("phone-server");
      if (result && result.ok) localStorage.removeItem("whole-habits-v2");
      if (result && result.state) state = {...state, ...result.state};
    } else {
      await initializeBrowser();
    }
    ready = true;
    return true;
  }

  async function getHabits(day) {
    const targetDay = day || DAY();
    if (window.Android) return android("getHabits", {date: targetDay});
    const result = await request("/api/habits?date=" + encodeURIComponent(targetDay));
    return (result.habits || []).map(habit => {
      const key = valueKey(habit.id, targetDay);
      const local = state.values[key];
      if (!local || !local.pending) state.values[key] = {value: Number(habit.value || 0), closed: Boolean(habit.closed)};
      return local && local.pending ? {...habit, value: local.value, closed: local.closed} : habit;
    });
  }

  async function mutateHabit(method, id, body, operation) {
    if (window.Android) return android(method, {id, ...(body || {})});
    const before = clone(state);
    try {
      const response = await operation();
      if (response && response.id) stashHabit(response);
      persist();
      return response;
    } catch (error) {
      state = before;
      persist();
      throw error;
    }
  }

  async function setDone(id, day, done) {
    if (window.Android) return android("setDone", {id, date: day, done});
    const key = valueKey(id, day), before = state.values[key];
    state.values[key] = {value: done ? 1 : 0, closed: done, pending: true};
    persist();
    try {
      const result = await request("/api/habits/" + encodeURIComponent(id) + "/value", {method: "POST", body: {date: day, done}});
      state.values[key] = {value: result.value, closed: result.closed};
      persist();
      return result;
    } catch (error) {
      if (before) state.values[key] = before;
      else delete state.values[key];
      persist();
      throw error;
    }
  }

  async function addUnit(id, day, delta) {
    if (window.Android) return android("addUnit", {id, date: day, delta});
    const key = valueKey(id, day), before = state.values[key];
    const current = before ? Number(before.value) : Number(state.habits.find(item => item.id === id)?.value || 0);
    state.values[key] = {value: Math.max(0, current + delta), closed: false, pending: true};
    persist();
    try {
      const result = await request("/api/habits/" + encodeURIComponent(id) + "/units", {method: "POST", body: {date: day, delta}});
      state.values[key] = {value: result.value, closed: result.closed};
      persist();
      return result;
    } catch (error) {
      if (before) state.values[key] = before;
      else delete state.values[key];
      persist();
      throw error;
    }
  }

  async function saveTime(id, day, seconds, graceStop) {
    if (window.Android) return android("saveTime", {id, date: day, seconds, grace_stop: Boolean(graceStop)});
    const key = valueKey(id, day), before = state.values[key];
    const timerBefore = clone(state.timer);
    state.values[key] = {value: seconds, closed: false, pending: true};
    if (seconds === 0 && state.timer && state.timer.id === id && state.timer.date === day && state.timer.finished) state.timer = null;
    persist();
    try {
      const result = await request("/api/habits/" + encodeURIComponent(id) + "/value", {
        method: "POST",
        body: {date: day, seconds, ...(graceStop ? {grace_stop: true} : {})}
      });
      state.values[key] = {value: result.value, closed: result.closed};
      persist();
      return result;
    } catch (error) {
      if (before) state.values[key] = before;
      else delete state.values[key];
      state.timer = timerBefore;
      persist();
      throw error;
    }
  }

  function timerElapsed(timer) {
    if (!timer) return 0;
    const accrued = Number(timer.seconds || 0);
    return accrued + (timer.running && timer.startedAt ? Math.max(0, Math.floor((Date.now() - timer.startedAt) / 1000)) : 0);
  }

  function keepTimer(timer) {
    state.timer = timer;
    persist();
    return clone(timer);
  }

  async function getTimer() {
    if (window.Android) return android("getTimer", {});
    return state.timer ? {...clone(state.timer), seconds: timerElapsed(state.timer)} : null;
  }

  async function startTimer(id) {
    if (window.Android) return android("startTimer", {id});
    if (state.timer && state.timer.id !== id && !state.timer.finished) {
      const previous = {...state.timer, seconds: timerElapsed(state.timer), running: false, startedAt: null};
      await saveTime(previous.id, previous.date, previous.seconds);
      keepTimer(null);
    }
    const existing = state.timer;
    if (existing && existing.id === id && existing.finished) throw new Error("This timer session is already saved.");
    const habit = state.habits.find(item => item.id === id);
    if ((!existing || existing.id !== id) && Number(state.values[valueKey(id, DAY())]?.value || habit?.value || 0) > 0) {
      throw new Error("This timer already has a saved session today.");
    }
    const session = existing && existing.id === id
      ? {...existing, running: true, startedAt: Date.now()}
      : {id, date: DAY(), seconds: 0, startedAt: Date.now(), running: true, finished: false, paused: false};
    if (habit && habit.track_by !== "timer") throw new Error("This habit is not a timer.");
    return keepTimer(session);
  }

  async function pauseTimer() {
    if (window.Android) return android("pauseTimer", {});
    if (!state.timer || !state.timer.running) return getTimer();
    const timer = {...state.timer, seconds: timerElapsed(state.timer), startedAt: null, running: false, paused: true};
    return keepTimer(timer);
  }

  async function resumeTimer() {
    if (window.Android) return android("resumeTimer", {});
    if (!state.timer || state.timer.finished) throw new Error("No paused timer session to resume.");
    return keepTimer({...state.timer, running: true, paused: false, startedAt: Date.now()});
  }

  async function discardTimer() {
    if (window.Android) return android("discardTimer", {});
    keepTimer(null);
    return true;
  }

  async function finishTimer(secondsOverride) {
    if (window.Android) return android("finishTimer", {seconds: secondsOverride});
    if (!state.timer) throw new Error("No timer session is running.");
    const timer = {...state.timer, seconds: Number.isInteger(secondsOverride) ? secondsOverride : timerElapsed(state.timer), running: false, startedAt: null, finished: true, paused: false};
    const habit = state.habits.find(item => item.id === timer.id);
    let seconds = timer.seconds;
    if (habit && habit.type === "quit") {
      const limit = Number(habit.target || 0);
      if (seconds >= limit && seconds <= limit + 60) seconds = limit;
    }
    const graceStop = Boolean(habit && habit.type === "quit" && seconds === Number(habit.target || 0));
    await saveTime(timer.id, timer.date, seconds, graceStop);
    if (seconds === 0) return keepTimer(null);
    return keepTimer({...timer, seconds});
  }

  async function addHabit(habit) {
    if (window.Android) return android("addHabit", habit);
    const body = {...habit, id: habit.id || crypto.randomUUID()};
    const before = clone(state);
    try {
      const result = await request("/api/habits", {method: "POST", body});
      stashHabit(result);
      persist();
      return result;
    } catch (error) {
      state = before;
      persist();
      throw error;
    }
  }

  async function updateHabit(id, changes) {
    if (window.Android) return android("updateHabit", {id, changes});
    const before = clone(state);
    try {
      const result = await request("/api/habits/" + encodeURIComponent(id), {method: "PUT", body: changes});
      stashHabit(result);
      persist();
      return result;
    } catch (error) {
      state = before;
      persist();
      throw error;
    }
  }

  async function reorder(ids) {
    if (window.Android) return android("reorder", {ids});
    const before = clone(state);
    try {
      const active = state.habits
        .filter(habit => !habit.deleted && !habit.archived_at)
        .slice()
        .sort((a, b) => a.position - b.position);
      const visible = new Set(ids);
      let next = 0;
      const orderedIds = active.map(habit => visible.has(habit.id) ? ids[next++] : habit.id);
      const result = await request("/api/habits/reorder", {method: "POST", body: {ids: orderedIds}});
      orderedIds.forEach((id, position) => {
        const habit = state.habits.find(item => item.id === id);
        if (habit) habit.position = position;
      });
      persist();
      return result;
    } catch (error) {
      state = before;
      persist();
      throw error;
    }
  }

  async function archiveHabit(id) {
    if (window.Android) return android("archiveHabit", {id});
    const result = await request("/api/habits/" + encodeURIComponent(id) + "/archive", {method: "POST", body: {}});
    stashHabit({...state.habits.find(item => item.id === id), ...result});
    persist();
    return result;
  }

  async function restoreHabit(id) {
    if (window.Android) return android("restoreHabit", {id});
    const result = await request("/api/habits/" + encodeURIComponent(id) + "/restore", {method: "POST", body: {}});
    stashHabit(result);
    persist();
    return result;
  }

  async function deleteHabit(id) {
    if (window.Android) return android("deleteHabit", {id});
    const result = await request("/api/habits/" + encodeURIComponent(id), {method: "DELETE", body: {}});
    const habit = state.habits.find(item => item.id === id);
    if (habit) habit.deleted = true;
    persist();
    return result;
  }

  async function getArchived() {
    if (window.Android) return android("getArchived", {});
    const result = await request("/api/habits/archived");
    return result.habits || [];
  }

  async function historyDays(id) {
    if (window.Android) return android("historyDays", {id});
    const result = await request("/api/habits/" + encodeURIComponent(id) + "/history");
    return (result.days || []).length;
  }

  async function pendingCount() {
    if (window.Android) return android("pendingCount", {});
    return 0;
  }

  async function sync() {
    try {
      const result = window.Android
        ? await android("sync", {})
        : await request("/api/sync", {method: "POST", body: {since: state.revision || 0, changes: []}});
      await resolveSyncFailures();
      return result;
    } catch (error) {
      try {
        await recordSyncFailure();
      } catch (recordError) {
        throw new Error(error.message + " The sync failure could not be added to reminders: " + recordError.message);
      }
      throw error;
    }
  }

  async function getNotifications() {
    if (window.Android) return android("getNotifications", {});
    return request("/api/notifications");
  }

  async function markNotificationRead(id) {
    if (window.Android) return android("markNotificationRead", {id});
    return request("/api/notifications/" + encodeURIComponent(id) + "/read", {method: "POST", body: {}});
  }

  async function markAllNotificationsRead() {
    if (window.Android) return android("markAllNotificationsRead", {});
    return request("/api/notifications/read-all", {method: "POST", body: {}});
  }

  async function recordSyncFailure() {
    if (window.Android) return android("recordSyncFailure", {});
    return request("/api/notifications/sync-failure", {method: "POST", body: {}});
  }

  async function resolveSyncFailures() {
    if (window.Android) return android("resolveSyncFailures", {});
    return request("/api/notifications/sync-success", {method: "POST", body: {}});
  }

  async function getSyncSettings() {
    if (window.Android) return android("getSyncSettings", {});
    try {
      return JSON.parse(localStorage.getItem(SETTINGS_KEY) || '{"url":"","token":""}');
    } catch (_error) {
      return {url: "", token: ""};
    }
  }

  async function saveSyncSettings(settings) {
    if (window.Android) return android("saveSyncSettings", settings);
    localStorage.setItem(SETTINGS_KEY, JSON.stringify(settings));
    return true;
  }

  async function getSummary(start, end) {
    if (window.Android) return android("getSummary", {start: start || null, end: end || null});
    const query = start && end
      ? "?start=" + encodeURIComponent(start) + "&end=" + encodeURIComponent(end)
      : "";
    const result = await request("/api/v1/summary" + query);
    return result;
  }

  async function getRewards() {
    if (window.Android) return android("getRewards", {});
    return request("/api/v1/rewards");
  }

  async function claimReward(id) {
    if (window.Android) return android("claimReward", {id, date: DAY()});
    return request("/api/v1/rewards/" + encodeURIComponent(id) + "/take", {method: "POST", body: {date: DAY()}});
  }

  window.Store = Object.freeze({
    init, getHabits, setDone, addUnit, saveTime, getTimer, startTimer, pauseTimer,
    resumeTimer, discardTimer, finishTimer, addHabit, updateHabit, reorder,
    archiveHabit, restoreHabit, deleteHabit, getArchived, historyDays, pendingCount,
    sync, getNotifications, markNotificationRead, markAllNotificationsRead,
    recordSyncFailure, resolveSyncFailures, getSyncSettings, saveSyncSettings,
    getSummary, getRewards, claimReward,
    today: DAY
  });
})();
