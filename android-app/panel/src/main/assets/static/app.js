(() => {
  "use strict";

  const charts = {};
  let svgUid = 1;
  let currentTab = "summary";
  let overviewCache = null;
  let dayCache = null;
  let summaryRenderedRef = null;
  let browseRenderedRef = null;
  let allHealthRenderedRef = null;
  let proInsightsRenderedRef = null;
  let proInsightsRenderedTab = "";
  let workoutsRenderedKey = "";
  let dayRenderedDate = "";
  const metricQueryCache = new Map();
  const workoutQueryCache = new Map();
  const workoutsListCache = new Map();
  const daySnapshotCache = new Map();
  const metricInflight = new Map();
  const workoutInflight = new Map();
  const workoutsListInflight = new Map();
  const daySnapshotInflight = new Map();
  let proInsightsInflight = null;
  let preloadEpoch = 0;
  let preloadQueue = [];
  const preloadScheduledKeys = new Set();
  let preloadRunning = false;
  let preloadResumeTimer = null;
  let preloadWakeFn = null;
  let lastUserInputAt = performance.now();
  let firstOverviewPaintAt = null;
  function cacheMapSet(map, key, val, maxSize = 24) {
    if (map.has(key)) map.delete(key);
    map.set(key, val);
    while (map.size > maxSize) {
      map.delete(map.keys().next().value);
    }
  }
  function invalidateViewRenderCaches({ clearData = true } = {}) {
    summaryRenderedRef = null;
    browseRenderedRef = null;
    allHealthRenderedRef = null;
    proInsightsRenderedRef = null;
    proInsightsRenderedTab = "";
    workoutsRenderedKey = "";
    dayRenderedDate = "";
    if (clearData) {
      metricQueryCache.clear();
      workoutQueryCache.clear();
      workoutsListCache.clear();
      daySnapshotCache.clear();
      metricInflight.clear();
      workoutInflight.clear();
      workoutsListInflight.clear();
      daySnapshotInflight.clear();
      proInsightsInflight = null;
      preloadEpoch += 1;
      preloadQueue = [];
      preloadScheduledKeys.clear();
      clearTimeout(preloadResumeTimer);
      preloadResumeTimer = null;
      if (preloadWakeFn) {
        const wake = preloadWakeFn;
        preloadWakeFn = null;
        wake();
      }
    }
  }
  const markPreloadUserInput = () => {
    lastUserInputAt = performance.now();
  };
  window.addEventListener("pointerdown", markPreloadUserInput, { passive: true });
  window.addEventListener("scroll", markPreloadUserInput, { passive: true });

  function isPreloadPaused() {
    return Boolean(
      activeCt ||
      restoringNavigation ||
      localSyncState.busy ||
      document.hidden ||
      (firstOverviewPaintAt !== null && performance.now() - firstOverviewPaintAt < 1800) ||
      (performance.now() - lastUserInputAt < 650)
    );
  }

  function resumeSecondaryPreload() {
    // A paused queue still needs its scheduled wake-up after input or sync.
    if (isPreloadPaused()) return;
    if (preloadResumeTimer) {
      clearTimeout(preloadResumeTimer);
      preloadResumeTimer = null;
    }
    if (preloadWakeFn && !isPreloadPaused()) {
      const wake = preloadWakeFn;
      preloadWakeFn = null;
      wake();
    } else if (!preloadRunning && preloadQueue.length && !isPreloadPaused()) {
      drainPreloadQueue();
    }
  }

  function waitForPreloadSlot(epoch) {
    return new Promise((resolve) => {
      const finish = (ok) => {
        preloadWakeFn = null;
        if (preloadResumeTimer) {
          clearTimeout(preloadResumeTimer);
          preloadResumeTimer = null;
        }
        resolve(ok);
      };
      const probe = () => {
        if (epoch !== preloadEpoch) {
          finish(false);
          return;
        }
        if (isPreloadPaused()) {
          preloadWakeFn = probe;
          preloadResumeTimer = setTimeout(probe, 320);
          return;
        }
        if (typeof window.requestIdleCallback === "function") {
          window.requestIdleCallback(() => {
            if (epoch !== preloadEpoch) finish(false);
            else if (isPreloadPaused()) probe();
            else finish(true);
          }, { timeout: 450 });
        } else {
          preloadResumeTimer = setTimeout(() => {
            if (epoch !== preloadEpoch) finish(false);
            else if (isPreloadPaused()) probe();
            else finish(true);
          }, 60);
        }
      };
      probe();
    });
  }

  function enqueuePreloadTask(key, fn, { high = false } = {}) {
    if (!key || typeof fn !== "function" || preloadScheduledKeys.has(key)) return;
    preloadScheduledKeys.add(key);
    const task = { key, fn };
    if (high) preloadQueue.unshift(task);
    else preloadQueue.push(task);
    if (!preloadRunning) drainPreloadQueue();
  }

  async function drainPreloadQueue() {
    if (preloadRunning) return;
    preloadRunning = true;
    try {
      while (preloadQueue.length) {
        const epoch = preloadEpoch;
        const ok = await waitForPreloadSlot(epoch);
        if (!ok || epoch !== preloadEpoch) continue;
        const task = preloadQueue.shift();
        if (!task) continue;
        try {
          await task.fn(epoch);
        } catch (_) {}
        if (epoch !== preloadEpoch) continue;
        await new Promise((resolve) => setTimeout(resolve, 50));
      }
    } finally {
      preloadRunning = false;
      if (preloadQueue.length && !isPreloadPaused()) {
        drainPreloadQueue();
      }
    }
  }

  function queueMetricPreload(metric, scope, { endDate = "", ecgId = "", bodyCompId = null, high = false } = {}) {
    const norm = normalizeTemperatureMetric(metric);
    const effScope = scope || defaultMetricScope(norm);
    const state = { metric: norm, scope: effScope, endDate: endDate || "", ecgId: ecgId || "", bodyCompId };
    const key = metricQueryKey(state);
    if (metricQueryCache.has(key)) return;
    enqueuePreloadTask(`m:${key}`, async (epoch) => {
      if (epoch !== preloadEpoch || metricQueryCache.has(key)) return;
      const d = await fetchMetricData(state);
      if (epoch === preloadEpoch && norm === "ecg" && d?.records?.length) {
        queueEcgRecordPreloads(d.records, 4, false);
      }
    }, { high });
  }

  function queueWorkoutPreload(wid, { high = false } = {}) {
    const idStr = wid != null ? String(wid) : "";
    if (!idStr || workoutQueryCache.has(idStr)) return;
    enqueuePreloadTask(`w:${idStr}`, async (epoch) => {
      if (epoch !== preloadEpoch || workoutQueryCache.has(idStr)) return;
      await fetchWorkoutData(wid);
    }, { high });
  }

  function queueEcgRecordPreloads(records, limit = 4, high = false) {
    (records || []).slice(0, limit).forEach((rec) => {
      if (rec?.start_ms != null) {
        queueMetricPreload("ecg_record", "W", { endDate: "", ecgId: String(rec.start_ms), high });
      }
    });
  }

  function queueDayStripPreloads(dateStr) {
    const metrics = ["steps", "heart_rate", "hrv", "spo2", "stress"];
    const targetDate = dateStr || "";
    metrics.forEach((m) => queueMetricPreload(m, "D", { endDate: targetDate }));
  }

  function scheduleHiddenDomPrewarm() {
    enqueuePreloadTask("dom:all-health", async (epoch) => {
      if (epoch !== preloadEpoch || allHealthOpen) return;
      if (overviewCache && !overviewCache.empty && allHealthRenderedRef !== overviewCache) {
        renderAllHealthView(overviewCache);
      }
    }, { high: true });
    enqueuePreloadTask("dom:pro-insights", async (epoch) => {
      if (epoch !== preloadEpoch || proInsightsOpen) return;
      if (proInsightsCache && !proInsightsCache.empty && proInsightsRenderedRef !== proInsightsCache) {
        proInsightsTab = "load";
        renderProInsightsView(proInsightsCache);
      }
    }, { high: true });
  }

  // Begin the exact pending request on contact so the click can reuse it.
  document.addEventListener("pointerdown", event => {
    if (!event.isPrimary || event.button !== 0 || activeCt || restoringNavigation) return;
    const card = event.target.closest?.("[data-metric], [data-wid], [data-ecg-id], #summary-readiness-card, #browse-pro-insights-btn");
    if (!card || !card.closest(".main-content")) return;
    if (card.dataset.wid) {
      fetchWorkoutData(card.dataset.wid).catch(() => {});
    } else if (card.matches("#summary-readiness-card, #browse-pro-insights-btn")) {
      fetchProInsightsData().catch(() => {});
    } else {
      const metric = normalizeTemperatureMetric(card.dataset.ecgId ? "ecg_record" : card.dataset.metric);
      const day = card.matches(".day-tile");
      const scope = day ? "D" : card.matches(".trend-card") ? "M" :
        card.matches(".vitals-row") ? (metric === "sleep" ? "D" : "W") :
        card.dataset.scope || defaultMetricScope(metric);
      fetchMetricData({ metric, scope, endDate: day ? selectedDay : card.dataset.endDate,
        ecgId: card.dataset.ecgId }).catch(() => {});
    }
  }, { passive: true, capture: true });

  function scheduleSecondaryPreload(data) {
    if (!data || data.empty) return;
    preloadQueue = [];
    preloadScheduledKeys.clear();
    const refDate = data.latest_day?.date || data.window?.end_date || "";
    const slpDate = data.latest_night_sleep?.date || refDate;
    if (data.body_composition) queueMetricPreload("body_composition", "W", { high: true });

    // The two primary cards are visible immediately. Warm their dated keys
    // without waiting for the idle queue that also builds hidden DOM.
    for (const [metric, endDate] of [["activity", refDate], ["sleep", slpDate]]) {
      fetchMetricData({ metric, scope: "D", endDate }).catch(() => {});
    }

    // Stage 1: Primary Level-2 Summary Cards & Hidden DOM Pre-render
    enqueuePreloadTask("dom:all-health", async (epoch) => {
      if (epoch !== preloadEpoch || allHealthOpen) return;
      if (overviewCache && !overviewCache.empty && allHealthRenderedRef !== overviewCache) {
        renderAllHealthView(overviewCache);
      }
    });
    queueMetricPreload("activity", "D", { endDate: "" });
    if (refDate) queueMetricPreload("activity", "D", { endDate: refDate });
    queueMetricPreload("sleep", "D", { endDate: "" });
    if (slpDate) queueMetricPreload("sleep", "D", { endDate: slpDate });

    enqueuePreloadTask("pro:insights", async (epoch) => {
      if (epoch !== preloadEpoch) return;
      const d = await fetchProInsightsData();
      if (epoch !== preloadEpoch || !d || d.empty) return;
      if (!proInsightsOpen && proInsightsRenderedRef !== d) {
        proInsightsTab = "load";
        renderProInsightsView(d);
      }
      (d.aerobic_lab?.ef_series || []).slice(-3).reverse().forEach((r) => queueWorkoutPreload(r.workout_id));
    });

    ["heart_rate", "hrv", "spo2", "temperature"].forEach((m) => queueMetricPreload(m, "W", { endDate: "" }));
    queueMetricPreload("altitude", "D", { endDate: "" });
    document.querySelectorAll("#summary-cards-grid .metric-card").forEach((el) => {
      if (el.dataset.metric) {
        queueMetricPreload(el.dataset.metric, el.dataset.scope || defaultMetricScope(el.dataset.metric), { endDate: "" });
      }
    });
    (data.recent_workouts || []).slice(0, 3).forEach((w) => queueWorkoutPreload(w.workout_id));

    // Stage 2: Remaining Level-2 Cards & Tab Preloads
    queueMetricPreload("vo2max", "6M", { endDate: "" });
    queueMetricPreload("training_index", "M", { endDate: "" });
    queueMetricPreload("running_index", "6M", { endDate: "" });
    document.querySelectorAll("#summary-highlights-stack .hl-insight-card").forEach((el) => {
      if (el.dataset.metric) {
        queueMetricPreload(el.dataset.metric, el.dataset.scope || defaultMetricScope(el.dataset.metric), { endDate: "" });
      }
    });
    document.querySelectorAll("#summary-trends-grid .trend-card").forEach((el) => {
      if (el.dataset.metric) queueMetricPreload(el.dataset.metric, "M", { endDate: "" });
    });
    queueMetricPreload("ecg", "W", { endDate: "" });

    enqueuePreloadTask("tab:workouts", async (epoch) => {
      if (epoch !== preloadEpoch) return;
      const wData = await fetchWorkoutsData("");
      if (epoch !== preloadEpoch) return;
      if (currentTab !== "workouts" && !currentSportFilter && workoutsRenderedKey !== "|1") {
        await loadWorkouts("", { skipDetail: true });
      }
      (wData?.workouts || []).slice(0, 6).forEach((w) => queueWorkoutPreload(w.workout_id));
    });

    enqueuePreloadTask("tab:day", async (epoch) => {
      if (epoch !== preloadEpoch) return;
      const dData = await fetchDaySnapshotData("");
      if (epoch !== preloadEpoch) return;
      if (currentTab !== "browse" && !dayRenderedDate) {
        await loadDaySnapshot("");
      }
      queueDayStripPreloads(dData?.date || "");
    });

    [
      ["steps", "W"],
      ["active_energy", "D"],
      ["basal_energy", "W"],
      ["distance", "D"],
      ["resting_hr", "W"],
      ["stress", "D"],
      ["temperature", "W"],
    ].forEach(([m, s]) => queueMetricPreload(m, s, { endDate: "" }));

    // Stage 3: Key Secondary Scopes
    [
      ["sleep", "W"],
      ["activity", "W"],
      ["heart_rate", "D"],
      ["steps", "D"],
    ].forEach(([m, s]) => queueMetricPreload(m, s, { endDate: "" }));
  }

  window.addEventListener("ct-transition-end", resumeSecondaryPreload);
  document.addEventListener("visibilitychange", () => {
    if (!document.hidden) resumeSecondaryPreload();
  });
  let selectedDay = null;
  let currentSportFilter = "";
  let workoutsCache = null;
  let selectedWorkoutId = null;
  let chartReaders = [];
  const overlaySeries=new Map();
  let routeCursor;
  let loadSport = "";
  let workoutOrigin;
  let workoutRequest = 0;
  let metricRequest = 0;
  let workoutDetailCache = null;
  let lastWorkoutBounds = null;
  let leafletMap = null;
  let leafletLayerGroup = null;
  let activeTileLayer = null;
  let manualMapOverride = null;
  let toastTimer = null;

  let detailState = null; // { metric, scope, endDate, fromTab, scrollY, sleepMode }
  let detailDataCache = null;

  const TAB_INDEX = { summary: 0, workouts: 1, browse: 2, more: 3 };
  const TAB_ORDER = ["summary", "workouts", "browse", "more"];
  const TAB_TITLES = { summary: "摘要", workouts: "体能训练", browse: "浏览", more: "更多" };
  const MAP_ORDER = ["gaode_vec", "gaode_dark", "gaode_sat"];
  const MAP_PROVIDERS = {
    gaode_vec: {
      label: "高德矢量",
      url: "https://webrd0{s}.is.autonavi.com/appmaptile?lang=zh_cn&size=1&scale=1&style=8&x={x}&y={y}&z={z}",
      subdomains: "1234",
      darkFilter: false,
      attr: "&copy; 高德地图 AutoNavi",
    },
    gaode_dark: {
      label: "高德暗黑",
      url: "https://webrd0{s}.is.autonavi.com/appmaptile?lang=zh_cn&size=1&scale=1&style=8&x={x}&y={y}&z={z}",
      subdomains: "1234",
      darkFilter: true,
      attr: "&copy; 高德地图 AutoNavi",
    },
    gaode_sat: {
      label: "高德卫星",
      url: "https://webst0{s}.is.autonavi.com/appmaptile?style=6&x={x}&y={y}&z={z}",
      subdomains: "1234",
      darkFilter: false,
      attr: "&copy; 高德卫星 AutoNavi",
    },
  };
  const SCOPE_LABELS = [
    { id: "D", label: "日" },
    { id: "W", label: "周" },
    { id: "M", label: "月" },
    { id: "6M", label: "半年" },
    { id: "Y", label: "全年" },
  ];
  const METRIC_SCOPE_STORAGE_KEY = "hwh_metric_detail_scope";
  const METRIC_SCOPE_IDS = new Set(SCOPE_LABELS.map((item) => item.id));

  function getMetricScopePreference() {
    try {
      const value = localStorage.getItem(METRIC_SCOPE_STORAGE_KEY);
      return METRIC_SCOPE_IDS.has(value) ? value : null;
    } catch (_) {
      return null;
    }
  }

  function setMetricScopePreference(scope) {
    if (!METRIC_SCOPE_IDS.has(scope)) return;
    try {
      localStorage.setItem(METRIC_SCOPE_STORAGE_KEY, scope);
    } catch (_) {}
  }

  const METRIC_META = {
    body_composition: { title: "身体测量数据", colorVar: "var(--body-weight)" },
    temperature: { title: "温度" },
    ecg: { title: "心电图" },
    ecg_record: { title: "心电图记录" },

    heart_rate: { title: "心率", colorVar: "var(--apple-red)" },
    resting_hr: { title: "静息心率", colorVar: "var(--apple-red)" },
    hrv: { title: "心率变异性", colorVar: "var(--apple-green)" },
    steps: { title: "步数", colorVar: "var(--apple-orange)" },
    active_energy: { title: "活动能量", colorVar: "var(--apple-activity-red)" },
    basal_energy: { title: "静息能量", colorVar: "var(--apple-vivid-orange)" },
    distance: { title: "距离", colorVar: "var(--apple-vivid-orange)" },
    sleep: { title: "睡眠", colorVar: "var(--apple-indigo)" },
    spo2: { title: "血氧饱和度", colorVar: "var(--apple-teal)" },
    altitude: { title: "全天海拔", colorVar: "var(--apple-blue)" },
    stress: { title: "压力与心理状态", colorVar: "var(--apple-purple)" },
    activity: { title: "健身记录", colorVar: "var(--ring-move)" },
    vo2max: { title: "最大摄氧量", colorVar: "var(--apple-red)" },
    training_index: { title: "训练指数", colorVar: "var(--apple-blue)" },
    running_index: { title: "跑步指数", colorVar: "var(--apple-green)" },
  };

  function snapshotLabelColor(color) {
    const token = /^var\(--((?:apple|ring)-[a-z-]+)\)$/.exec(color)?.[1];
    return token ? `var(--label-${token}, ${color})` : color;
  }

  const $ = (id) => document.getElementById(id);

  const glassSegmentSelector = ".scope-seg, .segmented-control, .sleep-mode-seg, .mini-pill-seg, .posture-seg, .chip-seg, .fitness-week-grid";
  const glassSegmentActive = ':scope > button:is(.active, [aria-selected="true"], [aria-pressed="true"])';

  function syncGlassSegThumb(container, animate = true) {
    const active = container.querySelector(glassSegmentActive);
    const thumb = container.querySelector(":scope > .seg-thumb");
    if (!thumb) return;
    const width = active?.offsetWidth || 0;
    thumb.hidden = !width;
    if (!width) return;
    const transform = `translate3d(${active.offsetLeft}px, 0, 0)`;
    if (thumb.style.width === `${width}px` && thumb.style.transform === transform) return;
    if (!animate || !thumb.style.width) thumb.style.transition = "none";
    thumb.style.width = `${width}px`;
    thumb.style.transform = transform;
    if (thumb.style.transition) {
      // Commit the starting position before enabling transitions.
      thumb.getBoundingClientRect();
      thumb.style.removeProperty("transition");
    }
  }

  const glassSegmentResize = new ResizeObserver((entries) => {
    for (const { target } of entries) syncGlassSegThumb(target, false);
  });

  function initGlassSegmented(root) {
    const containers = root.matches?.(glassSegmentSelector) ? [root] : [];
    containers.push(...root.querySelectorAll(glassSegmentSelector));
    for (const container of containers) {
      glassSegmentResize.observe(container);
      if (container.classList.contains("glass-segment")) continue;
      container.classList.add("glass-segment");
      let thumb = container.querySelector(":scope > .seg-thumb");
      if (!thumb) {
        thumb = document.createElement("span");
        thumb.className = "seg-thumb";
        thumb.setAttribute("aria-hidden", "true");
        container.prepend(thumb);
      } else {
        thumb.removeAttribute("style");
      }
      syncGlassSegThumb(container, false);
    }
  }

  function selectGlassSegment(container, selected) {
    for (const button of container.querySelectorAll(":scope > button")) {
      const active = button === selected;
      button.classList.toggle("active", active);
      if (button.getAttribute("aria-pressed") !== String(active)) button.setAttribute("aria-pressed", String(active));
    }
  }

  // Restore the visible thumb position before changing selection in a rebuilt card.
  function renderWithGlassSegments(root, markup, selector) {
    const previous = [...root.querySelectorAll(selector)].map((segment) => {
      const thumb = segment.querySelector(":scope > .seg-thumb");
      const style = thumb && !thumb.hidden ? getComputedStyle(thumb) : null;
      return { segment, thumb, width: style?.width, transform: style?.transform };
    });
    const focused = document.activeElement;
    root.innerHTML = markup;
    [...root.querySelectorAll(selector)].forEach((replacement, index) => {
      if (!previous[index]) return;
      const { segment, thumb, width, transform } = previous[index];
      const oldButtons = [...segment.querySelectorAll(":scope > button")];
      const newButtons = [...replacement.querySelectorAll(":scope > button")];
      if (oldButtons.length !== newButtons.length || oldButtons.some((button, i) =>
        button.textContent !== newButtons[i].textContent ||
        Object.entries(button.dataset).some(([key, value]) => newButtons[i].dataset[key] !== value))) return;
      const selected = newButtons.indexOf(replacement.querySelector(glassSegmentActive));
      replacement.replaceWith(segment);
      for (const [i, button] of oldButtons.entries()) {
        button.disabled = newButtons[i].disabled;
        if (button.innerHTML !== newButtons[i].innerHTML) button.innerHTML = newButtons[i].innerHTML;
      }
      selectGlassSegment(segment, oldButtons[selected]);
      if (width && transform && selected >= 0) {
        thumb.style.transition = "none";
        thumb.style.width = width;
        thumb.style.transform = transform;
        thumb.getBoundingClientRect();
        thumb.style.removeProperty("transition");
      }
      syncGlassSegThumb(segment);
      if (oldButtons.includes(focused)) focused.focus({ preventScroll: true });
    });
  }

  initGlassSegmented(document);
  new MutationObserver((records) => {
    const changed = new Set();
    for (const record of records) {
      const container = record.target.matches?.(glassSegmentSelector)
        ? record.target : record.target.parentElement;
      if (container?.matches(glassSegmentSelector)) changed.add(container);
      for (const node of record.addedNodes) {
        if (node instanceof HTMLElement && node.isConnected) initGlassSegmented(node);
      }
      for (const node of record.removedNodes) {
        if (!(node instanceof HTMLElement) || node.isConnected) continue;
        if (node.matches(".glass-segment")) glassSegmentResize.unobserve(node);
        node.querySelectorAll(".glass-segment").forEach((segment) => glassSegmentResize.unobserve(segment));
      }
    }
    for (const container of changed) {
      if (container.isConnected) syncGlassSegThumb(container);
    }
  }).observe(document.body, {
    subtree: true, childList: true, attributes: true,
    attributeFilter: ["class", "aria-selected", "aria-pressed"],
  });

  window.addEventListener("resize", () => {
    document.querySelectorAll(".glass-segment").forEach((segment) => syncGlassSegThumb(segment, false));
  }, { passive: true });
  const isMobileViewport = () => window.innerWidth < 960;
  const isNarrowPhone = () => window.innerWidth < 640;

  // -----------------------------------------------------------------------
  // Theme Engine (Follow Phone / Light / OLED Dark)
  // -----------------------------------------------------------------------

  const THEME_MODE_KEY = "hwh_theme_mode";
  const systemDarkQuery = window.matchMedia("(prefers-color-scheme: dark)");

  function normalizeThemeMode(value) {
    return value === "light" || value === "dark" || value === "system" ? value : "system";
  }

  function getTheme() {
    return document.documentElement.dataset.theme === "dark" ? "dark" : "light";
  }

  function getThemeMode() {
    return normalizeThemeMode(document.documentElement.dataset.themeMode);
  }

  function resolveTheme(mode) {
    const normalized = normalizeThemeMode(mode);
    if (normalized !== "system") return normalized;
    return systemDarkQuery.matches ? "dark" : "light";
  }

  function readThemeToken(name, fallback) {
    const value = getComputedStyle(document.documentElement).getPropertyValue(name).trim();
    return value || fallback;
  }

  function getThemePalette() {
    const dark = getTheme() === "dark";
    return {
      dark,
      text: readThemeToken("--text", dark ? "#FFFFFF" : "#1C1C1E"),
      text2: readThemeToken("--text-2", dark ? "#98989D" : "#6E6E73"),
      text3: readThemeToken("--text-3", dark ? "#6E6E73" : "#8E8E93"),
      grid: readThemeToken("--chart-grid", dark ? "rgba(255,255,255,0.10)" : "rgba(60,60,67,0.10)"),
      axisLine: readThemeToken("--hairline", dark ? "rgba(255,255,255,0.14)" : "rgba(60,60,67,0.16)"),
      tooltipBg: readThemeToken("--surface-solid", dark ? "#1C1C1E" : "#FFFFFF"),
      tooltipBorder: readThemeToken("--border", dark ? "rgba(255,255,255,0.14)" : "rgba(60,60,67,0.12)"),
      tooltipText: readThemeToken("--text", dark ? "#FFFFFF" : "#1C1C1E"),
      surfaceSolid: readThemeToken("--surface-solid", dark ? "#1C1C1E" : "#FFFFFF"),
      red: readThemeToken("--apple-red", dark ? "#FF375F" : "#FF2D55"),
      green: readThemeToken("--apple-green", dark ? "#30D158" : "#28CD41"),
      blue: readThemeToken("--apple-blue", dark ? "#0A84FF" : "#007AFF"),
      indigo: readThemeToken("--apple-indigo", dark ? "#5E5CE6" : "#5856D6"),
      deep: readThemeToken("--apple-deep", dark ? "#6366F1" : "#4338CA"),
      lightSleep: readThemeToken("--apple-light-sleep", dark ? "#3B82F6" : "#007AFF"),
      rem: readThemeToken("--apple-cyan", dark ? "#5AC8FA" : "#32ADE6"),
      awake: readThemeToken("--apple-awake", dark ? "#FF785A" : "#FF6B4A"),
      nap: readThemeToken("--apple-purple", dark ? "#BF5AF2" : "#AF52DE"),
      orange: readThemeToken("--apple-orange", dark ? "#FF9F0A" : "#FF9500"),
      teal: readThemeToken("--apple-teal", dark ? "#64D2FF" : "#30B0C7"),
      purple: readThemeToken("--apple-purple", dark ? "#BF5AF2" : "#AF52DE"),
      move: readThemeToken("--ring-move", "#FA114F"),
      ex: readThemeToken("--ring-ex", dark ? "#92E82A" : "#30D158"),
      stand: readThemeToken("--ring-stand", dark ? "#00E5FF" : "#00B4F0"),
      track: readThemeToken("--ring-track", dark ? "rgba(255,255,255,0.14)" : "rgba(120,120,128,0.15)"),
      baselineBand: readThemeToken("--baseline-band", dark ? "rgba(48, 209, 88, 0.18)" : "rgba(40, 205, 65, 0.15)"),
    };
  }

  function syncNativeTheme(mode) {
    fetch(`/api/v1/local/theme?mode=${encodeURIComponent(mode)}`, { method: "POST" }).catch(() => {});
  }

  function triggerNativeHaptic(kind = "tick") {
    fetch(`/api/v1/local/haptic?kind=${encodeURIComponent(kind)}`, { method: "POST" }).catch(() => {});
  }

  // -----------------------------------------------------------------------
  // Liquid Glass surfaces (reuses the bundled dashboard-glass stylesheet)
  // -----------------------------------------------------------------------

  const libraryGlassHosts = [];

  function mountGlassSurface(el, { size = "small", radius = 24 } = {}) {
    if (!(el instanceof Element) || el.querySelector(":scope > .glass-component-mount")) return;
    el.classList.add("has-library-glass");
    if (getComputedStyle(el).position === "static") el.style.position = "relative";
    const metrics = size === "large" ? { blur: 26, saturation: 1.3 } : { blur: 9, saturation: 1.15 };
    const theme = getTheme();
    const radiusCss = radius === "pill" ? "9999px" : `${Number(radius) || 24}px`;
    const mount = document.createElement("div");
    mount.className = "glass-component-mount";
    mount.setAttribute("aria-hidden", "true");
    mount.innerHTML = `<div class="lg-root lg-surface dashboard-glass-surface" data-lg-theme="${theme}" data-material="regular" data-backdrop-tone="${theme}" data-density="comfortable" data-renderer="css" data-glass-size="${size}" data-reduced-motion="false" data-transparency="normal" style="--lg-radius:${radiusCss};--lg-blur:${metrics.blur}px;--lg-backdrop:blur(${metrics.blur}px) saturate(${metrics.saturation}) contrast(var(--lg-glass-contrast,1))"><span class="lg-decoration" aria-hidden="true"><span class="lg-backdrop"></span><span class="lg-tint"></span><span class="lg-rim"></span><span class="lg-glow"></span></span></div>`;
    el.prepend(mount);
    if (!libraryGlassHosts.includes(el)) libraryGlassHosts.push(el);
  }

  function syncLibraryGlassTheme(theme) {
    for (const host of libraryGlassHosts) {
      const surface = host.querySelector(":scope > .glass-component-mount > .dashboard-glass-surface");
      if (!surface) continue;
      surface.setAttribute("data-lg-theme", theme);
      surface.setAttribute("data-backdrop-tone", theme);
    }
  }

  window.__mountGlassSurface = mountGlassSurface;
  document.querySelectorAll(".glass-modal-surface").forEach((surface) => mountGlassSurface(surface, { size: "large", radius: 28 }));

  function updateThemeControls() {
    const mode = getThemeMode();
    const theme = getTheme();
    document.querySelectorAll("#more-theme-segmented .seg-btn").forEach((button) => {
      const active = button.dataset.themeVal === mode;
      button.classList.toggle("active", active);
      button.setAttribute("aria-pressed", String(active));
    });
    const lbl = $("sidebar-theme-label");
    if (lbl) {
      lbl.textContent = mode === "system"
        ? `跟随手机 · ${theme === "dark" ? "深色" : "浅色"}`
        : (theme === "dark" ? "浅色外观" : "深色外观");
    }
    const nextMode = nextThemeMode();
    const nextTheme = resolveTheme(nextMode);
    const description = mode === "system"
      ? `当前跟随手机（${theme === "dark" ? "深色" : "浅色"}），点击切换为${nextTheme === "dark" ? "深色" : "浅色"}外观`
      : nextMode === "system"
        ? `当前为${theme === "dark" ? "深色" : "浅色"}外观，点击切换为跟随手机`
        : `切换为${nextTheme === "dark" ? "深色" : "浅色"}外观`;
    [
      "sidebar-theme-btn",
      "mobile-theme-btn",
      "detail-theme-btn",
      "all-health-theme-btn",
      "pro-insights-theme-btn",
      "ai-view-theme-btn",
    ].forEach((id) => {
      const button = $(id);
      if (!button) return;
      button.setAttribute("aria-label", description);
      button.title = description;
    });
  }

  function applyTheme(mode, {
    persist = true,
    rerender = true,
    syncNative = true,
    resolvedTheme = null,
  } = {}) {
    const selectedMode = normalizeThemeMode(mode);
    const theme = resolvedTheme === "dark" || resolvedTheme === "light"
      ? resolvedTheme
      : resolveTheme(selectedMode);
    const root = document.documentElement;
    root.dataset.themeMode = selectedMode;
    root.dataset.theme = theme;
    syncLibraryGlassTheme(theme);
    try {
      if (persist) {
        localStorage.setItem(THEME_MODE_KEY, selectedMode);
        localStorage.setItem("hwh_theme", theme);
      }
    } catch (_) {}
    const meta = $("theme-color-meta");
    if (meta) meta.content = theme === "dark" ? "#000000" : "#F2F2F7";
    if (syncNative) syncNativeTheme(selectedMode);
    updateThemeControls();

    if (!rerender) return;
    invalidateViewRenderCaches({ clearData: false });
    if (detailState && detailDataCache) {
      renderMetricDetailScreen(detailDataCache, "resize");
    }
    if (overviewCache && !overviewCache.empty) {
      renderSummaryTab(overviewCache);
      renderBrowseCategories(overviewCache);
      if (allHealthOpen) renderAllHealthView(overviewCache);
    }
    if (proInsightsOpen && proInsightsCache && !proInsightsCache.empty) {
      renderProInsightsView(proInsightsCache);
    }
    if (aiInsightOpen) window.__renderAiView?.();
    if (workoutDetailCache) {
      applyMapTiles();
      renderWorkoutDetailCards(workoutDetailCache, true);
    }
    scheduleHiddenDomPrewarm();
  }

  // ---- Theme switch motion (chosen by long-pressing a theme icon) --------------------------------
  const THEME_MOTION_KEY = "hwh_theme_motion";
  const THEME_DURATIONS = [0, 500, 800, 1000, 1500, 2000];
  const THEME_STYLE_OPTIONS = [
    { id: "circle", name: "圆形扩散", meta: "从按下的主题按钮位置向外扩散展开" },
    { id: "fade", name: "柔和淡入", meta: "新旧外观整页交叉淡化" },
    { id: "wipe", name: "自上而下", meta: "新外观从屏幕顶部向下擦除展开" },
    { id: "zoom", name: "缩放淡入", meta: "新外观轻微放大并淡入" },
  ];
  const THEME_STYLE_ICONS = {
    circle: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><circle cx="12" cy="12" r="8.5"/><circle cx="12" cy="12" r="4.2" fill="currentColor" stroke="none"/></svg>',
    fade: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><circle cx="12" cy="12" r="8.5"/><path d="M12 3.5a8.5 8.5 0 0 1 0 17z" fill="currentColor" stroke="none"/></svg>',
    wipe: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><rect x="4.5" y="4.5" width="15" height="15" rx="3.5"/><path d="M4.5 9.5h15" opacity=".45"/><path d="M12 12.2v5"/><path d="M9.4 15l2.6 2.6 2.6-2.6"/></svg>',
    zoom: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M4.5 9.5V4.5h5"/><path d="M19.5 9.5V4.5h-5"/><path d="M4.5 14.5v5h5"/><path d="M19.5 14.5v5h-5"/><rect x="9.5" y="9.5" width="5" height="5" rx="1.2" fill="currentColor" stroke="none"/></svg>',
  };

  function validThemeDuration(value) {
    const n = Number(value);
    return THEME_DURATIONS.includes(n) ? n : 1000;
  }

  function validThemeStyle(value) {
    return THEME_STYLE_OPTIONS.some((item) => item.id === value) ? value : "circle";
  }

  function readThemeMotion() {
    try {
      const raw = JSON.parse(localStorage.getItem(THEME_MOTION_KEY) || "null");
      if (raw && typeof raw === "object") {
        return { duration: validThemeDuration(raw.duration), style: validThemeStyle(raw.style) };
      }
    } catch (_) {}
    return { duration: 1000, style: "circle" };
  }

  let themeMotionDraft = readThemeMotion();

  function saveThemeMotion(motion) {
    themeMotionDraft = {
      duration: validThemeDuration(motion && motion.duration),
      style: validThemeStyle(motion && motion.style),
    };
    try {
      localStorage.setItem(THEME_MOTION_KEY, JSON.stringify(themeMotionDraft));
    } catch (_) {}
    return themeMotionDraft;
  }

  let themeSwitchBusyUntil = 0;
  let themeSwitchTimer = 0;

  /**
   * Switches the light / dark appearance using the motion style & duration chosen in the long-press
   * theme motion dialog. The whole page (charts, glass surfaces, cards, background) transitions as
   * one coordinated View Transition; the backdrop is applied instantly.
   */
  function switchTheme(mode, originEl = null) {
    const selectedMode = normalizeThemeMode(mode);
    const theme = resolveTheme(selectedMode);
    if (theme === getTheme()) {
      if (selectedMode !== getThemeMode()) {
        applyTheme(selectedMode, { rerender: false });
      }
      return;
    }
    const root = document.documentElement;
    const motion = themeMotionDraft;
    const reduced = window.matchMedia("(prefers-reduced-motion: reduce)").matches;
    const viewBusy = root.classList.contains("ct-animating") || Boolean(document.querySelector(".ct-sheet-layer"));
    if (
      !motion.duration ||
      typeof document.startViewTransition !== "function" ||
      reduced ||
      viewBusy ||
      performance.now() < themeSwitchBusyUntil
    ) {
      applyTheme(selectedMode);
      return;
    }
    let cx = window.innerWidth - 42;
    let cy = 44;
    if (originEl && typeof originEl.getBoundingClientRect === "function") {
      const rect = originEl.getBoundingClientRect();
      if (rect.width || rect.height) {
        cx = rect.left + rect.width / 2;
        cy = rect.top + rect.height / 2;
      }
    }
    // Radius reaches the farthest screen corner (plus a small margin) so the circular reveal covers the
    // whole viewport on every screen size while the motion runs for the full chosen duration.
    const radius = Math.ceil(Math.hypot(Math.max(cx, window.innerWidth - cx), Math.max(cy, window.innerHeight - cy)) * 1.02 + 16);
    root.style.setProperty("--theme-reveal-x", `${Math.round(cx)}px`);
    root.style.setProperty("--theme-reveal-y", `${Math.round(cy)}px`);
    root.style.setProperty("--theme-reveal-r", `${radius}px`);
    root.style.setProperty("--theme-anim-duration", `${motion.duration}ms`);
    root.dataset.themeReveal = motion.style;
    root.classList.add("theme-switching");
    themeSwitchBusyUntil = performance.now() + motion.duration + 60;
    const cleanup = () => {
      root.classList.remove("theme-switching");
      root.removeAttribute("data-theme-reveal");
      root.style.removeProperty("--theme-reveal-x");
      root.style.removeProperty("--theme-reveal-y");
      root.style.removeProperty("--theme-reveal-r");
      root.style.removeProperty("--theme-anim-duration");
    };
    clearTimeout(themeSwitchTimer);
    const transition = document.startViewTransition(() => applyTheme(selectedMode));
    if (transition && transition.finished && typeof transition.finished.finally === "function") {
      transition.finished.finally(cleanup);
    }
    transition?.updateCallbackDone?.catch?.(() => {});
    themeSwitchTimer = setTimeout(() => {
      if (performance.now() >= themeSwitchBusyUntil) cleanup();
    }, motion.duration + 650);
  }

  function nextThemeMode() {
    const mode = getThemeMode();
    if (mode === "system") return getTheme() === "dark" ? "light" : "dark";
    if (mode === "light") return "dark";
    return "system";
  }

  function toggleTheme(originEl = null) {
    switchTheme(nextThemeMode(), originEl);
  }

  const themeButtons = [$("sidebar-theme-btn"), $("mobile-theme-btn"), $("detail-theme-btn"), $("all-health-theme-btn"), $("pro-insights-theme-btn"), $("ai-view-theme-btn")].filter(Boolean);

  themeButtons.forEach((btn) => {
    btn.addEventListener("click", (event) => toggleTheme(event.currentTarget || btn));
  });

  document.querySelectorAll("#more-theme-segmented .seg-btn").forEach((btn) => {
    btn.addEventListener("click", () => switchTheme(btn.dataset.themeVal, btn));
  });

  // ── Custom Background Settings ──────────────────────────────────────
  const CUSTOM_BG_KEY = "hwh_custom_bg";
  const CUSTOM_BG_IMG_KEY = "hwh_custom_bg_image";
  const CUSTOM_BG_LABELS = {
    default: "默认液态渐变",
    aurora: "极光青蓝",
    sunset: "暖霞珊瑚",
    forest: "林间翠绿",
    lavender: "暮色薰衣草",
    minimal: "纯净极简",
  };

  function readCustomBgConfig() {
    try {
      const parsed = JSON.parse(localStorage.getItem(CUSTOM_BG_KEY) || "null");
      if (parsed && typeof parsed === "object") {
        return {
          type: parsed.type === "image" ? "image" : "preset",
          preset: CUSTOM_BG_LABELS[parsed.preset] ? parsed.preset : "default",
          blur: Number.isFinite(Number(parsed.blur)) ? Math.max(0, Math.min(24, Number(parsed.blur))) : 8,
          dim: Number.isFinite(Number(parsed.dim)) ? Math.max(0, Math.min(70, Number(parsed.dim))) : 25,
        };
      }
    } catch (_) {}
    return { type: "preset", preset: "default", blur: 8, dim: 25 };
  }

  function saveCustomBgConfig(cfg) {
    try {
      localStorage.setItem(CUSTOM_BG_KEY, JSON.stringify(cfg));
    } catch (_) {}
  }

  function applyCustomBackground(cfg) {
    const config = cfg || readCustomBgConfig();
    const imgData = (() => {
      try { return localStorage.getItem(CUSTOM_BG_IMG_KEY) || ""; } catch (_) { return ""; }
    })();
    const docEl = document.documentElement;
    const bgImgEl = $("custom-bg-image");
    const useImage = config.type === "image" && Boolean(imgData);

    if (useImage) {
      docEl.dataset.bgMode = "image";
      delete docEl.dataset.bgPreset;
      docEl.style.setProperty("--custom-bg-blur", `${config.blur}px`);
      docEl.style.setProperty("--custom-bg-dim", (config.dim / 100).toFixed(2));
      if (bgImgEl) bgImgEl.style.backgroundImage = `url("${imgData.replace(/"/g, "%22")}")`;
    } else {
      delete docEl.dataset.bgMode;
      if (config.preset && config.preset !== "default") {
        docEl.dataset.bgPreset = config.preset;
      } else {
        delete docEl.dataset.bgPreset;
      }
      if (bgImgEl) bgImgEl.style.backgroundImage = "";
    }

    const summaryEl = $("custom-bg-summary");
    if (summaryEl) {
      summaryEl.textContent = useImage
        ? `自定义图片（模糊 ${config.blur}px · 遮罩 ${config.dim}%）`
        : (CUSTOM_BG_LABELS[config.preset] || CUSTOM_BG_LABELS.default);
    }

    document.querySelectorAll("#custom-bg-presets .custom-bg-swatch").forEach((btn) => {
      const active = !useImage && btn.dataset.bgPreset === config.preset;
      btn.classList.toggle("active", active);
      btn.setAttribute("aria-pressed", String(active));
    });

    const previewWrap = $("custom-bg-preview-wrap");
    const previewImg = $("custom-bg-preview-img");
    const imgControls = $("custom-bg-image-controls");
    const clearBtn = $("custom-bg-clear-btn");
    const imgStatus = $("custom-bg-image-status");
    if (imgData) {
      if (previewImg) previewImg.src = imgData;
      previewWrap?.classList.remove("hidden");
      imgControls?.classList.remove("hidden");
      clearBtn?.classList.remove("hidden");
      if (imgStatus) imgStatus.textContent = useImage ? "当前正在使用自定义图片" : "已保存自定义图片，点击可重新启用";
    } else {
      if (previewImg) previewImg.removeAttribute("src");
      previewWrap?.classList.add("hidden");
      imgControls?.classList.add("hidden");
      clearBtn?.classList.add("hidden");
      if (imgStatus) imgStatus.textContent = "未选择自定义图片";
    }

    const blurRange = $("custom-bg-blur-range");
    const blurVal = $("custom-bg-blur-val");
    const dimRange = $("custom-bg-dim-range");
    const dimVal = $("custom-bg-dim-val");
    if (blurRange) blurRange.value = String(config.blur);
    if (blurVal) blurVal.textContent = `${config.blur} px`;
    if (dimRange) dimRange.value = String(config.dim);
    if (dimVal) dimVal.textContent = `${config.dim}%`;
  }

  function setCustomBackgroundImageData(dataUrl) {
    if (!dataUrl || typeof dataUrl !== "string" || !dataUrl.startsWith("data:image/")) {
      showToast("无法读取该图片，请换一张图片重试");
      return;
    }
    try {
      localStorage.setItem(CUSTOM_BG_IMG_KEY, dataUrl);
    } catch (_) {
      showToast("图片体积过大，请选择较小的图片");
      return;
    }
    const cfg = readCustomBgConfig();
    cfg.type = "image";
    saveCustomBgConfig(cfg);
    applyCustomBackground(cfg);
    showToast("自定义背景已更新");
  }

  function compressImageFileToDataUrl(file, cb) {
    const reader = new FileReader();
    reader.onload = () => {
      const img = new Image();
      img.onload = () => {
        const maxSide = 1280;
        let w = img.naturalWidth || img.width;
        let h = img.naturalHeight || img.height;
        if (w > maxSide || h > maxSide) {
          const scale = maxSide / Math.max(w, h);
          w = Math.max(1, Math.round(w * scale));
          h = Math.max(1, Math.round(h * scale));
        }
        const canvas = document.createElement("canvas");
        canvas.width = w;
        canvas.height = h;
        const ctx = canvas.getContext("2d");
        if (!ctx) {
          cb(String(reader.result || ""));
          return;
        }
        ctx.drawImage(img, 0, 0, w, h);
        cb(canvas.toDataURL("image/jpeg", 0.82));
      };
      img.onerror = () => cb("");
      img.src = String(reader.result || "");
    };
    reader.onerror = () => cb("");
    reader.readAsDataURL(file);
  }

  window.__onCustomBackgroundPicked = (dataUrl) => {
    setCustomBackgroundImageData(dataUrl);
  };

  const customBgDialog = $("custom-bg-dialog");
  $("custom-bg-settings-open")?.addEventListener("click", () => {
    applyCustomBackground();
    if (customBgDialog && !customBgDialog.open) customBgDialog.showModal();
  });
  $("custom-bg-dialog-close")?.addEventListener("click", () => customBgDialog?.close());
  customBgDialog?.addEventListener("click", (event) => {
    if (event.target === customBgDialog) customBgDialog.close();
  });

  document.querySelectorAll("#custom-bg-presets .custom-bg-swatch").forEach((btn) => {
    btn.addEventListener("click", () => {
      const cfg = readCustomBgConfig();
      cfg.type = "preset";
      cfg.preset = btn.dataset.bgPreset || "default";
      saveCustomBgConfig(cfg);
      applyCustomBackground(cfg);
    });
  });

  $("custom-bg-pick-btn")?.addEventListener("click", () => {
    if (typeof window.__panelNative?.pickCustomBackgroundImage === "function") {
      window.__panelNative.pickCustomBackgroundImage();
      return;
    }
    $("custom-bg-file-input")?.click();
  });

  $("custom-bg-file-input")?.addEventListener("change", (event) => {
    const file = event.target?.files?.[0];
    if (event.target) event.target.value = "";
    if (!file) return;
    compressImageFileToDataUrl(file, (dataUrl) => setCustomBackgroundImageData(dataUrl));
  });

  $("custom-bg-preview-img")?.addEventListener("click", () => {
    const cfg = readCustomBgConfig();
    if (cfg.type !== "image") {
      cfg.type = "image";
      saveCustomBgConfig(cfg);
      applyCustomBackground(cfg);
    }
  });

  $("custom-bg-clear-btn")?.addEventListener("click", () => {
    try { localStorage.removeItem(CUSTOM_BG_IMG_KEY); } catch (_) {}
    const cfg = readCustomBgConfig();
    cfg.type = "preset";
    saveCustomBgConfig(cfg);
    applyCustomBackground(cfg);
    showToast("已清除自定义背景图片");
  });

  $("custom-bg-blur-range")?.addEventListener("input", (event) => {
    const cfg = readCustomBgConfig();
    cfg.type = "image";
    cfg.blur = Math.max(0, Math.min(24, Number(event.target.value) || 0));
    saveCustomBgConfig(cfg);
    applyCustomBackground(cfg);
  });

  $("custom-bg-dim-range")?.addEventListener("input", (event) => {
    const cfg = readCustomBgConfig();
    cfg.type = "image";
    cfg.dim = Math.max(0, Math.min(70, Number(event.target.value) || 0));
    saveCustomBgConfig(cfg);
    applyCustomBackground(cfg);
  });

  applyCustomBackground();

  // ── Scroll-Driven Top Bar Morph (Capsule -> Progressive Blur) ───────
  (() => {
    const docEl = document.documentElement;
    let rafId = 0;
    const MAX_SCROLL = 72;

    const easeOutCubic = (t) => 1 - Math.pow(1 - t, 3);
    const easeInOutCubic = (t) => (t < 0.5 ? 4 * t * t * t : 1 - Math.pow(-2 * t + 2, 3) / 2);

    function applyHeaderMorph(scrollTop) {
      const y = Math.max(0, scrollTop || 0);
      const raw = Math.min(1, y / MAX_SCROLL);
      const p = easeOutCubic(raw);
      const shift = easeInOutCubic(raw);
      docEl.style.setProperty("--hdr-p", p.toFixed(4));
      docEl.style.setProperty("--hdr-shift", shift.toFixed(4));
      if (raw > 0.005) {
        docEl.dataset.hdrScrolled = "1";
      } else {
        delete docEl.dataset.hdrScrolled;
      }
    }

    function updateHeaderMorph() {
      rafId = 0;
      applyHeaderMorph(window.scrollY || document.documentElement.scrollTop || 0);
    }

    function scheduleHeaderMorph() {
      if (!rafId) rafId = requestAnimationFrame(updateHeaderMorph);
    }

    window.__syncHeaderMorphForNavigation = (scrollTop = 0) => {
      if (rafId) cancelAnimationFrame(rafId);
      rafId = 0;
      applyHeaderMorph(scrollTop);
    };

    window.addEventListener("scroll", scheduleHeaderMorph, { passive: true });
    window.addEventListener("resize", scheduleHeaderMorph, { passive: true });
    updateHeaderMorph();
  })();
  const onSystemThemeChange = () => {
    if (getThemeMode() === "system" && resolveTheme("system") !== getTheme()) {
      applyTheme("system", { persist: false });
    }
  };
  if (typeof systemDarkQuery.addEventListener === "function") {
    systemDarkQuery.addEventListener("change", onSystemThemeChange);
  } else {
    systemDarkQuery.addListener?.(onSystemThemeChange);
  }
  window.__onSystemAppearanceChanged = (dark) => {
    const resolved = dark ? "dark" : "light";
    if (getThemeMode() === "system" && resolved !== getTheme()) {
      applyTheme("system", { persist: false, resolvedTheme: resolved });
    }
  };
  applyTheme(getThemeMode(), { persist: false, rerender: false });

  // ---- Long-press on a theme icon: choose animation duration & style ----------------------------
  let themeMotionOrigin = null;

  function renderThemeMotionDialog() {
    const box = $("theme-motion-content");
    if (!box) return;
    const current = themeMotionDraft;
    const durations = [
      { value: 0, label: "无动画" },
      { value: 500, label: "0.5 秒" },
      { value: 800, label: "0.8 秒" },
      { value: 1000, label: "1 秒" },
      { value: 1500, label: "1.5 秒" },
      { value: 2000, label: "2 秒" },
    ];
    const durationHint = current.duration === 0
      ? "直接切换浅色 / 深色外观，不播放过渡动画"
      : `切换时整页（玻璃表面、卡片、图表与背景）协调过渡 ${current.duration / 1000} 秒，背景即时到位`;
    const styles = THEME_STYLE_OPTIONS.map((opt) => {
      const selected = opt.id === current.style;
      return `<button type="button" class="glass-select-option${selected ? " is-selected" : ""}" role="radio" aria-checked="${selected ? "true" : "false"}" data-tm-style="${opt.id}">
        <span class="tm-style-left">
          <span class="tm-style-icon" aria-hidden="true">${THEME_STYLE_ICONS[opt.id] || THEME_STYLE_ICONS.circle}</span>
          <span class="tm-style-text">
            <span class="glass-select-opt-main">${escapeHtml(opt.name)}</span>
            <span class="glass-select-opt-meta">${escapeHtml(opt.meta)}</span>
          </span>
        </span>
        ${selected ? '<span class="glass-select-check" aria-hidden="true">✓</span>' : ""}
      </button>`;
    }).join("");
    box.innerHTML = `
      <div class="ai-settings-section-title">动画时长</div>
      <div class="ai-settings-card">
        <div class="tm-duration-grid" role="radiogroup" aria-label="主题切换动画时长">
          ${durations.map((d) => `<button type="button" class="tp-select-chip${d.value === current.duration ? " is-selected" : ""}" role="radio" aria-checked="${d.value === current.duration ? "true" : "false"}" data-tm-duration="${d.value}"><span class="tp-chip-check" aria-hidden="true">✓</span>${escapeHtml(d.label)}</button>`).join("")}
        </div>
        <div class="ai-field-hint" id="tm-duration-hint">${escapeHtml(durationHint)}</div>
      </div>
      <div class="ai-settings-section-title">动画方式</div>
      <div class="ai-settings-card tm-style-list" role="radiogroup" aria-label="主题切换动画方式">
        ${styles}
      </div>
      <div class="ai-settings-note">设置只保存在本机，随时可以长按任意画面上的太阳 / 月亮图标重新调整。动画会在页面容器变换期间自动跳过，避免与转场动画冲突。</div>
      <div class="tp-form-actions">
        <button type="button" class="ai-btn ai-btn-secondary" data-tm-action="preview">切换并预览</button>
        <button type="button" class="ai-btn ai-btn-primary" data-tm-action="done">完成</button>
      </div>`;
  }

  function openThemeMotionDialog(originEl = null) {
    const dialog = $("theme-motion-dialog");
    if (!dialog) return;
    themeMotionOrigin = originEl || null;
    themeMotionDraft = readThemeMotion();
    renderThemeMotionDialog();
    if (!dialog.open) {
      dialog.showModal();
      syncNativeBackState();
    }
  }

  async function closeThemeMotionDialog() {
    const dialog = $("theme-motion-dialog");
    if (!dialog || !dialog.open || dialog.classList.contains("is-closing")) return;
    const reduced = window.matchMedia("(prefers-reduced-motion: reduce)").matches;
    const surface = dialog.querySelector(".glass-modal-surface");
    dialog.classList.add("is-closing");
    if (surface && !reduced && surface.animate) {
      const animation = surface.animate(
        [{ opacity: 1, transform: "none" }, { opacity: 0, transform: "translateY(12px) scale(.96)" }],
        { duration: 200, easing: "cubic-bezier(.4, 0, 1, 1)", fill: "forwards" }
      );
      await animation.finished.catch(() => {});
      animation.cancel();
    }
    dialog.classList.remove("is-closing");
    if (dialog.open) dialog.close();
    syncNativeBackState();
  }

  function onThemeMotionClick(event) {
    const target = event.target instanceof Element ? event.target : null;
    if (!target) return;
    const durationBtn = target.closest("[data-tm-duration]");
    if (durationBtn) {
      saveThemeMotion({ duration: Number(durationBtn.dataset.tmDuration), style: themeMotionDraft.style });
      triggerNativeHaptic("tick");
      renderThemeMotionDialog();
      return;
    }
    const styleBtn = target.closest("[data-tm-style]");
    if (styleBtn) {
      saveThemeMotion({ duration: themeMotionDraft.duration, style: styleBtn.dataset.tmStyle });
      triggerNativeHaptic("tick");
      renderThemeMotionDialog();
      return;
    }
    const action = target.closest("[data-tm-action]")?.dataset.tmAction;
    if (action === "done") {
      triggerNativeHaptic("tick");
      closeThemeMotionDialog();
    } else if (action === "preview") {
      triggerNativeHaptic("tick");
      const origin = themeMotionOrigin;
      closeThemeMotionDialog().then(() => {
        setTimeout(() => toggleTheme(origin && origin.isConnected ? origin : null), 30);
      });
    }
  }

  function bindThemeMotionDialog() {
    const dialog = $("theme-motion-dialog");
    if (!dialog) return;
    $("theme-motion-close")?.addEventListener("click", closeThemeMotionDialog);
    dialog.addEventListener("cancel", (event) => {
      event.preventDefault();
      closeThemeMotionDialog();
    });
    dialog.addEventListener("click", (event) => {
      if (event.target === dialog) closeThemeMotionDialog();
    });
    dialog.addEventListener("close", () => syncNativeBackState());
    dialog.nextElementSibling?.addEventListener("click", closeThemeMotionDialog);
    $("theme-motion-content")?.addEventListener("click", onThemeMotionClick);
  }

  function bindThemeButtonLongPress(btn) {
    let timer = 0;
    let startX = 0;
    let startY = 0;
    let longFired = false;
    const cancel = () => {
      if (timer) {
        clearTimeout(timer);
        timer = 0;
      }
    };
    btn.addEventListener("pointerdown", (event) => {
      if (event.pointerType === "mouse" && event.button !== 0) return;
      longFired = false;
      startX = event.clientX;
      startY = event.clientY;
      cancel();
      timer = setTimeout(() => {
        timer = 0;
        longFired = true;
        triggerNativeHaptic("confirm");
        openThemeMotionDialog(btn);
      }, 480);
    });
    btn.addEventListener("pointermove", (event) => {
      if (!timer) return;
      if (Math.hypot(event.clientX - startX, event.clientY - startY) > 8) cancel();
    });
    ["pointerup", "pointercancel", "pointerleave"].forEach((name) => btn.addEventListener(name, cancel));
    btn.addEventListener("contextmenu", (event) => {
      event.preventDefault();
      cancel();
      if (!longFired && !$("theme-motion-dialog")?.open) {
        longFired = true;
        openThemeMotionDialog(btn);
      }
    });
    // A long press must not also toggle the theme on release.
    btn.addEventListener(
      "click",
      (event) => {
        if (!longFired) return;
        longFired = false;
        event.preventDefault();
        event.stopImmediatePropagation();
      },
      true
    );
  }

  themeButtons.forEach(bindThemeButtonLongPress);
  bindThemeMotionDialog();

  // -----------------------------------------------------------------------
  // General Helpers & API
  // -----------------------------------------------------------------------

  function showToast(msg) {
    const el = $("toast");
    if (!el) return;
    el.textContent = msg;
    el.classList.remove("hidden");
    clearTimeout(toastTimer);
    toastTimer = setTimeout(() => el.classList.add("hidden"), 2000);
  }

  async function apiJson(url, opts = {}) {
    const resp = await fetch(url, {
      credentials: "same-origin",
      ...opts,
      headers: {
        ...(opts.body ? { "Content-Type": "application/json" } : {}),
        ...(opts.headers || {}),
      },
    });
    const data = await resp.json();
    if (!resp.ok) {
      const error = new Error(data.message || data.error || `HTTP ${resp.status}`);
      error.status = resp.status;
      throw error;
    }
    return data;
  }

  function escapeHtml(str) {
    return String(str ?? "")
      .replace(/&/g, "&amp;")
      .replace(/</g, "&lt;")
      .replace(/>/g, "&gt;")
      .replace(/"/g, "&quot;");
  }

  function fmtNum(v, digits = 0) {
    if (v === null || v === undefined || Number.isNaN(Number(v))) return "-";
    return Number(v).toLocaleString("zh-CN", {
      minimumFractionDigits: digits,
      maximumFractionDigits: digits,
    });
  }

  function sleepScoreDisplay(data, row) {
    const score = data.latest_night_sleep?.sleep_score ?? row?.sleep_score ?? data.kpis?.sleep_score?.current;
    return score == null ? "—" : `${fmtNum(score, 0)} 分`;
  }

  function sleepScoreSubtitle(data, row) {
    return `睡眠评分 ${sleepScoreDisplay(data, row)}`;
  }

  function fmtMinHm(min) {
    if (min === null || min === undefined || Number.isNaN(Number(min))) return "-";
    const m = Math.round(Number(min));
    const h = Math.floor(m / 60);
    const rem = m % 60;
    return h > 0 ? `${h}小时${rem}分` : `${rem}分钟`;
  }

  function fmtMinHmCn(min) {
    if (min === null || min === undefined || Number.isNaN(Number(min))) return "-";
    const m = Math.round(Number(min));
    const h = Math.floor(m / 60);
    const rem = m % 60;
    return h > 0 ? `${h} 小时 ${rem} 分钟` : `${rem} 分钟`;
  }

  function fmtSplitHmHtml(min) {
    if (min === null || min === undefined || Number.isNaN(Number(min))) return '<span class="num-lg">-</span>';
    const m = Math.round(Number(min));
    const h = Math.floor(m / 60);
    const rem = m % 60;
    if (h > 0) {
      return `<span class="num-lg">${h}</span><span class="unit-sm">小时</span><span class="num-lg">${rem}</span><span class="unit-sm">分钟</span>`;
    }
    return `<span class="num-lg">${rem}</span><span class="unit-sm">分钟</span>`;
  }

  function fmtSplitValHtml(valStr, unitStr) {
    return `<span class="num-lg">${escapeHtml(valStr)}</span>${unitStr ? `<span class="unit-sm">${escapeHtml(unitStr)}</span>` : ""}`;
  }

  function fmtDurationSec(sec) {
    if (sec === null || sec === undefined || Number.isNaN(Number(sec))) return "-";
    const s = Math.round(Number(sec));
    const h = Math.floor(s / 3600);
    const m = Math.floor((s % 3600) / 60);
    const rem = s % 60;
    if (h > 0) return `${h}:${String(m).padStart(2, "0")}:${String(rem).padStart(2, "0")}`;
    return `${m}:${String(rem).padStart(2, "0")}`;
  }

  function fmtPace(sPerKm) {
    if (!sPerKm || sPerKm <= 0) return "-";
    const total = Math.round(Number(sPerKm));
    const m = Math.floor(total / 60);
    const s = total % 60;
    return `${m}'${String(s).padStart(2, "0")}"/km`;
  }

  function fmtRelDate(dateStr, refLatestDate) {
    if (!dateStr) return "-";
    if (dateStr === refLatestDate) return "最新";
    return dateStr.slice(5);
  }

  function pickLatestValid(daysDesc, getter) {
    for (let i = 0; i < daysDesc.length; i += 1) {
      const val = getter(daysDesc[i]);
      if (val !== null && val !== undefined && !Number.isNaN(Number(val))) {
        return { row: daysDesc[i], value: Number(val) };
      }
    }
    return { row: daysDesc[0] || null, value: null };
  }

  let heroCounterRaf = null;
  function animateHeroNumber(el, fromText, toText, duration = 340) {
    if (!el) return;
    if (heroCounterRaf) {
      cancelAnimationFrame(heroCounterRaf);
      heroCounterRaf = null;
    }
    const sFrom = String(fromText ?? "").trim();
    const sTo = String(toText ?? "").trim();
    if (!sFrom || !sTo || sFrom === "-" || sTo === "-" || sFrom === sTo) {
      el.textContent = sTo;
      return;
    }
    const numRe = /\d+(?:,\d{3})*(?:\.\d+)?/g;
    const fromMatches = [...sFrom.matchAll(numRe)];
    const toMatches = [...sTo.matchAll(numRe)];
    if (!fromMatches.length || fromMatches.length !== toMatches.length) {
      el.textContent = sTo;
      return;
    }
    // Check that non-numeric structure matches
    const tplFrom = sFrom.replace(numRe, "#");
    const tplTo = sTo.replace(numRe, "#");
    if (tplFrom !== tplTo) {
      el.textContent = sTo;
      return;
    }
    const specs = toMatches.map((m, idx) => {
      const rawF = fromMatches[idx][0].replace(/,/g, "");
      const rawT = m[0].replace(/,/g, "");
      const hasComma = m[0].includes(",") || Number(rawT) >= 1000;
      const dotIdx = rawT.indexOf(".");
      const decimals = dotIdx >= 0 ? rawT.length - dotIdx - 1 : 0;
      return {
        from: Number(rawF),
        to: Number(rawT),
        hasComma,
        decimals,
      };
    });
    const parts = sTo.split(numRe);
    const startTs = performance.now();
    const step = (now) => {
      const t = Math.min(1, (now - startTs) / duration);
      const ease = 1 - Math.pow(1 - t, 3);
      let out = parts[0] || "";
      for (let i = 0; i < specs.length; i += 1) {
        const sp = specs[i];
        const cur = sp.from + (sp.to - sp.from) * ease;
        const formatted = sp.hasComma
          ? cur.toLocaleString("zh-CN", {
              minimumFractionDigits: sp.decimals,
              maximumFractionDigits: sp.decimals,
            })
          : cur.toFixed(sp.decimals);
        out += formatted + (parts[i + 1] || "");
      }
      el.textContent = out;
      if (t < 1) {
        heroCounterRaf = requestAnimationFrame(step);
      } else {
        el.textContent = sTo;
        heroCounterRaf = null;
      }
    };
    heroCounterRaf = requestAnimationFrame(step);
  }

  let detailExitTimer = null;
  let woExitTimer = null;
  let allHealthOpen = false;
  let allHealthExitTimer = null;
  let allHealthScrollY = 0;
  let proInsightsOpen = false;
  let proInsightsTab = "load";
  let proInsightsFromTab = "summary";
  let proInsightsScrollY = 0;
  let proInsightsExitTimer = null;
  let proInsightsCache = null;
  let aiInsightOpen = false;
  let aiInsightExitTimer = null;
  let aiInsightScrollY = 0;
  let polarWindow = "30d";
  let heatmapSpan = "26w";
  let selectedHeatmapDate = null;

  function triggerViewTransition(el, cls = "ios-view-enter") {
    if (!el) return;
    el.classList.remove("ios-view-enter", "ios-view-pop", "ios-view-exit-right");
    void el.offsetWidth;
    el.classList.add(cls);
  }

  function triggerChartMotion(el, cls = "chart-crossfade") {
    if (!el || !cls) return;
    const replay = el.classList.contains(cls);
    el.classList.remove("chart-slide-prev", "chart-slide-next", "chart-crossfade");
    if (replay) void el.offsetWidth;
    el.classList.add(cls);
  }

  // Strip one-shot entrance animations after completion so scrolling/relayout never replays them
  const ONE_SHOT_ANIMS = new Set([
    "ringSweep",
    "barGrowUp",
    "capExpand",
    "sleepBlockIn",
    "sleepGlowIn",
    "fadeIn",
    "cardRiseIn",
    "barFillRight",
    "balance-marker-enter",
  ]);
  function freezePanelAnimations(el) {
    if (!el) return;
    el.classList.remove("ios-view-enter", "ios-view-pop", "ios-view-exit-right", "chart-crossfade");
    el.classList.add("no-anim-replay");
  }
  function sealCardRiseAnimations(rootEl) {
    if (!rootEl) return;
    rootEl.querySelectorAll(".stagger-card").forEach((el) => el.classList.add("anim-done"));
  }
  const ONE_SHOT_SELECTOR =
    ".stagger-card, .ring-fg, .svg-bar-grow, .svg-cap-expand, .svg-sleep-block, " +
    ".svg-sleep-bridge, .svg-sleep-glow, .svg-line-draw, .hl-fill, " +
    ".sleep-amount-fill, .hr-zone-fill, .split-bar-fill, .balance-marker";
  function sealOneShotAnimations(rootEl) {
    if (!rootEl) return;
    rootEl.querySelectorAll(ONE_SHOT_SELECTOR).forEach((el) => el.classList.add("anim-done"));
  }
  document.addEventListener("animationend", (e) => {
    const el = e.target;
    if (!(el instanceof Element)) return;
    const name = e.animationName;
    if (name === "iosPushIn" || name === "iosPopIn") {
      el.classList.remove("ios-view-enter", "ios-view-pop");
    } else if (name === "chartSlidePrev" || name === "chartSlideNext" || name === "chartCrossfade") {
      el.classList.remove("chart-slide-prev", "chart-slide-next", "chart-crossfade");
    } else if (ONE_SHOT_ANIMS.has(name)) {
      el.classList.add("anim-done");
    }
  });

  function blendHex(hexA, hexB, t) {
    const parse = (h) => {
      const s = String(h || "#007AFF").replace("#", "");
      const full = s.length === 3 ? s.split("").map((c) => c + c).join("") : s.padEnd(6, "0");
      return [
        parseInt(full.slice(0, 2), 16),
        parseInt(full.slice(2, 4), 16),
        parseInt(full.slice(4, 6), 16),
      ];
    };
    const [r1, g1, b1] = parse(hexA);
    const [r2, g2, b2] = parse(hexB);
    const k = Math.max(0, Math.min(1, t));
    const r = Math.round(r1 + (r2 - r1) * k);
    const g = Math.round(g1 + (g2 - g1) * k);
    const b = Math.round(b1 + (b2 - b1) * k);
    return `#${[r, g, b].map((v) => v.toString(16).padStart(2, "0")).join("")}`;
  }

  let lastHapticAt = 0;
  function triggerHapticTick(duration = 4, interval = 28) {
    const now = performance.now();
    if (now - lastHapticAt < interval) return;
    try {
      if (window.__panelNative && typeof window.__panelNative.vibrate === "function") {
        window.__panelNative.vibrate(Math.round(duration));
        lastHapticAt = now;
        return;
      }
      if (navigator.vibrate?.(duration)) lastHapticAt = now;
    } catch (_) {}
  }

  function getChart(id) {
    if (!window.echarts) return null;
    const el = $(id);
    if (!el) return null;
    if (!charts[id]) {
      charts[id] = window.echarts.init(el);
    }
    return charts[id];
  }

  function resizeAllCharts() {
    Object.values(charts).forEach((c) => {
      try {
        if (c.getDom().getClientRects().length) c.resize();
      } catch (_) {}
    });
    if (leafletMap) {
      try {
        leafletMap.invalidateSize();
      } catch (_) {}
    }
  }

  let lastResizeWidth = window.innerWidth;
  let resizeTimer = null;

  window.addEventListener("resize", () => {
    const curW = window.innerWidth;
    if (Math.abs(curW - lastResizeWidth) < 3) {
      // Ignore mobile browser URL-bar collapse/expand height-only resizes on vertical scroll
      return;
    }
    lastResizeWidth = curW;
    if (resizeTimer) clearTimeout(resizeTimer);
    resizeTimer = setTimeout(() => {
      resizeTimer = null;
      resizeAllCharts();
      if (detailState && detailDataCache) {
        renderMetricDetailScreen(detailDataCache, "resize");
      }
      if (currentTab === "workouts" && !detailState) {
        if (!isMobileViewport() && workoutsCache?.workouts?.length && !workoutDetailCache) {
          selectedWorkoutId = selectedWorkoutId || workoutsCache.workouts[0].workout_id;
          loadWorkoutDetail(selectedWorkoutId, false);
        } else if (workoutDetailCache) {
          renderWorkoutDetailCards(workoutDetailCache, true);
        }
      }
    }, 150);
  });

  // -----------------------------------------------------------------------
  // Local panel startup
  // -----------------------------------------------------------------------

  function showAppShell() {
    $("app-shell").classList.remove("hidden");
    updateThemeControls();
  }

  function openLocalImport() {
    fetch("/api/v1/local/import", { method: "POST" }).catch(() => window.location.assign("/local/import"));
  }

  $("clear-research-archive-btn")?.addEventListener("click", () => {
    apiJson("/api/v1/local/clear-research-archive", { method: "POST" })
      .catch(() => showToast("无法清除导入的研究记录"));
  });

  let localSyncState = {
    busy: false,
    message: null,
    short_label: null,
    error: false,
    needs_huawei_health: false,
    can_launch_huawei_health: false,
    has_cached_key: false,
    independent: false,
    auto_sync_on_open: true,
    revision: 0,
    sync_result: null,
    event_seq: 0,
    research_issues: [],
  };
  let lastLocalRevision = -1;
  let lastLocalEventSeq = -1;
  let lastLocalToastKey = "";
  let researchIssuesExpanded = false;
  const LEGACY_SUMMARY_SYNC_FAILURE_KEY = "health_panel_summary_sync_failure_v1";

  function saveLegacySummarySyncFailure(message) {
    const reason = conciseSyncFailureMessage(message).slice(0, 600);
    try {
      if (reason) {
        localStorage.setItem(LEGACY_SUMMARY_SYNC_FAILURE_KEY, reason);
      } else {
        localStorage.removeItem(LEGACY_SUMMARY_SYNC_FAILURE_KEY);
      }
    } catch (_) {}
  }

  function readLegacySummarySyncFailure() {
    try {
      return String(localStorage.getItem(LEGACY_SUMMARY_SYNC_FAILURE_KEY) || "").trim();
    } catch (_) {
      return "";
    }
  }

  const ONBOARDING_KEY = "hwh_onboarding_v1_done";

  function renderOnboardingMode() {
    const independent = Boolean(localSyncState.independent);
    const setText = (id, value) => {
      const el = $(id);
      if (el) el.textContent = value;
    };
    if (independent) {
      setText("onboarding-subtitle", "Health Panel 互联模式 · 健康数据保存在本机");
      setText("onboarding-step1-title", "1. 保持设备与手机已配对");
      setText(
        "onboarding-step1-desc",
        "首次扫码配对仍可使用华为运动健康；完成系统配对后，本应用会直接连接并认证设备，日常同步无需启动华为运动健康。",
      );
      setText("onboarding-step2-title", "2. 连接并同步设备");
      setText(
        "onboarding-step2-desc",
        "点击下方按钮并选择已配对的设备。首次使用本应用绑定或提示绑定失效时，需要按提示在设备上确认。",
      );
      setText("onboarding-step3-title", "3. 后台与按需同步");
      setText(
        "onboarding-step3-desc",
        "开启后约每 10 分钟同步新增健康数据，也可以下拉立即同步。通知、提醒和设备空间按需连接。",
      );
      setText("onboarding-step4-title", "4. 本地保存与系统联动");
      setText(
        "onboarding-step4-desc",
        "健康记录保存在本应用数据库中，不会上传。ColorOS 闹钟、日历、流体云和设备空间可在“华为穿戴设备互联”中分别启用。",
      );
    } else {
      setText("onboarding-subtitle", "100% 本地离线 · Apple Health 风格健康看板");
      setText("onboarding-step1-title", "1. 授予 Root 权限");
      setText(
        "onboarding-step1-desc",
        "在 KernelSU 或 Magisk 中允许本应用使用 Root 权限，以便安全读取本机华为运动健康数据库快照。",
      );
      setText("onboarding-step2-title", "2. 首次打开一次华为运动健康");
      setText(
        "onboarding-step2-desc",
        "首次恢复加密密钥需先打开「华为运动健康」等待设备数据刷新片刻，切回本面板即可自动完成解密与解析。",
      );
      setText("onboarding-step3-title", "3. 自动同步 · 长下拉增量刷新");
      setText(
        "onboarding-step3-desc",
        "每次打开应用自动检测更新；在顶部页面向下长拉至绿环亮起后松开，可随时触发快速增量刷新。",
      );
      setText("onboarding-step4-title", "4. 本地加密与按需联网");
      setText(
        "onboarding-step4-desc",
        "密钥通过 Android Keystore 加密存储于本机，健康数据全程离线解析不上传（仅训练轨迹加载高德底图时联网），也可在“更多”中手动导入数据库。",
      );
    }
  }

  function renderOnboardingLiveStatus() {
    const strip = $("onboarding-live-strip");
    const txt = $("onboarding-live-text");
    const hwhBtn = $("onboarding-open-hwh-btn");
    const primaryBtn = $("onboarding-primary-btn");
    const independent = Boolean(localSyncState.independent);
    renderOnboardingMode();
    if (strip && txt) {
      strip.classList.remove("is-ready", "is-syncing", "is-warn");
      if (independent) {
        const background = readWatchBackgroundStatus();
        if (overviewCache && !overviewCache.empty) {
          strip.classList.add("is-ready");
          const days = overviewCache.sync_status?.counts?.daily_summary || 0;
          txt.textContent = background?.name
            ? `${background.name} · 已保存 ${days} 天数据`
            : `已保存 ${days} 天本地数据`;
        } else if (background?.name) {
          txt.textContent = `已找到 ${background.name} · 点击连接并同步`;
        } else {
          txt.textContent = "将直接连接系统已配对的华为穿戴设备，无需打开华为运动健康";
        }
      } else if (localSyncState.busy) {
        strip.classList.add("is-syncing");
        txt.textContent = localSyncState.message || "正在从华为运动健康同步…";
      } else if (localSyncState.error) {
        strip.classList.add("is-warn");
        txt.textContent = localSyncState.short_label
          ? `${localSyncState.short_label}：${localSyncState.message || "请按下方步骤检查"}`
          : (localSyncState.message || "等待授权与初次同步");
      } else if (overviewCache && !overviewCache.empty) {
        strip.classList.add("is-ready");
        const days = overviewCache.sync_status?.counts?.daily_summary || 0;
        const keyTxt = localSyncState.has_cached_key ? "密钥已安全缓存" : "就绪";
        txt.textContent = `已同步 ${days} 天数据 · ${keyTxt}`;
      } else {
        txt.textContent = "准备就绪 · 授予 Root 后即可自动恢复密钥并同步";
      }
    }
    if (hwhBtn) {
      hwhBtn.classList.toggle(
        "hidden",
        independent || !localSyncState.can_launch_huawei_health,
      );
    }
    if (primaryBtn) {
      primaryBtn.textContent = independent
        ? ((overviewCache?.empty && !localSyncState.busy) ? "连接并同步设备" : "开始使用")
        : ((overviewCache?.empty && !localSyncState.busy) ? "开始使用并同步" : "开始使用");
    }
  }

  function openOnboardingGuide(fromSettings = false) {
    const dialog = $("onboarding-dialog");
    if (!dialog || dialog.open) return;
    renderOnboardingMode();
    renderOnboardingLiveStatus();
    const skipBtn = $("onboarding-skip-btn");
    if (skipBtn) skipBtn.classList.toggle("hidden", Boolean(fromSettings));
    dialog.classList.remove("is-closing");
    dialog.showModal();
    syncNativeBackState();
  }

  async function animateDialogDismiss(dialogEl, surfaceEl, backdropSelector, endFrame, duration = 180, useScaleOnly = false) {
    const backdropEl = backdropSelector && dialogEl.nextElementSibling?.matches(backdropSelector)
      ? dialogEl.nextElementSibling
      : null;
    if (backdropEl) {
      backdropEl.style.transition = "";
      backdropEl.style.opacity = "";
    }
    if (surfaceEl && !matchMedia("(prefers-reduced-motion: reduce)").matches && surfaceEl.animate) {
      const startFrame = useScaleOnly
        ? { opacity: 1, scale: "1" }
        : { opacity: 1, transform: "none" };
      const animation = surfaceEl.animate([startFrame, endFrame], { duration, easing: "ease-in", fill: "forwards" });
      await animation.finished.catch(() => {});
      animation.cancel();
    }
    dialogEl.close();
    if (surfaceEl) {
      surfaceEl.style.transition = "";
      surfaceEl.style.transform = "";
      surfaceEl.style.scale = "";
      surfaceEl.style.opacity = "";
    }
    if (backdropEl) {
      backdropEl.style.transition = "";
      backdropEl.style.opacity = "";
    }
  }

  async function closeOnboardingGuide(markSeen = true) {
    const dialog = $("onboarding-dialog");
    if (!dialog || !dialog.open || dialog.classList.contains("is-closing")) return;
    if (markSeen) {
      try {
        localStorage.setItem(ONBOARDING_KEY, "1");
      } catch (_) {}
    }
    dialog.classList.add("is-closing");
    const surface = dialog.querySelector(".onboarding-surface");
    await animateDialogDismiss(
      dialog,
      surface,
      ".onboarding-backdrop",
      { opacity: 0, transform: "translateY(10px) scale(.97)" },
      180,
      false
    );
    dialog.classList.remove("is-closing");
    syncNativeBackState();
  }

  function createPullToRefreshController() {
    const indicator = $("ptr-indicator");
    const ringFill = $("ptr-ring-fill");
    const label = $("ptr-label");
    const mainContent = document.querySelector(".main-content");
    if (!indicator || !ringFill || !label || !mainContent) return null;

    const DEADZONE = 16;
    const THRESHOLD = 165;
    const MAX_OFFSET = 96;
    const CIRCUMFERENCE = 2 * Math.PI * 8.5;

    let phase = "idle"; // idle | dragging | syncing | done
    let ready = false;
    let settleTimer = 0;
    let finishTimer = 0;
    let safetyTimer = 0;
    let progressTimer = 0;
    let syncStartedAt = 0;
    let progressFloor = 0;
    let currentProgress = 0;
    let progressStage = "";

    function cleanProgressStage(value) {
      return String(value || "")
        .replace(/\b\d{10,}\s*(?:[-–~至]\s*\d{10,})?\b/g, "")
        .replace(/\s+/g, " ")
        .trim()
        .slice(0, 72);
    }

    function formatProgressLabel(percent, stage) {
      const rounded = Math.round(percent);
      const content = cleanProgressStage(stage)
        .replace(/\s*\d+\s*%\s*$/, "")
        .trim();
      if (!content) return `${rounded}%`;
      return `${content} · ${rounded}%`;
    }

    function clearTimers() {
      clearTimeout(settleTimer);
      clearTimeout(finishTimer);
      clearTimeout(safetyTimer);
      clearInterval(progressTimer);
      progressTimer = 0;
    }

    function clearMainTransform() {
      mainContent.classList.remove("ptr-spring-back");
      mainContent.style.transform = "";
    }

    function setRingProgress(progress) {
      const clamped = Math.max(0, Math.min(1, progress));
      ringFill.style.strokeDasharray = CIRCUMFERENCE.toFixed(2);
      ringFill.style.strokeDashoffset = (CIRCUMFERENCE * (1 - clamped)).toFixed(2);
    }

    function resetIdle() {
      const preserveFinishedState = phase === "done" || phase === "error";
      clearTimers();
      phase = "idle";
      ready = false;
      if (preserveFinishedState) {
        indicator.classList.add("is-dismissing");
        mainContent.classList.add("ptr-spring-back");
        mainContent.style.transform = "translate3d(0, 0px, 0)";
        finishTimer = setTimeout(() => {
          indicator.classList.remove(
            "is-dragging",
            "is-visible",
            "is-ready",
            "is-syncing",
            "is-done",
            "is-error",
            "is-dismissing",
          );
          indicator.style.opacity = "";
          indicator.style.transform = "";
          setRingProgress(0);
          currentProgress = 0;
          progressFloor = 0;
          progressStage = "";
          label.textContent = "继续下拉增量刷新";
          clearMainTransform();
        }, 340);
        return;
      }
      indicator.classList.remove(
        "is-dragging",
        "is-visible",
        "is-ready",
        "is-syncing",
        "is-done",
        "is-error",
        "is-dismissing",
      );
      indicator.style.opacity = "";
      indicator.style.transform = "";
      setRingProgress(0);
      currentProgress = 0;
      progressFloor = 0;
      progressStage = "";
      label.textContent = "继续下拉增量刷新";
      mainContent.classList.add("ptr-spring-back");
      mainContent.style.transform = "translate3d(0, 0px, 0)";
      finishTimer = setTimeout(clearMainTransform, 340);
    }

    function applyProgress(value, stage) {
      if (phase !== "syncing") return;
      const percent = Math.max(0, Math.min(100, Number(value) || 0));
      currentProgress = percent;
      if (stage !== undefined) progressStage = cleanProgressStage(stage);
      setRingProgress(percent / 100);
      label.textContent = formatProgressLabel(percent, progressStage);
    }

    function stateProgressHint(st) {
      const detail = String(st?.detail || st?.message || "");
      if (/等待后台|准备/.test(detail)) return 15;
      if (/经典蓝牙已连接|认证|绑定/.test(detail)) return 38;
      if (/恢复密钥|校验密钥/.test(detail)) return 52;
      if (/下载|读取|同步/.test(detail)) return 62;
      if (/解析|导入|写入/.test(detail)) return 78;
      return 12;
    }

    return {
      isBusyUi() {
        return phase === "syncing" || phase === "done";
      },
      onMove(raw) {
        if (phase === "syncing" || phase === "done") return;
        clearTimers();
        phase = "dragging";
        const effective = Math.max(0, raw - DEADZONE);
        const progress = Math.max(0, Math.min(1, (raw - DEADZONE) / (THRESHOLD - DEADZONE)));
        const visualY = Math.min(MAX_OFFSET, (effective * 0.46) / (1 + effective * 0.0022));
        mainContent.classList.remove("ptr-spring-back");
        mainContent.style.transform = `translate3d(0, ${visualY.toFixed(1)}px, 0)`;

        const nextReady = raw >= THRESHOLD;
        if (nextReady !== ready) {
          ready = nextReady;
          indicator.classList.toggle("is-ready", ready);
          label.textContent = ready ? "松开立即增量同步" : "继续下拉增量刷新";
          if (ready) triggerNativeHaptic("tick");
        }
        indicator.classList.add("is-dragging", "is-visible");
        indicator.classList.remove("is-done", "is-error", "is-syncing", "is-dismissing");
        const opacity = Math.max(0, Math.min(1, effective / 44));
        const scale = 0.86 + 0.14 * progress;
        const shiftY = Math.max(-18, Math.min(18, (visualY - 46) * 0.35));
        indicator.style.opacity = opacity.toFixed(3);
        indicator.style.transform = `translate3d(-50%, ${shiftY.toFixed(1)}px, 0) scale(${scale.toFixed(3)})`;
        setRingProgress(progress);
      },
      onCancelDrag() {
        if (phase !== "dragging") return;
        resetIdle();
      },
      onEnd(committed) {
        if (phase !== "dragging") return;
        indicator.classList.remove("is-dragging");
        if (!committed || !ready) {
          resetIdle();
          return;
        }
        ready = false;
        phase = "syncing";
        triggerNativeHaptic("confirm");
        indicator.classList.remove("is-ready", "is-done", "is-error", "is-dismissing");
        indicator.classList.add("is-visible", "is-syncing");
        indicator.style.opacity = "";
        indicator.style.transform = "";
        syncStartedAt = performance.now();
        progressFloor = localSyncState.busy ? 12 : 8;
        currentProgress = 0;
        progressStage = "正在准备同步";
        applyProgress(progressFloor, progressStage);
        progressTimer = setInterval(() => {
          if (phase !== "syncing") return;
          const elapsedMs = Math.max(0, performance.now() - syncStartedAt);
          const smooth = Math.min(92, 10 + elapsedMs / 280);
          applyProgress(Math.min(92, Math.max(progressFloor, smooth)));
        }, 250);
        mainContent.classList.add("ptr-spring-back");
        mainContent.style.transform = isMobileViewport() ? "translate3d(0, 44px, 0)" : "translate3d(0, 32px, 0)";
        // A wearable transfer can exceed 45 seconds while still making progress.
        // Its native connection controller owns the timeout and reports the result.
        if (!localSyncState.independent) safetyTimer = setTimeout(resetIdle, 45000);
        if (!localSyncState.busy) {
          triggerLocalSync(false, "pull");
        }
      },
      onSyncProgress(st) {
        if (phase !== "syncing") return;
        progressFloor = Math.max(progressFloor, stateProgressHint(st));
        const elapsedMs = Math.max(0, performance.now() - syncStartedAt);
        const stage = st?.detail || st?.headline || st?.message || progressStage;
        applyProgress(Math.min(92, Math.max(
          progressFloor,
          10 + elapsedMs / 280,
        )), stage);
      },
      setProgress(value, stage) {
        if (phase !== "syncing") return;
        progressFloor = Math.max(progressFloor, Math.min(100, Number(value) || 0));
        applyProgress(progressFloor, stage === undefined ? progressStage : stage);
      },
      onSyncFinished(st) {
        if (phase !== "syncing") return;
        clearTimers();
        phase = "done";
        indicator.classList.remove("is-syncing", "is-ready");
        if (st.error) {
          indicator.classList.add("is-error");
          label.textContent = st.short_label || "同步失败";
          triggerNativeHaptic("reject");
        } else {
          indicator.classList.add("is-done");
          setRingProgress(1);
          currentProgress = 100;
          label.textContent = st.short_label || "100%";
        }
        settleTimer = setTimeout(resetIdle, st.error ? 1800 : 1500);
      },
      // Called when navigating into a detail view: drop the pull offset immediately (the sync itself keeps running).
      cancelForNavigation() {
        if (phase === "idle" && !mainContent.style.transform) return;
        clearTimers();
        phase = "idle";
        ready = false;
        indicator.classList.remove("is-dragging", "is-visible", "is-ready", "is-syncing", "is-done", "is-error");
        indicator.classList.remove("is-dismissing");
        indicator.style.opacity = "";
        indicator.style.transform = "";
        setRingProgress(0);
        currentProgress = 0;
        progressFloor = 0;
        progressStage = "";
        label.textContent = "继续下拉增量刷新";
        mainContent.classList.remove("ptr-spring-back");
        mainContent.style.transform = "";
      },
    };
  }

  const ptrController = createPullToRefreshController();
  window.__panelPtr = ptrController;

  let silentWatchSyncTimer = 0;
  let silentWatchSyncToken = 0;
  let silentWatchSyncActive = false;

  function deviceTerminology(value) {
    return String(value ?? "").replaceAll("手表", "穿戴设备");
  }

  function watchSyncPercent(state, startedAt, now) {
    if (state.phase === "success" || state.phase === "partial") return 100;
    if (Number.isFinite(Number(state.progress))) {
      return Math.max(0, Math.min(96, Math.round(Number(state.progress))));
    }
    if (state.phase === "permission") return 5;
    if (state.phase === "preparing") return 12;
    if (state.phase === "choose") return 18;
    const detail = String(state.detail || "");
    let floor = 24;
    if (/等待后台/.test(detail)) floor = 18;
    else if (/经典蓝牙已连接|认证/.test(detail)) floor = 38;
    else if (/绑定/.test(detail)) floor = 44;
    else if (/恢复密钥|校验密钥/.test(detail)) floor = 54;
    else if (/下载|读取|同步/.test(detail)) floor = 62;
    else if (/解析|导入|写入/.test(detail)) floor = 79;
    const elapsed = Math.max(0, now - startedAt);
    return Math.min(92, Math.max(floor, 18 + elapsed / 280));
  }

  function finishSilentWatchSync(result) {
    silentWatchSyncToken += 1;
    silentWatchSyncActive = false;
    clearTimeout(silentWatchSyncTimer);
    silentWatchSyncTimer = 0;
    ptrController?.onSyncFinished(result);
    renderTopSyncStatus();
    renderSummarySyncFailure();
  }

  function startSilentWatchSync() {
    if (silentWatchSyncActive) return;
    const native = window.__panelNative;
    if (typeof native?.beginWatchPullSync !== "function") {
      finishSilentWatchSync({ error: true, short_label: "同步失败" });
      return;
    }
    silentWatchSyncToken += 1;
    const token = silentWatchSyncToken;
    silentWatchSyncActive = true;
    clearTimeout(silentWatchSyncTimer);
    const startedAt = performance.now();
    const initialVersion = readWatchConnectSyncState().version;
    ptrController?.setProgress(8, "正在连接设备");
    try {
      native.beginWatchPullSync();
    } catch (_) {
      finishSilentWatchSync({ error: true, short_label: "未能启动同步" });
      return;
    }
    const poll = async () => {
      if (token !== silentWatchSyncToken) return;
      const state = readWatchConnectSyncState();
      if (state.version <= initialVersion) {
        if (performance.now() - startedAt >= 5000 &&
            !["permission", "preparing", "connecting"].includes(state.phase)) {
          finishSilentWatchSync({ error: true, short_label: "未能启动同步" });
          return;
        }
        silentWatchSyncTimer = setTimeout(poll, 140);
        return;
      }
      if (state.phase === "success" || state.phase === "partial") {
        const partial = state.phase === "partial";
        ptrController?.setProgress(95, "正在刷新页面数据");
        const result = await refreshDashboardAfterSync();
        if (token !== silentWatchSyncToken) return;
        try { native.recordWatchPullRefresh?.(result); } catch (_) {}
        finishSilentWatchSync(result === "failed"
          ? { error: true, short_label: partial ? "同步部分完成，页面刷新失败" : "已同步，页面刷新失败" }
          : { error: false, short_label: partial ? "部分完成" : "100%" });
        return;
      }
      if (state.phase === "error") {
        finishSilentWatchSync({ error: true, short_label: "同步失败" });
        renderSummarySyncFailure();
        return;
      }
      if (state.phase === "idle" || state.phase === "cancelled") {
        finishSilentWatchSync({ error: true, short_label: "同步已取消" });
        return;
      }
      if (state.phase === "choose") {
        window.__panelNative?.dismissWatchConnectSync?.();
        finishSilentWatchSync({ error: true, short_label: "请先绑定" });
        return;
      }
      ptrController?.setProgress(
        watchSyncPercent(state, startedAt, performance.now()),
        deviceTerminology(
          state.detail || state.headline || (
            state.phase === "preparing" ? "正在准备连接" : "正在连接并同步"
          ),
        ),
      );
      silentWatchSyncTimer = setTimeout(poll, 140);
    };
    silentWatchSyncTimer = setTimeout(poll, 100);
  }

  async function stopSyncsForModeSwitch() {
    silentWatchSyncToken += 1;
    silentWatchSyncActive = false;
    clearTimeout(silentWatchSyncTimer);
    silentWatchSyncTimer = 0;
    ptrController?.cancelForNavigation();
    try {
      window.__panelNative?.cancelWatchConnectSyncForModeSwitch?.();
    } catch (_) {}
    try {
      const raw = window.__panelNative?.cancelLocalSyncForModeSwitch?.();
      if (raw) window.__onLocalSyncStatus(JSON.parse(raw));
    } catch (_) {}
    for (let attempt = 0; attempt < 20; attempt += 1) {
      const state = readWatchConnectSyncState();
      if (!["permission", "preparing", "connecting"].includes(state.phase)) break;
      await new Promise((resolve) => setTimeout(resolve, 25));
    }
  }

  async function triggerLocalSync(forceKey = false, mode = "manual") {
    if (localSyncState.independent) {
      if (mode === "pull") {
        startSilentWatchSync();
        return;
      }
      ptrController?.onSyncFinished({ error: false, short_label: "连接设备并同步" });
      if (typeof window.__panelNative?.beginWatchConnectSync === "function") {
        openWatchConnectSync();
      } else {
        showToast("当前版本无法发起设备连接");
      }
      return;
    }
    try {
      const qs = `?mode=${encodeURIComponent(mode)}${forceKey ? "&force_key=1" : ""}`;
      const data = await apiJson(`/api/v1/local/sync${qs}`, { method: "POST" });
      window.__onLocalSyncStatus(data);
    } catch (err) {
      ptrController?.onSyncFinished({ error: true, short_label: "同步失败" });
      localSyncState = {
        ...localSyncState,
        busy: false,
        error: true,
        short_label: "同步失败",
        message: err?.message || "无法发起同步",
      };
      saveLegacySummarySyncFailure(localSyncState.message);
      renderLocalSyncUI();
    }
  }

  async function setAutoSyncOnOpen(enabled) {
    try {
      const data = await apiJson(`/api/v1/local/auto-sync?enabled=${enabled ? "1" : "0"}`, { method: "POST" });
      window.__onLocalSyncStatus(data);
    } catch (err) {
      showToast(err?.message || "设置失败");
    }
  }

  function openHuaweiHealthApp() {
    fetch("/api/v1/local/open-huawei-health", { method: "POST" }).catch(() => {});
  }

  let watchConnectSyncState = {
    phase: "idle",
    headline: "",
    detail: "",
    progress: 0,
    devices: [],
    canRebind: false,
    version: -1,
  };
  let watchConnectSyncTimer = 0;
  let watchConnectSyncVersion = -1;
  let watchConnectSyncReload = false;

  function normalizeWatchConnectSyncState(parsed) {
    const phases = new Set([
      "idle",
      "permission",
      "choose",
      "preparing",
      "connecting",
      "success",
      "partial",
      "error",
      "cancelled",
    ]);
    if (!parsed || typeof parsed !== "object") {
      return {
        phase: "idle",
        headline: "",
        detail: "",
        progress: 0,
        devices: [],
        canRebind: false,
        version: -1,
      };
    }
    return {
      phase: phases.has(parsed.phase) ? parsed.phase : "idle",
      headline: deviceTerminology(parsed.headline),
      detail: deviceTerminology(parsed.detail),
      progress: Number.isFinite(Number(parsed.progress))
        ? Math.max(0, Math.min(100, Math.round(Number(parsed.progress))))
        : 0,
      devices: Array.isArray(parsed.devices)
        ? parsed.devices
          .filter((item) =>
            item
            && typeof item.address === "string"
            && typeof item.name === "string")
          .map((item) => ({ address: item.address, name: item.name }))
        : [],
      canRebind: Boolean(parsed.can_rebind),
      version: Number.isFinite(Number(parsed.version)) ? Number(parsed.version) : 0,
    };
  }

  function readWatchConnectSyncState() {
    try {
      if (typeof window.__panelNative?.watchConnectSyncState === "function") {
        return normalizeWatchConnectSyncState(
          JSON.parse(window.__panelNative.watchConnectSyncState()),
        );
      }
    } catch (_) {}
    return {
      phase: "idle",
      headline: "",
      detail: "",
      progress: 0,
      devices: [],
      canRebind: false,
      version: -1,
    };
  }

  function stopWatchConnectSyncPolling() {
    if (watchConnectSyncTimer) {
      clearTimeout(watchConnectSyncTimer);
      watchConnectSyncTimer = 0;
    }
  }

  function watchConnectSyncFallback(phase) {
    if (phase === "permission") {
      return {
        headline: "需要附近设备权限",
        detail: "请在系统授权提示中允许访问附近设备。",
      };
    }
    if (phase === "choose") {
      return {
        headline: "选择要连接的设备",
        detail: "选择后会立即连接并自动同步健康数据。",
      };
    }
    if (phase === "success") {
      return { headline: "连接和同步完成", detail: "健康数据已保存到本应用。" };
    }
    if (phase === "partial") {
      return { headline: "健康同步部分完成", detail: "已读取的数据已保存，其余项目稍后重试。" };
    }
    if (phase === "error") {
      return {
        headline: "未能完成连接和同步",
        detail: "请检查设备状态后重试；认证被拒绝时可以重新绑定。",
      };
    }
    return {
      headline: phase === "preparing" ? "正在准备连接…" : "正在连接并同步",
      detail: "正在与穿戴设备建立连接…",
    };
  }

  function renderWatchConnectSyncState() {
    const dialog = $("watch-connect-sync-dialog");
    const status = $("watch-connect-sync-status");
    if (!dialog || !status) return;
    const state = watchConnectSyncState;
    const phase = state.phase;
    const busy = ["permission", "preparing", "connecting"].includes(phase);
    const fallback = watchConnectSyncFallback(phase);
    status.dataset.phase = phase;
    $("watch-connect-sync-headline").textContent = state.headline || fallback.headline;
    $("watch-connect-sync-detail").textContent = state.detail || fallback.detail;
    const progress = Math.max(0, Math.min(100, Math.round(Number(state.progress) || 0)));
    $("watch-connect-sync-percent").textContent = `${progress}%`;
    $("watch-connect-sync-progress-bar").style.width = `${progress}%`;
    $("watch-connect-sync-progress")?.setAttribute("aria-valuenow", String(progress));

    const devices = $("watch-connect-sync-devices");
    if (devices) {
      devices.replaceChildren();
      const showDevices = phase === "choose" && state.devices.length > 0;
      devices.classList.toggle("hidden", !showDevices);
      if (showDevices) {
        for (const device of state.devices) {
          const button = document.createElement("button");
          button.type = "button";
          button.className = "glass-select-option";
          button.setAttribute("role", "option");
          button.setAttribute("aria-label", `${device.name}，连接并同步`);
          const text = document.createElement("span");
          const name = document.createElement("span");
          name.className = "glass-select-opt-main";
          name.textContent = device.name;
          const meta = document.createElement("span");
          meta.className = "glass-select-opt-meta";
          meta.textContent = "系统已配对 · 点击后自动连接并同步";
          text.append(name, meta);
          const chevron = document.createElement("span");
          chevron.className = "watch-sync-device-chevron";
          chevron.setAttribute("aria-hidden", "true");
          chevron.textContent = "›";
          button.append(text, chevron);
          button.addEventListener("click", () => {
            watchConnectSyncState = {
              phase: "preparing",
              headline: "正在准备连接…",
              detail: `正在连接 ${device.name}`,
              progress: 16,
              devices: [],
              canRebind: false,
              version: watchConnectSyncState.version,
            };
            watchConnectSyncVersion = -1;
            renderWatchConnectSyncState();
            window.__panelNative?.selectWatchConnectSync?.(device.address);
            scheduleWatchConnectSyncPolling();
          });
          devices.append(button);
        }
      }
    }

    const closeLabel = $("watch-connect-sync-close");
    if (closeLabel) closeLabel.textContent = busy || phase === "choose" ? "取消" : "完成";
    const actions = $("watch-connect-sync-actions");
    const retry = $("watch-connect-sync-retry");
    const rebind = $("watch-connect-sync-rebind");
    const showErrorActions = phase === "error";
    const showRetry = showErrorActions || phase === "partial";
    if (actions) actions.hidden = !showRetry;
    if (retry) retry.hidden = !showRetry;
    if (rebind) {
      rebind.hidden = !(showErrorActions && state.canRebind);
    }
    $("watch-connect-sync-rebind-note")?.classList.toggle(
      "hidden",
      !(showErrorActions && state.canRebind),
    );
    if (phase === "success" || phase === "partial") watchConnectSyncReload = true;
  }

  function scheduleWatchConnectSyncPolling() {
    stopWatchConnectSyncPolling();
    const tick = () => {
      watchConnectSyncTimer = 0;
      const dialog = $("watch-connect-sync-dialog");
      if (!dialog?.open) return;
      const next = readWatchConnectSyncState();
      if (
        next.version !== watchConnectSyncVersion
        || next.phase !== watchConnectSyncState.phase
        || next.progress !== watchConnectSyncState.progress
      ) {
        watchConnectSyncVersion = next.version;
        watchConnectSyncState = next;
        renderWatchConnectSyncState();
        if (["success", "partial", "error"].includes(next.phase)) {
          renderTopSyncStatus();
          renderSummarySyncFailure();
        }
      }
      if (!["success", "partial", "error", "cancelled"].includes(next.phase)) {
        watchConnectSyncTimer = setTimeout(tick, 180);
      }
    };
    watchConnectSyncTimer = setTimeout(tick, 100);
  }

  async function openWatchConnectSync() {
    const dialog = $("watch-connect-sync-dialog");
    if (!dialog || dialog.open) return;
    if (typeof window.__panelNative?.beginWatchConnectSync !== "function") {
      showToast("当前版本无法发起设备连接");
      return;
    }
    const settings = $("watch-feature-settings-dialog");
    if (settings?.open) await closeAnimatedDialog(settings);
    stopWatchConnectSyncPolling();
    watchConnectSyncVersion = -1;
    watchConnectSyncReload = false;
    watchConnectSyncState = {
      phase: "preparing",
      headline: "正在准备连接…",
      detail: "正在查找已配对的华为穿戴设备",
      progress: 0,
      devices: [],
      canRebind: false,
      version: -1,
    };
    renderWatchConnectSyncState();
    dialog.showModal();
    syncNativeBackState();
    window.__panelNative.beginWatchConnectSync();
    scheduleWatchConnectSyncPolling();
  }

  async function closeWatchConnectSync() {
    const dialog = $("watch-connect-sync-dialog");
    const shouldReload = watchConnectSyncReload;
    stopWatchConnectSyncPolling();
    window.__panelNative?.dismissWatchConnectSync?.();
    renderSummarySyncFailure();
    watchConnectSyncReload = false;
    if (dialog?.open) await closeAnimatedDialog(dialog);
    if (shouldReload) window.location.reload();
  }

  function retryWatchConnectSync() {
    stopWatchConnectSyncPolling();
    watchConnectSyncVersion = -1;
    watchConnectSyncReload = false;
    watchConnectSyncState = {
      phase: "preparing",
      headline: "正在准备连接…",
      detail: "正在重新查找已配对的华为穿戴设备",
      progress: 0,
      devices: [],
      canRebind: false,
      version: -1,
    };
    renderWatchConnectSyncState();
    window.__panelNative?.beginWatchConnectSync?.();
    scheduleWatchConnectSyncPolling();
  }

  function rebindWatchConnectSync() {
    if (typeof window.__panelNative?.rebindWatchConnectSync !== "function") {
      showToast("当前版本无法重新绑定设备");
      return;
    }
    stopWatchConnectSyncPolling();
    watchConnectSyncVersion = -1;
    watchConnectSyncReload = false;
    watchConnectSyncState = {
      phase: "preparing",
      headline: "正在准备重新绑定…",
      detail: "正在清除本应用保存的旧绑定，并准备在设备上确认新的配对请求",
      progress: 0,
      devices: [],
      canRebind: false,
      version: -1,
    };
    renderWatchConnectSyncState();
    window.__panelNative.rebindWatchConnectSync();
    scheduleWatchConnectSyncPolling();
  }

  function clearLocalDatabase() {
    fetch("/api/v1/local/clear", { method: "POST" }).catch(() => {});
  }

  function renderEmptySyncCard() {
    const card = $("hero-rings-card");
    if (!card) return;
    card.removeAttribute("role");
    card.removeAttribute("tabindex");
    if (localSyncState.independent) {
      card.innerHTML = `<p class="card-note">暂无本地记录，可导入数据库或设备心电文件。</p>
        <button type="button" class="ios-btn-secondary" id="empty-import-btn">导入本地记录</button>`;
      $("empty-import-btn").onclick = openLocalImport;
      return;
    }
    if (localSyncState.busy) {
      card.innerHTML = `<p class="card-note">${escapeHtml(localSyncState.message || "正在从华为运动健康同步数据…")}</p>`;
      return;
    }
    const statusText = localSyncState.message || "支持打开应用后通过 Root 自动从华为运动健康获取密钥并解密数据库，也可手动导入快照。";
    const openHwhHtml = localSyncState.needs_huawei_health && localSyncState.can_launch_huawei_health
      ? '<button type="button" class="ios-btn-secondary" id="empty-open-hwh-btn">打开华为运动健康</button>'
      : "";
    card.innerHTML = `
      <p class="card-note">${escapeHtml(statusText)}</p>
      <div class="local-sync-actions">
        <button type="button" class="liquid-pill mini-pill-btn" id="empty-auto-sync-btn">从华为运动健康同步</button>
        <button type="button" class="ios-btn-secondary" id="empty-import-btn">导入数据库或设备心电文件</button>
        ${openHwhHtml}
        <button type="button" class="ios-btn-secondary" id="empty-guide-btn">使用指南</button>
      </div>
    `;
    $("empty-auto-sync-btn").onclick = () => triggerLocalSync(false, "manual");
    $("empty-import-btn").onclick = openLocalImport;
    $("empty-guide-btn").onclick = () => openOnboardingGuide(true);
    const hwhBtn = $("empty-open-hwh-btn");
    if (hwhBtn) hwhBtn.onclick = openHuaweiHealthApp;
  }

  const WATCH_FEATURE_DEFAULTS = Object.freeze({
    background_sync: true,
    coloros_live: false,
    game_flashback: false,
    music_control: false,
    wifi_sync: false,
    weather_sync: false,
    device_space: false,
    notification_bridge: false,
    call_bridge: false,
    alarm_bridge: false,
    timer_bridge: false,
    calendar_bridge: false,
  });

  let watchFeaturePreferences = { ...WATCH_FEATURE_DEFAULTS };

  function readWatchBackgroundStatus() {
    try {
      if (typeof window.__panelNative?.watchBackgroundStatus === "function") {
        return JSON.parse(window.__panelNative.watchBackgroundStatus());
      }
    } catch (_) {}
    return null;
  }

  function conciseSyncFailureMessage(value) {
    const lines = String(value || "")
      .split(/\r?\n/)
      .map((line) => line.replace(/\s+/g, " ").trim())
      .filter(Boolean);
    if (!lines.length) return "";
    const markers = [
      "未完成",
      "失败",
      "超时",
      "中断",
      "无法",
      "不可用",
      "未确认",
      "未连接",
      "拒绝",
      "请保持手机亮屏",
    ];
    const selected = lines.find((line) => markers.some((marker) => line.includes(marker)))
      || lines[0];
    return selected.slice(0, 220);
  }

  function renderSummarySyncFailure() {
    const banner = $("summary-sync-failure");
    const reasonEl = $("summary-sync-failure-reason");
    if (!banner || !reasonEl) return;
    let reason = "";
    if (localSyncState.independent) {
      const background = readWatchBackgroundStatus();
      const lastSyncMs = Number(background?.last_sync_ms || 0);
      if (lastSyncMs > 0 && background?.last_success === false && background?.last_health_result !== "partial") {
        reason = conciseSyncFailureMessage(background.last_message);
        if (!reason) reason = "未能完成设备连接和健康数据同步。";
      }
    } else {
      reason = localSyncState.error
        ? conciseSyncFailureMessage(localSyncState.message)
        : readLegacySummarySyncFailure();
      if (localSyncState.error && !reason) reason = "未能完成健康数据同步。";
    }
    const visible = reason.length > 0;
    banner.hidden = !visible;
    reasonEl.textContent = visible ? reason : "";
  }

  const WATCH_COLOROS_FEATURE_CAPABILITIES = Object.freeze({
    coloros_live: "live_window",
    game_flashback: "live_window",
    device_space: "device_space",
    alarm_bridge: "clock",
    timer_bridge: "clock",
    calendar_bridge: "calendar",
    weather_sync: "weather",
  });

  let watchPlatformCapabilityState = {
    coloros: true,
    live_window: true,
    device_space: true,
    clock: true,
    calendar: true,
    weather: true,
    scope_reload: true,
  };

  function loadWatchPlatformCapabilities() {
    try {
      if (typeof window.__panelNative?.watchPlatformCapabilities === "function") {
        const parsed = JSON.parse(window.__panelNative.watchPlatformCapabilities());
        if (parsed && typeof parsed === "object") {
          watchPlatformCapabilityState = {
            coloros: parsed.coloros === true,
            live_window: parsed.live_window === true,
            device_space: parsed.device_space === true,
            clock: parsed.clock === true,
            calendar: parsed.calendar === true,
            weather: parsed.weather === true,
            scope_reload: parsed.scope_reload === true,
          };
        }
      }
    } catch (_) {}
  }

  function supportsWatchPlatformCapability(capability) {
    if (!capability) return true;
    return watchPlatformCapabilityState[capability] !== false;
  }

  function watchFeaturePlatformSupported(key) {
    const capability = WATCH_COLOROS_FEATURE_CAPABILITIES[key];
    return !capability || supportsWatchPlatformCapability(capability);
  }

  function watchPlatformUnavailableMessage(capability) {
    if (!watchPlatformCapabilityState.coloros) {
      return "当前系统不是 ColorOS，无法使用这项功能";
    }
    switch (capability) {
      case "live_window":
        return "当前系统未提供 ColorOS 智慧服务，实况窗和游戏闪回不可用";
      case "device_space":
        return "当前系统未提供 ColorOS 设备空间，无法使用该功能";
      case "clock":
        return "当前系统未提供 ColorOS 时钟，闹钟与计时器联动不可用";
      case "calendar":
        return "当前系统未提供 ColorOS 日历，日历提醒联动不可用";
      case "weather":
        return "当前系统未提供 ColorOS 天气服务";
      case "scope_reload":
        return "当前系统没有可重载的 ColorOS 作用域";
      default:
        return "当前系统不支持这项 ColorOS 功能";
    }
  }

  function renderWatchPlatformCapabilities() {
    document.querySelectorAll("[data-platform-capability]").forEach((row) => {
      const capability = row.dataset.platformCapability;
      const supported = supportsWatchPlatformCapability(capability);
      row.classList.toggle("platform-unavailable", !supported);
      const title = row.querySelector(".row-title");
      if (title) {
        let badge = title.querySelector('.platform-capability-note[data-source="platform"]');
        if (!badge) {
          badge = document.createElement("span");
          badge.className = "platform-capability-note";
          badge.dataset.source = "platform";
          title.appendChild(badge);
        }
        badge.textContent = "仅 ColorOS 可用";
        badge.classList.toggle("hidden", supported);
      }
      row.querySelectorAll("button:not(.watch-feature-help-btn), input, select, textarea").forEach((control) => {
        if (!supported) {
          control.dataset.platformBlocked = "true";
          control.setAttribute("aria-disabled", "true");
        } else if (control.dataset.platformBlocked === "true") {
          delete control.dataset.platformBlocked;
          control.removeAttribute("aria-disabled");
        }
      });
    });
  }

  const WATCH_DEVICE_CAPABILITY_FIELDS = Object.freeze({
    live_window: "declares_live_window",
    wifi_sync: "declares_new_wifi",
    sleep_link: "declares_sleep_status",
  });

  function supportsWatchDeviceCapability(capability, background = null) {
    if (!capability) return true;
    if (capability === "weather") {
      return window.__panelNative?.watchWeatherStatus?.() !== "unsupported";
    }
    const profile = (background || readWatchBackgroundStatus())?.compatibility;
    if (!profile || typeof profile !== "object") return true;
    const field = WATCH_DEVICE_CAPABILITY_FIELDS[capability];
    return !field || profile[field] !== false;
  }

  function watchDeviceUnavailableMessage(capability) {
    switch (capability) {
      case "live_window":
        return "当前穿戴设备未声明实况窗能力，因此实况窗与游戏闪回不可用";
      case "wifi_sync":
        return "当前穿戴设备未声明新版 Wi-Fi 同步能力，因此该功能不可用";
      case "sleep_link":
        return "当前穿戴设备未声明实时睡眠状态能力，因此入睡联动不可用";
      case "weather":
        return "当前穿戴设备未声明天气服务，因此天气同步不可用";
      default:
        return "当前穿戴设备不支持这项功能";
    }
  }

  function renderWatchDeviceCapabilities(background = readWatchBackgroundStatus()) {
    document.querySelectorAll("[data-device-capability]").forEach((row) => {
      const capability = row.dataset.deviceCapability;
      const supported = supportsWatchDeviceCapability(capability, background);
      row.classList.toggle("device-unavailable", !supported);
      const title = row.querySelector(".row-title");
      if (title) {
        let badge = title.querySelector('.platform-capability-note[data-source="device"]');
        if (!badge) {
          badge = document.createElement("span");
          badge.className = "platform-capability-note";
          badge.dataset.source = "device";
          title.appendChild(badge);
        }
        badge.textContent = "穿戴设备不支持";
        badge.classList.toggle("hidden", supported);
      }
      row.querySelectorAll("button:not(.watch-feature-help-btn), input, select, textarea").forEach((control) => {
        if (!supported) {
          control.dataset.deviceBlocked = "true";
          control.setAttribute("aria-disabled", "true");
        } else if (control.dataset.deviceBlocked === "true") {
          delete control.dataset.deviceBlocked;
          control.removeAttribute("aria-disabled");
        }
      });
      row.querySelector(".watch-feature-help-btn")?.setAttribute(
        "aria-label",
        supported
          ? `查看${title?.childNodes[0]?.textContent?.trim() || "功能"}说明`
          : `查看${title?.childNodes[0]?.textContent?.trim() || "功能"}不可用原因`,
      );
    });
  }

  window.__refreshWatchPlatformCapabilities = () => {
    loadWatchPlatformCapabilities();
    renderWatchPlatformCapabilities();
  };

  function watchCompatibilityFeatureLabels(profile) {
    const features = [];
    if (profile.health_summary) features.push("健康数据");
    if (profile.declares_live_window) features.push("实况窗");
    if (profile.declares_silent_push) features.push("静默通知");
    if (profile.declares_ecg) features.push("心电图");
    if (profile.declares_daytime_hrv) features.push("日间 HRV");
    if (profile.declares_wrist_temperature) features.push("腕温");
    return features;
  }

  function watchCompatibilityFeatureSummary() {
    return "穿戴设备能力支持";
  }

  function renderWatchCompatibilityDetails(background = readWatchBackgroundStatus()) {
    const container = $("watch-compatibility-details");
    if (!container) return;
    const profile = background?.compatibility;
    if (!profile || typeof profile !== "object") {
      container.innerHTML = `<div class="row-sub">尚未取得兼容报告。请先连接并同步设备。</div>`;
      return;
    }
    const authentication = profile.authentication_protocol_label ||
      (profile.authentication_protocol === "hichain_lite" ? "HiChain Lite" : "HiChain");
    const encryption = Number(profile.encryption_method) === 1 ? "AES-GCM" : "AES-CBC";
    const features = watchCompatibilityFeatureLabels(profile);
    const rows = [
      [
        "穿戴设备能力支持",
        features.length ? features.join("、") : "未识别到额外能力",
      ],
      ["当前设备", background?.name || "华为穿戴设备"],
      ["认证通道", authentication],
      [
        "连接协议",
        `协议 v${Number(profile.protocol_version) || 0} · 设备类型 ${Number(profile.device_type) || 0}`,
      ],
      [
        "会话加密",
        `认证版本 ${Number(profile.authentication_version) || 0} · ${encryption} · 分片 ${Number(profile.fragment_size) || 0}`,
      ],
      ["扩展能力", profile.capabilities_summary || "设备未返回扩展能力表"],
      ["健康服务", profile.health_summary || "设备未返回健康服务能力表"],
    ];
    container.innerHTML = rows.map(([label, value]) => `
      <div class="ai-settings-row">
        <div>
          <div class="row-title">${escapeHtml(String(label))}</div>
          <div class="row-sub">${escapeHtml(String(value))}</div>
        </div>
      </div>
    `).join("");
  }

  async function openWatchCompatibilityDetails() {
    const settings = $("watch-feature-settings-dialog");
    const dialog = $("watch-compatibility-dialog");
    if (!dialog || dialog.open) return;
    if (settings?.open) await closeAnimatedDialog(settings);
    renderWatchCompatibilityDetails();
    dialog.showModal();
    syncNativeBackState();
  }

  async function closeWatchCompatibilityDetails(returnToSettings = true) {
    const dialog = $("watch-compatibility-dialog");
    if (dialog?.open) await closeAnimatedDialog(dialog);
    if (returnToSettings) openWatchFeatureSettings();
  }

  function loadWatchFeaturePreferences() {
    loadWatchPlatformCapabilities();
    let stored = null;
    try {
      if (typeof window.__panelNative?.watchFeatureSettings === "function") {
        stored = JSON.parse(window.__panelNative.watchFeatureSettings());
      } else {
        const raw = localStorage.getItem("watch_feature_preferences");
        if (raw) stored = JSON.parse(raw);
      }
    } catch (_) {
      stored = null;
    }
    watchFeaturePreferences = {
      ...WATCH_FEATURE_DEFAULTS,
      ...(stored && typeof stored === "object" ? stored : {}),
    };
    renderWatchFeaturePreferences();
  }

  function persistWatchFeaturePreference(key, enabled) {
    if (!(key in WATCH_FEATURE_DEFAULTS)) return false;
    watchFeaturePreferences = { ...watchFeaturePreferences, [key]: enabled };
    try {
      if (typeof window.__panelNative?.setWatchFeatureSetting === "function") {
        if (window.__panelNative.setWatchFeatureSetting(key, enabled)) return true;
      }
      localStorage.setItem("watch_feature_preferences", JSON.stringify(watchFeaturePreferences));
      return true;
    } catch (_) {
      return false;
    }
  }

  let huaweiHealthControlState = {
    phase: "idle",
    busy: false,
    installed: true,
    enabled: false,
    action: "",
    message: "",
    version: 0,
  };
  let huaweiHealthControlTimer = 0;

  function readHuaweiHealthControl() {
    try {
      if (typeof window.__panelNative?.huaweiHealthControlState === "function") {
        const parsed = JSON.parse(window.__panelNative.huaweiHealthControlState());
        if (parsed && typeof parsed === "object") {
          return {
            phase: ["idle", "working", "success", "error"].includes(parsed.phase)
              ? parsed.phase
              : "idle",
            busy: Boolean(parsed.busy),
            installed: Boolean(parsed.installed),
            enabled: Boolean(parsed.enabled),
            action: String(parsed.action || ""),
            message: String(parsed.message || ""),
            version: Number(parsed.version) || 0,
          };
        }
      }
    } catch (_) {}
    return {
      ...huaweiHealthControlState,
      phase: "idle",
      busy: false,
      installed: true,
      enabled: false,
      action: "",
      message: "无法读取华为运动健康状态",
    };
  }

  function renderHuaweiHealthControl() {
    const status = $("huawei-health-control-status");
    const button = $("huawei-health-control-toggle");
    if (!status || !button) return;
    const state = huaweiHealthControlState;
    if (!state.installed) {
      status.textContent = "当前手机用户下未安装";
      button.textContent = "不可用";
      button.disabled = true;
      button.setAttribute("aria-label", "华为运动健康未安装");
      return;
    }
    if (state.busy) {
      status.textContent = state.message || "正在切换应用状态…";
      button.textContent = state.action === "enable" ? "恢复中…" : "停用中…";
      button.disabled = true;
      button.setAttribute("aria-label", status.textContent);
      return;
    }
    status.textContent = state.message || (
      state.enabled
        ? "当前已启用，可停用以释放蓝牙连接"
        : "当前已停用，可恢复后扫码或使用原应用"
    );
    button.textContent = state.enabled ? "停用" : "恢复";
    button.disabled = false;
    button.setAttribute(
      "aria-label",
      state.enabled ? "一键停用华为运动健康" : "一键恢复华为运动健康",
    );
  }

  function refreshHuaweiHealthControl(reportResult = false) {
    clearTimeout(huaweiHealthControlTimer);
    huaweiHealthControlState = readHuaweiHealthControl();
    renderHuaweiHealthControl();
    if (huaweiHealthControlState.busy) {
      huaweiHealthControlTimer = setTimeout(
        () => refreshHuaweiHealthControl(true),
        300,
      );
      return;
    }
    if (reportResult && ["success", "error"].includes(huaweiHealthControlState.phase)) {
      showToast(huaweiHealthControlState.message);
    }
  }

  function toggleHuaweiHealthControl() {
    if (huaweiHealthControlState.busy) return;
    if (typeof window.__panelNative?.setHuaweiHealthEnabled !== "function") {
      showToast("当前版本无法切换华为运动健康状态");
      return;
    }
    const enable = !huaweiHealthControlState.enabled;
    const accepted = window.__panelNative.setHuaweiHealthEnabled(enable) === true;
    if (!accepted) {
      showToast("无法切换华为运动健康状态，请稍后重试");
      refreshHuaweiHealthControl(false);
      return;
    }
    huaweiHealthControlState = {
      ...huaweiHealthControlState,
      phase: "working",
      busy: true,
      action: enable ? "enable" : "disable",
      message: enable ? "正在恢复华为运动健康…" : "正在停用华为运动健康…",
    };
    renderHuaweiHealthControl();
    refreshHuaweiHealthControl(true);
  }

  let watchKeepAliveState = {
    phase: "ready",
    message: "加入系统电池优化白名单，减少后台同步被系统中断",
    action_label: "申请保活",
    actionable: true,
    battery_optimization_exempt: false,
  };

  function readWatchKeepAliveState() {
    try {
      if (typeof window.__panelNative?.watchKeepAliveState === "function") {
        const parsed = JSON.parse(window.__panelNative.watchKeepAliveState());
        if (parsed && typeof parsed === "object") {
          return {
            phase: String(parsed.phase || "ready"),
            message: String(parsed.message || ""),
            action_label: String(parsed.action_label || "申请保活"),
            actionable: parsed.actionable === true,
            battery_optimization_exempt: parsed.battery_optimization_exempt === true,
          };
        }
      }
    } catch (_) {}
    return { ...watchKeepAliveState };
  }

  function renderWatchKeepAlive() {
    const status = $("watch-keep-alive-status");
    const button = $("watch-keep-alive-request");
    if (!status || !button) return;
    status.textContent = watchKeepAliveState.message;
    button.textContent = watchKeepAliveState.action_label;
    button.disabled = !watchKeepAliveState.actionable;
    $("watch-keepalive-battery-checked")?.classList.toggle(
      "hidden",
      !watchKeepAliveState.battery_optimization_exempt,
    );
  }

  function refreshWatchKeepAlive() {
    watchKeepAliveState = readWatchKeepAliveState();
    renderWatchKeepAlive();
  }

  function openWatchKeepAliveConfirm() {
    if (!watchKeepAliveState.actionable) return;
    if (typeof window.__panelNative?.requestWatchKeepAlive !== "function") {
      showToast("当前版本无法申请同步保活");
      return;
    }
    const dialog = $("watch-keepalive-confirm-dialog");
    if (!dialog || dialog.open) return;
    refreshWatchKeepAlive();
    dialog.showModal();
    syncNativeBackState();
  }

  async function closeWatchKeepAliveConfirm() {
    const dialog = $("watch-keepalive-confirm-dialog");
    if (dialog?.open) await closeAnimatedDialog(dialog);
    syncNativeBackState();
  }

  function requestWatchKeepAliveBattery() {
    if (typeof window.__panelNative?.requestWatchKeepAlive !== "function") {
      showToast("当前版本无法申请同步保活");
      return;
    }
    if (window.__panelNative.requestWatchKeepAlive() !== true) {
      showToast("无法启动同步保活，请稍后重试");
      refreshWatchKeepAlive();
      return;
    }
    watchKeepAliveState = {
      ...watchKeepAliveState,
      phase: "requesting",
      message: "正在打开系统授权…",
      action_label: "等待确认",
      actionable: false,
    };
    renderWatchKeepAlive();
    setTimeout(refreshWatchKeepAlive, 500);
  }

  function openWatchKeepAliveApplicationSettings() {
    if (typeof window.__panelNative?.openWatchKeepAliveApplicationSettings !== "function") {
      showToast("当前版本无法打开应用设置");
      return;
    }
    window.__panelNative.openWatchKeepAliveApplicationSettings();
  }

  window.__refreshWatchKeepAlive = refreshWatchKeepAlive;

  let watchDiagnosticSummary = {
    count: 0,
    size_bytes: 0,
    max_bytes: 2 * 1024 * 1024,
    retention_days: 7,
  };

  function readWatchDiagnosticSummary() {
    try {
      if (typeof window.__panelNative?.watchDiagnosticSummary === "function") {
        const parsed = JSON.parse(window.__panelNative.watchDiagnosticSummary());
        if (parsed && typeof parsed === "object") {
          return {
            count: Math.max(0, Number(parsed.count) || 0),
            size_bytes: Math.max(0, Number(parsed.size_bytes) || 0),
            max_bytes: Math.max(1, Number(parsed.max_bytes) || 2 * 1024 * 1024),
            retention_days: Math.max(1, Number(parsed.retention_days) || 7),
          };
        }
      }
    } catch (_) {}
    return { ...watchDiagnosticSummary };
  }

  function watchDiagnosticSizeLabel(bytes) {
    if (bytes >= 1024 * 1024) return `${(bytes / (1024 * 1024)).toFixed(2)} MB`;
    if (bytes <= 0) return "0 KB";
    return `${Math.max(0.1, bytes / 1024).toFixed(1)} KB`;
  }

  function renderWatchDiagnosticSummary() {
    const status = $("watch-diagnostic-status");
    const button = $("watch-diagnostic-export");
    if (!status || !button) return;
    const summary = watchDiagnosticSummary;
    const retention = `${summary.retention_days} 天`;
    const maxSize = `${Math.round(summary.max_bytes / (1024 * 1024))} MB`;
    status.textContent = summary.count > 0
      ? `已脱敏 · 最近 ${summary.count} 条，约 ${watchDiagnosticSizeLabel(summary.size_bytes)}；保留 ${retention}，最多 ${maxSize}`
      : `已脱敏 · 暂无记录；保留 ${retention}，最多 ${maxSize}`;
    button.disabled = false;
  }

  function refreshWatchDiagnosticSummary() {
    watchDiagnosticSummary = readWatchDiagnosticSummary();
    renderWatchDiagnosticSummary();
  }

  function exportWatchDiagnostics() {
    if (typeof window.__panelNative?.exportWatchDiagnostics !== "function") {
      showToast("当前版本无法导出诊断日志");
      return;
    }
    window.__panelNative.exportWatchDiagnostics();
  }

  let lsposedScopeReloadState = {
    busy: false,
    phase: "idle",
    message: "",
    version: 0,
  };
  let lsposedScopeReloadTimer = 0;

  function readLsposedScopeReloadState() {
    try {
      const parsed = JSON.parse(window.__panelNative?.lsposedScopeReloadState?.() || "{}");
      return {
        busy: Boolean(parsed.busy),
        phase: ["idle", "working", "success", "error"].includes(parsed.phase)
          ? parsed.phase
          : "idle",
        message: String(parsed.message || ""),
        version: Number(parsed.version) || 0,
      };
    } catch (_) {
      return { ...lsposedScopeReloadState, busy: false };
    }
  }

  function renderLsposedScopeReload() {
    const status = $("lsposed-scope-reload-status");
    const button = $("lsposed-scope-reload");
    if (!status || !button) return;
    status.textContent = lsposedScopeReloadState.message ||
      "";
    button.disabled = Boolean(lsposedScopeReloadState.busy);
    button.textContent = lsposedScopeReloadState.busy ? "重载中…" : "重载配置";
  }

  function refreshLsposedScopeReload(reportResult = false) {
    clearTimeout(lsposedScopeReloadTimer);
    lsposedScopeReloadState = readLsposedScopeReloadState();
    renderLsposedScopeReload();
    if (lsposedScopeReloadState.busy) {
      lsposedScopeReloadTimer = setTimeout(
        () => refreshLsposedScopeReload(true),
        250,
      );
      return;
    }
    if (reportResult && ["success", "error"].includes(lsposedScopeReloadState.phase)) {
      showToast(lsposedScopeReloadState.message);
    }
  }

  function reloadLsposedScopes() {
    if (lsposedScopeReloadState.busy) return;
    if (typeof window.__panelNative?.reloadLsposedScopes !== "function") {
      showToast("当前版本无法重载 LSPosed 作用域");
      return;
    }
    if (window.__panelNative.reloadLsposedScopes() !== true) {
      refreshLsposedScopeReload(false);
      return;
    }
    lsposedScopeReloadState = {
      ...lsposedScopeReloadState,
      busy: true,
      phase: "working",
      message: "正在查找运行中的作用域进程…",
    };
    renderLsposedScopeReload();
    refreshLsposedScopeReload(true);
  }

  function refreshWatchDeviceSpaceImage() {
    if (!$("watch-feature-settings-dialog")?.open) return;
    const preview = $("watch-device-image-preview");
    const state = $("watch-device-image-state");
    const reset = $("watch-device-image-reset");
    let custom = false;
    let catalog = false;
    let source = "";
    try {
      custom = window.__panelNative?.watchDeviceSpaceImageIsCustom?.() === true;
      catalog = !custom &&
        window.__panelNative?.watchDeviceSpaceImageIsCatalog?.() === true;
      source = window.__panelNative?.watchDeviceSpaceImagePreview?.() || "";
    } catch (_) {}
    if (preview) {
      preview.src = source || "/watch_device_icon.webp";
      preview.hidden = false;
    }
    if (state) {
      state.textContent = custom
        ? "正在使用这台穿戴设备的自定义图片；切换设备后会显示各自保存的图片"
        : catalog
          ? "正在使用该型号的缓存产品图；停用或卸载华为运动健康后仍可显示"
          : "暂未匹配到该型号的产品图，当前显示通用示意图";
    }
    if (reset) {
      const platformSupported = supportsWatchPlatformCapability("device_space");
      reset.disabled = !custom || !platformSupported;
      reset.setAttribute(
        "aria-disabled",
        String(!custom || !platformSupported),
      );
    }
  }

  window.__refreshWatchDeviceSpaceImage = refreshWatchDeviceSpaceImage;

  function pickWatchDeviceSpaceImage() {
    if (typeof window.__panelNative?.pickWatchDeviceImage !== "function") {
      showToast("当前版本无法选择设备空间图片");
      return;
    }
    window.__panelNative.pickWatchDeviceImage();
  }

  function resetWatchDeviceSpaceImage() {
    if (typeof window.__panelNative?.resetWatchDeviceImage !== "function") {
      showToast("当前版本无法恢复默认图片");
      return;
    }
    if (window.__panelNative.resetWatchDeviceImage() !== true) {
      showToast("恢复默认图片失败，请稍后重试");
      return;
    }
    refreshWatchDeviceSpaceImage();
    showToast("已恢复此设备的默认图片");
  }

  function renderWatchFeaturePreferences() {
    renderWatchPlatformCapabilities();
    renderWatchDeviceCapabilities();
    const weather = $("watch-weather-status");
    if (weather && supportsWatchPlatformCapability("weather")) {
      const result = window.__panelNative?.watchWeatherStatus?.();
      weather.textContent = !watchFeaturePreferences.weather_sync
        ? "已关闭"
        : ({
          provider_unavailable: "无法读取系统天气，请检查 Root 授权和天气城市设置",
          refresh_needed: "请先打开手机天气刷新，再回到首页下拉同步",
          unsupported: "当前穿戴设备不支持天气同步",
          current_sent: "已发送当前天气",
          forecast_sent: "已发送当前天气和预报",
          start_rejected: "穿戴设备未接受天气同步",
          unconfirmed: "穿戴设备尚未确认天气服务，下次同步时会再试",
        })[result] || "等待下次健康同步";
    }
    $("watch-call-permissions-btn")?.addEventListener("click", () => {
    window.__panelNative?.requestWatchCallPermissions?.();
  });
  window.__onWatchCallPermissionResult = () => {
    renderWatchFeaturePreferences();
  };
  document.querySelectorAll("[data-watch-feature]").forEach((button) => {
      const enabled = Boolean(watchFeaturePreferences[button.dataset.watchFeature]);
      button.setAttribute("aria-checked", String(enabled));
    });
    const notificationMirrorEnabled = Boolean(watchFeaturePreferences.notification_bridge);
    for (const id of ["watch-notification-reminder-mode-open", "watch-notification-apps-open"]) {
      const button = $(id);
      if (!button) continue;
      button.disabled = !notificationMirrorEnabled;
      button.closest(".ai-settings-row")?.classList.toggle("notification-mirror-disabled", !notificationMirrorEnabled);
    }
    const status = $("watch-feature-sync-status");
    if (!status) return;
    const background = readWatchBackgroundStatus();
    const summary = $("watch-feature-summary");
    if (summary) {
      summary.textContent = background?.name
        ? `${background.name} · 设备同步与手机联动`
        : "设备同步、通知、提醒与 ColorOS 联动";
    }
    const compatibility = $("watch-device-compatibility");
    const compatibilityButton = $("watch-compatibility-open");
    const profile = background?.compatibility;
    const hasProfile = Boolean(profile && typeof profile === "object");
    if (compatibility) {
      compatibility.textContent = hasProfile
        ? watchCompatibilityFeatureSummary()
        : "穿戴设备能力支持";
    }
    if (compatibilityButton) {
      compatibilityButton.classList.toggle("hidden", !hasProfile);
      compatibilityButton.disabled = !hasProfile;
    }
    refreshHuaweiHealthControl(false);
    refreshWatchKeepAlive();
    refreshWatchDiagnosticSummary();
    refreshLsposedScopeReload(false);
    const notificationStatus = $("watch-notification-status");
    if (notificationStatus) {
      notificationStatus.textContent = watchFeaturePreferences.notification_bridge
        ? (background?.notification_access
          ? "已开启"
          : "已开启 · 缺少通知使用权")
        : "已关闭";
    }
    const callStatus = $("watch-call-bridge-status");
    const callPermBtn = $("watch-call-permissions-btn");
    if (callStatus) {
      const perms = background?.call_permissions || {};
      const missing = [];
      if (!perms.read_phone_state) missing.push("电话状态");
      if (!perms.read_call_log) missing.push("通话记录");
      if (!perms.read_contacts) missing.push("通讯录");
      if (!perms.answer_phone_calls) missing.push("挂断电话");
      if (!perms.notification_access) missing.push("通知使用权");
      if (!watchFeaturePreferences.call_bridge) {
        callStatus.textContent = "已关闭";
      } else if (missing.length === 0) {
        callStatus.textContent = "已开启，系统来电、微信通话和拒接均可使用";
      } else {
        callStatus.textContent = `已开启，尚缺权限：${missing.join("、")}`;
      }
      if (callPermBtn) {
        callPermBtn.classList.toggle("hidden", !(watchFeaturePreferences.call_bridge && missing.length > 0));
      }
    }
    renderWatchNotificationAppsSummary();
    renderWatchNotificationReminderModeSummary();
    renderWatchNotificationManagementSummary();
    renderWatchBatteryAlertsSummary();
    renderWatchGameFlashbackSummary();
    renderWatchWifiSummary();
    renderWatchSleepLinkSummary();
    refreshWatchDeviceSpaceImage();
    if (!localSyncState.independent) {
      status.textContent = "请先在「健康数据来源」中选择互联模式";
      status.hidden = false;
    } else if (localSyncState.busy) {
      status.textContent = localSyncState.short_label || "正在同步设备健康数据";
      status.hidden = false;
    } else if (background) {
      const backgroundStatus = background.enabled ? "后台同步中" : "后台同步暂停";
      const healthSyncResult = background.last_health_result === "partial"
        ? "部分完成" : (background.last_success ? "成功" : "失败");
      const healthSyncStatus = Number(background.last_sync_ms || 0) > 0
        ? ` · 上次健康同步${healthSyncResult}`
        : "";
      status.textContent = `${backgroundStatus}${healthSyncStatus}`;
      status.hidden = false;
    } else {
      status.textContent = "后台同步暂停";
      status.hidden = false;
    }
    renderTopWatchBattery(Boolean(localSyncState.independent), background);
    renderSummarySyncFailure();
  }

  const WATCH_FEATURE_HELP_COPY = Object.freeze({
    connect: {
      title: "连接并同步",
      paragraphs: [
        "重新绑定会清除 Health Panel 保存的旧绑定，并让穿戴设备确认新的请求，不会重置穿戴设备、账号或其他应用。",
        "只有提示当前绑定被拒绝时，才需要使用「重新绑定并同步」。",
      ],
    },
    history: {
      title: "补全历史数据",
      paragraphs: [
        "首次连接成功后会自动尝试一次：通过 Root 从华为运动健康读取并解密历史数据。需要临时启用华为运动健康时，完成后会恢复原来的停用状态。",
        "点击「从华为运动健康补全」可手动再次执行该流程。",
      ],
    },
    background_sync: {
      title: "后台自动同步",
      paragraphs: [
        "约每 10 分钟检查并同步新增的健康数据。关闭后，后台定时同步会停止。",
      ],
    },
    music_control: {
      title: "穿戴设备控制手机音乐",
      paragraphs: [
        "在穿戴设备音乐页控制手机播放、暂停、上一首、下一首和音量，并向穿戴设备同步歌名。",
        "首次使用需要授予通知使用权；开启后会保持蓝牙监听连接。",
      ],
    },
    notification_bridge: {
      title: "通知同步到穿戴设备",
      paragraphs: [
        "把手机允许来源应用的普通通知发送到穿戴设备，并在手机清除通知时同步撤回。",
        "可继续设置提醒模式、来源应用、静默规则和连发冷却。穿戴设备应用自行接收的提醒不受这里的提醒模式控制。",
      ],
    },
    call_bridge: {
      title: "来电提醒",
      paragraphs: [
        "将手机系统来电以及微信语音、视频来电同步到穿戴设备。",
        "支持在穿戴设备拒接；手机接听后，穿戴设备会停止来电提醒。",
      ],
    },
    reminder_mode: {
      title: "提醒模式",
      paragraphs: [
        "多设备提醒会把手机普通通知同时转发到穿戴设备。",
        "单设备提醒在手机亮屏且已解锁时不转发普通通知，熄屏或锁屏时仍会转发。它不会关闭穿戴设备应用自行接收的提醒。",
      ],
    },
    notification_apps: {
      title: "通知来源应用",
      paragraphs: [
        "选择哪些手机应用的普通通知可以同步到穿戴设备。“全选”会包含之后新增且可列出的应用，“清空”会停止全部来源。",
        "系统界面、电话、闹钟和 Health Panel 自身通知不会通过该列表同步。",
      ],
    },
    notification_management: {
      title: "静默与防轰炸",
      paragraphs: [
        "静默规则可让手机免打扰、静默通知、专注模式或游戏前台时的通知只送达而不振动。",
        "连发冷却会抑制同一应用短时间内的后续振动；断连暂存可在短时断连后集中补发，并只让最新一条未静默通知振动。",
      ],
    },
    huawei_health: {
      title: "华为运动健康",
      paragraphs: [
        "这里只切换当前用户的启用状态，不会卸载应用，也不会清除账号、配对或健康数据。",
        "停用后可释放蓝牙连接；需要扫码或使用原应用时，可随时恢复。",
      ],
    },
    keepalive: {
      title: "后台同步保活",
      paragraphs: [
        "申请后会显示一条无声常驻通知，直接展示穿戴设备名称和上次同步时间，不显示电量或健康数据；关闭后台同步后会自动移除。",
        "点击「申请保活」会列出忽略电池优化、允许完全后台运行和锁定最近任务三项设置。前两项分别进入对应系统页面，返回后不会自动继续跳转。",
      ],
    },
    lsposed: {
      title: "LSPosed 与系统联动",
      paragraphs: [
        "勾选或取消作用域后，可用「重载配置」让已运行的系统应用重新加载。",
        "实况窗、游戏闪回、闹钟、计时器、日历和设备空间依赖可选 LSPosed 作用域。请启用 Health Panel 并勾选对应应用；未授权的应用不会被修改。",
      ],
      platformUnsupported: "当前系统不是 ColorOS，或缺少对应组件与 LSPosed 作用域，因此这项系统联动已停用。",
    },
    device_space_image: {
      title: "设备空间图片",
      paragraphs: [
        "为 ColorOS 设备空间选择该设备展示的图片；匹配不到型号图片时会使用通用示意图。",
      ],
      platformUnsupported: "当前系统不是 ColorOS，或未提供设备空间，因此无法使用该图片设置。",
    },
    device_space: {
      title: "ColorOS 设备空间卡片",
      paragraphs: [
        "在 ColorOS 设备空间显示穿戴设备的图片、名称、连接状态和电量。",
      ],
      platformUnsupported: "当前系统不是 ColorOS，或未提供设备空间，因此这项卡片功能已停用。",
    },
    live_window: {
      title: "实况窗与流体云卡片",
      paragraphs: [
        "将穿戴设备的实况活动同步到 ColorOS 实况窗和流体云。",
      ],
      platformUnsupported: "当前系统不是 ColorOS，或未提供智慧服务，因此实况窗不可用。",
      deviceUnsupported: "当前穿戴设备未声明实况窗能力，因此这项功能已停用。",
    },
    game_flashback: {
      title: "游戏闪回提醒",
      paragraphs: [
        "读取 ColorOS 游戏倒计时，并在到达设定时间前通过穿戴设备提醒。",
      ],
      platformUnsupported: "当前系统不是 ColorOS，或未提供智慧服务，因此游戏闪回不可用。",
      deviceUnsupported: "当前穿戴设备未声明实况窗能力，无法接收游戏闪回提醒。",
    },
    wifi_sync: {
      title: "Wi-Fi 同步",
      paragraphs: [
        "把手机保存的 Wi-Fi 同步到支持该功能的穿戴设备，并可在设备上查看或补充网络。",
      ],
      deviceUnsupported: "当前穿戴设备未声明新版 Wi-Fi 同步能力，因此这项功能已停用。",
    },
    sleep_link: {
      title: "入睡联动",
      paragraphs: [
        "穿戴设备实时报告入睡或醒来后，可按设置开启手机免打扰、暂停媒体，或在醒来时通知睡眠时长。",
      ],
      deviceUnsupported: "当前穿戴设备未声明实时睡眠状态能力，因此无法启用入睡与醒来联动。",
    },
    weather: {
      title: "系统天气",
      paragraphs: [
        "通过 Root 读取手机当前天气和预报，随健康同步发送到穿戴设备。",
      ],
      platformUnsupported: "当前系统不是 ColorOS，或未提供天气服务，因此系统天气不可用。",
      deviceUnsupported: "当前穿戴设备未声明天气服务，因此天气同步已停用。",
    },
    battery_alerts: {
      title: "电量提醒",
      paragraphs: [
        "可分别设置手机低电量时提醒穿戴设备、手机充满后通知穿戴设备，以及穿戴设备低电或充满时提醒手机。",
        "低电阈值和穿戴设备充满提醒阈值可在设置页中调整。",
      ],
    },
    clock: {
      title: "闹钟与计时器联动",
      paragraphs: [
        "闹钟反控可在穿戴设备响铃后由手机停止或延后提醒；计时器同步会把穿戴设备的计时状态显示在手机时钟。",
      ],
      platformUnsupported: "当前系统不是 ColorOS，或未提供时钟组件，因此闹钟反控与计时器同步已停用。",
    },
    calendar: {
      title: "日历提醒",
      paragraphs: [
        "将手机日程提醒发送到穿戴设备，并把穿戴设备上的处理操作同步回手机。",
      ],
      platformUnsupported: "当前系统不是 ColorOS，或未提供日历组件，因此日历提醒已停用。",
    },
    diagnostics: {
      title: "诊断日志",
      paragraphs: [
        "用于排查连接、同步和提醒问题。",
        "日志只保存状态代码，不包含通知内容、应用列表、账号、蓝牙地址、IP、路径、配对密钥或健康数值。",
      ],
    },
  });

  let watchFeatureHelpAnchor = null;

  function positionWatchFeatureHelp(anchor) {
    const popover = $("watch-feature-help-popover");
    if (!popover || !anchor) return;
    const margin = 12;
    const gap = 10;
    const anchorRect = anchor.getBoundingClientRect();
    const popoverRect = popover.getBoundingClientRect();
    const left = Math.min(
      Math.max(anchorRect.right - popoverRect.width + 8, margin),
      Math.max(margin, window.innerWidth - margin - popoverRect.width),
    );
    let placement = "below";
    let top = anchorRect.bottom + gap;
    if (top + popoverRect.height > window.innerHeight - margin) {
      const above = anchorRect.top - gap - popoverRect.height;
      if (above >= margin) {
        placement = "above";
        top = above;
      } else {
        top = Math.max(margin, Math.min(top, window.innerHeight - margin - popoverRect.height));
      }
    }
    const anchorCenter = anchorRect.left + anchorRect.width / 2;
    const arrowLeft = Math.max(20, Math.min(popoverRect.width - 20, anchorCenter - left));
    popover.dataset.placement = placement;
    popover.style.left = `${Math.round(left)}px`;
    popover.style.top = `${Math.round(top)}px`;
    popover.style.setProperty("--watch-help-arrow-left", `${Math.round(arrowLeft)}px`);
  }

  function openWatchFeatureHelp(key, anchor) {
    const copy = WATCH_FEATURE_HELP_COPY[key];
    const popover = $("watch-feature-help-popover");
    const title = $("watch-feature-help-title");
    const content = $("watch-feature-help-content");
    if (!copy || !popover || !title || !content || !anchor) return;
    if (popover.matches(":popover-open") && watchFeatureHelpAnchor === anchor) {
      popover.hidePopover();
      return;
    }
    const platformUnavailable = Boolean(anchor.closest(".platform-unavailable"));
    const deviceUnavailable = Boolean(anchor.closest(".device-unavailable"));
    title.textContent = copy.title;
    content.replaceChildren();
    const paragraphs = platformUnavailable && copy.platformUnsupported
      ? [copy.platformUnsupported]
      : deviceUnavailable && copy.deviceUnsupported
        ? [copy.deviceUnsupported]
        : copy.paragraphs;
    for (const paragraph of paragraphs) {
      const node = document.createElement("p");
      node.textContent = paragraph;
      content.append(node);
    }
    watchFeatureHelpAnchor?.setAttribute("aria-expanded", "false");
    watchFeatureHelpAnchor = anchor;
    anchor.setAttribute("aria-expanded", "true");
    if (!popover.matches(":popover-open")) popover.showPopover();
    positionWatchFeatureHelp(anchor);
  }

  function closeWatchFeatureHelp() {
    const popover = $("watch-feature-help-popover");
    if (popover?.matches(":popover-open")) popover.hidePopover();
  }

  async function closeWatchFeatureSettings() {
    closeWatchFeatureHelp();
    const dialog = $("watch-feature-settings-dialog");
    if (dialog?.open) await closeAnimatedDialog(dialog);
  }

  let watchNotificationPromptContinuation = null;
  const NOTIFICATION_PERMISSION_COPY = Object.freeze({
    watch: {
      title: "允许发送设备通知",
      subtitle: "华为穿戴设备互联",
      rowTitle: "手机通知权限",
      rowDesc: "用于显示后台同步状态、醒来提醒，以及闹钟、计时器、日程和电量提醒",
      note: "这里仅授予 Health Panel 发送通知的权限，不会读取其他应用的通知。如需把其他应用的通知同步到穿戴设备，还要开启「通知使用权」并选择来源应用。",
    },
    web: {
      title: "允许发送网页服务通知",
      subtitle: "本地网页服务",
      rowTitle: "后台服务通知",
      rowDesc: "用于显示本地网页服务的运行状态和停止入口",
      note: "这里只允许本应用发送通知，不会读取你的通知内容。你也可以稍后在系统设置中修改。",
    },
    mcp: {
      title: "允许发送 MCP 服务通知",
      subtitle: "本地 MCP 服务",
      rowTitle: "后台服务通知",
      rowDesc: "用于显示本地 MCP 服务的运行状态和停止入口",
      note: "这里只允许本应用发送通知，不会读取你的通知内容。你也可以稍后在系统设置中修改。",
    },
  });

  function watchNotificationPermissionGranted() {
    try {
      if (typeof window.__panelNative?.watchNotificationPermissionGranted === "function") {
        return window.__panelNative.watchNotificationPermissionGranted() === true;
      }
    } catch (_) {}
    return true;
  }

  let watchInteropPermissionContinuation = null;

  function showWatchInteropPermissionIntro(continuation) {
    const dialog = $("watch-interop-permission-dialog");
    watchInteropPermissionContinuation =
      typeof continuation === "function" ? continuation : null;
    if (!dialog) {
      const next = watchInteropPermissionContinuation;
      watchInteropPermissionContinuation = null;
      try {
        window.__panelNative?.requestWatchInteropPermissions?.();
      } catch (_) {}
      if (next) next();
      return;
    }
    if (!dialog.open) {
      dialog.showModal();
      syncNativeBackState();
    }
  }

  async function finishWatchInteropPermissionIntro(authorize) {
    const dialog = $("watch-interop-permission-dialog");
    if (dialog?.open) await closeAnimatedDialog(dialog);
    syncNativeBackState();
    try {
      if (authorize) {
        window.__panelNative?.requestWatchInteropPermissions?.();
      } else {
        window.__panelNative?.dismissWatchInteropPermissionIntro?.();
      }
    } catch (_) {}
    const next = watchInteropPermissionContinuation;
    watchInteropPermissionContinuation = null;
    if (next) next();
  }

  function finishWatchFeatureSettingsOpen() {
    const dialog = $("watch-feature-settings-dialog");
    if (!dialog || dialog.open) return;
    dialog.showModal();
    syncNativeBackState();
    setTimeout(() => {
      try {
        window.__panelNative?.refreshWatchDeviceImageFromCatalog?.();
      } catch (_) {}
    }, 0);
    setTimeout(renderWatchFeaturePreferences, 500);
  }

  function showWatchNotificationPermissionPrompt(continuation = null, context = "watch") {
    if (watchNotificationPermissionGranted()) {
      if (typeof continuation === "function") continuation();
      return;
    }
    watchNotificationPromptContinuation =
      typeof continuation === "function" ? continuation : null;
    const dialog = $("watch-notification-permission-dialog");
    if (!dialog) {
      const next = watchNotificationPromptContinuation;
      watchNotificationPromptContinuation = null;
      if (next) next();
      return;
    }
    const copy = NOTIFICATION_PERMISSION_COPY[context] || NOTIFICATION_PERMISSION_COPY.watch;
    const text = (id, value) => {
      const node = $(id);
      if (node) node.textContent = value;
    };
    text("watch-notification-permission-title", copy.title);
    text("watch-notification-permission-subtitle", copy.subtitle);
    text("watch-notification-permission-row-title", copy.rowTitle);
    text("watch-notification-permission-row-desc", copy.rowDesc);
    text("watch-notification-permission-note", copy.note);
    if (!dialog.open) {
      dialog.showModal();
      syncNativeBackState();
    }
  }

  async function finishWatchNotificationPermissionPrompt() {
    const dialog = $("watch-notification-permission-dialog");
    if (dialog?.open) await closeAnimatedDialog(dialog);
    syncNativeBackState();
    const next = watchNotificationPromptContinuation;
    watchNotificationPromptContinuation = null;
    if (next) next();
  }

  async function continueWatchNotificationPermission() {
    if (typeof window.__panelNative?.requestWatchNotificationPermission !== "function") {
      await finishWatchNotificationPermissionPrompt();
      return;
    }
    const dialog = $("watch-notification-permission-dialog");
    if (dialog?.open) await closeAnimatedDialog(dialog);
    try {
      window.__panelNative.requestWatchNotificationPermission();
    } catch (_) {
      await finishWatchNotificationPermissionPrompt();
    }
  }

  window.__openWatchNotificationPermissionPrompt = () =>
    showWatchNotificationPermissionPrompt(null, "watch");
  window.__openAppNotificationPermissionPrompt = (context) =>
    showWatchNotificationPermissionPrompt(null, context);
  window.__onWatchNotificationPermissionResult = async () => {
    await finishWatchNotificationPermissionPrompt();
  };
  window.__onWatchInteropPermissionsResult = () => {
    renderWatchFeaturePreferences();
  };

  function openWatchFeatureSettings() {
    const dialog = $("watch-feature-settings-dialog");
    if (!dialog) return;
    loadWatchFeaturePreferences();
    if (!dialog.open) {
      let showPermissionIntro = false;
      try {
        showPermissionIntro =
          window.__panelNative?.shouldShowWatchInteropPermissionIntro?.() === true;
      } catch (_) {}
      if (showPermissionIntro) {
        showWatchInteropPermissionIntro(finishWatchFeatureSettingsOpen);
      } else {
        finishWatchFeatureSettingsOpen();
      }
    }
  }

  const WATCH_GAME_FLASHBACK_DEFAULTS = Object.freeze({
    enabled: false,
    lead_seconds: 5,
  });

  let watchGameFlashbackState = { ...WATCH_GAME_FLASHBACK_DEFAULTS };

  function normalizeWatchGameFlashback(parsed) {
    const lead = Number(parsed?.lead_seconds);
    return {
      enabled: Boolean(parsed?.enabled),
      lead_seconds: Number.isFinite(lead)
        ? Math.max(0, Math.min(300, Math.round(lead)))
        : 5,
    };
  }

  function readWatchGameFlashback() {
    try {
      let raw = null;
      if (typeof window.__panelNative?.watchGameFlashbackSettings === "function") {
        raw = window.__panelNative.watchGameFlashbackSettings();
      } else {
        raw = localStorage.getItem("watch_game_flashback");
      }
      return normalizeWatchGameFlashback(raw ? JSON.parse(raw) : null);
    } catch (_) {
      return { ...WATCH_GAME_FLASHBACK_DEFAULTS };
    }
  }

  function persistWatchGameFlashbackLead() {
    const seconds = Math.max(
      0,
      Math.min(300, Math.round(Number(watchGameFlashbackState.lead_seconds) || 0)),
    );
    watchGameFlashbackState.lead_seconds = seconds;
    try {
      if (typeof window.__panelNative?.setWatchGameFlashbackLeadSeconds === "function") {
        return window.__panelNative.setWatchGameFlashbackLeadSeconds(seconds) === true;
      }
      localStorage.setItem("watch_game_flashback", JSON.stringify(watchGameFlashbackState));
      return true;
    } catch (_) {
      return false;
    }
  }

  function renderWatchGameFlashbackSummary(useCurrentState = false) {
    const status = $("watch-game-flashback-status");
    if (!status) return;
    const view = useCurrentState ? watchGameFlashbackState : readWatchGameFlashback();
    const timing = view.lead_seconds === 0
      ? "倒计时结束时提醒"
      : `倒计时提前 ${view.lead_seconds} 秒提醒`;
    status.textContent = view.enabled
      ? `${view.lead_seconds === 0 ? "已开启 · 结束时提醒" : `已开启 · 提前 ${view.lead_seconds} 秒`}`
      : "已关闭";
  }

  function renderWatchGameFlashbackDialog() {
    const state = watchGameFlashbackState;
    const toggle = document.querySelector("[data-watch-game-flashback-enabled]");
    if (toggle) toggle.setAttribute("aria-checked", String(Boolean(state.enabled)));
    const slider = $("watch-game-flashback-lead");
    const output = $("watch-game-flashback-lead-value");
    if (slider) {
      slider.value = String(state.lead_seconds);
      slider.disabled = !state.enabled;
    }
    if (output) output.textContent = `${state.lead_seconds} 秒`;
    renderWatchGameFlashbackSummary(true);
  }

  function updateWatchGameFlashback(changes, persist = true) {
    watchGameFlashbackState = normalizeWatchGameFlashback({
      ...watchGameFlashbackState,
      ...changes,
    });
    if (persist && !persistWatchGameFlashbackLead()) {
      watchGameFlashbackState = readWatchGameFlashback();
      showToast("游戏闪回设置未能保存");
    }
    renderWatchGameFlashbackDialog();
  }

  async function openWatchGameFlashback() {
    const settings = $("watch-feature-settings-dialog");
    const dialog = $("watch-game-flashback-dialog");
    if (!dialog) return;
    if (settings?.open) await closeAnimatedDialog(settings);
    watchGameFlashbackState = readWatchGameFlashback();
    renderWatchGameFlashbackDialog();
    if (!dialog.open) {
      dialog.showModal();
      syncNativeBackState();
    }
  }

  async function closeWatchGameFlashback(returnToSettings = true) {
    const dialog = $("watch-game-flashback-dialog");
    if (dialog?.open) await closeAnimatedDialog(dialog);
    if (returnToSettings) openWatchFeatureSettings();
  }

  const WATCH_WIFI_DEFAULTS = Object.freeze({
    enabled: false,
    scanning: false,
    phase: "idle",
    message: "尚未读取手机保存的 Wi-Fi 网络",
    networks: [],
    queue: {
      pending: 0,
      status: "idle",
      message: "",
      success_count: 0,
      failure_count: 0,
    },
  });

  let watchWifiState = {
    ...WATCH_WIFI_DEFAULTS,
    networks: [],
    queue: { ...WATCH_WIFI_DEFAULTS.queue },
  };
  let watchWifiSelected = new Set();
  let watchWifiPollTimer = null;

  function normalizeWatchWifi(parsed) {
    const networks = Array.isArray(parsed?.networks)
      ? parsed.networks
          .filter((item) => item && typeof item.id === "string")
          .map((item) => ({
            id: item.id,
            ssid: String(item.ssid || ""),
            security: String(item.security || "未知安全类型"),
            hidden: Boolean(item.hidden),
            supported: Boolean(item.supported),
            last_connected_ms: Number(item.last_connected_ms) || 0,
          }))
      : [];
    const queue = parsed?.queue && typeof parsed.queue === "object"
      ? {
          pending: Math.max(0, Number(parsed.queue.pending) || 0),
          status: String(parsed.queue.status || "idle"),
          message: String(parsed.queue.message || ""),
          success_count: Math.max(0, Number(parsed.queue.success_count) || 0),
          failure_count: Math.max(0, Number(parsed.queue.failure_count) || 0),
        }
      : { ...WATCH_WIFI_DEFAULTS.queue };
    return {
      enabled: Boolean(parsed?.enabled),
      scanning: Boolean(parsed?.scanning),
      phase: String(parsed?.phase || "idle"),
      message: String(parsed?.message || WATCH_WIFI_DEFAULTS.message),
      networks,
      queue,
    };
  }

  function readWatchWifiState() {
    try {
      if (typeof window.__panelNative?.watchWifiState === "function") {
        return normalizeWatchWifi(JSON.parse(window.__panelNative.watchWifiState()));
      }
    } catch (_) {}
    return normalizeWatchWifi(null);
  }

  function renderWatchWifiSummary(useCurrentState = false) {
    const status = $("watch-wifi-status");
    if (!status) return;
    const view = useCurrentState ? watchWifiState : readWatchWifiState();
    const pending = view.queue.pending;
    if (pending > 0) {
      status.textContent = `待发送 ${pending} 个已保存网络${view.enabled ? " · 自动同步已开启" : ""}`;
    } else if (view.enabled) {
      status.textContent = "已开启";
    } else {
      status.textContent = "已关闭";
    }
  }

  function renderWatchWifiDialog() {
    const state = watchWifiState;
    const toggle = document.querySelector("[data-watch-wifi-enabled]");
    if (toggle) toggle.setAttribute("aria-checked", String(Boolean(state.enabled)));
    const nativeAvailable =
      typeof window.__panelNative?.beginWatchWifiScan === "function";
    const scan = $("watch-wifi-scan");
    if (scan) {
      scan.disabled = !nativeAvailable || state.scanning;
      scan.textContent = state.scanning ? "读取中…" : "读取";
    }
    const status = $("watch-wifi-scan-status");
    if (status) {
      status.textContent = [state.message, state.queue.message]
        .filter(Boolean)
        .join("；") || WATCH_WIFI_DEFAULTS.message;
    }

    const availableIds = new Set(state.networks.map((network) => network.id));
    watchWifiSelected = new Set(
      [...watchWifiSelected].filter((id) => availableIds.has(id)),
    );
    const list = $("watch-wifi-network-list");
    if (list) {
      list.replaceChildren();
      if (state.networks.length === 0) {
        const empty = document.createElement("div");
        empty.className = "row-sub";
        empty.textContent = state.scanning
          ? "正在读取系统 Wi-Fi 配置…"
          : "未读取到网络。点击「读取」后选择需要发送的网络。";
        list.appendChild(empty);
      } else {
        for (const network of state.networks) {
          const button = document.createElement("button");
          button.type = "button";
          button.className = "glass-select-option";
          button.setAttribute("role", "checkbox");
          const selected = watchWifiSelected.has(network.id);
          button.setAttribute("aria-checked", String(selected));
          button.disabled = !network.supported || state.queue.status === "sending";
          button.dataset.watchWifiNetwork = network.id;
          const copy = document.createElement("span");
          const title = document.createElement("span");
          title.className = "glass-select-opt-main";
          title.textContent = network.ssid;
          const meta = document.createElement("span");
          meta.className = "glass-select-opt-meta";
          const details = [network.security];
          if (network.hidden) details.push("隐藏网络");
          if (!network.supported) details.push("当前协议不支持");
          meta.textContent = details.join(" · ");
          copy.append(title, meta);
          const check = document.createElement("span");
          check.className = "glass-select-check";
          check.setAttribute("aria-hidden", "true");
          check.textContent = "✓";
          check.hidden = !selected;
          button.append(copy, check);
          list.appendChild(button);
        }
      }
    }
    const syncSelected = $("watch-wifi-sync-selected");
    if (syncSelected) {
      syncSelected.disabled =
        watchWifiSelected.size === 0 ||
        typeof window.__panelNative?.syncWatchWifiNetworks !== "function" ||
        state.queue.status === "sending";
      syncSelected.textContent = watchWifiSelected.size > 0
        ? `同步所选（${watchWifiSelected.size}）`
        : "同步所选";
    }
    const clearQueue = $("watch-wifi-clear-queue");
    if (clearQueue) clearQueue.disabled = state.queue.pending === 0;
    renderWatchWifiSummary(true);
  }

  function refreshWatchWifiState() {
    watchWifiState = readWatchWifiState();
    renderWatchWifiDialog();
    scheduleWatchWifiPolling();
  }

  function stopWatchWifiPolling() {
    if (watchWifiPollTimer !== null) {
      clearTimeout(watchWifiPollTimer);
      watchWifiPollTimer = null;
    }
  }

  function scheduleWatchWifiPolling() {
    stopWatchWifiPolling();
    const active = watchWifiState.scanning ||
      watchWifiState.queue.pending > 0 ||
      watchWifiState.queue.status === "sending";
    if (!active || !$("watch-wifi-dialog")?.open) return;
    watchWifiPollTimer = setTimeout(() => {
      watchWifiPollTimer = null;
      if (!$("watch-wifi-dialog")?.open) return;
      refreshWatchWifiState();
    }, 600);
  }

  async function openWatchWifi() {
    const settings = $("watch-feature-settings-dialog");
    const dialog = $("watch-wifi-dialog");
    if (!dialog) return;
    if (settings?.open) await closeAnimatedDialog(settings);
    watchWifiSelected = new Set();
    refreshWatchWifiState();
    if (!dialog.open) {
      dialog.showModal();
      syncNativeBackState();
    }
    scheduleWatchWifiPolling();
  }

  async function closeWatchWifi(returnToSettings = true) {
    stopWatchWifiPolling();
    if (typeof window.__panelNative?.clearWatchWifiCatalog === "function") {
      window.__panelNative.clearWatchWifiCatalog();
    }
    watchWifiSelected = new Set();
    const dialog = $("watch-wifi-dialog");
    if (dialog?.open) await closeAnimatedDialog(dialog);
    watchWifiState = readWatchWifiState();
    renderWatchWifiSummary(true);
    if (returnToSettings) openWatchFeatureSettings();
  }

  const WATCH_SLEEP_LINK_DEFAULTS = Object.freeze({
    fall_asleep_enable_dnd: false,
    wake_up_exit_dnd: false,
    wake_up_notify_duration: false,
    fall_asleep_pause_media: false,
    fall_asleep_stop_video: false,
    custom_video_packages: [],
    policy_access: false,
    media_access: false,
    device_support: "unknown",
    last_event: "",
    last_event_ms: 0,
  });

  let watchSleepLinkState = {
    ...WATCH_SLEEP_LINK_DEFAULTS,
    custom_video_packages: [],
  };

  function normalizeWatchSleepLink(parsed) {
    const packages = Array.isArray(parsed?.custom_video_packages)
      ? parsed.custom_video_packages
          .map((item) => String(item || "").trim().toLowerCase())
          .filter(Boolean)
      : [];
    const deviceSupport = ["supported", "unsupported", "unknown"].includes(
      parsed?.device_support,
    ) ? parsed.device_support : "unknown";
    return {
      fall_asleep_enable_dnd: Boolean(parsed?.fall_asleep_enable_dnd),
      wake_up_exit_dnd: Boolean(parsed?.wake_up_exit_dnd),
      wake_up_notify_duration: Boolean(parsed?.wake_up_notify_duration),
      fall_asleep_pause_media: Boolean(parsed?.fall_asleep_pause_media),
      fall_asleep_stop_video: Boolean(parsed?.fall_asleep_stop_video),
      custom_video_packages: packages,
      policy_access: Boolean(parsed?.policy_access),
      media_access: Boolean(parsed?.media_access),
      device_support: deviceSupport,
      last_event: String(parsed?.last_event || ""),
      last_event_ms: Number(parsed?.last_event_ms) || 0,
    };
  }

  function readWatchSleepLink() {
    try {
      if (typeof window.__panelNative?.watchSleepLinkSettings === "function") {
        return normalizeWatchSleepLink(
          JSON.parse(window.__panelNative.watchSleepLinkSettings()),
        );
      }
    } catch (_) {}
    return normalizeWatchSleepLink(null);
  }

  function persistWatchSleepLink() {
    const payload = JSON.stringify({
      fall_asleep_enable_dnd: watchSleepLinkState.fall_asleep_enable_dnd,
      wake_up_exit_dnd: watchSleepLinkState.wake_up_exit_dnd,
      wake_up_notify_duration: watchSleepLinkState.wake_up_notify_duration,
      fall_asleep_pause_media: watchSleepLinkState.fall_asleep_pause_media,
      fall_asleep_stop_video: watchSleepLinkState.fall_asleep_stop_video,
      custom_video_packages: watchSleepLinkState.custom_video_packages,
    });
    try {
      if (typeof window.__panelNative?.setWatchSleepLinkSettings === "function") {
        return window.__panelNative.setWatchSleepLinkSettings(payload) === true;
      }
      localStorage.setItem("watch_sleep_link", payload);
      return true;
    } catch (_) {
      return false;
    }
  }

  let watchSleepVideoCatalog = { builtIn: [], apps: [] };

  function readWatchSleepVideoCatalog() {
    try {
      const raw = typeof window.__panelNative?.watchSleepVideoApps === "function"
        ? window.__panelNative.watchSleepVideoApps()
        : null;
      const parsed = raw ? JSON.parse(raw) : null;
      if (!parsed || typeof parsed !== "object") return { builtIn: [], apps: [] };
      return {
        builtIn: Array.isArray(parsed.built_in)
          ? parsed.built_in
              .filter((item) => item && typeof item.package === "string")
              .map((item) => ({
                package: item.package,
                label: typeof item.label === "string" && item.label ? item.label : item.package,
                installed: Boolean(item.installed),
              }))
          : [],
        apps: Array.isArray(parsed.apps)
          ? parsed.apps
              .filter((item) => item && typeof item.package === "string")
              .map((item) => ({
                package: item.package,
                label: typeof item.label === "string" && item.label ? item.label : item.package,
                system: Boolean(item.system),
              }))
          : [],
      };
    } catch (_) {
      return { builtIn: [], apps: [] };
    }
  }

  function renderWatchSleepBuiltInApps() {
    const box = $("watch-sleep-builtin-apps");
    if (!box) return;
    box.replaceChildren();
    if (!watchSleepVideoCatalog.builtIn.length) {
      const empty = document.createElement("span");
      empty.className = "row-sub";
      empty.textContent = "正在读取内置应用列表";
      box.append(empty);
      return;
    }
    for (const item of watchSleepVideoCatalog.builtIn) {
      const chip = document.createElement("span");
      chip.className = "watch-sleep-builtin-chip";
      chip.dataset.installed = String(item.installed);
      chip.textContent = item.installed ? item.label : `${item.label} · 未安装`;
      chip.title = item.installed
        ? `${item.label} 已安装，无需额外选择`
        : `${item.label} 当前未安装；安装后会自动识别`;
      box.append(chip);
    }
  }

  function customSleepVideoPackages() {
    const builtIn = new Set(watchSleepVideoCatalog.builtIn.map((item) => item.package));
    return watchSleepLinkState.custom_video_packages.filter((item) => !builtIn.has(item));
  }

  function renderWatchSleepCustomAppsSummary() {
    const status = $("watch-sleep-custom-apps-status");
    if (!status) return;
    const packages = customSleepVideoPackages();
    if (!packages.length) {
      status.textContent = "尚未额外选择应用";
      return;
    }
    const labels = packages.map((packageName) =>
      watchSleepVideoCatalog.apps.find((item) => item.package === packageName)?.label ||
      "已选应用");
    const visible = labels.slice(0, 3).join("、");
    status.textContent = `已额外选择 ${packages.length} 个：${visible}${labels.length > 3 ? " 等" : ""}`;
  }

  function renderWatchSleepLinkSummary(useCurrentState = false) {
    const status = $("watch-sleep-link-status");
    if (!status) return;
    const view = useCurrentState ? watchSleepLinkState : readWatchSleepLink();
    const enabled = [
      view.fall_asleep_enable_dnd,
      view.wake_up_exit_dnd,
      view.wake_up_notify_duration,
      view.fall_asleep_pause_media,
      view.fall_asleep_stop_video,
    ].filter(Boolean).length;
    if (enabled === 0) {
      status.textContent = "全部关闭";
      return;
    }
    const support = view.device_support === "supported"
      ? "穿戴设备支持"
      : view.device_support === "unsupported"
        ? "当前穿戴设备不支持"
        : "连接后自动检测";
    status.textContent = `已开启 ${enabled} 项 · ${support}`;
  }

  function renderWatchSleepLinkDialog() {
    const state = watchSleepLinkState;
    document.querySelectorAll("[data-watch-sleep-switch]").forEach((button) => {
      button.setAttribute(
        "aria-checked",
        String(Boolean(state[button.dataset.watchSleepSwitch])),
      );
    });
    const compatibility = $("watch-sleep-link-compatibility");
    if (compatibility) {
      compatibility.textContent = state.device_support === "supported"
        ? "当前设备支持实时睡眠状态，连接后会监听入睡与醒来事件。"
        : state.device_support === "unsupported"
          ? "当前设备不支持实时睡眠状态；开关会保留，但不会启动监听。"
          : "尚未读取当前设备的实时睡眠状态能力；连接并同步后会检查。";
    }
    const policy = $("watch-sleep-policy-status");
    if (policy) {
      policy.textContent = state.policy_access
        ? "已授权，可直接开启或关闭系统免打扰"
        : "尚未授予；仅开启免打扰联动时需要";
    }
    const policyButton = $("watch-sleep-policy-open");
    if (policyButton) policyButton.textContent = state.policy_access ? "已授权" : "授权";
    const mediaStatus = $("watch-sleep-media-status");
    if (mediaStatus) {
      mediaStatus.textContent = state.media_access
        ? "已授权，可识别正在播放的视频应用"
        : "尚未授予；识别正在播放的视频应用时需要";
    }
    const mediaButton = $("watch-sleep-media-open");
    if (mediaButton) mediaButton.textContent = state.media_access ? "已授权" : "授权";
    renderWatchSleepBuiltInApps();
    renderWatchSleepCustomAppsSummary();
    renderWatchSleepLinkSummary(true);
  }

  function updateWatchSleepLink(changes, persist = true) {
    watchSleepLinkState = normalizeWatchSleepLink({
      ...watchSleepLinkState,
      ...changes,
    });
    if (persist && !persistWatchSleepLink()) {
      watchSleepLinkState = readWatchSleepLink();
      showToast("入睡联动设置未能保存");
    }
    renderWatchSleepLinkDialog();
  }

  async function openWatchSleepLink() {
    const settings = $("watch-feature-settings-dialog");
    const dialog = $("watch-sleep-link-dialog");
    if (!dialog) return;
    if (settings?.open) await closeAnimatedDialog(settings);
    watchSleepLinkState = readWatchSleepLink();
    watchSleepVideoCatalog = readWatchSleepVideoCatalog();
    renderWatchSleepLinkDialog();
    if (!dialog.open) {
      dialog.showModal();
      syncNativeBackState();
    }
  }

  async function closeWatchSleepLink(returnToSettings = true) {
    const dialog = $("watch-sleep-link-dialog");
    if (dialog?.open) await closeAnimatedDialog(dialog);
    if (returnToSettings) openWatchFeatureSettings();
  }

  function renderWatchSleepVideoAppsList() {
    const list = $("watch-sleep-video-app-list");
    const count = $("watch-sleep-video-apps-count");
    if (!list) return;
    const builtIn = new Set(watchSleepVideoCatalog.builtIn.map((item) => item.package));
    const selected = new Set(
      watchSleepLinkState.custom_video_packages.filter((item) => !builtIn.has(item)),
    );
    const needle = ($("watch-sleep-video-app-search")?.value || "").trim().toLocaleLowerCase();
    const filtered = watchSleepVideoCatalog.apps.filter((app) =>
      !needle
      || app.label.toLocaleLowerCase().includes(needle)
      || app.package.toLocaleLowerCase().includes(needle));
    if (count) {
      count.textContent = `已额外选择 ${selected.size} 个应用 · 当前显示 ${filtered.length} 个`;
    }
    list.replaceChildren();
    if (!filtered.length) {
      const empty = document.createElement("div");
      empty.className = "watch-notification-empty";
      empty.textContent = watchSleepVideoCatalog.apps.length
        ? "没有匹配的应用"
        : "当前没有可列出的已安装应用";
      list.append(empty);
      return;
    }
    for (const app of filtered) {
      const row = document.createElement("div");
      row.className = "ai-settings-row";
      const text = document.createElement("div");
      text.style.minWidth = "0";
      const label = document.createElement("div");
      label.className = "watch-notification-app-label";
      label.textContent = app.label;
      const packageName = document.createElement("div");
      packageName.className = "watch-notification-app-package";
      packageName.textContent = app.package;
      text.append(label, packageName);
      const toggle = document.createElement("button");
      toggle.type = "button";
      toggle.className = "ios-switch-btn";
      toggle.setAttribute("role", "switch");
      toggle.setAttribute("aria-label", `入睡时停止 ${app.label}`);
      toggle.setAttribute("aria-checked", String(selected.has(app.package)));
      const track = document.createElement("span");
      track.className = "ios-switch";
      track.setAttribute("aria-hidden", "true");
      const knob = document.createElement("span");
      knob.className = "ios-switch-knob";
      track.append(knob);
      toggle.append(track);
      toggle.addEventListener("click", () => {
        const next = new Set(selected);
        if (next.has(app.package)) next.delete(app.package);
        else next.add(app.package);
        updateWatchSleepLink({ custom_video_packages: [...next].sort() });
        renderWatchSleepVideoAppsList();
      });
      row.append(text, toggle);
      list.append(row);
    }
  }

  function loadWatchSleepVideoApps() {
    watchSleepLinkState = readWatchSleepLink();
    watchSleepVideoCatalog = readWatchSleepVideoCatalog();
    const search = $("watch-sleep-video-app-search");
    if (search) search.value = "";
    renderWatchSleepVideoAppsList();
  }

  async function openWatchSleepVideoApps() {
    const settings = $("watch-sleep-link-dialog");
    const dialog = $("watch-sleep-video-apps-dialog");
    if (!dialog || dialog.open) return;
    if (settings?.open) await closeAnimatedDialog(settings);
    loadWatchSleepVideoApps();
    dialog.showModal();
    syncNativeBackState();
  }

  async function closeWatchSleepVideoApps(returnToSettings = true) {
    const dialog = $("watch-sleep-video-apps-dialog");
    if (dialog?.open) await closeAnimatedDialog(dialog);
    if (returnToSettings) openWatchSleepLink();
  }

  let watchNotificationAppsState = { mode: "all", packages: [], apps: [] };

  function readWatchNotificationApps() {
    try {
      let raw = null;
      if (typeof window.__panelNative?.watchNotificationApps === "function") {
        raw = window.__panelNative.watchNotificationApps();
      } else {
        raw = localStorage.getItem("watch_notification_app_selection");
      }
      const parsed = raw ? JSON.parse(raw) : null;
      if (!parsed || typeof parsed !== "object") {
        return { mode: "all", packages: [], apps: [] };
      }
      return {
        mode: parsed.mode === "selected" ? "selected" : "all",
        packages: Array.isArray(parsed.packages)
          ? [...new Set(parsed.packages.filter((value) => typeof value === "string"))]
          : [],
        apps: Array.isArray(parsed.apps)
          ? parsed.apps.filter((item) => item && typeof item.package === "string")
            .map((item) => ({
              package: item.package,
              label: typeof item.label === "string" && item.label ? item.label : item.package,
              system: Boolean(item.system),
            }))
          : [],
      };
    } catch (_) {
      return { mode: "all", packages: [], apps: [] };
    }
  }

  function persistWatchNotificationApps() {
    const payload = JSON.stringify({
      mode: watchNotificationAppsState.mode,
      packages: watchNotificationAppsState.packages,
    });
    try {
      if (typeof window.__panelNative?.setWatchNotificationApps === "function") {
        return window.__panelNative.setWatchNotificationApps(payload) === true;
      }
      localStorage.setItem("watch_notification_app_selection", payload);
      return true;
    } catch (_) {
      return false;
    }
  }

  function renderWatchNotificationAppsSummary(useCurrentState = false) {
    const status = $("watch-notification-apps-status");
    if (!status) return;
    const view = useCurrentState ? watchNotificationAppsState : readWatchNotificationApps();
    if (!view.apps.length) {
      status.textContent = view.mode === "selected"
        ? (view.packages.length
            ? `${view.packages.length} 个已选应用的通知会同步到穿戴设备`
            : "未选择任何通知来源")
        : "当前没有可列出的通知来源应用";
    } else {
      status.textContent = view.mode === "selected"
        ? (view.packages.length
            ? `${view.packages.length} 个已选应用的通知会同步到穿戴设备`
            : "已清空，所有应用通知都不会同步到穿戴设备")
        : `全部 ${view.apps.length} 个可列出的应用通知会同步到穿戴设备`;
    }
  }

  function renderWatchNotificationAppsList() {
    const list = $("watch-notification-app-list");
    const count = $("watch-notification-apps-count");
    if (!list) return;
    const allMode = watchNotificationAppsState.mode === "all";
    const selected = new Set(
      allMode
        ? watchNotificationAppsState.apps.map((item) => item.package)
        : watchNotificationAppsState.packages,
    );
    const needle = ($("watch-notification-app-search")?.value || "").trim().toLocaleLowerCase();
    const filtered = watchNotificationAppsState.apps.filter((app) =>
      !needle
      || app.label.toLocaleLowerCase().includes(needle)
      || app.package.toLocaleLowerCase().includes(needle));
    filtered.sort((a, b) => Number(selected.has(b.package)) - Number(selected.has(a.package)));
    if (count) {
      count.textContent = `已允许 ${selected.size} 个应用 · 当前显示 ${filtered.length} 个`;
    }
    list.replaceChildren();
    if (!filtered.length) {
      const empty = document.createElement("div");
      empty.className = "watch-notification-empty";
      empty.textContent = watchNotificationAppsState.apps.length
        ? "没有匹配的应用"
        : "当前环境没有可列出的应用";
      list.append(empty);
      return;
    }
    for (const app of filtered) {
      const row = document.createElement("div");
      row.className = "ai-settings-row";
      const text = document.createElement("div");
      text.style.minWidth = "0";
      const label = document.createElement("div");
      label.className = "watch-notification-app-label";
      label.textContent = app.label;
      const packageName = document.createElement("div");
      packageName.className = "watch-notification-app-package";
      packageName.textContent = app.package;
      text.append(label, packageName);
      const toggle = document.createElement("button");
      toggle.type = "button";
      toggle.className = "ios-switch-btn";
      toggle.setAttribute("role", "switch");
      toggle.setAttribute("aria-label", `${app.label} 的通知`);
      toggle.setAttribute("aria-checked", String(selected.has(app.package)));
      const track = document.createElement("span");
      track.className = "ios-switch";
      track.setAttribute("aria-hidden", "true");
      const knob = document.createElement("span");
      knob.className = "ios-switch-knob";
      track.append(knob);
      toggle.append(track);
      toggle.addEventListener("click", () => {
        const next = new Set(selected);
        if (next.has(app.package)) next.delete(app.package);
        else next.add(app.package);
        watchNotificationAppsState = {
          ...watchNotificationAppsState,
          mode: "selected",
          packages: [...next],
        };
        if (!persistWatchNotificationApps()) {
          watchNotificationAppsState = readWatchNotificationApps();
          showToast("通知来源设置未能保存");
        }
        renderWatchNotificationAppsList();
        renderWatchNotificationAppsSummary(true);
      });
      row.append(text, toggle);
      list.append(row);
    }
  }

  function loadWatchNotificationApps() {
    watchNotificationAppsState = readWatchNotificationApps();
    const search = $("watch-notification-app-search");
    if (search) search.value = "";
    renderWatchNotificationAppsList();
    renderWatchNotificationAppsSummary(true);
  }

  async function openWatchNotificationApps() {
    const settings = $("watch-feature-settings-dialog");
    const dialog = $("watch-notification-apps-dialog");
    if (!dialog) return;
    if (settings?.open) await closeAnimatedDialog(settings);
    loadWatchNotificationApps();
    const content = $("watch-notification-apps-content");
    if (content) content.scrollTop = 0;
    if (!dialog.open) {
      dialog.showModal();
      syncNativeBackState();
    }
  }

  async function closeWatchNotificationApps(returnToSettings = true) {
    const dialog = $("watch-notification-apps-dialog");
    if (dialog?.open) await closeAnimatedDialog(dialog);
    if (returnToSettings) openWatchFeatureSettings();
  }

  let watchNotificationReminderMode = "simultaneous";

  function readWatchNotificationReminderMode() {
    try {
      let raw;
      if (typeof window.__panelNative?.watchNotificationReminderMode === "function") {
        raw = window.__panelNative.watchNotificationReminderMode();
      } else {
        raw = localStorage.getItem("watch_notification_reminder_mode");
      }
      return raw === "single_device" ? "single_device" : "simultaneous";
    } catch (_) {
      return "simultaneous";
    }
  }

  function persistWatchNotificationReminderMode() {
    try {
      if (typeof window.__panelNative?.setWatchNotificationReminderMode === "function") {
        return window.__panelNative.setWatchNotificationReminderMode(
          watchNotificationReminderMode,
        ) === true;
      }
      localStorage.setItem(
        "watch_notification_reminder_mode",
        watchNotificationReminderMode,
      );
      return true;
    } catch (_) {
      return false;
    }
  }

  function renderWatchNotificationReminderModeSummary(useCurrentState = false) {
    const status = $("watch-notification-reminder-mode-status");
    if (!status) return;
    const mode = useCurrentState
      ? watchNotificationReminderMode
      : readWatchNotificationReminderMode();
    status.textContent = mode === "single_device"
      ? "单设备提醒 · 手机解锁时不转发"
      : "多设备提醒 · 手机通知同时转发到穿戴设备";
  }

  function renderWatchNotificationReminderModeDialog() {
    document.querySelectorAll("[data-watch-reminder-mode]").forEach((button) => {
      const selected = button.dataset.watchReminderMode === watchNotificationReminderMode;
      button.classList.toggle("is-selected", selected);
      button.setAttribute("aria-checked", String(selected));
      const check = button.querySelector(".glass-select-check");
      if (check) check.hidden = !selected;
    });
  }

  async function openWatchNotificationReminderMode() {
    const settings = $("watch-feature-settings-dialog");
    const dialog = $("watch-notification-reminder-mode-dialog");
    if (!dialog) return;
    if (settings?.open) await closeAnimatedDialog(settings);
    watchNotificationReminderMode = readWatchNotificationReminderMode();
    renderWatchNotificationReminderModeDialog();
    if (!dialog.open) {
      dialog.showModal();
      syncNativeBackState();
    }
  }

  async function closeWatchNotificationReminderMode(returnToSettings = true) {
    const dialog = $("watch-notification-reminder-mode-dialog");
    if (dialog?.open) await closeAnimatedDialog(dialog);
    if (returnToSettings) openWatchFeatureSettings();
  }

  const WATCH_NOTIFICATION_MANAGEMENT_DEFAULTS = {
    silent_on_dnd: false,
    silent_on_phone_silent: false,
    silent_on_focus: false,
    silent_on_game: false,
    burst_throttle_enabled: false,
    burst_window_sec: 10,
    disconnect_stage_enabled: false,
  };

  let watchNotificationManagementState = {
    ...WATCH_NOTIFICATION_MANAGEMENT_DEFAULTS,
  };

  function normalizeWatchNotificationManagement(parsed) {
    const number = Number(parsed?.burst_window_sec);
    return {
      silent_on_dnd: Boolean(parsed?.silent_on_dnd),
      silent_on_phone_silent: Boolean(parsed?.silent_on_phone_silent),
      silent_on_focus: Boolean(parsed?.silent_on_focus),
      silent_on_game: Boolean(parsed?.silent_on_game),
      burst_throttle_enabled: Boolean(parsed?.burst_throttle_enabled),
      burst_window_sec: Number.isFinite(number)
        ? Math.max(1, Math.min(300, number))
        : 10,
      disconnect_stage_enabled: Boolean(parsed?.disconnect_stage_enabled),
    };
  }

  function readWatchNotificationManagement() {
    try {
      let raw = null;
      if (typeof window.__panelNative?.watchNotificationManagement === "function") {
        raw = window.__panelNative.watchNotificationManagement();
      } else {
        raw = localStorage.getItem("watch_notification_management");
      }
      return normalizeWatchNotificationManagement(raw ? JSON.parse(raw) : null);
    } catch (_) {
      return { ...WATCH_NOTIFICATION_MANAGEMENT_DEFAULTS };
    }
  }

  function persistWatchNotificationManagement() {
    const payload = JSON.stringify(watchNotificationManagementState);
    try {
      if (typeof window.__panelNative?.setWatchNotificationManagement === "function") {
        return window.__panelNative.setWatchNotificationManagement(payload) === true;
      }
      localStorage.setItem("watch_notification_management", payload);
      return true;
    } catch (_) {
      return false;
    }
  }

  function renderWatchNotificationManagementSummary(useCurrentState = false) {
    const status = $("watch-notification-management-status");
    if (!status) return;
    const view = useCurrentState
      ? watchNotificationManagementState
      : readWatchNotificationManagement();
    const enabled = [
      view.silent_on_dnd,
      view.silent_on_phone_silent,
      view.silent_on_focus,
      view.silent_on_game,
      view.burst_throttle_enabled,
      view.disconnect_stage_enabled,
    ].filter(Boolean).length;
    status.textContent = enabled === 0
      ? "全部关闭"
      : `已开启 ${enabled} 项规则`;
  }

  function renderWatchNotificationManagementDialog() {
    const state = watchNotificationManagementState;
    document.querySelectorAll("[data-watch-notification-rule]").forEach((button) => {
      button.setAttribute(
        "aria-checked",
        String(Boolean(state[button.dataset.watchNotificationRule])),
      );
    });
    const slider = $("watch-notification-burst-window");
    const output = $("watch-notification-burst-value");
    if (slider) {
      slider.value = String(state.burst_window_sec);
      slider.disabled = !state.burst_throttle_enabled;
    }
    if (output) output.textContent = `${state.burst_window_sec} 秒`;
    renderWatchNotificationManagementSummary(true);
  }

  function updateWatchNotificationManagement(changes, persist = true) {
    watchNotificationManagementState = {
      ...watchNotificationManagementState,
      ...changes,
    };
    if (persist && !persistWatchNotificationManagement()) {
      watchNotificationManagementState = readWatchNotificationManagement();
      showToast("通知管理设置未能保存");
    }
    renderWatchNotificationManagementDialog();
  }

  async function openWatchNotificationManagement() {
    const settings = $("watch-feature-settings-dialog");
    const dialog = $("watch-notification-management-dialog");
    if (!dialog) return;
    if (settings?.open) await closeAnimatedDialog(settings);
    watchNotificationManagementState = readWatchNotificationManagement();
    renderWatchNotificationManagementDialog();
    if (!dialog.open) {
      dialog.showModal();
      syncNativeBackState();
    }
  }

  async function closeWatchNotificationManagement(returnToSettings = true) {
    const dialog = $("watch-notification-management-dialog");
    if (dialog?.open) await closeAnimatedDialog(dialog);
    if (returnToSettings) openWatchFeatureSettings();
  }

  const WATCH_BATTERY_DEFAULTS = {
    phone_low_to_watch: false,
    phone_low_threshold: 20,
    phone_full_to_watch: false,
    watch_low_to_phone: false,
    watch_low_threshold: 20,
    watch_full_to_phone: false,
    watch_charge_threshold: 100,
    notification_access: false,
  };

  let watchBatteryAlertState = { ...WATCH_BATTERY_DEFAULTS };

  function normalizeWatchBatteryAlerts(parsed) {
    const clamp = (value, min, max, fallback) => {
      const number = Number(value);
      return Number.isFinite(number) ? Math.max(min, Math.min(max, number)) : fallback;
    };
    return {
      phone_low_to_watch: Boolean(parsed?.phone_low_to_watch),
      phone_low_threshold: clamp(parsed?.phone_low_threshold, 1, 80, 20),
      phone_full_to_watch: Boolean(parsed?.phone_full_to_watch),
      watch_low_to_phone: Boolean(parsed?.watch_low_to_phone),
      watch_low_threshold: clamp(parsed?.watch_low_threshold, 1, 80, 20),
      watch_full_to_phone: Boolean(parsed?.watch_full_to_phone),
      watch_charge_threshold: clamp(parsed?.watch_charge_threshold, 60, 100, 100),
      notification_access: parsed?.notification_access !== false,
    };
  }

  function readWatchBatteryAlerts() {
    try {
      let raw = null;
      if (typeof window.__panelNative?.watchBatteryAlerts === "function") {
        raw = window.__panelNative.watchBatteryAlerts();
      } else {
        raw = localStorage.getItem("watch_battery_alerts");
      }
      return normalizeWatchBatteryAlerts(raw ? JSON.parse(raw) : null);
    } catch (_) {
      return { ...WATCH_BATTERY_DEFAULTS };
    }
  }

  function persistWatchBatteryAlerts() {
    const payload = JSON.stringify({
      phone_low_to_watch: watchBatteryAlertState.phone_low_to_watch,
      phone_low_threshold: watchBatteryAlertState.phone_low_threshold,
      phone_full_to_watch: watchBatteryAlertState.phone_full_to_watch,
      watch_low_to_phone: watchBatteryAlertState.watch_low_to_phone,
      watch_low_threshold: watchBatteryAlertState.watch_low_threshold,
      watch_full_to_phone: watchBatteryAlertState.watch_full_to_phone,
      watch_charge_threshold: watchBatteryAlertState.watch_charge_threshold,
    });
    try {
      if (typeof window.__panelNative?.setWatchBatteryAlerts === "function") {
        return window.__panelNative.setWatchBatteryAlerts(payload) === true;
      }
      localStorage.setItem("watch_battery_alerts", payload);
      return true;
    } catch (_) {
      return false;
    }
  }

  function renderWatchBatteryAlertsSummary(useCurrentState = false) {
    const status = $("watch-battery-alerts-status");
    if (!status) return;
    const view = useCurrentState ? watchBatteryAlertState : readWatchBatteryAlerts();
    const enabled = [
      view.phone_low_to_watch,
      view.phone_full_to_watch,
      view.watch_low_to_phone,
      view.watch_full_to_phone,
    ].filter(Boolean).length;
    status.textContent = enabled === 0
      ? "全部关闭"
      : `已开启 ${enabled} 项低电量或满电提醒`;
  }

  function renderWatchBatteryAlertsDialog() {
    const state = watchBatteryAlertState;
    document.querySelectorAll("[data-watch-battery-switch]").forEach((button) => {
      button.setAttribute(
        "aria-checked",
        String(Boolean(state[button.dataset.watchBatterySwitch])),
      );
    });
    const sliders = [
      {
        input: "watch-battery-phone-low-threshold",
        output: "watch-battery-phone-low-value",
        key: "phone_low_threshold",
        toggle: "phone_low_to_watch",
      },
      {
        input: "watch-battery-watch-low-threshold",
        output: "watch-battery-watch-low-value",
        key: "watch_low_threshold",
        toggle: "watch_low_to_phone",
      },
      {
        input: "watch-battery-watch-charge-threshold",
        output: "watch-battery-watch-charge-value",
        key: "watch_charge_threshold",
        toggle: "watch_full_to_phone",
      },
    ];
    for (const slider of sliders) {
      const input = $(slider.input);
      const output = $(slider.output);
      if (input) {
        input.value = String(state[slider.key]);
        input.disabled = !state[slider.toggle];
      }
      if (output) output.textContent = `${state[slider.key]}%`;
    }
    const note = $("watch-battery-notification-note");
    if (note) {
      note.textContent = state.notification_access
        ? "手机通知权限已允许。设备提醒手机会由本应用直接发送系统通知，不依赖华为运动健康。"
        : "尚未允许 Health Panel 发送系统通知；设备低电量或充电提醒暂时不会在手机显示。";
    }
    renderWatchBatteryAlertsSummary(true);
  }

  function updateWatchBatteryAlert(changes, persist = true) {
    watchBatteryAlertState = { ...watchBatteryAlertState, ...changes };
    if (persist && !persistWatchBatteryAlerts()) {
      const retainedAccess = watchBatteryAlertState.notification_access;
      watchBatteryAlertState = readWatchBatteryAlerts();
      watchBatteryAlertState.notification_access =
        watchBatteryAlertState.notification_access && retainedAccess;
      showToast("电量提醒设置未能保存");
    }
    renderWatchBatteryAlertsDialog();
  }

  async function openWatchBatteryAlerts() {
    const settings = $("watch-feature-settings-dialog");
    const dialog = $("watch-battery-alerts-dialog");
    if (!dialog) return;
    if (settings?.open) await closeAnimatedDialog(settings);
    watchBatteryAlertState = readWatchBatteryAlerts();
    renderWatchBatteryAlertsDialog();
    if (!dialog.open) {
      dialog.showModal();
      syncNativeBackState();
    }
  }

  async function closeWatchBatteryAlerts(returnToSettings = true) {
    const dialog = $("watch-battery-alerts-dialog");
    if (dialog?.open) await closeAnimatedDialog(dialog);
    if (returnToSettings) openWatchFeatureSettings();
  }

  let pendingSourceMode = null;
  let sourceModeSwitching = false;

  function renderTopWatchBattery(independent, background = null) {
    const indicator = $("mobile-watch-battery");
    const value = $("mobile-watch-battery-value");
    if (!indicator || !value) return;
    indicator.classList.toggle("hidden", !independent);
    indicator.classList.remove("is-high", "is-medium", "is-low");
    if (!independent) {
      indicator.setAttribute("aria-label", "尚未读取设备电量");
      indicator.removeAttribute("title");
      return;
    }
    const raw = Number(background?.last_battery);
    const valid = Number.isFinite(raw) && raw >= 0 && raw <= 100;
    const percent = valid ? Math.round(raw) : null;
    value.textContent = valid ? String(percent) : "--";
    if (valid) {
      indicator.classList.add(
        percent >= 60 ? "is-high" : (percent >= 21 ? "is-medium" : "is-low"),
      );
    }
    const label = valid ? `设备电量 ${percent}%` : "尚未读取设备电量";
    indicator.setAttribute("aria-label", label);
    indicator.setAttribute("title", label);
  }

  function renderTopSyncStatus() {
    const independent = Boolean(localSyncState.independent);
    const background = independent ? readWatchBackgroundStatus() : null;
    renderTopWatchBattery(independent, background);
    const syncIso = overviewCache?.sync_status?.sync_meta?.last_synced_iso || "";
    const shortSync = syncIso ? syncIso.slice(5, 16).replace("T", " ") : "本地";
    const syncing = Boolean(localSyncState.busy || sourceModeSwitching);
    const failed = Boolean(!syncing && localSyncState.error && overviewCache?.empty);
    const modeLabel = independent ? "互联" : "本地";
    const label = modeLabel;
    const description = syncing
      ? (localSyncState.message || "正在同步本应用数据")
      : (independent
        ? "当前为互联模式，点击切换到本地模式"
        : "当前为本地模式，点击切换到互联模式");
    const pill = $("mobile-sync-pill");
    if (pill) {
      pill.classList.toggle("is-syncing", syncing);
      pill.classList.toggle("is-error", failed);
      pill.classList.toggle("is-linked", independent && !failed);
      pill.setAttribute("aria-label", description);
      pill.title = description;
    }
    const mobileText = $("mobile-sync-text");
    if (mobileText && mobileText.textContent !== label) mobileText.textContent = label;
    const sidebarText = $("sidebar-sync-text");
    if (sidebarText) {
      const next = syncing ? (localSyncState.short_label || "同步中") : `${modeLabel}模式`;
      if (sidebarText.textContent !== next) sidebarText.textContent = next;
    }
    renderSummarySyncFailure();
  }

  function sourceModeConfirmation(mode) {
    if (mode === "independent") {
      return {
        title: "切换到互联模式？",
        text: "互联模式显示由本应用直接连接设备取得的健康数据。已有离线数据、导入记录和华为运动健康同步结果都会保留，不会被删除。",
        confirm: "切换到互联",
        success: "已切换到互联模式",
      };
    }
    return {
      title: "切换到本地模式？",
      text: "本地模式恢复原有数据来源，可继续读取离线数据或从华为运动健康同步。系统蓝牙配对和互联模式保留的设备绑定不会被解除。",
      confirm: "切换到本地",
      success: "已切换到本地模式",
    };
  }

  function requestSourceModeSwitch(mode) {
    if (localSyncState.busy && localSyncState.sync_trigger === "history") {
      showToast("正在补全历史数据，请稍后再切换");
      return;
    }
    if (sourceModeSwitching) {
      showToast("正在切换数据模式，请稍后再试");
      return;
    }
    const nextMode = mode === "independent" ? "independent" : "legacy";
    if (nextMode === (localSyncState.independent ? "independent" : "legacy")) return;
    const dialog = $("source-mode-confirm-dialog");
    if (!dialog) return;
    pendingSourceMode = nextMode;
    const copy = sourceModeConfirmation(nextMode);
    if (localSyncState.busy || silentWatchSyncActive) {
      copy.text += " 当前正在进行的下拉同步会先停止。";
    }
    $("source-mode-confirm-title").textContent = copy.title;
    $("source-mode-confirm-text").textContent = copy.text;
    $("source-mode-confirm-ok").textContent = copy.confirm;
    if (!dialog.open) {
      dialog.showModal();
      syncNativeBackState();
    }
  }

  async function closeSourceModeConfirmation() {
    pendingSourceMode = null;
    const dialog = $("source-mode-confirm-dialog");
    if (dialog?.open) await closeAnimatedDialog(dialog);
  }

  async function confirmSourceModeSwitch() {
    const target = pendingSourceMode;
    if (!target || sourceModeSwitching) return;
    pendingSourceMode = null;
    const dialog = $("source-mode-confirm-dialog");
    sourceModeSwitching = true;
    const copy = sourceModeConfirmation(target);
    renderTopSyncStatus();
    try {
      await stopSyncsForModeSwitch();
      if (dialog?.open) await closeAnimatedDialog(dialog);
      const state = await apiJson(
        `/api/v1/local/data-source?mode=${encodeURIComponent(target)}`,
        { method: "POST" },
      );
      window.__onLocalSyncStatus(state);
      await refreshDashboardAfterSync();
      if (overviewCache?.empty) renderEmptySyncCard();
      showToast(copy.success);
    } catch (err) {
      showToast(err?.message || "无法切换数据模式");
      try {
        window.__onLocalSyncStatus(await apiJson("/api/v1/local/sync-status"));
      } catch (_) {}
    } finally {
      sourceModeSwitching = false;
      renderLocalSyncUI();
    }
  }

  function renderLocalSyncUI() {
    const history = localSyncState.sync_trigger === "history";
    $("watch-history")?.classList.toggle("hidden",
      !localSyncState.independent || typeof window.__panelNative?.completeWatchHistory !== "function");
    const historyStatus = $("watch-history-status");
    if (historyStatus) {
      historyStatus.textContent = history ? localSyncState.message : "";
    }
    for (const id of ["watch-history-sync"]) {
      if ($(id)) $(id).disabled = Boolean(localSyncState.busy || sourceModeSwitching);
    }
    $("local-auto-sync-card")?.classList.toggle("hidden", localSyncState.independent);
    $("local-check-watch-btn")?.classList.toggle("hidden",
      !localSyncState.independent || typeof window.__panelNative?.beginWatchConnectSync !== "function");
    $("more-onboarding-btn")?.parentElement?.classList.toggle("hidden", localSyncState.independent);
    document.querySelectorAll("#more-source-segmented .seg-btn").forEach((button) => {
      const active = button.dataset.sourceMode === (localSyncState.independent ? "independent" : "legacy");
      button.classList.toggle("active", active);
      button.setAttribute("aria-pressed", String(active));
      button.disabled = typeof window.__panelNative?.vibrate !== "function";
    });
    document.querySelectorAll("#more-autosync-segmented .seg-btn").forEach((b) => {
      const want = localSyncState.auto_sync_on_open ? "1" : "0";
      const selected = b.dataset.autosyncVal === want;
      b.classList.toggle("active", selected);
      b.setAttribute("aria-pressed", String(selected));
      b.disabled = Boolean(localSyncState.busy);
    });

    if ($("local-key-status")) {
      $("local-key-status").textContent = localSyncState.has_cached_key ? "已安全缓存" : "尚未缓存（同步时自动获取）";
    }
    const statusMsg = $("local-sync-status-msg");
    const issues = Array.isArray(localSyncState.research_issues) ? localSyncState.research_issues : [];
    if (statusMsg) {
      statusMsg.textContent = localSyncState.message || "准备就绪";
      statusMsg.classList.toggle("is-expandable", issues.length > 0);
      if (issues.length) {
        statusMsg.setAttribute("role", "button");
        statusMsg.tabIndex = 0;
        statusMsg.setAttribute("aria-expanded", String(researchIssuesExpanded));
      } else {
        statusMsg.removeAttribute("role");
        statusMsg.removeAttribute("tabindex");
        statusMsg.removeAttribute("aria-expanded");
      }
    }
    const issueBox = $("local-research-issues");
    if (issueBox) {
      issueBox.classList.toggle("hidden", !(issues.length && researchIssuesExpanded));
      issueBox.innerHTML = issues.map((issue) => `
        <div class="research-issue-item">
          <strong>${escapeHtml(issue.label || issue.name || "研究数据源")}</strong>
          <span>${escapeHtml([issue.reason || "暂时无法读取", issue.name].filter(Boolean).join(" · "))}</span>
        </div>`).join("");
    }
    if ($("local-sync-now-btn")) {
      $("local-sync-now-btn").disabled = Boolean(localSyncState.busy);
      $("local-sync-now-btn").textContent = localSyncState.busy ? (localSyncState.short_label || "同步中…") : "立即同步";
    }
    if ($("local-rekey-btn")) {
      $("local-rekey-btn").disabled = Boolean(localSyncState.busy);
    }
    if ($("local-open-hwh-btn")) {
      $("local-open-hwh-btn").classList.toggle(
        "hidden",
        !(localSyncState.needs_huawei_health && localSyncState.can_launch_huawei_health)
      );
    }

    renderTopSyncStatus();
    const shortSync = overviewCache?.sync_status?.sync_meta?.last_synced_iso
      ?.slice(5, 16)
      .replace("T", " ") || "本地";
    if ($("summary-sync-tag")) {
      $("summary-sync-tag").textContent = localSyncState.busy
        ? (localSyncState.message || "正在同步…")
        : `最新同步 ${shortSync}`;
    }
    if (overviewCache?.empty) {
      renderEmptySyncCard();
    }
    renderOnboardingLiveStatus();
    renderWatchFeaturePreferences();
  }

  function flushPendingDashboardRefresh() {
    if (activeCt || restoringNavigation || !dashboardRefreshPending) return;
    dashboardRefreshPending = false;
    queueMicrotask(refreshDashboardAfterSync);
  }

  async function refreshDashboardAfterSync() {
    if (activeCt || restoringNavigation) {
      dashboardRefreshPending = true;
      return "deferred";
    }
    try {
      if (!(await loadOverview(30, { afterSync: true }))) return "deferred";
      const route = navigationRoute;
      if (currentTab === "workouts") {
        await loadWorkouts(currentSportFilter, { skipDetail: route.view === "workout" || route.view === "overlay" });
      } else if (currentTab === "browse") {
        await loadDaySnapshot(selectedDay);
      }
      if (activeCt || restoringNavigation) {
        dashboardRefreshPending = true;
        return "deferred";
      }
      if (route !== navigationRoute) return "deferred";
      if (allHealthOpen && overviewCache) renderAllHealthView(overviewCache);
      if (detailState) await fetchAndRenderMetricDetail({ keepDisplay: true });
      else if (proInsightsOpen) await fetchAndRenderProInsights();
      else if (route.view === "workout" && route.workoutId) await loadWorkoutDetail(route.workoutId);
      return "refreshed";
    } catch (_) {
      return "failed";
    }
  }

  window.__onWatchPanelForeground = function () {
    // A fresh WebView already loads the overview during initialization.
    if (overviewCache && localSyncState.independent && !silentWatchSyncActive && !sourceModeSwitching) {
      return refreshDashboardAfterSync();
    }
  };

  window.__onLocalSyncStatus = function (st) {
    if (!st || typeof st !== "object") return;
    if (Number(st.revision || 0) < Number(localSyncState.revision || 0) ||
        Number(st.event_seq || 0) < Number(localSyncState.event_seq || 0)) return;
    localSyncState = { ...localSyncState, ...st };
    if (!localSyncState.independent && !localSyncState.busy) {
      if (localSyncState.error) {
        saveLegacySummarySyncFailure(localSyncState.message);
      } else if (["updated", "partial", "unchanged"].includes(localSyncState.sync_result)) {
        saveLegacySummarySyncFailure("");
      }
    }
    const rev = Number(localSyncState.revision || 0);
    const eventSeq = Number(localSyncState.event_seq || 0);
    if (lastLocalRevision < 0) {
      lastLocalRevision = rev;
    } else if (rev > lastLocalRevision && !localSyncState.busy) {
      lastLocalRevision = rev;
      refreshDashboardAfterSync();
    }
    const ptrActiveForSync = Boolean(ptrController?.isBusyUi());
    if (localSyncState.busy) {
      ptrController?.onSyncProgress(localSyncState);
    }
    if (lastLocalEventSeq < 0) {
      lastLocalEventSeq = eventSeq;
    } else if (eventSeq > lastLocalEventSeq && !localSyncState.busy) {
      lastLocalEventSeq = eventSeq;
      ptrController?.onSyncFinished(localSyncState);
    }
    if (!localSyncState.busy && localSyncState.message) {
      const suppressAutoToast = !localSyncState.error && (
        localSyncState.sync_trigger === "auto" ||
        String(localSyncState.message || "").startsWith("已自动同步")
      );
      const suppressPtrToast = ptrActiveForSync && !localSyncState.error && localSyncState.sync_result === "unchanged";
      const toastKey = `${eventSeq}|${rev}|${Boolean(localSyncState.error)}|${localSyncState.message}`;
      if (toastKey !== lastLocalToastKey) {
        lastLocalToastKey = toastKey;
        if (!localSyncState.error && !suppressPtrToast && !suppressAutoToast) {
          showToast(localSyncState.message);
        }
      }
    }
    renderLocalSyncUI();
    if (!localSyncState.busy) resumeSecondaryPreload();
  };

  async function startOfflinePanel() {
    syncNativeTheme(getThemeMode());
    showAppShell();
    // Keep the native launch surface visible until WebView has painted the shell,
    // then let it fade out instead of exposing a blank frame during script startup.
    requestAnimationFrame(() => requestAnimationFrame(() => {
      window.__panelNative?.notifyPanelReady?.();
    }));
    try {
      const [statusRes, overviewRes] = await Promise.allSettled([
        apiJson("/api/v1/local/sync-status"),
        loadOverview(30),
      ]);
      if (statusRes.status === "fulfilled") {
        window.__onLocalSyncStatus(statusRes.value);
      }
      if (overviewRes.status === "rejected") {
        overviewCache = { empty: true };
        $("app-shell").classList.add("offline-empty");
        renderEmptySyncCard();
      }
    } catch (_) {
      overviewCache = { empty: true };
      $("app-shell").classList.add("offline-empty");
      renderEmptySyncCard();
    }
    try {
      if (localStorage.getItem(ONBOARDING_KEY) !== "1") {
        requestAnimationFrame(() => openOnboardingGuide(false));
      }
    } catch (_) {}
  }

  $("sidebar-logout-btn").addEventListener("click", openLocalImport);
  $("more-logout-btn").addEventListener("click", openLocalImport);
  $("more-clear-btn")?.addEventListener("click", clearLocalDatabase);
  $("more-onboarding-btn")?.addEventListener("click", () => openOnboardingGuide(true));
  $("onboarding-primary-btn")?.addEventListener("click", () => {
    if (localSyncState.independent) {
      const shouldConnect = Boolean(overviewCache?.empty);
      closeOnboardingGuide(true);
      if (shouldConnect) openWatchConnectSync();
      return;
    }
    const shouldSync = Boolean(overviewCache?.empty && !localSyncState.busy);
    closeOnboardingGuide(true);
    if (shouldSync) triggerLocalSync(false, "manual");
  });
  $("onboarding-skip-btn")?.addEventListener("click", () => closeOnboardingGuide(true));
  $("onboarding-open-hwh-btn")?.addEventListener("click", openHuaweiHealthApp);
  $("onboarding-dialog")?.addEventListener("cancel", (e) => {
    e.preventDefault();
    closeOnboardingGuide(true);
  });
  $("onboarding-dialog")?.addEventListener("click", (e) => {
    if (e.target === $("onboarding-dialog")) closeOnboardingGuide(true);
  });
  $("local-sync-status-msg")?.addEventListener("click", () => {
    if (!(Array.isArray(localSyncState.research_issues) && localSyncState.research_issues.length)) return;
    researchIssuesExpanded = !researchIssuesExpanded;
    renderLocalSyncUI();
  });
  $("local-sync-status-msg")?.addEventListener("keydown", (event) => {
    if (event.key !== "Enter" && event.key !== " ") return;
    if (!(Array.isArray(localSyncState.research_issues) && localSyncState.research_issues.length)) return;
    event.preventDefault();
    event.currentTarget.click();
  });
  $("local-sync-now-btn")?.addEventListener("click", () => triggerLocalSync(false, "manual"));
  $("local-rekey-btn")?.addEventListener("click", () => triggerLocalSync(true, "manual"));
  $("local-open-hwh-btn")?.addEventListener("click", openHuaweiHealthApp);
  $("watch-history-sync")?.addEventListener("click", () => window.__panelNative?.completeWatchHistory(false));
  $("local-check-watch-btn")?.addEventListener("click", openWatchConnectSync);
  $("watch-connect-sync-close")?.addEventListener("click", closeWatchConnectSync);
  $("watch-connect-sync-retry")?.addEventListener("click", retryWatchConnectSync);
  $("watch-connect-sync-rebind")?.addEventListener("click", rebindWatchConnectSync);
  $("watch-connect-sync-dialog")?.addEventListener("cancel", (event) => {
    event.preventDefault();
    closeWatchConnectSync();
  });
  $("watch-connect-sync-dialog")?.addEventListener("click", (event) => {
    if (event.target === $("watch-connect-sync-dialog")) closeWatchConnectSync();
  });
  $("watch-feature-settings-open")?.addEventListener("click", openWatchFeatureSettings);
  $("watch-feature-settings-close")?.addEventListener("click", closeWatchFeatureSettings);
  document.querySelectorAll("[data-watch-help-open]").forEach((button) => {
    const title = button.closest(".ai-settings-row")?.querySelector(".row-title");
    if (title) {
      title.classList.add("has-help-trigger");
      if (button.parentElement !== title) title.append(button);
    }
    button.setAttribute("aria-expanded", "false");
    button.setAttribute("aria-controls", "watch-feature-help-popover");
    button.addEventListener("click", () => {
      openWatchFeatureHelp(button.dataset.watchHelpOpen, button);
    });
  });
  $("watch-feature-help-popover")?.addEventListener("toggle", (event) => {
    if (event.newState !== "closed") return;
    watchFeatureHelpAnchor?.setAttribute("aria-expanded", "false");
    watchFeatureHelpAnchor = null;
  });
  $("watch-feature-settings-dialog")
    ?.querySelector(".ai-modal-scroll")
    ?.addEventListener("scroll", closeWatchFeatureHelp, { passive: true });
  window.addEventListener("resize", closeWatchFeatureHelp, { passive: true });
  $("watch-notification-permission-later")?.addEventListener(
    "click",
    finishWatchNotificationPermissionPrompt,
  );
  $("watch-notification-permission-continue")?.addEventListener(
    "click",
    continueWatchNotificationPermission,
  );
  $("watch-notification-permission-dialog")?.addEventListener("cancel", (event) => {
    event.preventDefault();
    finishWatchNotificationPermissionPrompt();
  });
  $("watch-notification-permission-dialog")?.addEventListener("click", (event) => {
    if (event.target === $("watch-notification-permission-dialog")) {
      finishWatchNotificationPermissionPrompt();
    }
  });
  $("watch-interop-permission-later")?.addEventListener("click", () => {
    finishWatchInteropPermissionIntro(false);
  });
  $("watch-interop-permission-continue")?.addEventListener("click", () => {
    finishWatchInteropPermissionIntro(true);
  });
  $("watch-interop-permission-dialog")?.addEventListener("cancel", (event) => {
    event.preventDefault();
    finishWatchInteropPermissionIntro(false);
  });
  $("watch-interop-permission-dialog")?.addEventListener("click", (event) => {
    if (event.target === $("watch-interop-permission-dialog")) {
      finishWatchInteropPermissionIntro(false);
    }
  });
  document.addEventListener("click", (event) => {
    if (event.target?.closest?.(".watch-feature-help-btn")) return;
    const row = event.target?.closest?.("[data-platform-capability]");
    if (!row) return;
    const capability = row.dataset.platformCapability;
    if (supportsWatchPlatformCapability(capability)) return;
    event.preventDefault();
    event.stopImmediatePropagation();
    showToast(watchPlatformUnavailableMessage(capability));
  }, true);
  document.addEventListener("click", (event) => {
    if (event.target?.closest?.(".watch-feature-help-btn")) return;
    const row = event.target?.closest?.("[data-device-capability]");
    if (!row) return;
    const capability = row.dataset.deviceCapability;
    if (supportsWatchDeviceCapability(capability)) return;
    event.preventDefault();
    event.stopImmediatePropagation();
    showToast(watchDeviceUnavailableMessage(capability));
  }, true);
  $("huawei-health-control-toggle")?.addEventListener("click", toggleHuaweiHealthControl);
  $("watch-keep-alive-request")?.addEventListener("click", openWatchKeepAliveConfirm);
  $("watch-keepalive-confirm-cancel")?.addEventListener("click", closeWatchKeepAliveConfirm);
  $("watch-keepalive-step-battery")?.addEventListener("click", requestWatchKeepAliveBattery);
  $("watch-keepalive-step-application")?.addEventListener(
    "click",
    openWatchKeepAliveApplicationSettings,
  );
  $("watch-keepalive-confirm-dialog")?.addEventListener("cancel", (event) => {
    event.preventDefault();
    closeWatchKeepAliveConfirm();
  });
  $("watch-keepalive-confirm-dialog")?.addEventListener("click", (event) => {
    if (event.target === $("watch-keepalive-confirm-dialog")) closeWatchKeepAliveConfirm();
  });
  $("watch-diagnostic-export")?.addEventListener("click", exportWatchDiagnostics);
  $("lsposed-scope-reload")?.addEventListener("click", reloadLsposedScopes);
  $("watch-compatibility-open")?.addEventListener("click", openWatchCompatibilityDetails);
  $("watch-device-image-pick")?.addEventListener("click", pickWatchDeviceSpaceImage);
  $("watch-device-image-reset")?.addEventListener("click", resetWatchDeviceSpaceImage);
  $("watch-compatibility-close")?.addEventListener(
    "click",
    () => closeWatchCompatibilityDetails(true),
  );
  $("watch-compatibility-dialog")?.addEventListener("cancel", (event) => {
    event.preventDefault();
    closeWatchCompatibilityDetails();
  });
  $("watch-compatibility-dialog")?.addEventListener("click", (event) => {
    if (event.target === $("watch-compatibility-dialog")) closeWatchCompatibilityDetails();
  });
  $("watch-notification-apps-open")?.addEventListener("click", openWatchNotificationApps);
  $("watch-notification-reminder-mode-open")?.addEventListener(
    "click",
    openWatchNotificationReminderMode,
  );
  $("watch-notification-reminder-mode-close")?.addEventListener(
    "click",
    () => closeWatchNotificationReminderMode(true),
  );
  $("watch-notification-reminder-mode-dialog")?.addEventListener("cancel", (event) => {
    event.preventDefault();
    closeWatchNotificationReminderMode(true);
  });
  $("watch-notification-reminder-mode-dialog")?.addEventListener("click", (event) => {
    if (event.target === $("watch-notification-reminder-mode-dialog")) {
      closeWatchNotificationReminderMode(true);
    }
  });
  document.querySelectorAll("[data-watch-reminder-mode]").forEach((button) => {
    button.addEventListener("click", () => {
      const mode = button.dataset.watchReminderMode;
      if (mode !== "simultaneous" && mode !== "single_device") return;
      watchNotificationReminderMode = mode;
      if (!persistWatchNotificationReminderMode()) {
        watchNotificationReminderMode = readWatchNotificationReminderMode();
        showToast("提醒模式设置未能保存");
      }
      renderWatchNotificationReminderModeDialog();
      renderWatchNotificationReminderModeSummary(true);
    });
  });
  $("watch-notification-management-open")?.addEventListener(
    "click",
    openWatchNotificationManagement,
  );
  $("watch-notification-management-close")?.addEventListener(
    "click",
    () => closeWatchNotificationManagement(true),
  );
  $("watch-notification-management-dialog")?.addEventListener("cancel", (event) => {
    event.preventDefault();
    closeWatchNotificationManagement(true);
  });
  $("watch-notification-management-dialog")?.addEventListener("click", (event) => {
    if (event.target === $("watch-notification-management-dialog")) {
      closeWatchNotificationManagement(true);
    }
  });
  document.querySelectorAll("[data-watch-notification-rule]").forEach((button) => {
    button.addEventListener("click", () => {
      const key = button.dataset.watchNotificationRule;
      if (!(key in WATCH_NOTIFICATION_MANAGEMENT_DEFAULTS)) return;
      updateWatchNotificationManagement({
        [key]: !watchNotificationManagementState[key],
      });
    });
  });
  $("watch-notification-burst-window")?.addEventListener("input", (event) => {
    const seconds = Math.max(1, Math.min(300, Number(event.currentTarget.value) || 10));
    updateWatchNotificationManagement({ burst_window_sec: seconds }, false);
  });
  $("watch-notification-burst-window")?.addEventListener("change", (event) => {
    const seconds = Math.max(1, Math.min(300, Number(event.currentTarget.value) || 10));
    updateWatchNotificationManagement({ burst_window_sec: seconds });
  });
  $("watch-battery-alerts-open")?.addEventListener("click", openWatchBatteryAlerts);
  $("watch-battery-alerts-close")?.addEventListener(
    "click",
    () => closeWatchBatteryAlerts(true),
  );
  $("watch-battery-alerts-dialog")?.addEventListener("cancel", (event) => {
    event.preventDefault();
    closeWatchBatteryAlerts(true);
  });
  $("watch-battery-alerts-dialog")?.addEventListener("click", (event) => {
    if (event.target === $("watch-battery-alerts-dialog")) {
      closeWatchBatteryAlerts(true);
    }
  });
  document.querySelectorAll("[data-watch-battery-switch]").forEach((button) => {
    button.addEventListener("click", () => {
      const key = button.dataset.watchBatterySwitch;
      if (!(key in WATCH_BATTERY_DEFAULTS)) return;
      updateWatchBatteryAlert({ [key]: !watchBatteryAlertState[key] });
    });
  });
  const watchBatterySliders = [
    ["watch-battery-phone-low-threshold", "phone_low_threshold", 1, 80],
    ["watch-battery-watch-low-threshold", "watch_low_threshold", 1, 80],
    ["watch-battery-watch-charge-threshold", "watch_charge_threshold", 60, 100],
  ];
  for (const [id, key, min, max] of watchBatterySliders) {
    const input = $(id);
    if (!input) continue;
    const readValue = () => Math.max(min, Math.min(max, Number(input.value) || min));
    input.addEventListener("input", () => {
      updateWatchBatteryAlert({ [key]: readValue() }, false);
    });
    input.addEventListener("change", () => {
      updateWatchBatteryAlert({ [key]: readValue() });
    });
  }
  $("watch-game-flashback-open")?.addEventListener("click", openWatchGameFlashback);
  $("watch-game-flashback-close")?.addEventListener(
    "click",
    () => closeWatchGameFlashback(true),
  );
  $("watch-game-flashback-dialog")?.addEventListener("cancel", (event) => {
    event.preventDefault();
    closeWatchGameFlashback(true);
  });
  $("watch-game-flashback-dialog")?.addEventListener("click", (event) => {
    if (event.target === $("watch-game-flashback-dialog")) {
      closeWatchGameFlashback(true);
    }
  });
  document.querySelector("[data-watch-game-flashback-enabled]")?.addEventListener(
    "click",
    () => {
      if (!watchFeaturePlatformSupported("game_flashback")) {
        showToast(watchPlatformUnavailableMessage("live_window"));
        return;
      }
      const enabled = !watchGameFlashbackState.enabled;
      if (!persistWatchFeaturePreference("game_flashback", enabled)) {
        showToast("游戏闪回开关未能保存");
        return;
      }
      watchGameFlashbackState = { ...watchGameFlashbackState, enabled };
      if (typeof window.__panelNative?.watchGameFlashbackSettings !== "function") {
        localStorage.setItem(
          "watch_game_flashback",
          JSON.stringify(watchGameFlashbackState),
        );
      }
      renderWatchGameFlashbackDialog();
      renderWatchFeaturePreferences();
    },
  );
  $("watch-game-flashback-lead")?.addEventListener("input", (event) => {
    const seconds = Math.max(
      0,
      Math.min(300, Math.round(Number(event.currentTarget.value) || 0)),
    );
    updateWatchGameFlashback({ lead_seconds: seconds }, false);
  });
  $("watch-game-flashback-lead")?.addEventListener("change", (event) => {
    const seconds = Math.max(
      0,
      Math.min(300, Math.round(Number(event.currentTarget.value) || 0)),
    );
    updateWatchGameFlashback({ lead_seconds: seconds });
  });
  $("watch-wifi-open")?.addEventListener("click", openWatchWifi);
  $("watch-wifi-close")?.addEventListener("click", () => closeWatchWifi(true));
  $("watch-wifi-dialog")?.addEventListener("cancel", (event) => {
    event.preventDefault();
    closeWatchWifi(true);
  });
  $("watch-wifi-dialog")?.addEventListener("click", (event) => {
    if (event.target === $("watch-wifi-dialog")) closeWatchWifi(true);
  });
  document.querySelector("[data-watch-wifi-enabled]")?.addEventListener("click", () => {
    const enabled = !watchWifiState.enabled;
    if (!persistWatchFeaturePreference("wifi_sync", enabled)) {
      showToast("Wi-Fi 同步开关未能保存");
      return;
    }
    watchWifiState = { ...watchWifiState, enabled };
    renderWatchWifiDialog();
    scheduleWatchWifiPolling();
    renderWatchFeaturePreferences();
  });
  $("watch-wifi-scan")?.addEventListener("click", () => {
    if (typeof window.__panelNative?.beginWatchWifiScan !== "function") return;
    if (window.__panelNative.beginWatchWifiScan() !== true) return;
    watchWifiState = {
      ...watchWifiState,
      scanning: true,
      phase: "scanning",
      message: "正在请求 Root 并读取已保存网络；密码只保留在本次内存中",
    };
    watchWifiSelected = new Set();
    renderWatchWifiDialog();
    scheduleWatchWifiPolling();
    setTimeout(refreshWatchWifiState, 500);
  });
  $("watch-wifi-network-list")?.addEventListener("click", (event) => {
    const button = event.target.closest?.("[data-watch-wifi-network]");
    if (!button || button.disabled) return;
    const id = button.dataset.watchWifiNetwork;
    if (!id) return;
    if (watchWifiSelected.has(id)) watchWifiSelected.delete(id);
    else watchWifiSelected.add(id);
    renderWatchWifiDialog();
  });
  $("watch-wifi-sync-selected")?.addEventListener("click", () => {
    if (watchWifiSelected.size === 0 ||
        typeof window.__panelNative?.syncWatchWifiNetworks !== "function") {
      return;
    }
    const accepted = window.__panelNative.syncWatchWifiNetworks(
      JSON.stringify([...watchWifiSelected]),
    );
    if (accepted !== true) {
      showToast("所选网络未能加入发送队列");
      return;
    }
    watchWifiSelected = new Set();
    showToast("已加入后台发送队列");
    renderWatchWifiDialog();
    setTimeout(refreshWatchWifiState, 350);
  });
  $("watch-wifi-clear-queue")?.addEventListener("click", () => {
    if (typeof window.__panelNative?.clearWatchWifiQueue !== "function") return;
    window.__panelNative.clearWatchWifiQueue();
    refreshWatchWifiState();
  });
  $("watch-sleep-link-open")?.addEventListener("click", openWatchSleepLink);
  $("watch-sleep-link-close")?.addEventListener(
    "click",
    () => closeWatchSleepLink(true),
  );
  $("watch-sleep-link-dialog")?.addEventListener("cancel", (event) => {
    event.preventDefault();
    closeWatchSleepLink(true);
  });
  $("watch-sleep-link-dialog")?.addEventListener("click", (event) => {
    if (event.target === $("watch-sleep-link-dialog")) closeWatchSleepLink(true);
  });
  document.querySelectorAll("[data-watch-sleep-switch]").forEach((button) => {
    button.addEventListener("click", () => {
      const key = button.dataset.watchSleepSwitch;
      if (!(key in WATCH_SLEEP_LINK_DEFAULTS)) return;
      const next = !watchSleepLinkState[key];
      updateWatchSleepLink({ [key]: next });
      if (key === "fall_asleep_enable_dnd" && next && !watchSleepLinkState.policy_access) {
        showToast("请先授予健康面板的免打扰控制权限");
        if (typeof window.__panelNative?.openWatchSleepPolicyAccess === "function") {
          window.__panelNative.openWatchSleepPolicyAccess();
        }
      }
      if (key === "fall_asleep_stop_video" && next && !watchSleepLinkState.media_access) {
        showToast("请先授予通知使用权，本应用才能识别正在播放的视频应用");
        if (typeof window.__panelNative?.openWatchSleepMediaAccess === "function") {
          window.__panelNative.openWatchSleepMediaAccess();
        }
      }
    });
  });
  $("watch-sleep-policy-open")?.addEventListener("click", () => {
    if (typeof window.__panelNative?.openWatchSleepPolicyAccess === "function") {
      window.__panelNative.openWatchSleepPolicyAccess();
    }
  });
  $("watch-sleep-media-open")?.addEventListener("click", () => {
    if (typeof window.__panelNative?.openWatchSleepMediaAccess === "function") {
      window.__panelNative.openWatchSleepMediaAccess();
    }
  });
  $("watch-sleep-video-apps-open")?.addEventListener("click", openWatchSleepVideoApps);
  $("watch-sleep-video-apps-close")?.addEventListener(
    "click",
    () => closeWatchSleepVideoApps(true),
  );
  $("watch-sleep-video-apps-dialog")?.addEventListener("cancel", (event) => {
    event.preventDefault();
    closeWatchSleepVideoApps(true);
  });
  $("watch-sleep-video-apps-dialog")?.addEventListener("click", (event) => {
    if (event.target === $("watch-sleep-video-apps-dialog")) {
      closeWatchSleepVideoApps(true);
    }
  });
  $("watch-sleep-video-app-search")?.addEventListener(
    "input",
    renderWatchSleepVideoAppsList,
  );
  $("watch-sleep-video-apps-clear")?.addEventListener("click", () => {
    updateWatchSleepLink({ custom_video_packages: [] });
    renderWatchSleepVideoAppsList();
  });
  window.addEventListener("focus", () => {
    if ($("watch-feature-settings-dialog")?.open) refreshHuaweiHealthControl(false);
    if ($("watch-feature-settings-dialog")?.open) refreshWatchKeepAlive();
    if ($("watch-feature-settings-dialog")?.open) refreshWatchDiagnosticSummary();
    if ($("watch-sleep-link-dialog")?.open) {
      watchSleepLinkState = readWatchSleepLink();
      watchSleepVideoCatalog = readWatchSleepVideoCatalog();
      renderWatchSleepLinkDialog();
    }
    if ($("watch-sleep-video-apps-dialog")?.open) loadWatchSleepVideoApps();
  });
  $("watch-notification-apps-close")?.addEventListener(
    "click",
    () => closeWatchNotificationApps(true),
  );
  $("watch-notification-apps-dialog")?.addEventListener("cancel", (event) => {
    event.preventDefault();
    closeWatchNotificationApps(true);
  });
  $("watch-notification-apps-dialog")?.addEventListener("click", (event) => {
    if (event.target === $("watch-notification-apps-dialog")) {
      closeWatchNotificationApps(true);
    }
  });
  $("watch-notification-apps-select-all")?.addEventListener("click", () => {
    watchNotificationAppsState = {
      ...watchNotificationAppsState,
      mode: "all",
      packages: [],
    };
    if (!persistWatchNotificationApps()) showToast("通知来源设置未能保存");
    renderWatchNotificationAppsList();
    renderWatchNotificationAppsSummary(true);
  });
  $("watch-notification-app-search")?.addEventListener(
    "input",
    renderWatchNotificationAppsList,
  );
  $("watch-notification-apps-clear")?.addEventListener("click", () => {
    watchNotificationAppsState = {
      ...watchNotificationAppsState,
      mode: "selected",
      packages: [],
    };
    if (!persistWatchNotificationApps()) showToast("通知来源设置未能保存");
    renderWatchNotificationAppsList();
    renderWatchNotificationAppsSummary(true);
  });
  $("watch-feature-settings-dialog")?.addEventListener("cancel", (event) => {
    event.preventDefault();
    closeWatchFeatureSettings();
  });
  $("watch-feature-settings-dialog")?.addEventListener("click", (event) => {
    if (event.target === $("watch-feature-settings-dialog")) closeWatchFeatureSettings();
  });
  $("watch-call-permissions-btn")?.addEventListener("click", () => {
    window.__panelNative?.requestWatchCallPermissions?.();
  });
  window.__onWatchCallPermissionResult = () => {
    renderWatchFeaturePreferences();
  };
  document.querySelectorAll("[data-watch-feature]").forEach((button) => {
    button.addEventListener("click", () => {
      const key = button.dataset.watchFeature;
      if (!watchFeaturePlatformSupported(key)) {
        showToast(
          watchPlatformUnavailableMessage(WATCH_COLOROS_FEATURE_CAPABILITIES[key]),
        );
        renderWatchPlatformCapabilities();
        return;
      }
      const next = button.getAttribute("aria-checked") !== "true";
      if (!persistWatchFeaturePreference(key, next)) {
        showToast("设置未能保存");
        return;
      }
      renderWatchFeaturePreferences();
      triggerHapticTick(8);
      setTimeout(renderWatchFeaturePreferences, 700);
    });
  });
  loadWatchFeaturePreferences();
  document.querySelectorAll("#more-source-segmented .seg-btn").forEach((button) => {
    button.addEventListener("click", () => requestSourceModeSwitch(button.dataset.sourceMode));
  });
  $("mobile-sync-pill")?.addEventListener("click", () => {
    requestSourceModeSwitch(localSyncState.independent ? "legacy" : "independent");
  });
  $("source-mode-confirm-cancel")?.addEventListener("click", closeSourceModeConfirmation);
  $("source-mode-confirm-ok")?.addEventListener("click", confirmSourceModeSwitch);
  $("source-mode-confirm-dialog")?.addEventListener("cancel", (event) => {
    event.preventDefault();
    closeSourceModeConfirmation();
  });
  $("source-mode-confirm-dialog")?.addEventListener("click", (event) => {
    if (event.target === $("source-mode-confirm-dialog")) closeSourceModeConfirmation();
  });
  $("summary-sync-tag")?.addEventListener("click", () => { if (!localSyncState.busy) triggerLocalSync(false, "manual"); });
  setInterval(() => {
    if (document.visibilityState === "visible") renderTopSyncStatus();
  }, 2000);
  document.addEventListener("visibilitychange", () => {
    if (document.visibilityState === "visible") renderTopSyncStatus();
  });
  document.querySelectorAll("#more-autosync-segmented .seg-btn").forEach((btn) => {
    btn.addEventListener("click", () => setAutoSyncOnOpen(btn.dataset.autosyncVal === "1"));
  });

  // -----------------------------------------------------------------------
  // 4-Tab Navigation + Detail View Stack
  // -----------------------------------------------------------------------

  function updateDockPosition(tab) {
    const idx = TAB_INDEX[tab] ?? 0;
    const ind = $("dock-indicator");
    if (ind) ind.style.setProperty("--active-idx", String(idx));
  }

  function setDockCompact(compact) {
    const dock = $("bottom-dock");
    if (!dock) return;
    dock.classList.toggle("dock-compact", Boolean(compact));
  }

  function activateBottomTab(targetTab) {
    markPreloadUserInput();
    if (!targetTab) return;
    setDockCompact(false);
    if (targetTab === "workouts") {
      $("workouts-layout")?.classList.remove("mobile-detail-open");
      $("app-shell")?.classList.remove("wo-detail-active");
    }
    switchTab(targetTab);
  }

  let lastDockDragAt = 0;
  function initBottomDockGesture() {
    const dockInner = document.querySelector(".bottom-dock-inner");
    const dock = $("bottom-dock") || dockInner;
    const ind = $("dock-indicator");
    if (!dock || !dockInner || !ind) return;

    let active = false;
    let activePointerId = null;
    let moved = false;
    let startX = 0;
    let startY = 0;
    let lastX = 0;
    let lastTime = 0;
    let startBtn = null;
    let stretch = 0;
    let settleAnimation;
    const reducedMotion = matchMedia("(prefers-reduced-motion: reduce)");
    let curFloatIdx = TAB_INDEX[currentTab] ?? 0;
    let lastHoverIdx = curFloatIdx;
    const dockBtns = [...dockInner.querySelectorAll(".bottom-tab-btn")];

    dock.addEventListener("pointerdown", (e) => {
      if (e.button !== undefined && e.button !== 0) return;
      if (active && activePointerId !== null) return;
      if ((activeCt && activeCt.opening) || restoringNavigation) return;
      active = true;
      activePointerId = e.pointerId;
      moved = false;
      startX = lastX = e.clientX;
      startY = e.clientY;
      lastTime = e.timeStamp;
      startBtn = e.target instanceof Element ? e.target.closest(".bottom-tab-btn") : null;
      stretch = 0;
      settleAnimation?.cancel();
      curFloatIdx = TAB_INDEX[currentTab] ?? 0;
      lastHoverIdx = Math.round(curFloatIdx);
    });

    dock.addEventListener("pointermove", (e) => {
      if (!active || e.pointerId !== activePointerId) return;
      const dx = Math.abs(e.clientX - startX);
      const dy = Math.abs(e.clientY - startY);
      if (!moved && dx > 14 && dx > dy) {
        moved = true;
        ind.classList.add("dragging");
        try {
          dock.setPointerCapture(e.pointerId);
        } catch (_) {}
      }
      if (!moved) return;
      const rect = dockInner.getBoundingClientRect();
      const rel = (e.clientX - rect.left) / Math.max(rect.width, 1);
      curFloatIdx = Math.max(0, Math.min(3, rel * 4 - 0.5));
      ind.style.setProperty("--active-idx", curFloatIdx.toFixed(3));
      const speed = Math.abs(e.clientX - lastX) / Math.max(8, e.timeStamp - lastTime);
      stretch = Math.min(.23, .07 + speed * .10);
      lastX = e.clientX;
      lastTime = e.timeStamp;
      ind.style.setProperty("--dock-stretch", stretch.toFixed(3));
      const hoverIdx = Math.max(0, Math.min(3, Math.round(curFloatIdx)));
      if (hoverIdx !== lastHoverIdx) {
        lastHoverIdx = hoverIdx;
        triggerHapticTick();
      }
      dockBtns.forEach((b, i) => b.classList.toggle("active", i === hoverIdx));
    });

    const endDrag = (e, cancelled) => {
      if (!active || e.pointerId !== activePointerId) return;
      active = false;
      activePointerId = null;
      try {
        if (dock.hasPointerCapture(e.pointerId)) {
          dock.releasePointerCapture(e.pointerId);
        }
      } catch (_) {}
      const releasedTransform = getComputedStyle(ind).transform;
      ind.classList.remove("dragging");

      if (moved) {
        lastDockDragAt = performance.now();
        const targetIdx = cancelled ? (TAB_INDEX[currentTab] ?? 0) : Math.max(0, Math.min(3, Math.round(curFloatIdx)));
        const targetTab = TAB_ORDER[targetIdx] || currentTab;
        updateDockPosition(targetTab);
        if (!reducedMotion.matches) {
          const at = (offset, x, y) => `translateX(${(targetIdx + offset) * 100}%) scale(${x},${y})`;
          const overshoot = Math.max(-.13, Math.min(.13, (targetIdx - curFloatIdx) * .28));
          settleAnimation = ind.animate([
            { transform: releasedTransform },
            { transform: at(overshoot, .94, 1.10), offset: .42 },
            { transform: at(-overshoot * .35, 1.035, .96), offset: .68 },
            { transform: at(0, 1, 1) },
          ], { duration: 420, easing: "cubic-bezier(.2,.68,.25,1)" });
        }
        dockBtns.forEach((b) => b.classList.toggle("active", b.dataset.tab === targetTab));
        if (!cancelled && targetTab !== currentTab) {
          activateBottomTab(targetTab);
        } else {
          setDockCompact(false);
          updateDockPosition(currentTab);
          dockBtns.forEach((b) => b.classList.toggle("active", b.dataset.tab === currentTab));
        }
      } else if (!cancelled && Math.abs(e.clientY - startY) < 48) {
        if ((activeCt && activeCt.opening) || restoringNavigation) return;
        const hitBtn = e.target instanceof Element ? e.target.closest(".bottom-tab-btn") : null;
        let targetTab = hitBtn?.dataset?.tab || startBtn?.dataset?.tab || "";
        if (!targetTab) {
          const rect = dockInner.getBoundingClientRect();
          if (e.clientX >= rect.left - 8 && e.clientX <= rect.right + 8) {
            const rel = (e.clientX - rect.left) / Math.max(rect.width, 1);
            const idx = Math.max(0, Math.min(3, Math.floor(rel * 4)));
            targetTab = TAB_ORDER[idx] || "";
          }
        }
        if (targetTab) {
          lastDockDragAt = performance.now();
          activateBottomTab(targetTab);
        }
      }
    };

    dock.addEventListener("pointerup", (e) => endDrag(e, false));
    dock.addEventListener("pointercancel", (e) => endDrag(e, true));
  }

  function initScrollCompactDock() {
    let previousY = window.scrollY;
    let travel = 0;

    window.addEventListener("scroll", () => {
      const y = Math.max(0, window.scrollY);
      const delta = y - previousY;
      previousY = y;
      if (restoringNavigation || activeCt) {
        travel = 0;
        return;
      }
      if (!delta) return;
      const atEnd = y + window.innerHeight >= document.documentElement.scrollHeight - 24;
      if (!isMobileViewport() || detailState || allHealthOpen || proInsightsOpen ||
          $("app-shell").classList.contains("wo-detail-active") || y < 32 || atEnd) {
        travel = 0;
        setDockCompact(false);
        return;
      }
      travel = Math.sign(travel) === Math.sign(delta) ? travel + delta : delta;
      if (travel <= -18 || (y > 64 && travel >= 24)) {
        setDockCompact(travel > 0);
        travel = 0;
      }
    }, { passive: true });
  }

  const navigationSession = Date.now();
  const baseRoute = { tab: "summary", view: "tab", depth: 0 };
  let navigationRoute = baseRoute;
  let restoringNavigation = false;
  let navigationRestore = Promise.resolve();
  let dashboardRefreshPending = false;
  let lastNativeCanGoBack = null;
  const originByDepth = new Map();
  let activeCt = null;
  let pendingPostTransitionResize = false;
  const CT_OPEN_DURATION = 380;
  const CT_OPEN_BEZIER = [0.22, 0.90, 0.24, 1];
  const CT_CLOSE_DURATION = 340;
  const CT_CLOSE_BEZIER = [0.22, 0.88, 0.28, 1];
  function solveCubicBezierY(x, x1, y1, x2, y2) {
    if (x <= 0) return 0;
    if (x >= 1) return 1;
    const ax = 3 * x1 - 3 * x2 + 1;
    const bx = 3 * x2 - 6 * x1;
    const cx = 3 * x1;
    let t = x;
    for (let i = 0; i < 6; i += 1) {
      const err = ((ax * t + bx) * t + cx) * t - x;
      if (Math.abs(err) < 1e-5) break;
      const dx = (3 * ax * t + 2 * bx) * t + cx;
      if (Math.abs(dx) < 1e-5) break;
      t = Math.max(0, Math.min(1, t - err / dx));
    }
    return Math.max(0, Math.min(1, ((3 * y1 - 3 * y2 + 1) * t * t + (3 * y2 - 6 * y1) * t + 3 * y1) * t));
  }

  function syncCtAnimatingClass() {
    const wasAnimating = document.documentElement.classList.contains("ct-animating");
    const isAnimating = Boolean(activeCt || document.querySelector(".ct-sheet-layer"));
    document.documentElement.classList.toggle("ct-animating", isAnimating);
    if (wasAnimating && !isAnimating) {
      window.dispatchEvent(new Event("ct-transition-end"));
      if (pendingPostTransitionResize) {
        pendingPostTransitionResize = false;
        requestAnimationFrame(resizeAllCharts);
      }
    }
  }

  // App history restores views asynchronously. Browser restoration can race
  // that work and overwrite the scroll position when the source remounts.
  history.scrollRestoration = "manual";
  history.replaceState({ healthSession: navigationSession, route: baseRoute }, "");

  // Modal stacking follows showModal() order, not document order. Keep the shared
  // toast outside the animated/scrolling surface but inside the browser's top layer.
  const dialogStack = new Set(document.querySelectorAll("dialog[open]"));
  const panelToast = $("toast");
  function syncDialogLayers() {
    const top = [...dialogStack].at(-1);
    document.documentElement.classList.toggle("panel-modal-open", Boolean(top));
    const host = top || document.body;
    if (panelToast && panelToast.parentNode !== host) host.append(panelToast);
  }

  function getTopmostOpenDialog() {
    return [...dialogStack].reverse().find(d => d.open && !d.classList.contains("is-closing"))
      || document.querySelector("dialog[open]:not(.is-closing)");
  }

  function syncNativeBackState(force = false) {
    const canGoBack = Boolean(getTopmostOpenDialog() || activeCt || restoringNavigation || navigationRoute.depth > 0);
    if (!force && canGoBack === lastNativeCanGoBack) return;
    lastNativeCanGoBack = canGoBack;
    window.__panelNative?.setCanGoBack?.(canGoBack);
  }
  window.__syncNativeBackState = syncNativeBackState;
  window.__isPanelTransitionBusy = () => Boolean(activeCt || restoringNavigation);
  syncDialogLayers();
  syncNativeBackState(true);

  if (typeof MutationObserver === "function" && document.body) {
    const dialogOpenObserver = new MutationObserver((mutations) => {
      let changed = false;
      for (const m of mutations) {
        const dialog = m.target;
        if (dialog.tagName !== "DIALOG") continue;
        dialogStack.delete(dialog);
        if (dialog.open && dialog.isConnected) dialogStack.add(dialog);
        changed = true;
      }
      if (changed) {
        syncDialogLayers();
        syncNativeBackState();
      }
    });
    dialogOpenObserver.observe(document.body, { subtree: true, attributes: true, attributeFilter: ["open"] });
  }
  document.addEventListener("close", (e) => {
    if (e.target?.tagName === "DIALOG") syncNativeBackState();
  }, true);

  window.__onNativeBackPress = () => {
    if ($("watch-feature-help-popover")?.matches(":popover-open")) {
      closeWatchFeatureHelp();
      return;
    }
    const dlg = getTopmostOpenDialog();
    if (dlg) {
      dlg.dispatchEvent(new Event("cancel", { cancelable: true }));
      return;
    }
    if (restoringNavigation) return;
    if (navigationRoute.depth > 0) {
      history.back();
      return;
    }
    if (activeCt) return;
    syncNativeBackState(true);
    window.__panelNative?.finishFromBack?.();
  };

  function canUseContainerTransform() {
    return isMobileViewport() && !(window.matchMedia && window.matchMedia("(prefers-reduced-motion: reduce)").matches);
  }

  function buildOriginSelector(el) {
    if (!(el instanceof Element)) return "";
    if (el.id) return `#${CSS.escape(el.id)}`;
    const wid = el.dataset?.wid;
    const loadSession = el.dataset?.loadSession;
    const metric = el.dataset?.metric;
    if (el.closest("#summary-cards-grid") && metric) {
      return `#summary-cards-grid .metric-card[data-metric="${CSS.escape(metric)}"]`;
    }
    if (el.closest("#summary-athletic-grid") && metric) {
      return `#summary-athletic-grid .metric-card[data-metric="${CSS.escape(metric)}"]`;
    }
    if (el.closest("#summary-vitals-card") && metric) {
      return `#summary-vitals-card .vitals-row[data-metric="${CSS.escape(metric)}"]`;
    }
    if (el.closest("#summary-highlights-stack") && metric) {
      return `#summary-highlights-stack .hl-insight-card[data-metric="${CSS.escape(metric)}"]`;
    }
    if (el.closest("#summary-trends-grid") && metric) {
      return `#summary-trends-grid .trend-card[data-metric="${CSS.escape(metric)}"]`;
    }
    if (el.closest("#summary-recent-workouts") && wid) {
      return `#summary-recent-workouts .grouped-row[data-wid="${CSS.escape(wid)}"]`;
    }
    if (el.closest("#all-health-body") && metric) {
      return `#all-health-body .ah-card[data-metric="${CSS.escape(metric)}"]`;
    }
    if (el.closest("#workout-list") && wid) {
      return `#workout-list .wo-list-item[data-wid="${CSS.escape(wid)}"]`;
    }
    if (el.closest("[aria-labelledby=browse-research-title]") && metric) {
      return `#tab-browse [data-metric="${CSS.escape(metric)}"]`;
    }
    if (el.closest("#browse-categories") && metric) {
      return `#browse-categories .grouped-row[data-metric="${CSS.escape(metric)}"]`;
    }
    if (el.closest("#day-strip") && metric) {
      return `#day-strip .day-tile[data-metric="${CSS.escape(metric)}"]`;
    }
    if (el.closest("#heatmap-readout") && loadSession) {
      return `#heatmap-readout [data-load-session="${CSS.escape(loadSession)}"]`;
    }
    if (el.closest("#pro-insights-body") && wid) {
      return `#pro-insights-body .aerobic-run-row[data-wid="${CSS.escape(wid)}"]`;
    }
    if (el.closest("#metric-detail-body") && wid) {
      return `#metric-detail-body .grouped-row[data-wid="${CSS.escape(wid)}"]`;
    }
    return "";
  }

  function clampRectToViewport(rawRect, vw, vh) {
    if (!rawRect) return null;
    const rawW = Number(rawRect.width);
    const rawH = Number(rawRect.height);
    if (!Number.isFinite(rawW) || !Number.isFinite(rawH) || rawW < 4 || rawH < 4) return null;
    const rawLeft = Number(rawRect.left) || 0;
    const rawTop = Number(rawRect.top) || 0;
    const rawRight = rawLeft + rawW;
    const rawBottom = rawTop + rawH;
    if (rawBottom <= 0 || rawTop >= vh || rawRight <= 0 || rawLeft >= vw) return null;
    const left = Math.max(0, Math.min(vw - 12, rawLeft));
    const top = Math.max(0, Math.min(vh - 12, rawTop));
    const right = Math.max(left + 12, Math.min(vw, rawRight));
    const bottom = Math.max(top + 12, Math.min(vh, rawBottom));
    return {
      left,
      top,
      width: Math.max(12, right - left),
      height: Math.max(12, bottom - top),
    };
  }

  function parseOriginRadius(el) {
    if (!(el instanceof Element)) return 20;
    const rawRadius = Number.parseFloat(getComputedStyle(el).borderTopLeftRadius);
    return Math.max(16, Math.min(28, Number.isFinite(rawRadius) && rawRadius > 0 ? rawRadius : 20));
  }

  function getUntransformedDomRect(el) {
    const domRect = el.getBoundingClientRect();
    const layoutW = el.offsetWidth;
    const layoutH = el.offsetHeight;
    if (layoutW > 0 && layoutH > 0) {
      const restW = Math.max(domRect.width, layoutW);
      const restH = Math.max(domRect.height, layoutH);
      const cx = domRect.left + domRect.width / 2;
      const cy = domRect.top + domRect.height / 2;
      return {
        left: cx - restW / 2,
        top: cy - restH / 2,
        width: restW,
        height: restH,
      };
    }
    return domRect;
  }

  function captureOriginCard(el) {
    if (!(el instanceof Element) || !el.isConnected) return null;
    const vw = window.innerWidth || 390;
    const vh = window.innerHeight || 844;
    const normalizedRect = getUntransformedDomRect(el);
    const rect = clampRectToViewport(normalizedRect, vw, vh);
    if (!rect) return null;
    return {
      el, selector: buildOriginSelector(el), rect,
      top: normalizedRect.top, scrollY: window.scrollY, radius: parseOriginRadius(el),
    };
  }

  function findOriginElement(originMeta) {
    if (originMeta?.el?.isConnected && originMeta.el.getClientRects().length) return originMeta.el;
    return originMeta?.selector ? document.querySelector(originMeta.selector) : null;
  }

  function restoreRouteScroll(route, originMeta, alignCard = false) {
    const top = originMeta?.scrollY ?? route.scrollY ?? 0;
    window.scrollTo({ top, behavior: "instant" });
    if (!alignCard || !originMeta) return;
    const liveEl = findOriginElement(originMeta);
    if (!liveEl?.getClientRects().length || liveEl === originMeta.el) return;
    const delta = liveEl.getBoundingClientRect().top - originMeta.top;
    if (Math.abs(delta) > 1) window.scrollBy({ top: delta, behavior: "instant" });
  }

  function resolveOriginForClose(originMeta) {
    if (!originMeta) return null;
    const vw = window.innerWidth || 390;
    const vh = window.innerHeight || 844;
    const liveEl = findOriginElement(originMeta);
    if (liveEl) {
      const domRect = liveEl.getBoundingClientRect();
      const clamped = clampRectToViewport(domRect, vw, vh);
      if (clamped) {
        return { rect: clamped, radius: parseOriginRadius(liveEl) };
      }
    }
    const rect = clampRectToViewport(originMeta.rect, vw, vh);
    return rect ? { rect, radius: originMeta.radius } : null;
  }

  function cancelSheetAnimations(sheet) {
    if (Array.isArray(sheet?._ctAnims)) {
      sheet._ctAnims.forEach((anim) => {
        anim.onfinish = null;
        try { anim.cancel(); } catch (_) {}
      });
      sheet._ctAnims = null;
    }
  }

  function resetCardSheet(sheet) {
    if (!sheet) return;
    cancelSheetAnimations(sheet);
    sheet.classList.remove("ct-sheet-layer", "ct-at-top", "ct-preserve-glass");
    sheet.style.transformOrigin = "";
    sheet.style.transform = "";
    sheet.style.clipPath = "";
    sheet.style.opacity = "";
    sheet.style.animation = "";
    syncCtAnimatingClass();
  }

  function cancelActiveTransition(holdOpeningPose = false) {
    const transition = activeCt;
    if (!transition) return null;
    activeCt = null;
    clearTimeout(transition.timer);
    cancelAnimationFrame(transition.frameId);
    let held = null;
    try {
      if (holdOpeningPose && transition.opening) {
        const { sheet } = transition;
        const pose = transition.getPose();
        const elapsed = transition.getElapsed();
        transition.pinPose?.(pose);
        transition.cancelAnims?.();
        held = { sheet, pose, elapsed };
      }
      transition.finish(held === null);
    } finally {
      syncCtAnimatingClass();
      syncNativeBackState();
      if (!held) flushPendingDashboardRefresh();
    }
    return held;
  }

  function animateCardSheet(sheet, origin, opening, finish, held = null) {
    // Keep the glass at device scale and animate only its visible bounds.
    const {left, top, width, height} = origin.rect;
    const cardPose = { t: top, r: window.innerWidth - left - width,
      b: window.innerHeight - top - height, l: left, rad: origin.radius, op: 0 };
    const fullPose = { t: 0, r: 0, b: 0, l: 0, rad: 0, op: 1 };
    const startPose = held ? { ...held.pose } : (opening ? cardPose : fullPose);
    const endPose = opening ? fullPose : cardPose;
    const duration = opening ? CT_OPEN_DURATION :
      held ? Math.max(90, Math.min(CT_CLOSE_DURATION, held.elapsed)) : CT_CLOSE_DURATION;
    const bezier = opening ? CT_OPEN_BEZIER : CT_CLOSE_BEZIER;

    let startTime = null;

    const formatClipPath = (pose) =>
      `inset(${pose.t.toFixed(2)}px ${pose.r.toFixed(2)}px ${pose.b.toFixed(2)}px ${pose.l.toFixed(2)}px round ${pose.rad.toFixed(2)}px)`;

    const applyPose = (pose) => {
      sheet.style.clipPath = formatClipPath(pose);
      sheet.style.opacity = pose.op.toFixed(4);
    };

    const computePoseAtProgress = (progress) => {
      const u = Math.max(0, Math.min(1, progress));
      const p = solveCubicBezierY(u, bezier[0], bezier[1], bezier[2], bezier[3]);
      const lerp = (a, b, amount = p) => a + (b - a) * amount;
      let op;
      if (held) {
        const k = solveCubicBezierY(u, 0.25, 0.46, 0.45, 0.94);
        op = startPose.op * (1 - k);
      } else if (opening) {
        op = u >= 0.24 ? 1 : solveCubicBezierY(u / 0.24, 0.22, 1, 0.36, 1);
      } else if (u <= 0.22) {
        op = 1;
      } else if (u >= 0.88) {
        op = 0;
      } else {
        const k = solveCubicBezierY((u - 0.22) / 0.66, 0.42, 0, 0.58, 1);
        op = 1 - k;
      }
      // Reveal the destination's own title bar as soon as the expanding sheet
      // becomes opaque. Moving the top clip edge at the old pace kept the
      // header clipped until the final frame, which looked like the title bar
      // stalled before its glass rim suddenly appeared.
      const topP = opening && !held ? Math.min(1, p * 3) : p;
      return {
        t: lerp(startPose.t, endPose.t, topP),
        r: lerp(startPose.r, endPose.r),
        b: lerp(startPose.b, endPose.b),
        l: lerp(startPose.l, endPose.l),
        rad: lerp(startPose.rad, endPose.rad),
        op,
      };
    };
    const computePoseAt = (elapsedMs) =>
      startTime === null ? { ...startPose } : computePoseAtProgress(elapsedMs / duration);

    cancelSheetAnimations(sheet);
    document.documentElement.classList.add("ct-animating");
    applyPose(startPose);

    const transition = {
      sheet,
      opening,
      frameId: 0,
      timer: null,
      getElapsed: () => (startTime === null ? 0 : Math.max(0, performance.now() - startTime)),
      getPose: () => computePoseAt(transition.getElapsed()),
      pinPose: applyPose,
      cancelAnims: () => cancelSheetAnimations(sheet),
      finish: (commit) => {
        try {
          finish(commit);
        } finally {
          // Swap views while the departing layer still has its final clip
          // and opacity. Release it only after it is no longer visible.
          if (commit) {
            resetCardSheet(sheet);
            if (opening) window.scrollTo({ top: 0, behavior: "instant" });
          }
        }
      },
    };
    activeCt = transition;
    syncNativeBackState();

    const complete = () => {
      if (activeCt === transition) cancelActiveTransition();
    };

    const step = (now) => {
      if (activeCt !== transition) return;
      if (startTime === null) startTime = now;
      const elapsed = now - startTime;
      applyPose(computePoseAt(elapsed));
      if (elapsed < duration) {
        transition.frameId = requestAnimationFrame(step);
      } else {
        complete();
      }
    };

    const launch = (now) => {
      if (activeCt !== transition) return;
      clearTimeout(transition.timer);
      startTime = now;
      if (typeof sheet.animate === "function") {
        const easingStr = `cubic-bezier(${bezier[0]}, ${bezier[1]}, ${bezier[2]}, ${bezier[3]})`;
        const openingGeometry = opening && !held
          ? Array.from({ length: 13 }, (_, index) => {
              const offset = index / 12;
              return {
                clipPath: formatClipPath(computePoseAtProgress(offset)),
                offset,
              };
            })
          : [
              { clipPath: formatClipPath(startPose) },
              { clipPath: formatClipPath(endPose) },
            ];
        const geomAnim = sheet.animate(
          openingGeometry,
          {
            duration,
            easing: opening && !held ? "linear" : easingStr,
            fill: "both",
          },
        );
        let opKeyframes;
        if (held) {
          opKeyframes = [
            { opacity: startPose.op, easing: "cubic-bezier(0.25, 0.46, 0.45, 0.94)" },
            { opacity: 0 },
          ];
        } else if (opening) {
          opKeyframes = [
            { opacity: 0, offset: 0, easing: "cubic-bezier(0.22, 1, 0.36, 1)" },
            { opacity: 1, offset: 0.32 },
            { opacity: 1, offset: 1 },
          ];
        } else {
          opKeyframes = [
            { opacity: 1, offset: 0 },
            { opacity: 1, offset: 0.22, easing: "ease-in-out" },
            { opacity: 0, offset: 0.88 },
            { opacity: 0, offset: 1 },
          ];
        }
        const opAnim = sheet.animate(opKeyframes, { duration, fill: "both" });
        cancelSheetAnimations(sheet);
        sheet._ctAnims = [geomAnim, opAnim];
        sheet.style.clipPath = "";
        sheet.style.transform = "";
        sheet.style.opacity = "";
        geomAnim.onfinish = complete;
        // Wait until the compositor has actually started the animation before
        // arming the short completion fallback; otherwise a slow initial paint
        // can expire the timer mid-flight and cut the expansion short.
        transition.timer = setTimeout(complete, duration + 1200);
        geomAnim.ready?.then(() => {
          if (activeCt !== transition) return;
          startTime = performance.now();
          clearTimeout(transition.timer);
          transition.timer = setTimeout(complete, duration + 300);
        }).catch(() => {});
      } else {
        transition.frameId = requestAnimationFrame(step);
        transition.timer = setTimeout(complete, duration + 300);
      }
    };

    if (opening) {
      // Let the newly un-hidden sheet complete its initial layout and paint
      // while pinned at startPose (opacity 0) so WAAPI's startTime begins
      // after rasterization instead of expiring during the first paint.
      transition.timer = setTimeout(() => launch(performance.now()), 500);
      transition.frameId = requestAnimationFrame((now) => launch(now));
    } else {
      // Closing sheets are already painted; start immediately.
      launch(performance.now());
    }

  }

  // Source cards and dock buttons remain visible behind the moving sheet.
  // Ignore taps there until the navigation transaction is done.
  window.addEventListener("click", (event) => {
    if (!(activeCt || restoringNavigation) || !(event.target instanceof Element)) return;
    if (!event.target.closest("#app-shell") || event.target.closest("dialog")) return;
    if (event.target.closest("#bottom-dock") && activeCt && !activeCt.opening && !restoringNavigation) return;
    event.preventDefault();
    event.stopImmediatePropagation();
  }, true);

  function runContainerOpenTransition({ targetEl, originMeta, prepare, onFinish }) {
    cancelActiveTransition();
    window.__clearGlassTouchLight?.(true);
    window.__panelPtr?.onCancelDrag?.();
    // The incoming sheet is pinned at the top. Reset the outgoing tab's
    // scroll-driven header pose before its first visible frame, otherwise the
    // detail title and glass rim snap after the card expansion completes.
    window.__syncHeaderMorphForNavigation?.(0);
    const rect = clampRectToViewport(originMeta?.rect, window.innerWidth, window.innerHeight);
    if (!canUseContainerTransform() || !rect || !targetEl) {
      prepare?.();
      onFinish?.();
      window.scrollTo({ top: 0, behavior: "instant" });
      return Promise.resolve(true);
    }

    targetEl.classList.remove("hidden", "ios-view-enter", "ios-view-pop", "ios-view-exit-right");
    targetEl.classList.add("ct-sheet-layer", "ct-at-top");
    document.documentElement.classList.add("ct-animating");
    if (targetEl === $("workout-detail-card") && $("tab-workouts").classList.contains("hidden")) {
      $("tab-workouts").classList.add("ct-keep-mounted");
    }
    prepare?.();
    // The opening layer clips at the top and cannot retain a scroll offset.
    return new Promise((resolve) => {
      animateCardSheet(targetEl, { rect, radius: originMeta.radius }, true, (commit) => {
        try {
          if (commit) {
            $("tab-workouts").classList.remove("ct-keep-mounted");
            onFinish?.();
            sealOneShotAnimations(targetEl);
          }
        } finally {
          resolve(commit);
        }
      });
    });
  }

  function runContainerCloseTransition({ closingEl, keepTabWorkoutsMounted, originMeta, held, onFinish }) {
    window.__clearGlassTouchLight?.(true);
    window.__panelPtr?.onCancelDrag?.();
    const origin = resolveOriginForClose(originMeta);
    const finish = () => {
      onFinish?.();
      if (keepTabWorkoutsMounted) $("tab-workouts").classList.remove("ct-keep-mounted");
    };
    if (!canUseContainerTransform() || !origin || !closingEl) {
      finish();
      resetCardSheet(closingEl);
      return;
    }
    animateCardSheet(closingEl, origin, false, finish, held);
  }

  function pushHealthView(view, options = {}) {
    if (restoringNavigation) return;
    // Opening a detail view from the summary must not inherit an active pull-to-refresh offset on <main>.
    window.__panelPtr?.cancelForNavigation?.();
    const previous = { ...navigationRoute, scrollY: window.scrollY, filter: currentSportFilter };
    if (detailState) previous.metricOptions = { ...detailState };
    if (proInsightsOpen) previous.insightsTab = proInsightsTab;
    history.replaceState({ healthSession: navigationSession, route: previous }, "");
    navigationRoute = { tab: currentTab, view, depth: previous.depth + 1, ...options };
    history.pushState({ healthSession: navigationSession, route: navigationRoute }, "");
    syncNativeBackState();
  }

  function requestHealthBack(fallback) {
    if (navigationRoute.depth > 0) history.back();
    else fallback();
  }

  window.addEventListener("popstate", (event) => {
    if (event.state?.healthSession !== navigationSession) return;
    navigationRestore = navigationRestore
      .then(() => restoreHealthRoute(event.state.route))
      .catch((error) => console.error("Could not restore health dashboard view", error));
  });

  async function restoreHealthRoute(route) {
    const prior = navigationRoute;
    const held = cancelActiveTransition(route.depth < prior.depth);
    navigationRoute = route;
    const overlay = document.querySelector(".training-overlay[open]");
    if (overlay) {
      overlay.dispatchEvent(new Event("health-overlay-dismiss"));
      if (prior.view === "overlay" && route.view === "workout" && prior.workoutId === route.workoutId) {
        syncNativeBackState();
        flushPendingDashboardRefresh();
        return;
      }
    }
    if ($("app-shell").classList.contains("hidden")) return;
    window.__clearGlassTouchLight?.();

    const isGoingBack = Boolean(prior && route && Number(prior.depth) > Number(route.depth));
    let closingEl = null;
    if (isGoingBack && canUseContainerTransform()) {
      if (prior.view === "metric" && route.view !== "metric") closingEl = $("metric-detail-view");
      else if (prior.view === "all-health") closingEl = $("all-health-view");
      else if (prior.view === "insights") closingEl = $("pro-insights-view");
      else if (prior.view === "ai") closingEl = $("ai-insight-view");
      else if (prior.view === "workout") closingEl = $("workout-detail-card");
      if (closingEl && closingEl.classList.contains("hidden") && prior.view !== "workout") {
        closingEl = null;
      }
    }
    const savedOriginMeta = isGoingBack ? (originByDepth.get(prior.depth) || null) : null;
    for (const d of [...originByDepth.keys()]) {
      if (d > (route?.depth ?? 0)) originByDepth.delete(d);
    }

    if (held && held.sheet !== closingEl) {
      resetCardSheet(held.sheet);
      $("tab-workouts").classList.remove("ct-keep-mounted");
    }
    const keepWorkoutsMounted = closingEl === $("workout-detail-card") &&
      (route.tab !== "workouts" || route.view !== "tab");
    const cachedMetricData = detailDataCache;
    const cachedMetricState = detailState ? { ...detailState } : null;
    const mountedMetricAttr = $("metric-detail-body")?.getAttribute("data-mounted-metric");

    if (closingEl) {
      const closingScrollY = held?.sheet === closingEl ? closingEl.scrollTop : window.scrollY || 0;
      closingEl.style.animation = "none";
      closingEl.classList.remove("ios-view-enter", "ios-view-pop", "ios-view-exit-right", "hidden", "ct-preserve-glass");
      closingEl.classList.add("ct-sheet-layer");
      closingEl.classList.toggle("ct-at-top", closingScrollY <= 1);
      document.documentElement.classList.add("ct-animating");
      closingEl.scrollTop = closingScrollY;
      if (keepWorkoutsMounted) {
        $("tab-workouts")?.classList.add("ct-keep-mounted");
        $("tab-workouts")?.classList.remove("hidden");
      }
    }

    restoringNavigation = true;
    syncNativeBackState();
    try {
      ++workoutRequest;
      $("workouts-layout").classList.remove("mobile-detail-open");
      currentSportFilter = route.filter || "";
      const workout = route.view === "workout" || route.view === "overlay";
      await switchTab(
        route.tab,
        workout
          ? { openDetailId: route.workoutId, keepClosingEl: closingEl, keepWorkoutsMounted, forTargetView: route.view }
          : { keepClosingEl: closingEl, keepWorkoutsMounted, forTargetView: route.view }
      );
      if (route.view === "all-health" || route.metricOptions?.fromTab === "all-health") {
        openAllHealthView(null, { keepClosingEl: closingEl });
      }
      if (route.view === "metric") {
        const reqOpts = route.metricOptions || {};
        const canReuseMetric = Boolean(
          cachedMetricData &&
          cachedMetricState &&
          cachedMetricData.metric === route.metric &&
          (reqOpts.scope || cachedMetricState.scope) === cachedMetricState.scope &&
          (reqOpts.endDate || null) === (cachedMetricState.endDate || null) &&
          (reqOpts.bodyCompId || null) === (cachedMetricState.bodyCompId || null) &&
          mountedMetricAttr === route.metric
        );
        await openMetricDetail(route.metric, {
          ...reqOpts,
          keepClosingEl: closingEl,
          reuseCached: canReuseMetric ? { data: cachedMetricData, state: cachedMetricState } : null,
        });
      }
      if (route.view === "insights") {
        await openProInsightsView(route.insightsTab, route.tab, null, { keepClosingEl: closingEl });
      }
      if (route.view === "ai") {
        openAiInsightView(null, { keepClosingEl: closingEl });
      }
      if (route.view === "overlay" && overlaySeries.size) openTrainingOverlay();
      if (closingEl) freezePanelAnimations($("tab-" + (route.tab || "summary")));
      restoreRouteScroll(route, savedOriginMeta, true);
      if (closingEl) {
        runContainerCloseTransition({
          closingEl,
          keepTabWorkoutsMounted: keepWorkoutsMounted,
          originMeta: savedOriginMeta,
          held: held?.sheet === closingEl ? held : null,
          onFinish: () => {
            if (closingEl !== $("workout-detail-card")) {
              closingEl.classList.add("hidden");
              if (closingEl === $("metric-detail-view") && navigationRoute.view !== "metric") {
                $("metric-detail-body")?.removeAttribute("data-mounted-metric");
              }
            } else if (currentTab !== "workouts" || navigationRoute.view !== "tab") {
              $("tab-workouts")?.classList.add("hidden");
            }
            if (keepWorkoutsMounted) {
              $("tab-workouts")?.classList.remove("ct-keep-mounted");
            }
            syncNativeBackState();
          },
        });
      } else {
        syncCtAnimatingClass();
      }
    } catch (error) {
      console.error("Could not restore health dashboard view", error);
      if (closingEl) {
        resetCardSheet(closingEl);
        if (closingEl !== $("workout-detail-card")) {
          closingEl.classList.add("hidden");
          if (closingEl === $("metric-detail-view") && navigationRoute.view !== "metric") {
            $("metric-detail-body")?.removeAttribute("data-mounted-metric");
          }
        }
        $("tab-workouts")?.classList.remove("ct-keep-mounted");
      }
      syncCtAnimatingClass();
    } finally {
      restoringNavigation = false;
      syncNativeBackState();
      flushPendingDashboardRefresh();
    }
  }

  function refitWorkoutMap() {
    if (!leafletMap) return;
    try {
      leafletMap.invalidateSize();
      if (lastWorkoutBounds) leafletMap.fitBounds(lastWorkoutBounds, { padding: [18, 18] });
    } catch (_) {}
  }

  async function switchTab(tab, opts = {}) {
    if (tab === "workouts" && opts.openDetailId && !restoringNavigation && !opts.keepClosingEl && canUseContainerTransform() && opts.originEl) {
      const originMeta = captureOriginCard(opts.originEl);
      if (originMeta) {
        cancelActiveTransition();
        const prevOrigin = {
          tab: currentTab,
          y: window.scrollY,
          detail: detailState && { ...detailState },
          pro: proInsightsOpen ? proInsightsTab : null,
          filter: currentSportFilter,
        };
        pushHealthView("workout", { tab: "workouts", workoutId: opts.openDetailId });
        originByDepth.set(navigationRoute.depth, originMeta);
        workoutOrigin = prevOrigin;
        currentSportFilter = "";
        const finalizeTabSwitch = () => {
          if (detailExitTimer) {
            clearTimeout(detailExitTimer);
            detailExitTimer = null;
          }
          if (woExitTimer) {
            clearTimeout(woExitTimer);
            woExitTimer = null;
          }
          if (allHealthExitTimer) {
            clearTimeout(allHealthExitTimer);
            allHealthExitTimer = null;
          }
          if (proInsightsExitTimer) {
            clearTimeout(proInsightsExitTimer);
            proInsightsExitTimer = null;
          }
          setDockCompact(false);
          currentTab = "workouts";
          allHealthOpen = false;
          proInsightsOpen = false;
          detailState = null;
          detailDataCache = null;
          const mBody = $("metric-detail-body");
          if (mBody) mBody.removeAttribute("data-mounted-metric");
          $("app-shell").classList.remove("detail-active");
          $("app-shell").classList.add("wo-detail-active");
          $("workouts-layout").classList.add("mobile-detail-open");
          $("metric-detail-view")?.classList.add("hidden");
          $("all-health-view")?.classList.add("hidden");
          $("pro-insights-view")?.classList.add("hidden");
          $("ai-insight-view")?.classList.add("hidden");
          document.querySelectorAll(".tab-panel").forEach((p) => {
            if (p.id === "metric-detail-view" || p.id === "all-health-view" || p.id === "pro-insights-view" || p.id === "ai-insight-view") return;
            p.classList.toggle("hidden", p.id !== "tab-workouts");
          });
          document.querySelectorAll(".nav-item, .bottom-tab-btn").forEach((b) => {
            b.classList.toggle("active", b.dataset.tab === prevOrigin.tab);
          });
          updateDockPosition(prevOrigin.tab);
          const mTitleEl = $("mobile-page-title");
          if (mTitleEl) mTitleEl.textContent = TAB_TITLES.workouts || "体能训练";

          if (!workoutsCache || workoutsRenderedKey !== "|1") {
            loadWorkouts("", { skipDetail: true }).catch(() => {});
          }
        };
        await loadWorkoutDetail(opts.openDetailId, true, originMeta, { deferFinalize: finalizeTabSwitch });
        return;
      }
    }

    if (opts.openDetailId) {
      pushHealthView("workout", { tab: "workouts", workoutId: opts.openDetailId });
    } else if (!restoringNavigation) {
      cancelActiveTransition();
      originByDepth.clear();
      navigationRoute = { tab, view: "tab", depth: 0, filter: currentSportFilter };
      history.replaceState({ healthSession: navigationSession, route: navigationRoute }, "");
      syncNativeBackState();
    }
    if (detailExitTimer) {
      clearTimeout(detailExitTimer);
      detailExitTimer = null;
    }
    if (woExitTimer) {
      clearTimeout(woExitTimer);
      woExitTimer = null;
    }
    if (allHealthExitTimer) {
      clearTimeout(allHealthExitTimer);
      allHealthExitTimer = null;
    }
    if (proInsightsExitTimer) {
      clearTimeout(proInsightsExitTimer);
      proInsightsExitTimer = null;
    }
    if (aiInsightExitTimer) {
      clearTimeout(aiInsightExitTimer);
      aiInsightExitTimer = null;
    }
    setDockCompact(false);
    if (tab === "workouts" && opts.openDetailId) {
      workoutOrigin = { tab: currentTab, y: window.scrollY, detail: detailState && { ...detailState }, pro: proInsightsOpen ? proInsightsTab : null, filter: currentSportFilter };
      if (!restoringNavigation) currentSportFilter = "";
    } else workoutOrigin = null;
    currentTab = tab;
    allHealthOpen = false;
    proInsightsOpen = false;
    aiInsightOpen = false;
    detailState = null;
    detailDataCache = null;
    const keepEl = opts.keepClosingEl || null;
    const body = $("metric-detail-body");
    if (body && keepEl !== $("metric-detail-view")) body.removeAttribute("data-mounted-metric");
    $("app-shell").classList.remove("detail-active");
    if (tab !== "workouts" || !opts.openDetailId) {
      $("app-shell").classList.remove("wo-detail-active");
    }
    if (keepEl !== $("metric-detail-view")) $("metric-detail-view").classList.add("hidden");
    if (keepEl !== $("all-health-view")) $("all-health-view")?.classList.add("hidden");
    if (keepEl !== $("pro-insights-view")) $("pro-insights-view")?.classList.add("hidden");
    if (keepEl !== $("ai-insight-view")) $("ai-insight-view")?.classList.add("hidden");

    document.querySelectorAll(".nav-item, .bottom-tab-btn").forEach((b) => {
      b.classList.toggle("active", b.dataset.tab === tab);
    });
    updateDockPosition(tab);

    const suppressTabShow = Boolean(
      restoringNavigation && (
        opts.forTargetView === "all-health" ||
        opts.forTargetView === "metric" ||
        opts.forTargetView === "insights" ||
        opts.forTargetView === "ai"
      )
    );
    document.querySelectorAll(".tab-panel").forEach((p) => {
      if (p.id === "metric-detail-view" || p.id === "all-health-view" || p.id === "pro-insights-view" || p.id === "ai-insight-view") return;
      if (p.id === "tab-workouts" && opts.keepWorkoutsMounted) {
        p.classList.remove("hidden");
        return;
      }
      const isTarget = !suppressTabShow && p.id === `tab-${tab}`;
      if (isTarget && restoringNavigation) freezePanelAnimations(p);
      p.classList.toggle("hidden", !isTarget);
      if (isTarget && !restoringNavigation) triggerChartMotion(p, "chart-crossfade");
    });
    if (!restoringNavigation) window.scrollTo({ top: 0, behavior: "instant" });

    const mTitle = $("mobile-page-title");
    if (mTitle) mTitle.textContent = TAB_TITLES[tab] || "健康";
    syncLayoutCustomHeader(tab);

    let tabDidRender = false;
    if (tab === "summary") {
      if (!overviewCache) {
        await loadOverview(30);
        tabDidRender = true;
      } else if (summaryRenderedRef !== overviewCache) {
        renderSummaryTab(overviewCache);
        tabDidRender = true;
      }
    } else if (tab === "workouts") {
      const needReloadWorkouts =
        !workoutsCache ||
        Boolean(opts.openDetailId) ||
        workoutsRenderedKey !== `${currentSportFilter || ""}|1`;
      if (needReloadWorkouts) {
        await loadWorkouts(currentSportFilter, opts);
        tabDidRender = true;
      } else if (!isMobileViewport() && !workoutDetailCache && selectedWorkoutId) {
        await loadWorkoutDetail(selectedWorkoutId, false);
      }
    } else if (tab === "browse") {
      if (!overviewCache) {
        await loadOverview(30);
        tabDidRender = true;
      } else if (browseRenderedRef !== overviewCache) {
        renderBrowseCategories(overviewCache);
        tabDidRender = true;
      }
      const wantDay = opts.date || selectedDay;
      if (!dayCache || !dayRenderedDate || (wantDay && dayRenderedDate !== wantDay)) {
        await loadDaySnapshot(wantDay);
        tabDidRender = true;
      }
    } else if (tab === "more") {
      if (!overviewCache) {
        await loadOverview(30);
        tabDidRender = true;
      }
      if (!$("sys-status-box")?.childElementCount) {
        renderMoreTab();
        tabDidRender = true;
      }
    }

    if (!restoringNavigation || tabDidRender) {
      if (opts.keepClosingEl || activeCt) pendingPostTransitionResize = true;
      else setTimeout(resizeAllCharts, 45);
    }
  }

  document.querySelectorAll(".nav-item, .bottom-tab-btn").forEach((btn) => {
    btn.addEventListener("click", () => {
      if (btn.classList.contains("bottom-tab-btn") && performance.now() - lastDockDragAt < 450) {
        return;
      }
      activateBottomTab(btn.dataset.tab);
    });
  });

  initBottomDockGesture();
  initScrollCompactDock();

  $("summary-all-workouts-btn").addEventListener("click", () => {
    $("workouts-layout").classList.remove("mobile-detail-open");
    $("app-shell").classList.remove("wo-detail-active");
    switchTab("workouts");
  });

  $("summary-browse-link").addEventListener("click", () => {
    switchTab("browse");
  });

  $("summary-all-data-btn")?.addEventListener("click", (e) => {
    openAllHealthView(e.currentTarget);
  });

  function openAllHealthView(originEl = null, opts = {}) {
    if (!restoringNavigation) cancelActiveTransition();
    const shouldAnimate = Boolean(!restoringNavigation && originEl && canUseContainerTransform());
    const originMeta = shouldAnimate ? captureOriginCard(originEl) : null;
    pushHealthView("all-health");
    if (originMeta) originByDepth.set(navigationRoute.depth, originMeta);
    if (allHealthExitTimer) {
      clearTimeout(allHealthExitTimer);
      allHealthExitTimer = null;
    }
    allHealthOpen = true;
    allHealthScrollY = window.scrollY || 0;
    setDockCompact(false);
    const ahView = $("all-health-view");
    const renderAllHealthOnOpen = () => {
      if (!overviewCache || overviewCache.empty || allHealthRenderedRef === overviewCache) return;
      if (!restoringNavigation) ahView?.classList.remove("no-anim-replay");
      renderAllHealthView(overviewCache);
    };
    if (originMeta && ahView) {
      runContainerOpenTransition({
        targetEl: ahView,
        originMeta,
        prepare: () => {
          renderAllHealthOnOpen();
          sealOneShotAnimations(ahView);
        },
        onFinish: () => {
          if (!allHealthOpen) return;
          $("app-shell").classList.add("detail-active");
          document.querySelectorAll(".tab-panel").forEach((p) => {
            if (p !== ahView) p.classList.add("hidden");
          });
          ahView.classList.remove("hidden");

        },
      });
      return;
    }
    renderAllHealthOnOpen();
    $("app-shell").classList.add("detail-active");
    const keepEl = opts.keepClosingEl || null;
    document.querySelectorAll(".tab-panel").forEach((p) => {
      if (p === keepEl) return;
      if (p.id === "tab-workouts" && p.classList.contains("ct-keep-mounted")) return;
      p.classList.add("hidden");
    });
    if (ahView) {
      if (restoringNavigation) freezePanelAnimations(ahView);
      ahView.classList.remove("hidden");
      if (!restoringNavigation) triggerViewTransition(ahView, "ios-view-enter");
    }
    if (!restoringNavigation) window.scrollTo({ top: 0, behavior: "instant" });
  }

  function closeAllHealthView() {
    if (!allHealthOpen) return;
    allHealthOpen = false;
    const ahView = $("all-health-view");
    if (!ahView) return;
    triggerViewTransition(ahView, "ios-view-exit-right");

    const finishClose = () => {
      allHealthExitTimer = null;
      ahView.classList.remove("ios-view-exit-right");
      ahView.classList.add("hidden");
      $("app-shell").classList.remove("detail-active");
      document.querySelectorAll(".tab-panel").forEach((p) => {
        if (p.id === "metric-detail-view" || p.id === "all-health-view") return;
        const isBack = p.id === `tab-${currentTab || "summary"}`;
        if (isBack) freezePanelAnimations(p);
        p.classList.toggle("hidden", !isBack);
      });
      updateDockPosition(currentTab || "summary");
      window.scrollTo({ top: allHealthScrollY, behavior: "instant" });
      syncNativeBackState();
      setTimeout(resizeAllCharts, 40);
    };

    const reducedMotion = window.matchMedia && window.matchMedia("(prefers-reduced-motion: reduce)").matches;
    if (reducedMotion) {
      finishClose();
    } else {
      allHealthExitTimer = setTimeout(finishClose, 175);
    }
  }

  $("all-health-back-btn")?.addEventListener("click", () => requestHealthBack(closeAllHealthView));

  async function openProInsightsView(tab = "load", fromTab = currentTab, originEl = null, opts = {}) {
    if (!restoringNavigation) cancelActiveTransition();
    const shouldAnimate = Boolean(!restoringNavigation && originEl && canUseContainerTransform());
    const originMeta = shouldAnimate ? captureOriginCard(originEl) : null;
    pushHealthView("insights", { insightsTab: tab });
    if (originMeta) originByDepth.set(navigationRoute.depth, originMeta);
    if (proInsightsExitTimer) {
      clearTimeout(proInsightsExitTimer);
      proInsightsExitTimer = null;
    }
    proInsightsOpen = true;
    proInsightsTab = tab || "load";
    proInsightsFromTab = fromTab || currentTab || "summary";
    proInsightsScrollY = window.scrollY || 0;
    setDockCompact(false);

    const piView = $("pro-insights-view");
    const piBody = $("pro-insights-body");
    const reuseMountedPro = Boolean(
      restoringNavigation &&
      proInsightsCache &&
      proInsightsRenderedRef === proInsightsCache &&
      proInsightsRenderedTab === proInsightsTab &&
      piBody?.getAttribute("data-mounted-pro") === "1"
    );
    if (!reuseMountedPro && piBody && !proInsightsCache) piBody.removeAttribute("data-mounted-pro");
    if (restoringNavigation && piView) freezePanelAnimations(piView);
    else if (piView) piView.classList.remove("no-anim-replay");

    if (originMeta && piView) {
      const prewarmedPro = proInsightsCache && !proInsightsCache.empty ? proInsightsCache : null;
      const proFetchPromise = prewarmedPro ? null : fetchProInsightsData();
      const afterOpening = runContainerOpenTransition({
        targetEl: piView,
        originMeta,
        prepare: () => {
          if (prewarmedPro && !prewarmedPro.empty) {
            const canReuseHidden = Boolean(
              proInsightsRenderedRef === prewarmedPro &&
              proInsightsRenderedTab === proInsightsTab &&
              piBody?.getAttribute("data-mounted-pro") === "1"
            );
            if (!canReuseHidden) renderProInsightsView(prewarmedPro);
            sealOneShotAnimations(piView);
          } else if (piBody) {
            piBody.innerHTML = '<div class="card"><div class="card-note">正在计算深度生理与训练分析...</div></div>';
          }
        },
        onFinish: () => {
          if (!proInsightsOpen) return;
          $("app-shell").classList.add("detail-active");
          document.querySelectorAll(".tab-panel").forEach((p) => {
            if (p !== piView) p.classList.add("hidden");
          });
          piView.classList.remove("hidden");

        },
      });
      if (!prewarmedPro || prewarmedPro.empty) {
        await fetchAndRenderProInsights({ afterOpening, fetchPromise: proFetchPromise });
      }
      return;
    }

    $("app-shell").classList.add("detail-active");
    const keepEl = opts.keepClosingEl || null;
    document.querySelectorAll(".tab-panel").forEach((p) => {
      if (p === keepEl) return;
      if (p.id === "tab-workouts" && p.classList.contains("ct-keep-mounted")) return;
      p.classList.add("hidden");
    });
    if (piView) {
      piView.classList.remove("hidden");
      if (!restoringNavigation) triggerViewTransition(piView, "ios-view-enter");
    }
    if (!restoringNavigation) window.scrollTo({ top: 0, behavior: "instant" });
    if (!reuseMountedPro) await fetchAndRenderProInsights();
  }

  async function fetchProInsightsData() {
    if (proInsightsCache && !proInsightsCache.empty) return proInsightsCache;
    if (proInsightsInflight) return proInsightsInflight;
    const epoch = preloadEpoch;
    const p = apiJson("/api/v1/dashboard/insights")
      .then((data) => {
        if (epoch === preloadEpoch) proInsightsCache = data;
        return data;
      })
      .finally(() => {
        if (proInsightsInflight === p) proInsightsInflight = null;
      });
    proInsightsInflight = p;
    return p;
  }

  function canPopulateOpening(sheet) {
    return activeCt?.opening && activeCt.sheet === sheet && !restoringNavigation;
  }

  async function fetchAndRenderProInsights(opts = {}) {
    const piBody = $("pro-insights-body");
    if (!proInsightsCache && piBody && !opts.afterOpening) {
      piBody.innerHTML = '<div class="card"><div class="card-note">正在计算深度生理与训练分析...</div></div>';
    }
    const route = navigationRoute;
    try {
      const data = await (opts.fetchPromise || fetchProInsightsData());
      if (opts.afterOpening && !canPopulateOpening($("pro-insights-view")) && !(await opts.afterOpening)) return;
      if (proInsightsOpen && route === navigationRoute) {
        const canReuse = Boolean(
          proInsightsRenderedRef === data &&
          proInsightsRenderedTab === proInsightsTab &&
          piBody?.getAttribute("data-mounted-pro") === "1"
        );
        if (!canReuse) renderProInsightsView(data);
        if (opts.afterOpening) sealOneShotAnimations($("pro-insights-view"));
      }
    } catch (err) {
      if (opts.afterOpening && !(await opts.afterOpening)) return;
      if (piBody && proInsightsOpen && route === navigationRoute) {
        piBody.innerHTML = `<div class="card"><div class="card-note">加载洞察失败：${escapeHtml(err.message)}</div></div>`;
      }
    }
  }

  function closeProInsightsView() {
    if (!proInsightsOpen) return;
    proInsightsOpen = false;
    const piView = $("pro-insights-view");
    if (!piView) return;
    triggerViewTransition(piView, "ios-view-exit-right");

    const finishClose = () => {
      proInsightsExitTimer = null;
      piView.classList.remove("ios-view-exit-right");
      piView.classList.add("hidden");
      $("app-shell").classList.remove("detail-active");
      const targetTab = proInsightsFromTab || currentTab || "summary";
      document.querySelectorAll(".tab-panel").forEach((p) => {
        if (p.id === "metric-detail-view" || p.id === "all-health-view" || p.id === "pro-insights-view") return;
        const isBack = p.id === `tab-${targetTab}`;
        if (isBack) freezePanelAnimations(p);
        p.classList.toggle("hidden", !isBack);
      });
      updateDockPosition(targetTab);
      window.scrollTo({ top: proInsightsScrollY, behavior: "instant" });
      syncNativeBackState();
      setTimeout(resizeAllCharts, 40);
    };

    const reducedMotion = window.matchMedia && window.matchMedia("(prefers-reduced-motion: reduce)").matches;
    if (reducedMotion) {
      finishClose();
    } else {
      proInsightsExitTimer = setTimeout(finishClose, 175);
    }
  }

  $("pro-insights-back-btn")?.addEventListener("click", () => requestHealthBack(closeProInsightsView));
  $("wo-pro-insights-btn")?.addEventListener("click", (e) => openProInsightsView("aerobic", "workouts", e.currentTarget));
  $("wo-export-tcx-all")?.addEventListener("click", () => {
    if (typeof window.__panelNative?.exportWorkoutsTcx === "function") {
      window.__panelNative.exportWorkoutsTcx();
    } else {
      showToast("当前版本不支持批量导出 TCX");
    }
  });
  $("browse-pro-insights-btn")?.addEventListener("click", (e) => openProInsightsView("load", "browse", e.currentTarget));

  // -----------------------------------------------------------------------
  // AI insight view: first-class view-stack page (same container transform as details)
  // -----------------------------------------------------------------------

  function openAiInsightView(originEl = null, opts = {}) {
    if (!restoringNavigation) cancelActiveTransition();
    const shouldAnimate = Boolean(!restoringNavigation && originEl && canUseContainerTransform());
    const originMeta = shouldAnimate ? captureOriginCard(originEl) : null;
    pushHealthView("ai");
    if (originMeta) originByDepth.set(navigationRoute.depth, originMeta);
    if (aiInsightExitTimer) {
      clearTimeout(aiInsightExitTimer);
      aiInsightExitTimer = null;
    }
    aiInsightOpen = true;
    aiInsightScrollY = window.scrollY || 0;
    setDockCompact(false);
    const view = $("ai-insight-view");
    const renderView = () => {
      if (!restoringNavigation) view?.classList.remove("no-anim-replay");
      window.__onAiViewOpened?.();
      window.__renderAiView?.();
    };
    if (originMeta && view) {
      runContainerOpenTransition({
        targetEl: view,
        originMeta,
        prepare: () => {
          renderView();
          sealOneShotAnimations(view);
        },
        onFinish: () => {
          if (!aiInsightOpen) return;
          $("app-shell").classList.add("detail-active");
          document.querySelectorAll(".tab-panel").forEach((p) => {
            if (p !== view) p.classList.add("hidden");
          });
          view.classList.remove("hidden");
        },
      });
      return;
    }
    renderView();
    $("app-shell").classList.add("detail-active");
    const keepEl = opts.keepClosingEl || null;
    document.querySelectorAll(".tab-panel").forEach((p) => {
      if (p === keepEl) return;
      if (p.id === "tab-workouts" && p.classList.contains("ct-keep-mounted")) return;
      p.classList.add("hidden");
    });
    if (view) {
      if (restoringNavigation) freezePanelAnimations(view);
      view.classList.remove("hidden");
      if (!restoringNavigation) triggerViewTransition(view, "ios-view-enter");
    }
    if (!restoringNavigation) window.scrollTo({ top: 0, behavior: "instant" });
  }

  function closeAiInsightView() {
    if (!aiInsightOpen) return;
    aiInsightOpen = false;
    const view = $("ai-insight-view");
    if (!view) return;
    triggerViewTransition(view, "ios-view-exit-right");
    const finishClose = () => {
      aiInsightExitTimer = null;
      view.classList.remove("ios-view-exit-right");
      view.classList.add("hidden");
      $("app-shell").classList.remove("detail-active");
      document.querySelectorAll(".tab-panel").forEach((p) => {
        if (p.id === "metric-detail-view" || p.id === "all-health-view" || p.id === "pro-insights-view" || p.id === "ai-insight-view") return;
        const isBack = p.id === `tab-${currentTab || "summary"}`;
        if (isBack) freezePanelAnimations(p);
        p.classList.toggle("hidden", !isBack);
      });
      updateDockPosition(currentTab || "summary");
      window.scrollTo({ top: aiInsightScrollY, behavior: "instant" });
      syncNativeBackState();
      setTimeout(resizeAllCharts, 40);
    };
    const reducedMotion = window.matchMedia && window.matchMedia("(prefers-reduced-motion: reduce)").matches;
    if (reducedMotion) {
      finishClose();
    } else {
      aiInsightExitTimer = setTimeout(finishClose, 175);
    }
  }

  $("ai-view-back-btn")?.addEventListener("click", () => requestHealthBack(closeAiInsightView));
  window.__openAiView = (originEl) => openAiInsightView(originEl || null);
  window.__isAiViewOpen = () => aiInsightOpen;

  // Push / Pop Metric Detail Stack
  const RESEARCH_PANELS = {
    research_heart: { title: "心脏健康研究", trend: "周期筛查平均心率", unit: "次/分", color: "var(--apple-red)" },
    research_breath: { title: "呼吸健康研究", trend: "夜间平均呼吸率", unit: "次/分", color: "var(--apple-teal)" },
    research_vascular: { title: "血管健康研究", trend: "脉搏波传导速度", unit: "米/秒", color: "var(--apple-blue)" },
    research_plateau: { title: "高原血氧研究", trend: "血氧饱和度", unit: "%", color: "var(--apple-indigo)" },
    research_pressure: { title: "血压相关研究", trend: "收缩压", unit: "mmHg", color: "var(--apple-red)" },
    research_sleep: { title: "睡眠呼吸暂停研究", trend: "整夜平均血氧", unit: "%", color: "var(--apple-indigo)" },
  };

  document.querySelectorAll("[data-research-icon]").forEach(icon => {
    icon.innerHTML = icon.dataset.researchIcon === "vascular"
      ? '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" aria-hidden="true"><path d="M5 19V6m0 8c7 0 8-8 14-8M5 17c6 0 8 2 14 2"/><circle cx="19" cy="6" r="1"/><circle cx="19" cy="19" r="1"/></svg>'
      : appleCategoryIconSvg(icon.dataset.researchIcon);
  });

  document.querySelectorAll("#tab-browse button[data-metric^='research_']").forEach(button => {
    button.addEventListener("click", () =>
      openMetricDetail(button.dataset.metric, { fromTab: "browse" }, button));
  });

  function renderSleepApneaDetail(body, data) {
    const levels = [
      { label: "未见异常", range: "AHI < 5", color: "var(--apple-green)" },
      { label: "疑似轻度", range: "5 ≤ AHI ≤ 15", color: "var(--apple-yellow, #EAB620)" },
      { label: "疑似中度", range: "15 < AHI ≤ 30", color: "var(--apple-orange)" },
      { label: "疑似重度", range: "AHI > 30", color: "var(--apple-red)" },
    ];
    const dateKey = date => [date.getFullYear(), date.getMonth() + 1, date.getDate()]
      .map(value => String(value).padStart(2, "0")).join("-");
    const byDay = new Map();
    for (const report of data.reports) {
      const date = new Date(report.time);
      const key = dateKey(date);
      if (!byDay.has(key)) byDay.set(key, report);
    }
    const latest = data.reports[0];
    const first = data.reports.at(-1);
    const levelFor = report => {
      if (Number.isFinite(report?.ahi) && report.ahi >= 0) {
        return levels[report.ahi < 5 ? 0 : report.ahi <= 15 ? 1 : report.ahi <= 30 ? 2 : 3];
      }
      return report?.risk_code === 1 ? levels[0] : null;
    };
    const latestLevel = levelFor(latest);
    const counts = levels.map(level => [...byDay.values()].filter(report => levelFor(report) === level).length);
    const unknownDays = byDay.size - counts.reduce((sum, count) => sum + count, 0);
    const week = latest ? Array.from({ length: 7 }, (_, i) => {
      const day = new Date(latest.time);
      day.setDate(day.getDate() + i - 6);
      return { day, report: byDay.get(dateKey(day)) };
    }) : [];
    const gaugeSegments = levels.map((level, index) =>
      `<line x1="${20 + index * 74}" x2="${82 + index * 74}" y1="35" y2="35"
        stroke="${level.color}" stroke-width="8" stroke-linecap="round"/>`).join("");
    const weekGrid = levels.map((level, index) => {
      const y = 115 - index * 28;
      return `<line x1="22" x2="239" y1="${y}" y2="${y}" stroke="var(--border)"/>
        <text x="252" y="${y + 4}" fill="var(--text-2)" font-size="11">${level.label}</text>`;
    }).join("");
    const weekPoints = week.map(({ day, report }, index) => {
      const x = 22 + index * 36;
      const level = levelFor(report);
      return `${level ? `<circle data-slot="${index}" data-base-op="1" cx="${x}" cy="${115 - levels.indexOf(level) * 28}" r="4" fill="${level.color}"/>` : ""}
        <text x="${x}" y="140" text-anchor="middle" fill="var(--text-2)" font-size="11">${dateKey(day).slice(5)}</text>`;
    }).join("");
    body.dataset.mountedMetric = data.metric;
    body.innerHTML = `
      <div class="section-head"><h2>最新检测</h2></div>
      <div class="card apple-chart-card">
        ${latest ? `<p class="card-note">${dateKey(new Date(latest.time))}</p>
        <div class="scrub-main-row"><strong class="scrub-value" style="color:${latestLevel?.color || "var(--text)"}">
          ${latestLevel?.label || `设备等级 ${latest.risk_code}`}
        </strong></div>
        <svg class="apple-svg-chart" viewBox="0 0 324 51" role="img" aria-label="AHI 四级参考标尺">
          ${gaugeSegments}
          ${latestLevel ? `<path d="M43 17h16l-8 9z" fill="var(--text)" transform="translate(${levels.indexOf(latestLevel) * 74} 0)"/>` : ""}
        </svg>
        <div class="chart-legend-row">${levels.map(level => `
          <span class="chart-legend-item"><span class="ring-swatch" style="background:${level.color}"></span>
          ${level.label} <small>${escapeHtml(level.range)}</small></span>`).join("")}</div>
        ${latest.ahi == null ? "" : `<p class="card-note">AHI ${fmtNum(latest.ahi, 1)}</p>`}` :
        '<p class="card-note">暂无检测结果</p>'}
      </div>
      ${latest ? `
        <div class="section-head"><h2>检测分布</h2></div>
        <div class="card">
          <p class="card-note">${dateKey(new Date(first.time))} 至 ${dateKey(new Date(latest.time))} · 每日取最后一次检测</p>
          <div class="kv-list">${levels.map((level, index) => `
            <div class="kv-row"><span class="kv-k">${level.label}</span>
            <strong class="kv-v">${counts[index]} 天</strong></div>`).join("")}
            ${unknownDays ? `<div class="kv-row"><span class="kv-k">等级待识别</span><strong class="kv-v">${unknownDays} 天</strong></div>` : ""}
          </div>
        </div>
        <div class="section-head"><h2>近 7 天趋势</h2></div>
        <div class="card apple-chart-card">
          <p class="card-note" data-sleep-apnea-readout data-default="${week.filter(entry => entry.report).length} 天有检测结果">${week.filter(entry => entry.report).length} 天有检测结果</p>
          <svg class="apple-svg-chart" viewBox="0 0 324 150" role="img" aria-label="最近七天睡眠呼吸暂停检测分布">
            ${weekGrid}${weekPoints}
            ${scrubCursorLine(18, 128)}
          </svg>
        </div>
        <div class="card grouped-card">
          ${week.map(({ day, report }) => `<div class="grouped-row"><span>${dateKey(day).slice(5)}</span>
          <strong style="color:${levelFor(report)?.color || "var(--text)"}">${levelFor(report)?.label || (report ? `设备等级 ${report.risk_code}` : "暂无检测")}</strong></div>`).join("")}
        </div>` : ""}
      ${data.samples.length ? `<div class="section-head"><h2>整夜血氧与心率</h2></div>
        <div class="card"><div class="kv-list">${data.samples.slice(-14).reverse().map(row => `
          <div class="kv-row"><span class="kv-k">${escapeHtml(row.date)}</span>
          <span class="kv-v">${row.value == null ? "—" : fmtNum(row.value, 1) + "%"} ·
          ${row.heart_rate == null ? "—" : fmtNum(row.heart_rate, 0) + " 次/分"}</span></div>`).join("")}</div></div>` : ""}
    `;
    const apneaChart = body.querySelector('svg[aria-label="最近七天睡眠呼吸暂停检测分布"]');
    if (apneaChart && week.length) {
      const readout = body.querySelector("[data-sleep-apnea-readout]");
      const defaultText = readout?.dataset.default || readout?.textContent || "";
      const circles = [...apneaChart.querySelectorAll("[data-slot]")];
      attachSimpleSvgScrub(apneaChart, week.map(({ day, report }, index) => ({
        index, cx: 22 + index * 36, day, report,
      })), {
        onPick: slot => {
          circles.forEach(el => {
            const hit = Number(el.dataset.slot) === slot.index;
            el.classList.toggle("scrub-hit", hit);
            el.classList.toggle("scrub-dim", !hit);
          });
          if (!readout) return;
          const dateText = dateKey(slot.day).slice(5);
          if (!slot.report) {
            readout.textContent = `${dateText} · 暂无检测`;
            return;
          }
          const level = levelFor(slot.report);
          const label = level?.label || `设备等级 ${slot.report.risk_code}`;
          const ahi = Number.isFinite(slot.report.ahi) ? ` · AHI ${fmtNum(slot.report.ahi, 1)}` : "";
          readout.textContent = `${dateText} · ${label}${ahi}`;
        },
        onReset: () => {
          circles.forEach(el => el.classList.remove("scrub-hit", "scrub-dim"));
          if (readout) readout.textContent = defaultText;
        },
      });
    }
  }

  const heartDetectionDialog = $("heart-detection-dialog");
  $("heart-detection-close").addEventListener("click", () => heartDetectionDialog.close());
  heartDetectionDialog.addEventListener("cancel", () => heartDetectionDialog.close());
  heartDetectionDialog.addEventListener("close", () => syncNativeBackState());

  function showHeartDetection(row, label, detail, note = "华为创新研究设备筛查结果，仅供参考。") {
    const { min, max, intervals = [], classes = [], amplitudes = [] } = detail || {};
    const beats = [];
    let elapsed = 0;
    // The first RR interval precedes the measurement timeline.
    intervals.slice(1).forEach((interval, index) => {
      if (!Number.isFinite(interval) || interval <= 0) return;
      const start = elapsed;
      elapsed += interval / 1000;
      beats.push({ start, end: elapsed, bpm: 60000 / interval, kind: classes[index + 1], amplitude: amplitudes[index + 1] });
    });
    const maxAmplitude = Math.max(1, ...beats.filter(beat => beat.kind !== 6 && Number.isFinite(beat.amplitude))
      .map(beat => beat.amplitude));
    const palette = { 3: "var(--apple-red)", 6: "var(--text-3)", 8: "var(--apple-orange)" };
    const charts = Array.from({ length: Math.ceil(elapsed / 15) }, (_, index) => {
      const start = index * 15;
      const stop = start + 15;
      const visible = beats.filter(beat => beat.start < stop && beat.end > start);
      const points = visible.filter(beat => beat.end >= start && beat.end < stop && beat.kind !== 6);
      const values = points.map(beat => beat.bpm);
      const lo = values.length ? Math.floor(Math.min(...values) / 10) * 10 : 40;
      const hi = values.length ? Math.max(lo + 10, Math.ceil(Math.max(...values) / 10) * 10) : 90;
      const x = time => 17 + (time - start) / 15 * 263;
      const y = bpm => 86 - (bpm - lo) / (hi - lo) * 64;
      const uid = ++svgUid;
      const paths = [];
      let run = [];
      for (const beat of visible) {
        if (beat.kind === 6) {
          if (run.length) paths.push(run);
          run = [];
        } else if (beat.end >= start && beat.end < stop) {
          run.push(beat);
        }
      }
      if (run.length) paths.push(run);
      return `<div class="card apple-chart-card">
        <h3 class="card-title">${start}–${stop} 秒测量数据</h3>
        <svg class="apple-svg-chart" viewBox="0 0 320 162" role="img" aria-label="${start} 至 ${stop} 秒逐搏心率与心搏分类">
          <defs><clipPath id="heart-beats-${uid}"><rect x="17" y="18" width="263" height="127"/></clipPath></defs>
          <path d="M17 22H280 M17 54H280 M17 86H280 M17 145H280" stroke="var(--border)" fill="none"/>
          <text x="286" y="26" font-size="11" fill="var(--text-2)">${hi}</text>
          <text x="286" y="90" font-size="11" fill="var(--text-2)">${lo}</text>
          <g clip-path="url(#heart-beats-${uid})">
            ${visible.map(beat => {
              const left = x(beat.start);
              const right = x(beat.end);
              const width = right - left;
              const color = palette[beat.kind] || "var(--apple-teal)";
              const peak = 145 - 44 * beat.amplitude / maxAmplitude;
              return beat.kind === 6
                ? `<rect x="${left}" y="22" width="${width}" height="123" fill="${color}" opacity=".23"/>`
                : Number.isFinite(beat.amplitude) ? `<path data-beat-peak="${peak}" d="M${left} 145 C${left + width * .22} 143 ${left + width * .22} ${peak} ${left + width * .5} ${peak}
                   S${right - width * .22} 143 ${right} 145 Z"
                   fill="${color}" fill-opacity=".32" stroke="${color}" stroke-width=".7"/>` : "";
            }).join("")}
            ${paths.map(group => `<polyline points="${group.map(beat => `${x(beat.end)},${y(beat.bpm)}`).join(" ")}"
              fill="none" stroke="var(--apple-teal)" stroke-width="1.6"/>`).join("")}
            ${points.map(beat => `<circle cx="${x(beat.end)}" cy="${y(beat.bpm)}" r="2" fill="var(--apple-teal)"/>`).join("")}
          </g>
          ${[0, 5, 10, 15].map(offset => `<text x="${x(start + offset)}" y="159" text-anchor="middle"
            font-size="10" fill="var(--text-2)">${start + offset}s</text>`).join("")}
        </svg>
      </div>`;
    }).join("");
    $("heart-detection-body").innerHTML = `
      <div class="card">
        <p class="card-note">${escapeHtml(new Date(row.time).toLocaleString("zh-CN", { hour12: false }))}</p>
        <h3 class="card-title" style="color:var(--apple-orange)">${escapeHtml(label)}</h3>
        <div class="kv-list">
          <div class="kv-row"><span class="kv-k">平均心率</span><strong class="kv-v">${fmtNum(row.value, 0)} 次/分</strong></div>
          ${min > 0 && max >= min ? `<div class="kv-row"><span class="kv-k">心率范围</span><strong class="kv-v">${fmtNum(min, 0)}–${fmtNum(max, 0)} 次/分</strong></div>` : ""}
        </div>
        <p class="card-note">${escapeHtml(note)}</p>
      </div>
      ${charts ? '<p class="card-note">上方折线为逐搏心率；下方按 RR 间期和 PPG 相对振幅绘制心搏，青色为普通心搏，粉色为不规则标记，橙色为疑似早搏，灰色为干扰。</p>' + charts :
        '<div class="card"><p class="card-note">此记录无逐搏明细。</p></div>'}`;
    heartDetectionDialog.showModal();
    $("heart-detection-body").scrollTop = 0;
    syncNativeBackState();
  }

  const HEART_SOURCE_KEY = "hwh_heart_source";
  const HEART_SOURCES = ["research", "health", "local"];

  function readHeartSource() {
    try {
      const value = localStorage.getItem(HEART_SOURCE_KEY);
      return HEART_SOURCES.includes(value) ? value : "research";
    } catch (_) {
      return "research";
    }
  }

  function writeHeartSource(value) {
    if (!HEART_SOURCES.includes(value)) return;
    try { localStorage.setItem(HEART_SOURCE_KEY, value); } catch (_) {}
  }

  function decorateHeartBlocks(body) {
    body.querySelectorAll(":scope > [data-heart-block]").forEach(block => {
      const head = block.querySelector(":scope > .section-head");
      if (!head) return;
      head.classList.add("heart-block-head");
      const title = head.querySelector("h2");
      if (title && !title.querySelector(".heart-block-arrow")) {
        title.insertAdjacentHTML("beforeend",
          '<svg class="heart-block-arrow" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M6 9l6 6 6-6"/></svg>');
      }
      if (!head.dataset.heartBound) {
        head.dataset.heartBound = "1";
        head.setAttribute("role", "button");
        head.setAttribute("tabindex", "0");
        const toggle = () => {
          const collapsed = block.classList.toggle("is-collapsed");
          head.setAttribute("aria-expanded", String(!collapsed));
        };
        head.addEventListener("click", (event) => {
          if (event.target.closest(".heart-filter-wrap")) return;
          toggle();
        });
        head.addEventListener("keydown", (event) => {
          if (event.key === "Enter" || event.key === " ") {
            event.preventDefault();
            if (event.target.closest(".heart-filter-wrap")) return;
            toggle();
          }
        });
      }
      head.setAttribute("aria-expanded", String(!block.classList.contains("is-collapsed")));
    });
  }

  function collapseHeartBlocksByDefault(body) {
    const expandedByDefault = new Set(["stats", "risk"]);
    body.querySelectorAll(":scope > [data-heart-block]").forEach(block => {
      const collapsed = !expandedByDefault.has(block.dataset.heartBlock);
      block.classList.toggle("is-collapsed", collapsed);
      const head = block.querySelector(":scope > .section-head");
      head?.setAttribute("aria-expanded", String(!collapsed));
    });
  }

  function renderHeartResearchDetail(body, data) {
    const newestPlausibleTime = Date.now() + 5 * 60 * 1000;
    const cleanRows = rows => (rows || []).filter(row => row?.time != null
      && Number.isFinite(Number(row.time))
      && Number(row.time) <= newestPlausibleTime
      && row.value != null)
      .slice().sort((a, b) => a.time - b.time);
    const sources = {
      research: {
        label: "华为健康研究",
        rows: cleanRows(data.detections),
        details: data.details || {},
        labels: {0: "未见异常", 1: "不规则心律", 4: "疑似房颤", 8: "疑似早搏（不规则心律）"},
        short: {0: "未见异常", 1: "不规则心律", 4: "疑似房颤", 8: "疑似早搏"},
        categories: [0, 8, 4, 1],
      },
      health: {
        label: "华为运动健康",
        rows: cleanRows(data.health_detections),
        details: data.health_details || {},
        labels: {0: "未见心律异常", 1: "不规则心律", 4: "疑似房颤", 8: "疑似早搏"},
        short: {0: "未见心律异常", 1: "不规则心律", 4: "疑似房颤", 8: "疑似早搏"},
        categories: [0, 8, 4],
      },
      local: {
        label: "本软件算法",
        rows: cleanRows(data.local_detections),
        details: data.local_details || {},
        labels: {0: "规则心率", 1: "不规则心律", 4: "疑似房颤", 8: "疑似早搏"},
        short: {0: "规则心率", 1: "不规则心律", 4: "疑似房颤", 8: "疑似早搏"},
        categories: [0, 8, 4, 1],
      },
    };
    const colors = {
      0: "var(--apple-green)",
      1: "var(--apple-yellow, #EAB620)",
      4: "var(--apple-red)",
      8: "var(--apple-orange)",
    };
    const heartSource = () => {
      let source = readHeartSource();
      if (!sources[source].rows.length) {
        const fallback = HEART_SOURCES.find(id => sources[id].rows.length);
        if (fallback) source = fallback;
      }
      return source;
    };
    let currentSource = heartSource();
    let heartChart = "line";
    try {
      const storedChart = localStorage.getItem("hwh_heart_chart");
      if (storedChart === "line" || storedChart === "bar") heartChart = storedChart;
    } catch (_) {}
    let scope = 0;
    let mode = "automatic";
    let filter = "all";
    let shown = 30;
    const scopes = ["日", "周", "月", "半年", "全年"];
    const filters = [
      { id: "all", label: "全部" },
      { id: "normal", label: "规则心率" },
      { id: "irregular", label: "不规则心律" },
      { id: "premature", label: "疑似早搏" },
      { id: "af", label: "疑似房颤" },
    ];
    const dateKey = time => new Date(time).toLocaleDateString("sv-SE");
    const clockKey = time => new Date(time).toLocaleTimeString("zh-CN", { hour: "2-digit", minute: "2-digit", hour12: false });
    const dateTimeKey = time => new Date(time).toLocaleString("zh-CN", { hour12: false });
    const startOfDay = date => new Date(date.getFullYear(), date.getMonth(), date.getDate());
    const codeColor = code => colors[code] || "var(--text-2)";
    const resultColor = text => /未见|正常/.test(text) ? colors[0]
      : /房颤/.test(text) ? colors[4]
      : /早搏/.test(text) ? colors[8]
      : /不规则|异常/.test(text) ? colors[1] : "var(--text-2)";
    const riskLevel = code => ({ 0: "正常", 1: "低风险", 2: "中风险", 3: "高风险" }[code]
      || (code != null ? `等级 ${code}` : "未知"));
    const riskColor = code => code === 0 || code === 1 ? colors[0]
      : code === 2 ? colors[8] : code === 3 ? colors[4] : "var(--text-2)";
    const percent = value => {
      const number = Number(value);
      if (!Number.isFinite(number)) return "—";
      const pct = number * 100;
      return `${fmtNum(pct, pct < 1 ? 1 : 0)}%`;
    };
    const latestAny = sources[currentSource].rows.at(-1)
      || sources.research.rows.at(-1) || sources.health.rows.at(-1) || sources.local.rows.at(-1);

    function riskMarkup() {
      const predictions = (data.predictions || []).filter(row => Number.isFinite(row?.time)).slice().sort((a, b) => a.time - b.time);
      const stats = (data.prediction_statistics || []).filter(row => Number.isFinite(row?.time)).slice().sort((a, b) => a.time - b.time);
      const history = (data.prediction_history || []).filter(row => Number.isFinite(row?.time)).slice().sort((a, b) => a.time - b.time);
      if (!predictions.length && !stats.length && !history.length) return "";
      const latest = predictions.at(-1);
      const latestStat = stats.at(-1);
      const levelCounts = {};
      for (const row of predictions) levelCounts[row.code] = (levelCounts[row.code] || 0) + 1;
      const levelSummary = Object.keys(levelCounts).sort().map(code => `${riskLevel(Number(code))} ${levelCounts[code]} 次`).join(" · ");
      const recentStats = stats.slice(-7).reverse();
      const recentHistory = history.slice(-5).reverse();
      const riskBlock = `
        <div class="heart-block" data-heart-block="risk">
          <div class="section-head"><h2>心脏风险预测</h2></div>
          <div class="card apple-chart-card">
            ${latest ? `<div style="display:flex;justify-content:space-between;align-items:flex-end;gap:12px">
              <div>
                <p class="card-note">最新风险预测</p>
                <strong style="font-size:26px;color:${riskColor(latest.code)}">${escapeHtml(riskLevel(latest.code))}</strong>
                <span class="scrub-unit">风险概率 ${percent(latest.value)}</span>
              </div>
              <div style="text-align:right">
                <p class="card-note">评估时间</p>
                <strong style="font-size:14px">${escapeHtml(dateTimeKey(latest.time))}</strong>
              </div>
            </div>
            <div class="kv-list" style="margin-top:10px">
              <div class="kv-row"><span class="kv-k">风险概率</span><strong class="kv-v">${percent(latest.value)}</strong></div>
              <div class="kv-row"><span class="kv-k">预测等级分布</span><strong class="kv-v">${escapeHtml(levelSummary || "—")}</strong></div>
              ${latestStat ? `<div class="kv-row"><span class="kv-k">最近统计 ${escapeHtml(dateKey(latestStat.time))}</span><strong class="kv-v">预测 ${fmtNum(latestStat.count, 0)} 次 · 预警 ${fmtNum(latestStat.warnings, 0)} 次</strong></div>` : ""}
            </div>` : '<p class="card-note">暂无风险预测数据</p>'}
          </div>
        </div>`;
      const statsBlock = `
        <div class="heart-block" data-heart-block="risk_stats">
          <div class="section-head"><h2>预测统计</h2></div>
          <div class="card grouped-card">
            ${recentStats.length ? `
              <div class="grouped-row" style="pointer-events:none"><span><strong>每日预测统计</strong><small class="seg-time">最近 ${recentStats.length} 天 · 共 ${stats.length} 天</small></span></div>
              ${recentStats.map(row => `<div class="grouped-row">
                <span><strong>${escapeHtml(dateKey(row.time))}</strong><small class="seg-time">平均风险 ${percent(row.value)}</small></span>
                <strong class="grouped-val">预测 ${fmtNum(row.count, 0)} 次 · 预警 ${fmtNum(row.warnings, 0)} 次</strong>
              </div>`).join("")}` : '<p class="card-note">暂无预测统计数据</p>'}
          </div>
        </div>`;
      const historyBlock = `
        <div class="heart-block" data-heart-block="risk_history">
          <div class="section-head"><h2>预测历史</h2></div>
          <div class="card grouped-card">
            ${recentHistory.length ? `
              <div class="grouped-row" style="pointer-events:none"><span><strong>最近预测记录</strong><small class="seg-time">最近 ${recentHistory.length} 条 · 共 ${history.length} 条</small></span></div>
              ${recentHistory.map(row => `<div class="grouped-row">
                <span><strong>${escapeHtml(dateTimeKey(row.time))}</strong><small class="seg-time">${escapeHtml(riskLevel(row.code))} · 基于 ${fmtNum(row.features, 0)} 项特征</small></span>
                <strong class="grouped-val">${Number(row.count) > 0 ? `测量 ${fmtNum(row.count, 0)} 次` : "已完成评估"}</strong>
              </div>`).join("")}` : '<p class="card-note">暂无预测历史</p>'}
          </div>
        </div>`;
      return riskBlock + statsBlock + historyBlock;
    }

    body.dataset.mountedMetric = data.metric;
    body.innerHTML = `
      <div class="heart-block" data-heart-block="stats">
        <div class="section-head"><h2>测量统计</h2></div>
        <div class="card apple-chart-card" data-heart-stat-card>
          <div class="scope-seg has-thumb" role="group" aria-label="测量统计周期">
            <div class="seg-thumb" data-heart-scope-thumb style="--seg-count:5;--seg-idx:0" aria-hidden="true"></div>
            ${scopes.map((title, index) => `<button type="button" class="scope-btn" data-heart-scope="${index}">${title}</button>`).join("")}
          </div>
          <div style="display:flex;align-items:center;justify-content:space-between;gap:10px;margin-top:10px;flex-wrap:wrap">
            <input class="ios-date-input" type="date" aria-label="统计日期" style="margin:0" ${latestAny ? `value="${dateKey(latestAny.time)}" max="${dateKey(latestAny.time)}" min="${dateKey(latestAny.time)}"` : "disabled"}>
            <div class="scope-seg has-thumb heart-chart-toggle" role="group" aria-label="图表类型">
              <div class="seg-thumb" data-heart-chart-thumb style="--seg-count:2;--seg-idx:0" aria-hidden="true"></div>
              <button type="button" class="scope-btn" data-heart-chart="line">折线</button>
              <button type="button" class="scope-btn" data-heart-chart="bar">柱状</button>
            </div>
          </div>
          <p class="card-note" data-heart-source-note style="margin-top:6px"></p>
          <div data-heart-stat></div>
        </div>
      </div>
      <div class="heart-block" data-heart-block="records">
        <div class="section-head">
          <h2>检测记录</h2>
          <div class="heart-filter-wrap">
            <button type="button" class="mini-pill-btn heart-filter-btn" data-heart-filter-btn aria-haspopup="menu" aria-expanded="false">筛选 · 全部</button>
            <div class="heart-filter-menu hidden" data-heart-filter-menu role="menu">
              ${filters.map(item => `<button type="button" role="menuitem" class="${filter === item.id ? "active" : ""}" data-heart-filter="${item.id}">${item.label}</button>`).join("")}
            </div>
          </div>
        </div>
        <div class="card grouped-card">
          <div class="scope-seg has-thumb" style="grid-template-columns: repeat(2, minmax(0, 1fr))" role="group" aria-label="检测记录类型">
            <div class="seg-thumb" data-heart-mode-thumb style="--seg-count:2;--seg-idx:0" aria-hidden="true"></div>
            <button type="button" class="scope-btn" data-heart-mode="automatic">自动测量</button>
            <button type="button" class="scope-btn" data-heart-mode="reports">筛查报告</button>
          </div>
          <div data-heart-history></div>
          <button type="button" data-heart-more class="grouped-row hidden">加载更多</button>
        </div>
      </div>
      ${riskMarkup()}`;
    const dateInput = body.querySelector("input[type=date]");
    const stat = body.querySelector("[data-heart-stat]");
    const history = body.querySelector("[data-heart-history]");
    const more = body.querySelector("[data-heart-more]");
    const sourceNote = body.querySelector("[data-heart-source-note]");
    const filterBtn = body.querySelector("[data-heart-filter-btn]");
    const filterMenu = body.querySelector("[data-heart-filter-menu]");

    function periodFor(scopeIndex) {
      const baseKey = dateInput.value || dateKey(latestAny?.time ?? Date.now());
      const endDate = new Date(baseKey + "T00:00:00");
      const from = new Date(endDate);
      const to = new Date(endDate);
      if (scopeIndex === 1) from.setDate(from.getDate() - 6);
      if (scopeIndex === 2) from.setDate(1);
      if (scopeIndex === 3) from.setMonth(from.getMonth() - 5, 1);
      if (scopeIndex === 4) from.setMonth(0, 1);
      to.setDate(to.getDate() + 1);
      return { from, to };
    }

    function categoryFor(row, labels) {
      const label = row.code != null ? (labels[row.code] || row.result || "") : (row.result || "");
      if (row.code === 0 || /未见|正常/.test(label)) return "normal";
      if (row.code === 8 || /早搏/.test(label)) return "premature";
      if (row.code === 4 || /房颤/.test(label)) return "af";
      if (row.code === 1 || /不规则/.test(label)) return "irregular";
      return "other";
    }

    function closeFilterMenu() {
      filterMenu?.classList.add("hidden");
      filterBtn?.setAttribute("aria-expanded", "false");
    }

    function donutChart(counts, total, source) {
      const radius = 44;
      const circumference = 2 * Math.PI * radius;
      let offset = 0;
      const segments = source.categories.map(code => {
        const count = counts[code] || 0;
        if (!count || !total) return "";
        const length = circumference * count / total;
        const gap = length > 3 ? 1.5 : 0;
        const visible = Math.max(0, length - gap);
        const segment = `<circle cx="60" cy="60" r="${radius}" fill="none" stroke="${colors[code]}" stroke-width="13"
          stroke-dasharray="${visible.toFixed(2)} ${(circumference - visible).toFixed(2)}"
          stroke-dashoffset="${(-offset).toFixed(2)}" transform="rotate(-90 60 60)"/>`;
        offset += length;
        return segment;
      }).join("");
      return `<svg viewBox="0 0 120 120" width="108" height="108" role="img" aria-label="心律分类占比" style="flex:none">
        <circle cx="60" cy="60" r="${radius}" fill="none" stroke="var(--border)" stroke-width="13"/>
        ${segments}
        <text x="60" y="57" text-anchor="middle" font-size="20" font-weight="700" fill="var(--text)">${total}</text>
        <text x="60" y="73" text-anchor="middle" font-size="9" fill="var(--text-2)">次测量</text>
      </svg>`;
    }

    function lineChart(selected, bounds, labels) {
      const min = Math.floor(Math.min(...selected.map(row => Number(row.value))) / 10) * 10 - 10;
      const max = Math.ceil(Math.max(...selected.map(row => Number(row.value))) / 10) * 10 + 10;
      const x = time => (14 + 278 * (time - +bounds.from) / (+bounds.to - +bounds.from)).toFixed(1);
      const y = value => (92 - 68 * (value - min) / (max - min)).toFixed(1);
      const buckets = new Map();
      for (const row of selected) {
        const key = scope === 0 ? row.time : dateKey(row.time).slice(0, scope >= 3 ? 7 : 10);
        const group = buckets.get(key) || { time: 0, sum: 0, count: 0 };
        group.time += row.time;
        group.sum += Number(row.value);
        group.count += 1;
        buckets.set(key, group);
      }
      const plotted = [...buckets.values()].map(group => ({
        x: x(group.time / group.count), y: y(group.sum / group.count),
      }));
      const timeline = `<polyline points="${plotted.map(point => `${point.x},${point.y}`).join(" ")}"
        fill="none" stroke="var(--apple-red)" stroke-width="1.8" stroke-linejoin="round"/>` +
        plotted.map(point => `<circle cx="${point.x}" cy="${point.y}" r="2.5" fill="var(--apple-red)"/>`).join("");
      const rhythm = selected.filter(row => labels[row.code]).map(row =>
        `<circle data-heart-rhythm="${row.time}" cx="${x(row.time)}" cy="${row.code === 0 ? 144 : 121}" r="2.8" fill="${codeColor(row.code)}"/>`).join("");
      const ticks = [0, .25, .5, .75, 1].map((fraction, index) => {
        const time = +bounds.from + (+bounds.to - +bounds.from) * fraction;
        const label = scope === 0 ? String(index * 6).padStart(2, "0") + ":00" : dateKey(index === 4 ? time - 1 : time).slice(5);
        return `<text x="${x(time)}" y="171" text-anchor="${index === 0 ? "start" : index === 4 ? "end" : "middle"}" fill="var(--text-2)" font-size="10">${label}</text>`;
      }).join("");
      const svg = `<svg class="apple-svg-chart" viewBox="0 0 324 178" role="img" aria-label="平均心率与心律筛查时间轴">
        <path d="M14 24H292 M14 58H292 M14 92H292 M14 121H292 M14 144H292" stroke="var(--border)" fill="none"/>
        <text x="300" y="28" fill="var(--text-2)" font-size="10">${max}</text>
        <text x="300" y="96" fill="var(--text-2)" font-size="10">${min}</text>
        ${timeline}${rhythm}${ticks}
        ${scrubCursorLine(20, 152)}
        <circle class="heart-line-dot" r="4.5" fill="var(--apple-red)" stroke="var(--surface-solid)" stroke-width="1.5" opacity="0"/>
      </svg>`;
      return {
        svg,
        slots: selected.map((row, index) => ({
          index, cx: Number(x(row.time)), cy: Number(y(row.value)), row,
        })),
      };
    }

    function barChart(selected, bounds, source) {
      const selectedDate = new Date((dateInput.value || dateKey(latestAny?.time ?? Date.now())) + "T00:00:00");
      let bucketCount;
      let bucketOf;
      if (scope === 0) {
        bucketCount = 24;
        bucketOf = row => new Date(row.time).getHours();
      } else if (scope === 1) {
        bucketCount = 7;
        const base = startOfDay(bounds.from);
        bucketOf = row => Math.floor((startOfDay(new Date(row.time)) - base) / 86400000);
      } else if (scope === 2) {
        bucketCount = Math.max(1, selectedDate.getDate());
        bucketOf = row => new Date(row.time).getDate() - 1;
      } else if (scope === 3) {
        bucketCount = 6;
        bucketOf = row => {
          const date = new Date(row.time);
          return (date.getFullYear() - bounds.from.getFullYear()) * 12 + date.getMonth() - bounds.from.getMonth();
        };
      } else {
        bucketCount = selectedDate.getMonth() + 1;
        bucketOf = row => new Date(row.time).getMonth();
      }
      const buckets = Array.from({ length: bucketCount }, () => ({ total: 0, sum: 0, counts: {} }));
      for (const code of source.categories) for (const bucket of buckets) bucket.counts[code] = 0;
      for (const row of selected) {
        const index = bucketOf(row);
        if (index < 0 || index >= bucketCount) continue;
        const bucket = buckets[index];
        bucket.total += 1;
        bucket.sum += Number(row.value) || 0;
        if (row.code in bucket.counts) bucket.counts[row.code] += 1;
      }
      const bucketLabel = index => {
        if (scope === 0) return `${String(index).padStart(2, "0")}:00–${String(index + 1).padStart(2, "0")}:00`;
        if (scope === 1) {
          const day = new Date(bounds.from);
          day.setDate(day.getDate() + index);
          return `${dateKey(+day).slice(5)}`;
        }
        if (scope === 2) return `${String(index + 1).padStart(2, "0")} 日`;
        if (scope === 3) {
          const month = new Date(bounds.from.getFullYear(), bounds.from.getMonth() + index, 1);
          return `${month.getMonth() + 1} 月`;
        }
        return `${index + 1} 月`;
      };
      const maxTotal = Math.max(1, ...buckets.map(bucket => bucket.total));
      const left = 18, right = 296, top = 18, base = 138, plotHeight = base - top;
      const step = (right - left) / bucketCount;
      const barWidth = Math.max(2, Math.min(14, step * 0.62));
      const bars = buckets.map((bucket, index) => {
        const x = left + step * index + (step - barWidth) / 2;
        let y = base;
        const rects = source.categories.map(code => {
          const count = bucket.counts[code] || 0;
          if (!count) return "";
          const height = count / maxTotal * plotHeight;
          y -= height;
          return `<rect x="${x.toFixed(1)}" y="${y.toFixed(1)}" width="${barWidth.toFixed(1)}"
            height="${Math.max(1, height).toFixed(1)}" rx="1.3" fill="${colors[code]}"/>`;
        }).join("");
        return `<g data-slot="${index}" data-base-op="1">${rects}</g>`;
      }).join("");
      const grid = [maxTotal, maxTotal / 2, 0].map((value, index) => {
        const y = index === 0 ? top : index === 1 ? top + plotHeight / 2 : base;
        const text = Number.isInteger(value) ? String(value) : value.toFixed(1);
        return `<line x1="${left}" x2="${right}" y1="${y}" y2="${y}" stroke="var(--border)"/>
          <text x="${right + 4}" y="${y + 3}" fill="var(--text-2)" font-size="9">${text}</text>`;
      }).join("");
      let xLabels = "";
      if (scope === 0) {
        xLabels = [0, 6, 12, 18, 24].map(hour => {
          const x = left + (right - left) * hour / 24;
          return `<text x="${x.toFixed(1)}" y="158" text-anchor="${hour === 0 ? "start" : hour === 24 ? "end" : "middle"}" fill="var(--text-2)" font-size="10">${String(hour).padStart(2, "0")}:00</text>`;
        }).join("");
      } else if (scope === 1) {
        xLabels = Array.from({ length: 7 }, (_, index) => {
          const day = new Date(bounds.from);
          day.setDate(day.getDate() + index);
          const x = left + step * (index + 0.5);
          return `<text x="${x.toFixed(1)}" y="158" text-anchor="middle" fill="var(--text-2)" font-size="9">${dateKey(+day).slice(5)}</text>`;
        }).join("");
      } else if (scope === 2) {
        xLabels = [1, 5, 10, 15, 20, 25, 30].filter(day => day <= bucketCount).map(day => {
          const x = left + step * (day - 0.5);
          return `<text x="${x.toFixed(1)}" y="158" text-anchor="middle" fill="var(--text-2)" font-size="9">${day}</text>`;
        }).join("");
      } else if (scope === 3) {
        xLabels = Array.from({ length: bucketCount }, (_, index) => {
          const month = new Date(bounds.from.getFullYear(), bounds.from.getMonth() + index, 1);
          const x = left + step * (index + 0.5);
          return `<text x="${x.toFixed(1)}" y="158" text-anchor="middle" fill="var(--text-2)" font-size="9">${month.getMonth() + 1}月</text>`;
        }).join("");
      } else {
        xLabels = Array.from({ length: bucketCount }, (_, index) => {
          const x = left + step * (index + 0.5);
          return `<text x="${x.toFixed(1)}" y="158" text-anchor="middle" fill="var(--text-2)" font-size="9">${index + 1}月</text>`;
        }).join("");
      }
      const svg = `<svg class="apple-svg-chart" viewBox="0 0 324 166" role="img" aria-label="按时间分布的心律分类堆叠柱状图">
        ${grid}${bars}${xLabels}
        ${scrubCursorLine(14, 140)}
      </svg>`;
      return {
        svg,
        slots: buckets.map((bucket, index) => ({
          index, cx: left + step * (index + 0.5), bucket, label: bucketLabel(index),
        })),
      };
    }

    function render() {
      currentSource = heartSource();
      const source = sources[currentSource];
      const rows = source.rows;
      const labels = source.labels;
      const details = source.details;
      if (sourceNote) {
        sourceNote.textContent = currentSource === "research"
          ? "数据来源：华为健康研究 · 周期自动筛查（可在右上角自定义切换）"
          : currentSource === "health"
            ? "数据来源：华为运动健康 · 脉搏波心律失常分析（可在右上角自定义切换）"
            : "数据来源：本软件算法 · 按 RR 间期与静息心率 60–100 次/分医学参考独立计算（右上角自定义切换）";
      }
      body.querySelector("[data-heart-scope-thumb]").style.setProperty("--seg-idx", scope);
      body.querySelector("[data-heart-chart-thumb]")?.style.setProperty("--seg-idx", heartChart === "line" ? 0 : 1);
      body.querySelector("[data-heart-mode-thumb]").style.setProperty("--seg-idx", mode === "automatic" ? 0 : 1);
      body.querySelectorAll("[data-heart-scope]").forEach(button => {
        const active = Number(button.dataset.heartScope) === scope;
        button.classList.toggle("active", active);
        button.setAttribute("aria-pressed", String(active));
      });
      body.querySelectorAll("[data-heart-chart]").forEach(button => {
        const active = button.dataset.heartChart === heartChart;
        button.classList.toggle("active", active);
        button.setAttribute("aria-pressed", String(active));
      });
      body.querySelectorAll("[data-heart-filter]").forEach(button => {
        const active = button.dataset.heartFilter === filter;
        button.classList.toggle("active", active);
        button.setAttribute("aria-pressed", String(active));
      });
      if (filterBtn) {
        const filterLabel = filters.find(item => item.id === filter)?.label || "全部";
        filterBtn.textContent = `筛选 · ${filterLabel}`;
      }
      body.querySelectorAll("[data-heart-mode]").forEach(button => {
        const active = button.dataset.heartMode === mode;
        button.classList.toggle("active", active);
        button.setAttribute("aria-pressed", String(active));
      });
      if (rows.length) {
        const first = rows[0].time, last = rows.at(-1).time;
        dateInput.disabled = false;
        dateInput.min = dateKey(first);
        dateInput.max = dateKey(last);
        if (!dateInput.value || dateInput.value < dateInput.min || dateInput.value > dateInput.max) {
          dateInput.value = dateKey(last);
        }
      } else {
        dateInput.disabled = true;
      }
      const bounds = periodFor(scope);
      const selected = rows.filter(row => row.time >= +bounds.from && row.time < +bounds.to);
      const counts = {};
      for (const code of source.categories) counts[code] = 0;
      let unknown = 0;
      for (const row of selected) {
        if (row.code in counts) counts[row.code] += 1;
        else unknown += 1;
      }
      const newest = selected.at(-1);
      const categories = source.categories.map(code => ({ code, label: source.short[code], color: colors[code] }));
      const legend = categories.map(category =>
        `<span class="chart-legend-item"><span class="ring-swatch" style="background:${category.color}"></span>${category.label}</span>`).join("");
      const breakdown = categories.map(category => {
        const count = counts[category.code] || 0;
        const share = Math.round(count / selected.length * 100);
        return `<div class="kv-row"><span class="kv-k" style="color:${category.color}">${category.label}</span>
          <strong class="kv-v">${count} 次${count ? ` · ${share || "<1"}%` : ""}</strong></div>`;
      }).join("") + (unknown ? `<div class="kv-row"><span class="kv-k">分类待识别</span><strong class="kv-v">${unknown} 次</strong></div>` : "");
      const chart = selected.length
        ? (heartChart === "bar" ? barChart(selected, bounds, source) : lineChart(selected, bounds, labels))
        : null;
      stat.innerHTML = selected.length ? `
        <div style="display:flex;justify-content:space-between;align-items:flex-end;gap:12px;margin:10px 0 2px">
          <div>
            <p class="card-note" data-heart-hero-time>检测结果 ${clockKey(newest.time)}</p>
            <strong data-heart-hero-label style="font-size:22px;color:${codeColor(newest.code)}">${escapeHtml(labels[newest.code] || "分类待识别")}</strong>
          </div>
          <div style="text-align:right">
            <p class="card-note">平均心率</p>
            <strong class="scrub-value" data-heart-hero-value style="font-size:26px;color:var(--apple-red)">${fmtNum(newest.value, 0)}</strong><span class="scrub-unit">次/分</span>
          </div>
        </div>
        ${chart.svg}
        <p class="card-note" data-heart-scrub-readout style="margin-top:4px;min-height:16px;visibility:hidden"></p>
        <div class="chart-legend-row">${legend}</div>
        <div style="display:flex;align-items:center;gap:16px;margin-top:12px">
          ${donutChart(counts, selected.length, source)}
          <div class="kv-list" style="flex:1;min-width:0">${breakdown}</div>
        </div>
        <p class="card-note" style="margin-top:8px">筛查结果仅供参考，不作为医疗诊断依据。</p>` : '<p class="card-note" style="margin-top:12px">此期间暂无自动测量</p>';
      if (selected.length) {
        const svgEl = stat.querySelector("svg");
        const heroTime = stat.querySelector("[data-heart-hero-time]");
        const heroLabel = stat.querySelector("[data-heart-hero-label]");
        const heroValue = stat.querySelector("[data-heart-hero-value]");
        const readoutEl = stat.querySelector("[data-heart-scrub-readout]");
        const setHero = (timeText, labelText, tone, valueText) => {
          if (heroTime) heroTime.textContent = timeText;
          if (heroLabel) {
            heroLabel.textContent = labelText;
            heroLabel.style.color = tone;
          }
          if (heroValue) heroValue.textContent = valueText;
        };
        const resetHero = () => setHero(
          `检测结果 ${clockKey(newest.time)}`,
          labels[newest.code] || "分类待识别",
          codeColor(newest.code),
          fmtNum(newest.value, 0)
        );
        if (heartChart === "line") {
          const dot = svgEl?.querySelector(".heart-line-dot");
          const rhythmDots = [...(svgEl?.querySelectorAll("[data-heart-rhythm]") || [])];
          attachSimpleSvgScrub(svgEl, chart.slots, {
            onPick: slot => {
              const row = slot.row;
              setHero(`检测结果 ${clockKey(row.time)}`, labels[row.code] || "分类待识别",
                codeColor(row.code), fmtNum(row.value, 0));
              if (dot) {
                dot.setAttribute("cx", slot.cx.toFixed(1));
                dot.setAttribute("cy", slot.cy.toFixed(1));
                dot.setAttribute("fill", codeColor(row.code));
                dot.setAttribute("opacity", "1");
              }
              rhythmDots.forEach(el => {
                const hit = el.dataset.heartRhythm === String(row.time);
                el.setAttribute("opacity", hit ? "1" : "0.22");
                el.setAttribute("r", hit ? "4" : "2.8");
              });
            },
            onReset: () => {
              resetHero();
              dot?.setAttribute("opacity", "0");
              rhythmDots.forEach(el => {
                el.setAttribute("opacity", "1");
                el.setAttribute("r", "2.8");
              });
            },
          });
        } else {
          const groups = [...(svgEl?.querySelectorAll("[data-slot]") || [])];
          attachSimpleSvgScrub(svgEl, chart.slots, {
            onPick: slot => {
              const bucket = slot.bucket;
              const avg = bucket.total ? bucket.sum / bucket.total : 0;
              setHero(`统计区间 ${slot.label}`, `共 ${bucket.total} 次测量`, "var(--text)",
                avg > 0 ? fmtNum(avg, 0) : "—");
              groups.forEach((group, index) => {
                group.classList.toggle("scrub-hit", index === slot.index);
                group.classList.toggle("scrub-dim", index !== slot.index);
              });
              if (readoutEl) {
                readoutEl.style.visibility = "visible";
                readoutEl.textContent = source.categories
                  .map(code => `${source.short[code]} ${bucket.counts[code] || 0} 次`).join(" · ");
              }
            },
            onReset: () => {
              resetHero();
              groups.forEach(group => group.classList.remove("scrub-hit", "scrub-dim"));
              if (readoutEl) {
                readoutEl.style.visibility = "hidden";
                readoutEl.textContent = "";
              }
            },
          });
        }
        if (!matchMedia("(prefers-reduced-motion: reduce)").matches) {
          svgEl?.animate([{ opacity: .55 }, { opacity: 1 }], { duration: 200 });
        }
      }
      const periodReports = (data.reports || []).filter(row => row.time >= +bounds.from && row.time < +bounds.to);
      const allRecords = mode === "automatic" ? selected.slice().reverse() : periodReports.slice();
      const filtered = filter === "all" ? allRecords : allRecords.filter(row => categoryFor(row, labels) === filter);
      more.classList.toggle("hidden", filtered.length <= shown);
      more.innerHTML = "加载更多";
      history.innerHTML = filtered.slice(0, shown).map((row, index) => {
        const isAuto = mode === "automatic";
        const label = isAuto ? (labels[row.code] || row.result || "分类待识别") : (row.result || labels[row.code] || "分类待识别");
        const tone = isAuto ? codeColor(row.code) : resultColor(label);
        const detail = isAuto ? details[row.time] : (data.details?.[row.time] || details[row.time]);
        const actionable = Boolean(detail) && !/^未见/.test(label);
        const tag = actionable ? "button" : "div";
        const heartRate = Number(row.value ?? row.heart_rate);
        return `<${tag} class="grouped-row" ${actionable ? `type="button" data-detection-index="${index}" aria-haspopup="dialog"` : ""}>
          <span><strong style="color:${tone}">${escapeHtml(label)}</strong>
          <small class="seg-time" style="color:var(--text-2)">${escapeHtml(dateTimeKey(row.time))}</small></span>
          <strong class="grouped-val">${heartRate > 0 ? fmtNum(heartRate, 0) + " 次/分" : "—"}${actionable ? " ›" : ""}</strong>
        </${tag}>`;
      }).join("") || '<p class="card-note">该日期与筛选条件下暂无检测记录</p>';
      history.querySelectorAll("[data-detection-index]").forEach(button => {
        const row = filtered[Number(button.dataset.detectionIndex)];
        const isAuto = mode === "automatic";
        const label = isAuto ? (labels[row.code] || row.result || "分类待识别") : (row.result || labels[row.code] || "分类待识别");
        const detail = isAuto ? details[row.time] : (data.details?.[row.time] || details[row.time]);
        const note = !isAuto || currentSource === "research"
          ? "华为创新研究设备筛查结果，仅供参考。"
          : currentSource === "health"
            ? "华为运动健康脉搏波心律失常分析结果，仅供参考。"
            : "本软件算法计算结果，仅供参考，不作为医疗诊断依据。";
        button.onclick = () => showHeartDetection({ ...row, value: row.value ?? row.heart_rate }, label, detail, note);
      });
    }

    body.querySelectorAll("[data-heart-scope]").forEach(button => {
      button.onclick = () => { scope = Number(button.dataset.heartScope); shown = 30; render(); };
    });
    body.querySelectorAll("[data-heart-chart]").forEach(button => {
      button.onclick = () => {
        const next = button.dataset.heartChart === "bar" ? "bar" : "line";
        if (next === heartChart) return;
        heartChart = next;
        try { localStorage.setItem("hwh_heart_chart", heartChart); } catch (_) {}
        render();
        const active = body.querySelector(`[data-heart-chart="${heartChart}"]`);
        if (active) {
          active.classList.remove("is-flash");
          void active.offsetWidth;
          active.classList.add("is-flash");
          active.addEventListener("animationend", () => active.classList.remove("is-flash"), { once: true });
        }
      };
    });
    if (filterBtn && filterMenu) {
      filterBtn.onclick = (event) => {
        event.stopPropagation();
        const hidden = filterMenu.classList.toggle("hidden");
        filterBtn.setAttribute("aria-expanded", String(!hidden));
      };
      filterMenu.querySelectorAll("[data-heart-filter]").forEach(button => {
        button.onclick = () => {
          filter = button.dataset.heartFilter || "all";
          closeFilterMenu();
          shown = 30;
          render();
        };
      });
    }
    body.onclick = (event) => {
      if (!event.target.closest(".heart-filter-wrap")) closeFilterMenu();
    };
    body.querySelectorAll("[data-heart-mode]").forEach(button => {
      button.onclick = () => { mode = button.dataset.heartMode; shown = 30; render(); };
    });
    dateInput.onchange = () => { shown = 30; render(); };
    more.onclick = () => { shown += 30; render(); };
    window.__heartDetailRefresh = () => {
      if (body.dataset.mountedMetric !== "research_heart") return;
      render();
    };
    render();
  }

  const RESEARCH_SECTIONS = {
    ecg: ["心电图", "次/分"], ecg_results: ["心电检测结果", "次/分"],
    periodic_rr: ["周期 RR 检测", "次/分"], cycle_ppg: ["周期 PPG 筛查", "次/分"],
    predictions: ["心脏风险预测", ""], prediction_history: ["预测历史", ""],
    prediction_statistics: ["预测统计", ""], active_tests: ["主动测试", "次/分"],
    temperature: ["夜间温度统计", "°C"], nightly_assessments: ["夜间评估", ""],
    respiratory_detail: ["呼吸率采样记录", ""], rr_detail: ["RR 间期采样记录", ""],
    oxygen_detail: ["血氧采样记录", ""], temperature_detail: ["温度明细", "°C"],
    sleep_detail: ["睡眠记录", ""], pressure: ["血压记录", "mmHg"],
    vascular_ecg: ["血管研究心电采样", ""], vascular_ppg: ["血管研究脉搏采样", ""],
    daily: ["每日血氧汇总", "%"], alerts: ["血压提醒", ""], rhythm: ["昼夜血压", "mmHg"],
    reports: ["评估历史", ""], results: ["检测历史", ""], measurements: ["测量明细", ""],
  };

  function appendResearchSections(body, data) {
    const fields = { code: "设备分类", count: "条目数", warnings: "预警次数", total: "总数",
      temperature: "温度", min: "最低", max: "最高", skin: "皮肤温度", ambient: "环境温度",
      systolic: "收缩压", diastolic: "舒张压", heart_rate: "心率", altitude: "海拔",
      vascular_age: "血管年龄", hrv: "HRV", risk_code: "设备等级", ahi: "AHI", events: "事件数", night: "夜间收缩压", features: "特征数", length: "信号长度" };
    for (const [key, count] of Object.entries(data.sections || {})) {
      const config = RESEARCH_SECTIONS[key];
      if (!count || !config) continue;
      const [title, defaultUnit] = config;
      const unit = key === "measurements" ? RESEARCH_PANELS[data.metric].unit : defaultUnit;
      const section = document.createElement("section");
      if (data.metric === "research_heart") {
        section.dataset.heartBlock = key;
        section.classList.add("heart-block");
      }
      section.innerHTML = `<div class="section-head"><h2>${title}</h2></div>
        <div class="card grouped-card"><div class="research-history"></div>
          <button type="button" class="grouped-row"><span>查看记录</span><span class="grouped-val">${count} 条 ›</span></button>
        </div>`;
      body.append(section);
      const more = section.querySelector("button");
      const list = section.querySelector(".research-history");
      let offset = 0;
      more.onclick = async () => {
        more.disabled = true;
        try {
          const query = new URLSearchParams({ type: data.metric, section: key, offset });
          const page = await apiJson(`/api/v1/dashboard/research?${query}`);
          if (!section.isConnected) return;
          const wrapper = document.createElement("div");
          wrapper.innerHTML = page.records.map(row => {
            const date = new Date(row.time).toLocaleString("zh-CN", { hour12: false });
            const value = row.value == null ? "" : fmtNum(row.value, 2) + (unit ? " " + unit : "");
            const details = Object.entries(fields).filter(([field]) => row[field] != null)
              .map(([field, label]) => `${label} ${fmtNum(row[field], 2)}`).join(" · ");
            const tag = key === "ecg" ? "button" : "div";
            const charts = [[row.signal, title], [row.ecg_signal, "心电波形"], [row.ppg_signal, "脉搏波形"]]
              .filter(([signal]) => Array.isArray(signal) && signal.length > 1)
              .map(([signal, label]) => {
                const low = Math.min(...signal);
                const span = Math.max(...signal) - low || 1;
                const points = signal.map((value, i) =>
                  `${(5 + 310 * i / (signal.length - 1)).toFixed(1)},${(77 - 67 * (value - low) / span).toFixed(1)}`).join(" ");
                return `<figure><figcaption class="card-note">${escapeHtml(label)} · 相对幅度</figcaption>
                  <svg class="apple-svg-chart" viewBox="0 0 320 85" role="img" aria-label="${escapeHtml(label)}">
                    <polyline points="${points}" fill="none" stroke="var(--apple-teal)" stroke-width="1.5"/>
                  </svg></figure>`;
              }).join("");
            return `<${tag} class="grouped-row" ${tag === "button" ? `type="button" data-ecg-id="${escapeHtml(row.id)}"` : ""}>
              <span><strong>${escapeHtml(value || row.title || title)}</strong>
              <small class="seg-time">${escapeHtml([date, row.result, details].filter(Boolean).join(" · "))}</small></span>
              ${tag === "button" ? '<span class="grouped-val">›</span>' : ""}</${tag}>${charts ? `<details><summary class="card-note">查看采样图</summary>${charts}</details>` : ""}`;
          }).join("");
          wrapper.querySelectorAll("[data-ecg-id]").forEach(button => {
            button.onclick = () => openMetricDetail("ecg_record", { ecgId: button.dataset.ecgId, fromTab: "browse" }, button);
          });
          list.append(...wrapper.children);
          offset += page.records.length;
          more.classList.toggle("hidden", offset >= page.total);
          more.innerHTML = '<span>加载更多</span><span class="grouped-val">›</span>';
        } catch (error) {
          showToast(error.message || "无法读取研究记录");
        } finally {
          more.disabled = false;
        }
      };
    }
  }

  const vascularSections = {
    measurements: "检测记录", daily: "每日汇总", pressure: "收缩压",
    raw: "原始检测", signals: "未匹配信号",
  };
  const vascularFields = {
    pwv: ["PWV", "米/秒"], systolic: ["收缩压", "mmHg"], pulse: ["脉搏", "次/分"],
    vascular_age: ["血管年龄", "岁"], min: ["最低"], avg: ["平均"], max: ["最高"],
    count: ["测量次数"], code: ["设备分类码"], ecg_count: ["心电采样数"],
    ppg_count: ["脉搏采样数"], sample_count: ["采样数"],
  };
  const ResearchUI = {
    segmentMarkup(options, selected, label) {
      return `<div class="scope-seg research-segment" role="group" aria-label="${escapeHtml(label)}">
        ${options.map(({id,label}) => `<button type="button" class="scope-btn ${id === selected ? "active" : ""}"
          data-research-option="${escapeHtml(id)}" aria-pressed="${id === selected}">${escapeHtml(label)}</button>`).join("")}
        </div>`;
    },
    bindSegment(element, onChange) {
      if (!element) return;
      const buttons = [...element.querySelectorAll("[data-research-option]")];
      for (const button of buttons) button.onclick = () => {
        if (button.classList.contains("active")) return;
        selectGlassSegment(element, button);
        onChange(button.dataset.researchOption);
      };
    },
    dateStepperMarkup({end, max}) {
      if (!end) return "";
      return `<div class="period-stepper" data-research-stepper>
        <button type="button" class="stepper-arrow" data-research-step="-1" aria-label="前一周期"><svg viewBox="0 0 16 16" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M9.75 3.5L5.25 8l4.5 4.5"/></svg></button>
        <input class="ios-date-input" type="date" aria-label="周期结束日期" value="${escapeHtml(end)}" max="${escapeHtml(max || "")}">
        <button type="button" class="stepper-arrow" data-research-step="1" aria-label="后一周期" ${max && end >= max ? "disabled" : ""}><svg viewBox="0 0 16 16" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M6.25 3.5L10.75 8l-4.5 4.5"/></svg></button>
      </div>`;
    },
    bindDateStepper(element, {end, max, scope}, onChange) {
      if (!element) return;
      const input = element.querySelector("input");
      input.onchange = () => { if (input.value) onChange(input.value); };
      element.querySelectorAll("[data-research-step]").forEach(button => {
        button.onclick = () => {
          const day = new Date(end + "T12:00:00");
          const direction = Number(button.dataset.researchStep);
          if (scope === "6M" || scope === "Y") {
            const d = day.getDate();
            day.setDate(1);
            day.setMonth(day.getMonth() + direction * (scope === "Y" ? 12 : 6));
            day.setDate(Math.min(d, new Date(day.getFullYear(), day.getMonth() + 1, 0).getDate()));
          } else day.setDate(day.getDate() + direction * ({ D: 1, W: 7, M: 30 }[scope] || 7));
          const next = day.toLocaleDateString("sv-SE");
          onChange(max && next > max ? max : next);
        };
      });
    },
    chartCardMarkup(heading, body) {
      return `<section class="card apple-chart-card"><h2 class="card-title">${escapeHtml(heading)}</h2>${body}</section>`;
    },
    setStatus(status) {
      const state = typeof status === "string" ? status : status?.state;
      const messages = {loading:"正在加载", empty:"暂无记录", stale:"显示上次同步数据", partial:"部分研究数据暂不可读"};
      const last = state === "stale" && status?.last_success_ms
        ? " · " + escapeHtml(vascularDate(status.last_success_ms, true)) : "";
      return messages[state] ? `<p class="card-note" role="status">${messages[state]}${last}</p>` : "";
    },
    openDetails(dialog, trigger, render) {
      const body = dialog.querySelector(".training-info-scroll");
      const close = dialog.querySelector(".glass-modal-close-btn");
      const scroll = window.scrollY;
      const dismiss = () => this.closeDetails(dialog);
      close.onclick = dismiss;
      dialog.oncancel = event => { event.preventDefault(); dismiss(); };
      dialog.onclose = () => {
        body.replaceChildren();
        if (trigger?.isConnected) {
          trigger.focus({preventScroll:true});
          window.scrollTo(0, scroll);
        }
        syncNativeBackState();
      };
      render();
      if (!dialog.open) dialog.showModal();
      body.scrollTop = 0;
      close.focus();
      syncNativeBackState();
    },
    closeDetails(dialog) {
      return closeAnimatedDialog(dialog);
    },
  };

  const vascularDialog = $("vascular-history-dialog");

  function vascularTimezone() {
    return Intl.DateTimeFormat().resolvedOptions().timeZone || "UTC";
  }

  function vascularRequest(fields) {
    const query = new URLSearchParams({ type: "research_vascular", view: "vascular-v2", tz: vascularTimezone() });
    for (const [key, value] of Object.entries(fields)) {
      if (value != null) query.set(key, value);
    }
    return apiJson(`/api/v1/dashboard/research?${query}`);
  }

  function vascularDate(time, withTime = false) {
    const options = { month: "numeric", day: "numeric" };
    if (withTime) Object.assign(options, { year: "numeric", hour: "2-digit", minute: "2-digit", hour12: false });
    return new Date(time).toLocaleString("zh-CN", options);
  }

  function vascularPeerCard(reference) {
    const rows = reference?.curves;
    if (!rows || rows.length < 2) return "";
    const measurement = reference.measurement;
    const xMin = rows[0][0];
    const xMax = rows.at(-1)[0];
    const yMax = Math.max(16, Math.ceil(Math.max(rows.at(-1)[3], measurement?.pwv || 0) / 4) * 4);
    const yMin = Math.min(4, Math.floor(Math.min(rows[0][1], measurement?.pwv ?? 4)));
    const x = age => 34 + 268 * (age - xMin) / (xMax - xMin);
    const y = value => 149 - 130 * (value - yMin) / (yMax - yMin);
    const lines = [
      { key: 3, label: "预警参考线", color: "var(--apple-red)" },
      { key: 2, label: "基准线", color: "var(--text-2)", dash: 'stroke-dasharray="5 4"' },
      { key: 1, label: "健康参考线", color: "var(--apple-green)" },
    ];
    const ages = [20, 30, 40, 50, 60, 70, 80, 90].filter(age => age >= xMin && age <= xMax);
    const ticks = Array.from({ length: 4 }, (_, i) => Math.round(yMin + (yMax - yMin) * i / 3));
    const matching = measurement && rows.find(row => row[0] === measurement.age);
    const delta = matching ? Number((measurement.pwv - matching[2]).toFixed(1)) : null;
    const comparison = matching
      ? `${measurement.age} 岁 · ${delta === 0 ? "与同龄基准接近" :
          `较同龄基准${delta > 0 ? "高" : "低"} ${fmtNum(Math.abs(delta), 1)} 米/秒`}`
      : "按年龄查看华为研究参考值";
    return `<section class="card apple-chart-card vascular-peer-card" aria-labelledby="vascular-peer-title">
      <h2 id="vascular-peer-title" class="card-title">与同龄人相比</h2>
      <p class="card-note">脉搏波传导速度 · 米/秒</p>
      <svg class="apple-svg-chart vascular-peer-chart" viewBox="0 0 324 177" role="img" aria-label="各年龄的脉搏波传导速度参考线">
        ${ticks.map(value => `<line x1="34" x2="302" y1="${y(value)}" y2="${y(value)}" stroke="var(--border)"/>
          <text x="27" y="${y(value) + 4}" text-anchor="end">${value}</text>`).join("")}
        ${ages.map(age => `<text x="${x(age)}" y="166" text-anchor="middle">${age}${age === ages.at(-1) ? "岁" : ""}</text>`).join("")}
        ${lines.map(({ key, color, dash }) => `<polyline fill="none" stroke="${color}" ${dash || ""} stroke-width="2.1"
          stroke-linejoin="round" stroke-linecap="round" points="${rows.map(row => `${x(row[0]).toFixed(1)},${y(row[key]).toFixed(1)}`).join(" ")}"/>`).join("")}
        ${measurement ? `<circle cx="${x(measurement.age)}" cy="${y(measurement.pwv)}" r="5" fill="var(--apple-blue)" stroke="var(--surface)" stroke-width="2"/>` : ""}
      </svg>
      <div class="chart-legend-row vascular-peer-legend">${lines.map(({label,color}) =>
        `<span class="chart-legend-item"><span class="ring-swatch" style="background:${color}"></span>${label}</span>`).join("")}</div>
      <p class="vascular-conclusion">${escapeHtml(comparison)}</p>
    </section>`;
  }

  function renderVascularOverview(body, data) {
    const existingCard = body.querySelector(".vascular-overview");
    const source = data.sources.find(item => item.id === data.source);
    const delta = data.delta == null ? null : Number(data.delta.toFixed(1));
    const comparison = delta == null ? "" : delta === 0 ? "最近一次与上次持平" :
      `最近一次较上次${delta > 0 ? "高" : "低"} ${fmtNum(Math.abs(delta), 1)} 米/秒`;
    const result = data.latest ? comparison || (data.count > 1
      ? `本周期测得 ${data.count} 次，范围 ${fmtNum(data.minimum, 1)}–${fmtNum(data.maximum, 1)} 米/秒`
      : "目前只有一次测量") : "";
    const points = data.points;
    const min = points.length ? Math.floor(Math.min(...points.map(row => row.pwv))) : 0;
    const max = points.length ? Math.max(min + 1, Math.ceil(Math.max(...points.map(row => row.pwv)))) : 1;
    const span = data.window_end_ms - data.window_start_ms || 1;
    const positions = points.map(row => ({
      x: 19 + 272 * (row.time_ms - data.window_start_ms) / span,
      y: 105 - 88 * (row.pwv - min) / (max - min),
    }));
    const endDisplay = data.end || source?.last_day || "";
    body.dataset.mountedMetric = data.metric;
    if (!existingCard) body.innerHTML = ResearchUI.segmentMarkup(SCOPE_LABELS, data.scope, "时间颗粒度");
    const period = { end: endDisplay, max: source?.last_day, scope: data.scope };
    const card = `<section class="card apple-chart-card vascular-overview">
        ${ResearchUI.dateStepperMarkup(period)}
        <div class="vascular-result">
        <p class="card-note">脉搏波传导速度</p>
        ${data.latest ? `<div class="scrub-main-row"><strong class="scrub-value" data-vascular-value>${fmtNum(data.latest.pwv, 1)}</strong><span class="scrub-unit">米/秒</span></div>
          <p class="vascular-conclusion" data-vascular-caption>${escapeHtml(result)}</p>
          <svg class="apple-svg-chart vascular-chart" viewBox="0 0 324 130" role="img" aria-label="脉搏波传导速度趋势">
            <path d="M19 17H291 M19 61H291 M19 105H291" stroke="var(--border)" fill="none"/>
            <text x="302" y="21">${max}</text><text x="302" y="109">${min}</text>
            <text x="19" y="123">${escapeHtml(vascularDate(data.window_start_ms))}</text>
            <text x="291" y="123" text-anchor="end">${escapeHtml(vascularDate(data.window_end_ms - 1))}</text>
            ${positions.map(({x,y}) => `<circle cx="${x}" cy="${y}" r="3.5" fill="currentColor"/>`).join("")}
          </svg>` : '<p class="card-note">此期间暂无测量</p>'}
        </div>
        <button type="button" class="grouped-row" data-vascular-details><span>查看测量详情</span><span class="grouped-val">›</span></button>
      </section>`;
    const peer = body.querySelector(".vascular-peer-card");
    const markup = card + vascularPeerCard(data.peer_reference);
    peer?.remove();
    if (existingCard) existingCard.outerHTML = markup;
    else body.insertAdjacentHTML("beforeend", markup);
    const update = changes => {
      if (detailState?.metric !== "research_vascular") return;
      Object.assign(detailState, { endDate: endDisplay || null }, changes);
      fetchAndRenderMetricDetail({ keepDisplay: true });
    };
    if (existingCard && !matchMedia("(prefers-reduced-motion: reduce)").matches) {
      body.querySelector(".vascular-result")?.animate([{ opacity: .55 }, { opacity: 1 }], { duration: 220 });
    }
    ResearchUI.bindSegment(body.querySelector(".research-segment"), scope => {
      setMetricScopePreference(scope);
      update({scope});
    });
    ResearchUI.bindDateStepper(body.querySelector("[data-research-stepper]"), period, endDate => update({endDate}));
    const chart = body.querySelector(".vascular-chart");
    if (chart) {
      const heading = body.querySelector("[data-vascular-value]");
      const caption = body.querySelector("[data-vascular-caption]");
      const clear = () => { heading.textContent = fmtNum(data.latest.pwv, 1); caption.textContent = result; };
      const inspect = event => {
        if (vascularDialog.open) return;
        const rect = chart.getBoundingClientRect();
        const x = (event.clientX - rect.left) / rect.width * 324;
        const found = positions.reduce((best, p, i) =>
          Math.abs(p.x - x) <= Math.abs(positions[best].x - x) ? i : best, 0);
        const row = points[found];
        heading.textContent = fmtNum(row.pwv, 1);
        caption.textContent = vascularDate(row.time_ms, true);
      };
      let startX = 0;
      let dragging = false;
      let reset;
      chart.onpointerdown = event => {
        clearTimeout(reset);
        startX = event.clientX;
        dragging = false;
        chart.setPointerCapture(event.pointerId);
        inspect(event);
      };
      chart.onpointermove = event => {
        if (!chart.hasPointerCapture(event.pointerId)) return;
        dragging ||= Math.abs(event.clientX - startX) > 4;
        inspect(event);
      };
      chart.onpointerup = () => {
        if (dragging) clear();
        else reset = setTimeout(clear, 1200);
      };
      chart.onpointercancel = clear;
    }
    body.querySelector("[data-vascular-details]").onclick = event => openVascularHistory(data, event.currentTarget);
  }

  function openVascularHistory(initial, trigger) {
    const body = $("vascular-history-body");
    let data = initial;
    let period = Boolean(data.source && data.end && data.sources.find(row => row.id === data.source)?.has_pwv);
    let section = "measurements";
    let request = 0;

    function render() {
      const owner = ++request;
      if (!body.querySelector(".research-segment")) {
        body.innerHTML = ResearchUI.segmentMarkup([{id:"period",label:"本周期"},{id:"all",label:"全部数据"}],
          period ? "period" : "all","详情范围") + '<div data-research-history-content></div>';
      }
      body.querySelector("[data-research-option=period]").disabled = !data.end;
      body.querySelector("[data-research-history-content]").innerHTML = `
        ${!period && data.source ? `<select class="ios-date-input" data-history-section aria-label="记录类型">${Object.entries(vascularSections)
          .map(([key, title]) => `<option value="${key}" ${key === section ? "selected" : ""}>${title}</option>`).join("")}</select>` : ""}
        <div class="card grouped-card vascular-history-list"></div>`;
      ResearchUI.bindSegment(body.querySelector(".research-segment"), next => {
        period = next === "period";
        if (period) section = "measurements";
        render();
      });
      const sectionControl = body.querySelector("[data-history-section]");
      if (sectionControl) sectionControl.onchange = () => { section = sectionControl.value; render(); };
      const list = body.querySelector(".vascular-history-list");
      let offset = 0;
      const current = () => owner === request && vascularDialog.open && list.isConnected;
      const params = () => ({ source: "all", revision: data.revision });
      async function refresh(error) {
        if (error.status !== 409) return false;
        showToast("记录已更新");
        try {
          const next = await vascularRequest({ source: "all", scope: data.scope, end: data.end });
          if (!current()) return true;
          data = next;
          render();
          return true;
        } catch {
          return false;
        }
      }
      async function load(trigger) {
        trigger.disabled = true;
        trigger.textContent = "正在加载";
        try {
          const page = await vascularRequest({ ...params(), section, offset,
            ...(period ? { scope: data.scope, end: data.end } : {}) });
          if (!current()) return;
          trigger.remove();
          for (const row of page.records) list.append(createRecord(row));
          if (page.next_offset != null) {
            offset = page.next_offset;
            addButton("加载更多");
          } else if (!list.children.length) {
            list.innerHTML = '<p class="card-note">暂无记录</p>';
          }
        } catch (error) {
          if (!current() || await refresh(error)) return;
          trigger.disabled = false;
          trigger.textContent = "读取失败，重试";
        }
      }
      function addButton(text) {
        const button = document.createElement("button");
        button.className = "grouped-row";
        button.type = "button";
        button.textContent = text;
        list.append(button);
        button.onclick = () => load(button);
        return button;
      }
      function createRecord(row) {
        const card = document.createElement("details");
        const fields = Object.entries(vascularFields).filter(([key]) => row.fields[key] != null);
        const heading = row.fields.pwv == null ? vascularSections[section] : `${fmtNum(row.fields.pwv, 1)} 米/秒`;
        card.innerHTML = `<summary class="grouped-row"><span>${escapeHtml(heading)}</span>
          <span class="grouped-val">${row.time_ms == null ? "日期未知" : escapeHtml(vascularDate(row.time_ms, true))}</span></summary>
          <div class="vascular-record-detail">${fields.map(([key, [label, unit = ""]]) =>
            `<div class="kv-row"><span>${label}</span><strong>${fmtNum(row.fields[key], 1)} ${unit}</strong></div>`).join("")}
          ${row.has_waveform ? '<button type="button" class="liquid-pill">查看波形</button>' : ""}</div>`;
        const button = card.querySelector("button");
        if (button) button.onclick = async () => {
          button.disabled = true;
          try {
            const waveform = await vascularRequest({ ...params(), section: "waveform", id: row.id });
            if (!current() || !card.open) return;
            button.insertAdjacentHTML("beforebegin", waveform.signals.map(vascularSignal).join("") ||
              '<p class="card-note">暂无波形</p>');
            button.remove();
          } catch (error) {
            if (current() && !(await refresh(error))) button.textContent = "读取失败，重试";
          } finally {
            button.disabled = false;
          }
        };
        return card;
      }
      if (data.source) load(addButton("加载记录"));
      else list.innerHTML = '<p class="card-note">暂无记录</p>';
    }
    ResearchUI.openDetails(vascularDialog, trigger, render);
  }

  function vascularSignal(signal) {
    const label = signal.label || (signal.type === "ecg" ? "心电波形" : "脉搏波形");
    if (signal.status === "absent") return "";
    if (signal.status !== "ok") return `<p class="card-note">${label}暂无法读取</p>`;
    const last = signal.points.at(-1)?.[0] || 1;
    const values = signal.points.map(point => point[1]);
    const min = Math.min(...values);
    const span = Math.max(...values) - min || 1;
    const path = signal.points.map(([index, value]) =>
      `${(5 + 310 * index / last).toFixed(1)},${(77 - 67 * (value - min) / span).toFixed(1)}`).join(" ");
    return `<figure class="vascular-signal"><figcaption class="card-note">${label} · 相对幅度</figcaption>
      <svg class="apple-svg-chart" viewBox="0 0 320 85" role="img" aria-label="${label}">
        <polyline points="${path}" fill="none" stroke="currentColor" stroke-width="1.5"/>
      </svg></figure>`;
  }

  const respiratorySections = {
    statistics:"测量统计", reports:"肺功能评估", active_tests:"主动测试", nights:"夜间指标",
    respiratory_detail:"呼吸率采样", oxygen_detail:"血氧采样", rr_detail:"RR 间期",
    temperature_detail:"温度采样", sleep_detail:"睡眠记录",
  };
  const detailRanges = [{id:"period",label:"本周期"},{id:"all",label:"全部记录"}];
  let respiratoryInFlight = false;
  let queuedRespiratory;

  function respiratoryRequest(fields) {
    const query = new URLSearchParams({type:"research_breath",view:"respiratory-v2",tz:vascularTimezone()});
    Object.entries(fields).forEach(([key,value]) => { if (value != null) query.set(key,value); });
    return apiJson(`/api/v1/dashboard/research?${query}`);
  }

  function requestRespiratoryOverview(fields) {
    return new Promise((resolve, reject) => {
      const run = () => {
        respiratoryInFlight = true;
        respiratoryRequest(fields).then(resolve, reject).finally(() => {
          respiratoryInFlight = false;
          const next = queuedRespiratory;
          queuedRespiratory = null;
          next?.run();
        });
      };
      if (!respiratoryInFlight) run();
      else {
        queuedRespiratory?.reject(new Error("已切换周期"));
        queuedRespiratory = {run,reject};
      }
    });
  }

  function respiratoryValue(metric, unit) {
    if (!metric) return "—";
    const validRange = metric.min != null && metric.max != null;
    return (validRange ? `${fmtNum(metric.min,1)}–${fmtNum(metric.max,1)}` : fmtNum(metric.avg,1)) + " " + unit;
  }

  function respiratoryRange(title, metric, unit) {
    const range = metric && metric.min != null && metric.max != null;
    const fraction = range && metric.max > metric.min ? (metric.avg-metric.min)/(metric.max-metric.min) : .5;
    return `<div class="research-range"><span class="card-note">${title}</span>
      <strong>${escapeHtml(respiratoryValue(metric,unit))}</strong>
      ${range ? `<svg viewBox="0 0 120 12" aria-hidden="true"><line x1="8" x2="112" y1="6" y2="6" stroke="currentColor" stroke-width="3" stroke-linecap="round"/>
        <circle cx="${8+104*fraction}" cy="6" r="4" fill="currentColor"/></svg>` : ""}</div>`;
  }

  function renderRespiratoryOverview(body, data) {
    const existing = body.querySelector(".respiratory-overview");
    if (!existing) body.innerHTML = ResearchUI.segmentMarkup(SCOPE_LABELS,data.scope,"时间颗粒度");
    const period = {end:data.end, max:new Date().toLocaleDateString("sv-SE"), scope:data.scope};
    const assessment = data.latest_assessment;
    const night = data.night;
    const markup = `<div class="respiratory-overview">
      ${ResearchUI.dateStepperMarkup(period)}
      ${ResearchUI.setStatus(data.freshness)}
      ${ResearchUI.chartCardMarkup("肺功能评估", assessment
        ? `<p class="research-assessment">${escapeHtml(assessment.caption)}</p><p class="card-note">${escapeHtml(vascularDate(assessment.time_ms,true))}
           ${assessment.newer_unknown ? " · 最近一条有结论的评估" : ""}</p>`
        : '<p class="card-note">暂无可显示的评估</p>')}
      ${ResearchUI.chartCardMarkup("风险趋势",'<p class="card-note">此期间暂无可显示的风险趋势</p>')}
      ${ResearchUI.chartCardMarkup("测量指标", night
        ? `<div class="research-range-grid">${respiratoryRange("呼吸率",night.respiration,"次/分")}
          ${respiratoryRange("皮肤温度",night.temperature,"°C")}</div>
          <p class="card-note">${night.start_ms ? "入睡 "+escapeHtml(vascularDate(night.start_ms,true))+" · " : ""}
            ${night.start_ms ? "醒来 " : "记录时间 "}${escapeHtml(vascularDate(night.end_ms,true))}</p>`
        : '<p class="card-note">此期间暂无夜间记录</p>')}
      <button type="button" class="card grouped-row research-details-entry">查看测量统计 <span class="grouped-val">›</span></button>
      </div>`;
    if (existing) existing.outerHTML = markup;
    else body.insertAdjacentHTML("beforeend",markup);
    body.dataset.mountedMetric = data.metric;
    const overview = body.querySelector(".respiratory-overview");
    if (existing && !matchMedia("(prefers-reduced-motion: reduce)").matches) {
      overview.animate([{opacity:.55},{opacity:1}],{duration:220});
    }
    const update = changes => {
      if (detailState?.metric !== data.metric) return;
      Object.assign(detailState,{endDate:data.end},changes);
      fetchAndRenderMetricDetail({keepDisplay:true});
    };
    ResearchUI.bindSegment(body.querySelector(".research-segment"),scope => {
      setMetricScopePreference(scope);
      update({scope});
    });
    ResearchUI.bindDateStepper(overview.querySelector("[data-research-stepper]"),period,endDate => update({endDate}));
    overview.querySelector(".research-details-entry").onclick = event => openRespiratoryDetails(data,event.currentTarget);
  }

  function openRespiratoryDetails(initial, trigger) {
    const dialog = $("respiratory-history-dialog");
    const body = $("respiratory-history-body");
    let data = initial, range = "period", section = "statistics", version = 0;
    function render() {
      const owner = ++version;
      if (!body.querySelector(".research-segment")) {
        body.innerHTML = ResearchUI.segmentMarkup(detailRanges,range,"详情范围") + '<div data-research-history-content></div>';
      }
      body.querySelector("[data-research-history-content]").innerHTML = `<select class="ios-date-input" aria-label="记录类型">${Object.entries(respiratorySections).map(([id,title]) =>
          `<option value="${id}" ${id===section?"selected":""}>${title}</option>`).join("")}</select>
        ${ResearchUI.setStatus(data.freshness)}<div class="card grouped-card respiratory-records"></div>`;
      ResearchUI.bindSegment(body.querySelector(".research-segment"),next => { range=next; render(); });
      body.querySelector("select").onchange = event => { section=event.target.value; render(); };
      const list = body.querySelector(".respiratory-records");
      const current = () => version === owner && list.isConnected && dialog.open;
      async function load(offset, button) {
        if (button) button.disabled = true;
        try {
          const reply = await respiratoryRequest({section,offset,revision:data.revision,
            ...(range==="period" ? {scope:data.scope,end:data.end} : {})});
          if (!current()) return;
          if (!offset) list.replaceChildren();
          button?.remove();
          if (section==="statistics") {
            list.innerHTML = `<p class="card-note">暂无可分类的测量${reply.unknown_count ? " · "+reply.unknown_count+" 条等级未确认" : ""}</p>`;
            return;
          }
          if (!reply.records.length) list.insertAdjacentHTML("beforeend",ResearchUI.setStatus("empty"));
          for (const row of reply.records) {
            const value = row.caption || (row.respiratory_rate != null ? `${fmtNum(row.respiratory_rate,1)} 次/分` :
              row.respiration || row.temperature ? [respiratoryValue(row.respiration,"次/分"),respiratoryValue(row.temperature,"°C")].join(" · ") :
              row.sample_count != null ? `${row.sample_count} 个采样点` :
              row.skin_c != null ? `${fmtNum(row.skin_c,1)} °C` : respiratorySections[section]);
            const preview = Array.isArray(row.preview) && row.preview.length>1 ? vascularSignal({
              type:"respiratory",label:respiratorySections[section],status:"ok",points:row.preview.map((v,i)=>[i,v]),
            }) : "";
            list.insertAdjacentHTML("beforeend",`<details><summary class="grouped-row">
              <span>${escapeHtml(value)}<small class="seg-time">${escapeHtml(vascularDate(row.time_ms,true))}</small></span>
              <span class="grouped-val">›</span></summary>
              <div class="vascular-record-detail">${preview || `<p class="card-note">${row.end_ms ? "结束 "+escapeHtml(vascularDate(row.end_ms,true)) : escapeHtml(row.title || respiratorySections[section])}</p>`}</div>
              </details>`);
          }
          if (reply.next_offset != null) {
            const more = document.createElement("button");
            more.className="grouped-row"; more.type="button"; more.textContent="加载更多";
            more.onclick=()=>load(reply.next_offset,more); list.append(more);
          }
        } catch (error) {
          if (!current()) return;
          if (error.status===409) {
            try {
              const latest=await respiratoryRequest({scope:data.scope,end:data.end});
              if (current()) {data=latest; render();}
              return;
            } catch { if (!current()) return; }
          }
          if (button) button.disabled=false;
          else {
            list.innerHTML='<button type="button" class="grouped-row">读取失败，重试</button>';
            list.querySelector("button").onclick=()=>load(0);
          }
        }
      }
      list.innerHTML=ResearchUI.setStatus("loading");
      load(0);
    }
    ResearchUI.openDetails(dialog,trigger,render);
  }

  function renderResearchDetail(body, data) {
    const panel = RESEARCH_PANELS[data.metric];
    const formatDate = row => row.date || new Date(row.time).toLocaleString("zh-CN", { hour12: false });
    const points = data.samples.filter(row => Number.isFinite(row.value)).slice(-120);
    const latest = points.at(-1);
    const values = points.map(row => row.value);
    const floor = Math.min(...values) - 1;
    const ceiling = Math.max(...values) + 1;
    const plot = points.map((row, index) => [
      10 + 300 * index / Math.max(points.length - 1, 1),
      90 - 75 * (row.value - floor) / (ceiling - floor),
    ]);
    const paths = plot.map(([x, y]) => x.toFixed(1) + "," + y.toFixed(1)).join(" ");
    const unit = escapeHtml(panel.unit);
    const reports = data.reports.map(row => `
      <div class="grouped-row">
        <span><strong>${escapeHtml(row.title || "研究评估")}</strong><small class="seg-time">${escapeHtml(formatDate(row))}</small></span>
        <span>${escapeHtml(row.result || "—")}${Number(row.heart_rate) > 0 ? `<small class="seg-time">${fmtNum(row.heart_rate, 0)} 次/分</small>` : ""}</span>
      </div>`).join("");
    const history = data.samples.slice(-14).reverse().map(row => `
      <div class="kv-row"><span class="kv-k">${escapeHtml(formatDate(row))}</span><span class="kv-v">
        ${row.value == null ? "—" : fmtNum(row.value, 1) + " " + unit}
        ${row.diastolic != null ? " / " + fmtNum(row.diastolic, 0) : ""}
        ${row.altitude != null ? " · " + fmtNum(row.altitude, 0) + " 米" : ""}
        ${Number(row.heart_rate) > 0 ? " · " + fmtNum(row.heart_rate, 0) + " 次/分" : ""}
      </span></div>`).join("");
    body.dataset.mountedMetric = data.metric;
    body.innerHTML = `
      <div class="section-head"><h2>研究结果</h2></div>
      <div class="card grouped-card">${reports || '<p class="card-note">暂无可展示的研究结果</p>'}</div>
      <div class="section-head"><h2>${escapeHtml(panel.trend)}</h2></div>
      <div class="card apple-chart-card">
        ${latest ? `<div class="scrub-main-row"><strong class="scrub-value" data-research-hero-value style="color:${panel.color}">${fmtNum(latest.value, 1)}</strong><span class="scrub-unit">${unit}</span></div>
        <p class="card-note" data-research-hero-date>${escapeHtml(formatDate(latest))}</p>
        <svg class="apple-svg-chart" viewBox="0 0 320 105" role="img" aria-label="${escapeHtml(panel.trend)}">
          <path d="M10 15H310 M10 52.5H310 M10 90H310" fill="none" stroke="var(--border)"/>
          <polyline points="${paths}" fill="none" stroke="${panel.color}" stroke-width="2.6" stroke-linecap="round" stroke-linejoin="round"/>
          ${plot.map(([x, y], index) => `<circle data-slot="${index}" data-base-op="1" cx="${x}" cy="${y}" r="2.6" fill="${panel.color}"/>`).join("")}
          ${scrubCursorLine(8, 96)}
        </svg>` : '<p class="card-note">暂无趋势数据</p>'}
      </div>
      ${history ? `<div class="section-head"><h2>历史记录</h2></div><div class="card"><div class="kv-list">${history}</div></div>` : ""}
    `;
    const trendSvg = body.querySelector('svg[aria-label="' + CSS.escape(panel.trend) + '"]');
    if (latest && trendSvg && points.length) {
      const heroValue = body.querySelector("[data-research-hero-value]");
      const heroDate = body.querySelector("[data-research-hero-date]");
      const circles = [...trendSvg.querySelectorAll("[data-slot]")];
      const resetTrend = () => {
        if (heroValue) heroValue.textContent = fmtNum(latest.value, 1);
        if (heroDate) heroDate.textContent = formatDate(latest);
        circles.forEach(el => el.classList.remove("scrub-hit", "scrub-dim"));
      };
      attachSimpleSvgScrub(trendSvg, points.map((row, index) => ({
        index, cx: Number(plot[index][0]), row,
      })), {
        onPick: slot => {
          if (heroValue) heroValue.textContent = fmtNum(slot.row.value, 1);
          if (heroDate) heroDate.textContent = formatDate(slot.row);
          circles.forEach((el, index) => {
            el.classList.toggle("scrub-hit", index === slot.index);
            el.classList.toggle("scrub-dim", index !== slot.index);
          });
        },
        onReset: resetTrend,
      });
    }
  }

  function normalizeTemperatureMetric(metric) {
    return ["body_temperature", "skin_temperature", "skin_temperature_absolute"].includes(metric) ? "temperature" : metric;
  }

  function defaultMetricScope(metric) {
    return metric === "activity" || metric === "sleep" || metric === "stress" || metric === "active_energy" || metric === "distance" || metric === "altitude"
      ? "D"
      : metric === "vo2max" || metric === "running_index"
        ? "6M"
        : metric === "training_index"
          ? "M"
          : "W";
  }

  async function openMetricDetail(metric, opts = {}, originEl = null) {
    metric = normalizeTemperatureMetric(metric);
    if (!restoringNavigation) cancelActiveTransition();
    if (!restoringNavigation) window.__syncHeaderMorphForNavigation?.(0);
    const shouldAnimate = Boolean(!restoringNavigation && originEl && canUseContainerTransform());
    const originMeta = shouldAnimate ? captureOriginCard(originEl) : null;
    pushHealthView("metric", { metric, metricOptions: opts });
    if (originMeta) originByDepth.set(navigationRoute.depth, originMeta);
    if (detailExitTimer) {
      clearTimeout(detailExitTimer);
      detailExitTimer = null;
    }
    if (allHealthExitTimer) {
      clearTimeout(allHealthExitTimer);
      allHealthExitTimer = null;
    }

    const mdView = $("metric-detail-view");
    const body = $("metric-detail-body");
    if (opts.reuseCached && mdView) {
      detailDataCache = opts.reuseCached.data;
      detailState = { ...opts.reuseCached.state };
      if (body) body.dataset.mountedMetric = metric;
      freezePanelAnimations(mdView);
      $("app-shell").classList.add("detail-active");
      const keepEl = opts.keepClosingEl || null;
      document.querySelectorAll(".tab-panel").forEach((p) => {
        if (p === mdView || p === keepEl) return;
        if (p.id === "tab-workouts" && p.classList.contains("ct-keep-mounted")) return;
        p.classList.add("hidden");
      });
      mdView.classList.remove("hidden");
      $("detail-back-label").textContent = detailState.fromTab === "all-health" ? "所有健康数据" : (TAB_TITLES[detailState.fromTab] || "返回");
      $("detail-nav-title").textContent = detailDataCache.title || RESEARCH_PANELS[metric]?.title || METRIC_META[metric]?.title || "详情";
      return;
    }

    const sharedScope = opts.endDate ? null : getMetricScopePreference();
    const initScope = sharedScope || opts.scope || defaultMetricScope(metric);
    const initSleepMode = opts.sleepMode || "stages";
    detailState = {
      metric,
      scope: initScope,
      endDate: opts.endDate || null,
      fromTab: opts.fromTab || currentTab,
      scrollY: window.scrollY || 0,
      sleepMode: initSleepMode,
      stressMode: "emotion",
      ecgId: opts.ecgId || null,
      bodyCompId: opts.bodyCompId || null,
      hrMode: getHrChartMode(),
      prevPrimaryText: null,
      pendingDir: "initial",
    };

    if (body) body.removeAttribute("data-mounted-metric");
    $("detail-back-label").textContent = detailState.fromTab === "all-health" ? "所有健康数据" : (TAB_TITLES[detailState.fromTab] || "返回");
    $("detail-nav-title").textContent = RESEARCH_PANELS[metric]?.title || METRIC_META[metric]?.title || "详情";
    if (mdView) {
      if (restoringNavigation) freezePanelAnimations(mdView);
      else mdView.classList.remove("no-anim-replay");
    }

    if (originMeta && mdView) {
      detailDataCache = null;
      const stateRef = detailState;
      const routeRef = navigationRoute;
      const request = ++metricRequest;
      const prewarmedData = metricQueryCache.get(metricQueryKey(stateRef)) || null;
      const fetchPromise = prewarmedData ? null : fetchMetricData(stateRef);
      if (restoringNavigation || request !== metricRequest || detailState !== stateRef || navigationRoute !== routeRef) {
        return;
      }
      const finishOpening = () => {
        if (detailState !== stateRef) return;
        $("app-shell").classList.add("detail-active");
        document.querySelectorAll(".tab-panel").forEach((p) => {
          if (p !== mdView) p.classList.add("hidden");
        });
        mdView.classList.remove("hidden");

        setTimeout(resizeAllCharts, 40);
      };
      if (prewarmedData) {
        await runContainerOpenTransition({
          targetEl: mdView,
          originMeta,
          prepare: () => {
            if (detailState !== stateRef) return;
            detailDataCache = prewarmedData;
            detailState.pendingDir = null;
            detailState.endDate = prewarmedData.anchor_date || detailState.endDate;
            $("detail-nav-title").textContent = prewarmedData.title || RESEARCH_PANELS[metric]?.title || METRIC_META[metric]?.title || "详情";
            renderMetricDetailScreen(prewarmedData, "initial");
            sealOneShotAnimations(mdView);
          },
          onFinish: finishOpening,
        });
        return;
      }
      const afterOpening = runContainerOpenTransition({
        targetEl: mdView,
        originMeta,
        prepare: () => {
          if (body) body.innerHTML = '<div class="card"><div class="card-note">正在加载详细数据...</div></div>';
        },
        onFinish: finishOpening,
      });
      await fetchAndRenderMetricDetail({ afterOpening, fetchPromise });
      return;
    }

    $("app-shell").classList.add("detail-active");
    const keepEl = opts.keepClosingEl || null;
    document.querySelectorAll(".tab-panel").forEach((p) => {
      if (p === keepEl) return;
      if (p.id === "tab-workouts" && p.classList.contains("ct-keep-mounted")) return;
      p.classList.add("hidden");
    });
    mdView.classList.remove("hidden");
    if (!restoringNavigation) triggerViewTransition(mdView, "ios-view-enter");
    if (!restoringNavigation) window.scrollTo({ top: 0, behavior: "instant" });

    await fetchAndRenderMetricDetail();
  }

  function metricQueryKey(state) {
    if (state.metric === "body_composition") return `body_composition|${state.bodyCompId || ""}`;
    const key = `${state.metric}|${state.scope}|${state.endDate || ""}|${state.ecgId || ""}`;
    return ["research_vascular","research_breath"].includes(state.metric) ? `${key}|${vascularTimezone()}` : key;
  }

  async function fetchMetricData(state) {
    const key = metricQueryKey(state);
    if (metricQueryCache.has(key)) return metricQueryCache.get(key);
    if (metricInflight.has(key)) return metricInflight.get(key);
    const epoch = preloadEpoch;
    const req = (async () => {
      let data;
      if (state.metric === "research_vascular") {
        data = await vascularRequest({ source: "all", scope: state.scope, end: state.endDate });
      } else if (state.metric === "research_breath") {
        data = await requestRespiratoryOverview({scope:state.scope,end:state.endDate});
      } else if (RESEARCH_PANELS[state.metric]) {
        data = await apiJson(`/api/v1/dashboard/research?type=${state.metric}`);
      } else if (state.metric === "body_composition") {
        const query = state.bodyCompId ? `?id=${encodeURIComponent(state.bodyCompId)}` : "";
        data = await apiJson(`/api/v1/dashboard/body-composition${query}`);
      } else if (state.metric === "ecg" || state.metric === "ecg_record") {
        const query = state.ecgId ? `?id=${encodeURIComponent(state.ecgId)}` : "";
        data = await apiJson(`/api/v1/dashboard/ecg${query}`);
        data.metric = state.metric;
        data.title = METRIC_META[state.metric].title;
      } else {
        const qs = new URLSearchParams({
          type: state.metric,
          scope: state.scope,
        });
        if (state.endDate) qs.set("end", state.endDate);
        data = await apiJson(`/api/v1/dashboard/metric?${qs.toString()}`);
      }
      if (epoch === preloadEpoch) {
        cacheMapSet(metricQueryCache, key, data, 120);
        if (state.metric === "body_composition" && data?.record && !state.bodyCompId) {
          cacheMapSet(metricQueryCache, metricQueryKey({ ...state, bodyCompId: data.record.start_ms }), data, 120);
        } else if (data?.anchor_date && !state.endDate) {
          cacheMapSet(metricQueryCache, `${state.metric}|${state.scope}|${data.anchor_date}|${state.ecgId || ""}`, data, 120);
        } else if (state.endDate && !data?.next_end) {
          cacheMapSet(metricQueryCache, `${state.metric}|${state.scope}||${state.ecgId || ""}`, data, 120);
        }
      }
      return data;
    })().finally(() => {
      if (metricInflight.get(key) === req) metricInflight.delete(key);
    });
    metricInflight.set(key, req);
    return req;
  }

  async function fetchAndRenderMetricDetail(opts = {}) {
    if (!detailState) return;
    const request = ++metricRequest;
    const state = detailState;

    if ((!detailDataCache || detailDataCache.metric !== detailState.metric) && !opts.afterOpening && !opts.keepDisplay && !metricQueryCache.has(metricQueryKey(state))) {
      $("metric-detail-body").innerHTML = '<div class="card"><div class="card-note">正在加载详细数据...</div></div>';
    }
    let data;
    try {
      data = await (opts.fetchPromise || fetchMetricData(state));
    } catch (error) {
      if (opts.afterOpening && !(await opts.afterOpening)) return;
      if (request === metricRequest && state === detailState) {
        const failed = $("metric-detail-body");
        if (["research_vascular","research_breath"].includes(state.metric)) {
          failed.innerHTML = '<div class="card"><p class="card-note">暂时无法读取</p><button type="button" class="liquid-pill">重试</button></div>';
          failed.querySelector("button").onclick = () => fetchAndRenderMetricDetail();
        } else {
          failed.innerHTML = `<div class="card"><div class="card-note">加载详细数据失败：${escapeHtml(error.message)}</div></div>`;
        }
      }
      return;
    }
    if (opts.afterOpening && !canPopulateOpening($("metric-detail-view")) && !(await opts.afterOpening)) return;
    if (request !== metricRequest || state !== detailState) return;
    detailDataCache = data;
    if (detailState) {
      const navDir = detailState.pendingDir || "crossfade";
      detailState.pendingDir = null;
      detailState.endDate = data.anchor_date || detailState.endDate;
      $("detail-nav-title").textContent = data.title || RESEARCH_PANELS[detailState.metric]?.title || METRIC_META[detailState.metric]?.title || "详情";
      renderMetricDetailScreen(data, navDir);
      if (opts.afterOpening) sealOneShotAnimations($("metric-detail-view"));
    }
  }

  function closeMetricDetail() {
    if (!detailState) return;
    const backTab = detailState.fromTab || "summary";
    const restoreY = detailState.scrollY || 0;
    detailState = null;
    detailDataCache = null;
    const body = $("metric-detail-body");
    if (body) body.removeAttribute("data-mounted-metric");

    const mdView = $("metric-detail-view");
    triggerViewTransition(mdView, "ios-view-exit-right");

    const finishClose = () => {
      detailExitTimer = null;
      mdView.classList.remove("ios-view-exit-right");
      mdView.classList.add("hidden");
      const toAllHealth = backTab === "all-health";
      allHealthOpen = toAllHealth;
      $("app-shell").classList.toggle("detail-active", toAllHealth);
      document.querySelectorAll(".tab-panel").forEach((p) => {
        if (p.id === "metric-detail-view") return;
        const isBack = toAllHealth ? p.id === "all-health-view" : p.id === `tab-${backTab}`;
        if (isBack) freezePanelAnimations(p);
        p.classList.toggle("hidden", !isBack);
      });
      if (!toAllHealth) updateDockPosition(backTab);
      window.scrollTo({ top: restoreY, behavior: "instant" });
      syncNativeBackState();
      setTimeout(resizeAllCharts, 40);
    };

    const reducedMotion = window.matchMedia && window.matchMedia("(prefers-reduced-motion: reduce)").matches;
    if (reducedMotion) {
      finishClose();
    } else {
      detailExitTimer = setTimeout(finishClose, 175);
    }
  }

  $("detail-back-btn").addEventListener("click", () => requestHealthBack(closeMetricDetail));
  $("detail-custom-btn")?.addEventListener("click", () => {
    if (detailState?.metric === "research_heart") {
      triggerNativeHaptic("tick");
      openLayoutCustomEditor("heart");
    } else if (detailState?.metric === "heart_rate") {
      triggerNativeHaptic("tick");
      openLayoutCustomEditor("heart_rate");
    }
  });

  // -----------------------------------------------------------------------
  // Micro SVG Visualizers for Summary Cards
  // -----------------------------------------------------------------------

  function ringStrokeOffset(ratio, circumference) {
    const fraction = Math.max(0, Math.min(1, Number.isFinite(ratio) ? ratio : 0));
    return (circumference * (1 - fraction)).toFixed(1);
  }

  function renderActivityRingsSvg(moveRatio, exRatio, standRatio, sizeClass = "rings-svg") {
    const rings = [
      { r: 47, ratio: moveRatio, color: "var(--ring-move)", delay: 0 },
      { r: 35, ratio: exRatio, color: "var(--ring-ex)", delay: 70 },
      { r: 23, ratio: standRatio, color: "var(--ring-stand)", delay: 140 },
    ];
    const parts = rings.map((rg) => {
      const circ = 2 * Math.PI * rg.r;
      const offset = ringStrokeOffset(rg.ratio, circ);
      return `
        <circle cx="58" cy="58" r="${rg.r}" fill="none" stroke="var(--ring-track)" stroke-width="9.5"/>
        <circle class="ring-fg" cx="58" cy="58" r="${rg.r}" fill="none" stroke="${rg.color}" stroke-width="9.5"
          stroke-linecap="round"
          stroke-dasharray="${circ.toFixed(1)}"
          stroke-dashoffset="${offset}"
          style="--circ:${circ.toFixed(1)};--target-offset:${offset};--ring-delay:${rg.delay}ms"
          transform="rotate(-90 58 58)"/>
      `;
    });
    return `<svg viewBox="0 0 116 116" class="${sizeClass}" aria-hidden="true">${parts.join("")}</svg>`;
  }

  function renderMiniRingIcon(moveRatio, exRatio, standRatio) {
    const rings = [
      { r: 12.5, ratio: moveRatio, color: "var(--ring-move)", sw: 3.1, delay: 0 },
      { r: 8.6, ratio: exRatio, color: "var(--ring-ex)", sw: 3.1, delay: 45 },
      { r: 4.8, ratio: standRatio, color: "var(--ring-stand)", sw: 3.1, delay: 90 },
    ];
    const parts = rings.map((rg) => {
      const circ = 2 * Math.PI * rg.r;
      const offset = ringStrokeOffset(rg.ratio, circ);
      return `
        <circle cx="16" cy="16" r="${rg.r}" fill="none" stroke="var(--ring-track)" stroke-width="${rg.sw}"/>
        <circle class="ring-fg" cx="16" cy="16" r="${rg.r}" fill="none" stroke="${rg.color}" stroke-width="${rg.sw}"
          stroke-linecap="round" stroke-dasharray="${circ.toFixed(1)}" stroke-dashoffset="${offset}"
          style="--circ:${circ.toFixed(1)};--target-offset:${offset};--ring-delay:${rg.delay}ms"
          transform="rotate(-90 16 16)"/>
      `;
    });
    return `<svg viewBox="0 0 32 32" width="32" height="32" aria-hidden="true">${parts.join("")}</svg>`;
  }

  function renderHrCapsuleSvg(days14) {
    const valid = days14.filter((d) => d.hr_min != null && d.hr_max != null && d.hr_max >= d.hr_min);
    if (!valid.length) {
      return '<svg viewBox="0 0 132 48"><line x1="6" y1="24" x2="126" y2="24" stroke="var(--hairline)" stroke-width="2" stroke-dasharray="3 3"/></svg>';
    }
    const allMin = Math.min(...valid.map((d) => Number(d.hr_min)));
    const allMax = Math.max(...valid.map((d) => Number(d.hr_max)));
    const lo = Math.max(30, allMin - 6);
    const hi = Math.max(lo + 20, allMax + 6);
    const n = days14.length;
    const step = 124 / Math.max(n, 1);
    const barW = Math.min(5.5, Math.max(3, step * 0.52));

    const capsules = days14.map((d, idx) => {
      if (d.hr_min == null || d.hr_max == null || d.hr_max < d.hr_min) return "";
      const x = 4 + idx * step + (step - barW) / 2;
      const yTop = 4 + ((hi - Number(d.hr_max)) / (hi - lo)) * 40;
      const yBot = 4 + ((hi - Number(d.hr_min)) / (hi - lo)) * 40;
      const h = Math.max(barW, yBot - yTop);
      const isLast = idx === n - 1;
      const fill = isLast ? "var(--apple-red)" : "rgba(255,45,85,0.45)";
      let restDot = "";
      if (d.hr_rest != null) {
        const yRest = 4 + ((hi - Number(d.hr_rest)) / (hi - lo)) * 40;
        restDot = `<circle cx="${(x + barW / 2).toFixed(1)}" cy="${yRest.toFixed(1)}" r="1.8" fill="var(--surface-solid)"/>`;
      }
      return `<rect x="${x.toFixed(1)}" y="${yTop.toFixed(1)}" width="${barW.toFixed(1)}" height="${h.toFixed(1)}" rx="${(barW / 2).toFixed(1)}" fill="${fill}"/>${restDot}`;
    });
    return `<svg viewBox="0 0 132 48" aria-hidden="true">${capsules.join("")}</svg>`;
  }

  function renderSparklineSvg(values, strokeVar, fillRgba) {
    const pts = [];
    values.forEach((v, i) => {
      if (v !== null && v !== undefined && !Number.isNaN(Number(v))) pts.push({ i, v: Number(v) });
    });
    if (!pts.length) {
      return '<svg viewBox="0 0 132 48"><line x1="6" y1="24" x2="126" y2="24" stroke="var(--hairline)" stroke-width="2" stroke-dasharray="3 3"/></svg>';
    }
    const minV = Math.min(...pts.map((p) => p.v));
    const maxV = Math.max(...pts.map((p) => p.v));
    const pad = Math.max(1, (maxV - minV) * 0.18);
    const lo = minV - pad;
    const hi = maxV + pad;
    const totalCols = Math.max(values.length - 1, 1);
    const coords = pts.map((p) => ({
      x: 6 + (p.i / totalCols) * 120,
      y: 6 + ((hi - p.v) / Math.max(hi - lo, 1e-6)) * 35,
    }));
    if (coords.length === 1) {
      return `<svg viewBox="0 0 132 48" aria-hidden="true"><circle cx="${coords[0].x.toFixed(1)}" cy="${coords[0].y.toFixed(1)}" r="4" fill="${strokeVar}"/></svg>`;
    }
    const lineD = buildSmoothSvgPath(coords);
    const areaD = `${lineD} L${coords[coords.length - 1].x.toFixed(1)} 45 L${coords[0].x.toFixed(1)} 45 Z`;
    const last = coords[coords.length - 1];
    return `
      <svg viewBox="0 0 132 48" aria-hidden="true">
        <path d="${areaD}" fill="${fillRgba}"/>
        <path d="${lineD}" fill="none" stroke="${strokeVar}" stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round"/>
        <circle cx="${last.x.toFixed(1)}" cy="${last.y.toFixed(1)}" r="3.2" fill="${strokeVar}" stroke="var(--surface-solid)" stroke-width="1.3"/>
      </svg>
    `;
  }

  function renderMiniBarsSvg(values, colorVar, goalVal = null) {
    const clean = values.map((v) => (v !== null && v !== undefined && !Number.isNaN(Number(v)) ? Number(v) : 0));
    const maxV = Math.max(...clean, goalVal || 0, 1);
    const n = clean.length || 1;
    const step = 124 / n;
    const barW = Math.min(6, Math.max(3, step * 0.58));
    let goalLine = "";
    if (goalVal && goalVal > 0) {
      const gy = 43 - (goalVal / maxV) * 37;
      goalLine = `<line x1="4" y1="${gy.toFixed(1)}" x2="128" y2="${gy.toFixed(1)}" stroke="var(--hairline)" stroke-width="1" stroke-dasharray="3 2"/>`;
    }
    const bars = clean.map((v, idx) => {
      const h = v > 0 ? Math.max(3, (v / maxV) * 37) : 2;
      const x = 4 + idx * step + (step - barW) / 2;
      const y = 43 - h;
      const op = idx === n - 1 ? "1" : goalVal && v >= goalVal ? "0.75" : "0.42";
      return `<rect x="${x.toFixed(1)}" y="${y.toFixed(1)}" width="${barW.toFixed(1)}" height="${h.toFixed(1)}" rx="${(barW / 2).toFixed(1)}" fill="${colorVar}" fill-opacity="${op}"/>`;
    });
    return `<svg viewBox="0 0 132 48" aria-hidden="true">${goalLine}${bars.join("")}</svg>`;
  }

  function renderSleepMiniBarsSvg(days14) {
    const totals = days14.map((d) => Number(d.sleep_total_min || 0));
    const maxT = Math.max(...totals, 480);
    const n = days14.length || 1;
    const step = 124 / n;
    const barW = Math.min(6, Math.max(3, step * 0.58));
    const bars = days14.map((d, idx) => {
      const deep = Number(d.sleep_deep_min || 0);
      const light = Number(d.sleep_light_min || 0);
      const rem = Number(d.sleep_rem_min || 0);
      if (deep + light + rem <= 0) return "";
      const x = 4 + idx * step + (step - barW) / 2;
      const scale = 39 / maxT;
      let cursor = 44;
      return [
        { v: deep, c: "var(--apple-deep)" },
        { v: light, c: "var(--apple-light-sleep)" },
        { v: rem, c: "var(--apple-cyan)" },
      ]
        .map((s) => {
          if (s.v <= 0) return "";
          const h = Math.max(1.5, s.v * scale);
          cursor -= h;
          return `<rect x="${x.toFixed(1)}" y="${cursor.toFixed(1)}" width="${barW.toFixed(1)}" height="${h.toFixed(1)}" rx="1.5" fill="${s.c}"/>`;
        })
        .join("");
    });
    return `<svg viewBox="0 0 132 48" aria-hidden="true">${bars.join("")}</svg>`;
  }

  function renderAppleBarsMiniSvg(values, accentHex, count = 7) {
    const p = getThemePalette();
    const slice = (values || []).slice(-count);
    const clean = slice.map((v) => (v !== null && v !== undefined && !Number.isNaN(Number(v)) ? Number(v) : 0));
    if (!clean.length || clean.every((v) => v <= 0)) {
      return '<svg viewBox="0 0 112 42" aria-hidden="true"><line x1="6" y1="36" x2="106" y2="36" stroke="var(--hairline)" stroke-width="2" stroke-linecap="round"/></svg>';
    }
    const maxV = Math.max(...clean, 1);
    const n = clean.length;
    const step = 100 / Math.max(n, 1);
    const barW = Math.min(8, Math.max(4, step * 0.56));
    const muted = p.dark ? "rgba(152,152,157,0.34)" : "rgba(142,142,147,0.28)";
    const bars = clean.map((v, idx) => {
      const h = v > 0 ? Math.max(4, (v / maxV) * 32) : 3;
      const x = 6 + idx * step + (step - barW) / 2;
      const y = 38 - h;
      const fill = idx === n - 1 ? accentHex : muted;
      return `<rect x="${x.toFixed(1)}" y="${y.toFixed(1)}" width="${barW.toFixed(1)}" height="${h.toFixed(1)}" rx="${(barW / 2).toFixed(1)}" fill="${fill}"/>`;
    });
    return `<svg viewBox="0 0 112 42" aria-hidden="true">${bars.join("")}</svg>`;
  }

  function renderAppleHollowLineMiniSvg(values, accentHex, limit = 7) {
    const p = getThemePalette();
    const slice = (values || []).slice(-limit);
    const pts = [];
    slice.forEach((v, i) => {
      if (v !== null && v !== undefined && !Number.isNaN(Number(v))) pts.push({ i, v: Number(v) });
    });
    if (!pts.length) {
      return '<svg viewBox="0 0 112 42" aria-hidden="true"><line x1="6" y1="21" x2="106" y2="21" stroke="var(--hairline)" stroke-width="1.6" stroke-dasharray="3 3"/></svg>';
    }
    const minV = Math.min(...pts.map((pt) => pt.v));
    const maxV = Math.max(...pts.map((pt) => pt.v));
    const pad = Math.max(1, (maxV - minV) * 0.22);
    const lo = minV - pad;
    const hi = maxV + pad;
    const totalCols = Math.max(slice.length - 1, 1);
    const coords = pts.map((pt) => ({
      x: 8 + (pt.i / totalCols) * 94,
      y: 7 + ((hi - pt.v) / Math.max(hi - lo, 1e-6)) * 28,
    }));
    const strokeMuted = p.dark ? "rgba(174,174,178,0.48)" : "rgba(142,142,147,0.45)";
    const polyPts = coords.map((c) => `${c.x.toFixed(1)},${c.y.toFixed(1)}`).join(" ");
    const circles = coords.map((c, idx) => {
      const isLast = idx === coords.length - 1;
      return `<circle cx="${c.x.toFixed(1)}" cy="${c.y.toFixed(1)}" r="${isLast ? "3.4" : "2.5"}" fill="${p.surfaceSolid}" stroke="${isLast ? accentHex : strokeMuted}" stroke-width="${isLast ? "2.1" : "1.5"}"/>`;
    });
    return `
      <svg viewBox="0 0 112 42" aria-hidden="true">
        ${coords.length > 1 ? `<polyline points="${polyPts}" fill="none" stroke="${strokeMuted}" stroke-width="1.6" stroke-linecap="round" stroke-linejoin="round"/>` : ""}
        ${circles.join("")}
      </svg>
    `;
  }

  function renderAppleSleepMiniHypnoSvg(stagePairs, days14) {
    const p = getThemePalette();
    if (!stagePairs || !stagePairs.length) {
      return renderSleepMiniBarsSvg(days14 || []);
    }
    const yRow = { a: 5, r: 13, l: 21, d: 29 };
    const colMap = { a: p.awake, r: p.rem, l: p.lightSleep, d: p.deep };
    const totDur = Math.max(stagePairs.reduce((s, item) => s + Number(item[1] || 0), 0), 1);
    let cursor = 4;
    const wAvail = 104;
    const rects = [];
    const links = [];
    let prevPos = null;
    stagePairs.forEach((item) => {
      const code = String(item[0] || "l");
      const dur = Math.max(1, Number(item[1] || 1));
      const bw = Math.max(2.4, (dur / totDur) * wAvail);
      const y = yRow[code] ?? 21;
      const c = colMap[code] || p.lightSleep;
      if (prevPos) {
        const lx = cursor;
        const y1 = Math.min(prevPos.y + 3, y + 3);
        const y2 = Math.max(prevPos.y + 3, y + 3);
        links.push(`<line x1="${lx.toFixed(1)}" y1="${y1.toFixed(1)}" x2="${lx.toFixed(1)}" y2="${y2.toFixed(1)}" stroke="${c}" stroke-width="1.2" opacity="0.55"/>`);
      }
      rects.push(`<rect x="${cursor.toFixed(1)}" y="${y}" width="${bw.toFixed(1)}" height="5.8" rx="2.4" fill="${c}"/>`);
      prevPos = { x: cursor + bw, y };
      cursor += bw;
    });
    return `<svg viewBox="0 0 112 42" aria-hidden="true">${links.join("")}${rects.join("")}</svg>`;
  }

  function renderHeartRateWeekMiniSvg(days, accent) {
    const week = days.slice(-7);
    const ranges = week.flatMap((day, i) =>
      day.hr_min > 0 && day.hr_max >= day.hr_min ? [{ i, low: day.hr_min, high: day.hr_max }] : []);
    if (!ranges.length) return renderAppleHollowLineMiniSvg(week.map(day => day.hr_avg ?? day.hr_last), accent);
    const low = Math.min(...ranges.map(day => day.low));
    const high = Math.max(...ranges.map(day => day.high));
    const y = value => high === low ? 21 : 34 - (value - low) / (high - low) * 26;
    return `<svg viewBox="0 0 112 42" role="img" aria-label="近七天每日心率范围">${ranges.map((day, index) => {
      const x = 10 + day.i * 92 / Math.max(week.length - 1, 1);
      const top = y(day.high);
      return `<rect x="${x-3}" y="${top-2}" width="6" height="${Math.max(4, y(day.low)-top+4)}" rx="3" fill="${index===ranges.length-1 ? accent : "var(--text)"}" opacity="${index===ranges.length-1 ? 1 : .2}"/>`;
    }).join("")}</svg>`;
  }

  // -----------------------------------------------------------------------
  // Overview & Tab 1 (Summary) + Tab 3 (Browse)
  // -----------------------------------------------------------------------

  async function loadOverview(days = 30, { afterSync = false } = {}) {
    const data = await apiJson(`/api/v1/dashboard/overview?days=${days}`);
    if (afterSync) {
      if (activeCt || restoringNavigation) {
        dashboardRefreshPending = true;
        return false;
      }
      workoutsCache = null;
      proInsightsCache = null;
      invalidateViewRenderCaches();
    }
    overviewCache = data;
    $("app-shell").classList.toggle("offline-empty", Boolean(data.empty));

    if (data.empty) {
      renderEmptySyncCard();
      renderBrowseCategories(data);
      renderMoreTab();
      renderLocalSyncUI();
      return true;
    }

    renderSummaryTab(data);
    renderBrowseCategories(data);
    renderMoreTab();
    renderLocalSyncUI();
    firstOverviewPaintAt ??= performance.now();
    scheduleSecondaryPreload(data);
    return true;
  }

  function appleCategoryIconSvg(metric) {
    if (metric === "body_composition") return '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><rect x="3.5" y="3.5" width="17" height="17" rx="4"/><path d="M7.5 11a4.5 4.5 0 0 1 9 0zM12 11l1.6-2.6"/></svg>';
    if (metric === "ecg") return '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" aria-hidden="true"><path d="M2 12h5l2-5 3 10 3-7 2 2h5"/></svg>';
    if (metric === "temperature") return '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" aria-hidden="true"><path d="M9 14V6a3 3 0 0 1 6 0v8a5 5 0 1 1-6 0Z"/><path d="M12 9v8"/></svg>';
    if (metric === "readiness") {
      return `
        <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.1" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
          <circle cx="12" cy="12" r="8.5" stroke-opacity="0.28"/>
          <path d="M12 3.5a8.5 8.5 0 1 1-6.5 13.9"/>
          <path d="M9.2 12.4l2 2 4-4.6"/>
        </svg>
      `;
    }
    if (metric === "activity") {
      // Apple Fitness 3-Ring SF Symbol
      return `
        <svg viewBox="0 0 24 24" aria-hidden="true">
          <circle cx="12" cy="12" r="9.4" fill="none" stroke="rgba(250,17,79,0.22)" stroke-width="2.4"/>
          <circle cx="12" cy="12" r="9.4" fill="none" stroke="var(--ring-move)" stroke-width="2.4" stroke-linecap="round" stroke-dasharray="48 16" transform="rotate(-90 12 12)"/>
          <circle cx="12" cy="12" r="6.3" fill="none" stroke="rgba(48,209,88,0.22)" stroke-width="2.4"/>
          <circle cx="12" cy="12" r="6.3" fill="none" stroke="var(--ring-ex)" stroke-width="2.4" stroke-linecap="round" stroke-dasharray="30 12" transform="rotate(-90 12 12)"/>
          <circle cx="12" cy="12" r="3.2" fill="none" stroke="rgba(0,180,240,0.22)" stroke-width="2.4"/>
          <circle cx="12" cy="12" r="3.2" fill="none" stroke="var(--ring-stand)" stroke-width="2.4" stroke-linecap="round" stroke-dasharray="15 8" transform="rotate(-90 12 12)"/>
        </svg>
      `;
    }
    if (metric === "sleep") {
      // Apple Health Sleep (bed.double.fill)
      return `
        <svg viewBox="0 0 24 24" fill="currentColor" aria-hidden="true">
          <path d="M2.1 6.5a1 1 0 0 1 2 0v5.7h16.2a1.6 1.6 0 0 1 1.6 1.6v4a1 1 0 1 1-2 0v-1.2H4.1V18a1 1 0 1 1-2 0V6.5z"/>
          <circle cx="6.8" cy="10.1" r="1.65"/>
          <path d="M9.6 9.3c0-.7.6-1.3 1.3-1.3h7.4a2.6 2.6 0 0 1 2.6 2.6v1.6H9.6V9.3z"/>
        </svg>
      `;
    }
    if (metric === "heart_rate" || metric === "resting_hr") {
      // Apple Health Heart (heart.fill + subtle ECG notch)
      return `
        <svg viewBox="0 0 24 24" aria-hidden="true">
          <path d="M12 20.6C12 20.6 3.2 14.9 3.2 8.9A4.8 4.8 0 0 1 12 6.1a4.8 4.8 0 0 1 8.8 2.8c0 6-8.8 11.7-8.8 11.7z" fill="currentColor"/>
          <path d="M6.2 11.2h2.4l1.2-2.6 2 5 1.5-3.2 1 .8h3.5" fill="none" stroke="var(--surface-solid)" stroke-width="1.6" stroke-linecap="round" stroke-linejoin="round"/>
        </svg>
      `;
    }
    if (metric === "active_energy" || metric === "basal_energy") {
      // Apple Fitness Flame (flame.fill)
      return `
        <svg viewBox="0 0 24 24" fill="currentColor" aria-hidden="true">
          <path d="M12.9 2.3c.3 2.5-.9 4.5-2.6 6-1.5 1.4-2.1 2.7-1.6 4.2.3.8 1 1.4 1.8 1.5-.6-1-.5-2.2.3-3.1.9-1 2.4-1.5 3.1-3.3 1.7 1.3 3.3 3.7 3.3 6.5 0 4.2-3.2 7.6-7.2 7.6S3.2 18.3 3.2 14c0-3.2 1.8-6 4.5-8.1 1.7-1.3 3.4-2.1 5.2-3.6z" transform="translate(1.8 0)"/>
        </svg>
      `;
    }
    if (metric === "distance") {
      // Apple Fitness Walking+Running Distance
      return `
        <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.1" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
          <path d="M4 17h6a3 3 0 0 0 0-6H8a3 3 0 0 1 0-6h11"/>
          <polyline points="15 2 19 5 15 8"/>
          <circle cx="4" cy="17" r="1.6" fill="currentColor" stroke="none"/>
        </svg>
      `;
    }
    if (metric === "hrv") {
      // Apple Health HRV (waveform.path.ecg)
      return `
        <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
          <rect x="2.5" y="4" width="19" height="16" rx="4.5" stroke-width="1.7" opacity="0.32"/>
          <path d="M4.5 12.2h3.1l1.9-5.2 2.9 10 2.5-7.6 1.7 2.8h2.9"/>
        </svg>
      `;
    }
    if (metric === "steps") {
      // Apple Health Activity / Steps (figure.walk)
      return `
        <svg viewBox="0 0 24 24" fill="currentColor" aria-hidden="true">
          <circle cx="13.6" cy="4.3" r="2.1"/>
          <path d="M13 7.6c-1.4 0-2.5.7-3.3 1.9l-2 3a1.05 1.05 0 1 0 1.75 1.15l1.55-2.3v3.3l-2.7 5.05a1.15 1.15 0 1 0 2.02 1.1l2.53-4.6 2.35 2.05.75 2.65a1.15 1.15 0 1 0 2.2-.65l-.95-3.25a1.5 1.5 0 0 0-.45-.65l-1.95-1.7v-2.75l1.25 1.15c.42.38 1.05.42 1.52.08l1.95-1.45a1.05 1.05 0 1 0-1.26-1.68l-1.28.95-1.75-1.6c-.72-.68-1.58-.95-2.63-.95z"/>
        </svg>
      `;
    }
    if (metric === "spo2") {
      // Apple Health Respiratory / SpO2 (lungs.fill)
      return `
        <svg viewBox="0 0 24 24" fill="currentColor" aria-hidden="true">
          <path d="M12 3.2c.55 0 1 .45 1 1v4.4l2.1 1.5a.9.9 0 0 1-1.06 1.45L12 10.1l-2.04 1.45a.9.9 0 1 1-1.06-1.45L11 8.6V4.2c0-.55.45-1 1-1z" opacity="0.88"/>
          <path d="M9.6 8.6C6.4 8.6 3.5 11.4 3.2 15.6c-.2 2.4 1.3 4.2 3.5 4.4 1.9.15 3.6-.85 3.8-2.6l.2-7.6c0-.7-.5-1.2-1.1-1.2zm4.8 0c3.2 0 6.1 2.8 6.4 7 .2 2.4-1.3 4.2-3.5 4.4-1.9.15-3.6-.85-3.8-2.6l-.2-7.6c0-.7.5-1.2 1.1-1.2z"/>
        </svg>
      `;
    }
    if (metric === "altitude") {
      // Apple Health Altitude / Elevation (mountain.2.fill style)
      return `
        <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
          <path d="M3 18.5L9.2 7.5l4.4 7.4 2.8-4.2L21 18.5Z" fill="currentColor" fill-opacity="0.18"/>
          <path d="M3 18.5h18"/>
        </svg>
      `;
    }
    if (metric === "vo2max") {
      // Apple Cardio Fitness (heart + ascending VO2 wave)
      return `
        <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
          <path d="M12 20s-7.5-4.8-7.5-10a4.2 4.2 0 0 1 7.5-2.6A4.2 4.2 0 0 1 19.5 10c0 5.2-7.5 10-7.5 10z" fill="currentColor" fill-opacity="0.16"/>
          <path d="M7.5 12h2l1.3-3 2 5.4 1.3-2.4h2.4"/>
        </svg>
      `;
    }
    if (metric === "training_index") {
      // Apple watchOS Training Load / Index (gauge + flame bars)
      return `
        <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
          <rect x="4" y="13" width="3.5" height="7" rx="1.2" fill="currentColor" fill-opacity="0.35"/>
          <rect x="10.25" y="8" width="3.5" height="12" rx="1.2" fill="currentColor" fill-opacity="0.72"/>
          <rect x="16.5" y="4" width="3.5" height="16" rx="1.2" fill="currentColor"/>
        </svg>
      `;
    }
    if (metric === "running_index") {
      // Running Ability Index (runner + upward vector)
      return `
        <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.1" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
          <circle cx="13" cy="5" r="2"/>
          <path d="M7 20l3-6 2.5 1.5L15 20"/>
          <path d="M6 12l4-3 3 2 4-3"/>
          <polyline points="16 17 20 13 20 17" stroke-width="1.8"/>
        </svg>
      `;
    }
    // stress: Apple Mindfulness Lotus / Brain Waves
    return `
      <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.65" stroke-linejoin="round" aria-hidden="true">
        <ellipse cx="12" cy="12" rx="4.2" ry="7.6" fill="currentColor" fill-opacity="0.22"/>
        <ellipse cx="12" cy="12" rx="4.2" ry="7.6" transform="rotate(60 12 12)" fill="currentColor" fill-opacity="0.22"/>
        <ellipse cx="12" cy="12" rx="4.2" ry="7.6" transform="rotate(120 12 12)" fill="currentColor" fill-opacity="0.22"/>
        <circle cx="12" cy="12" r="2.2" fill="currentColor" stroke="none"/>
      </svg>
    `;
  }

  const HR_MODE_STORAGE_KEY = "hwh_hr_chart_mode";

  function getHrChartMode() {
    try {
      return localStorage.getItem(HR_MODE_STORAGE_KEY) === "line" ? "line" : "range";
    } catch (_) {
      return "range";
    }
  }

  function setHrChartMode(mode) {
    const val = mode === "line" ? "line" : "range";
    try {
      localStorage.setItem(HR_MODE_STORAGE_KEY, val);
    } catch (_) {}
    return val;
  }

  function infoIconBtnHtml(modalKey, ariaLabel) {
    return `<button type="button" class="info-icon-btn" data-info-modal="${escapeHtml(modalKey)}" aria-label="${escapeHtml(ariaLabel)}"><svg viewBox="0 0 20 20" width="15" height="15" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><circle cx="10" cy="10" r="8"/><path d="M10 9.2v4.3"/><circle cx="10" cy="6.4" r="0.7" fill="currentColor" stroke="none"/></svg></button>`;
  }

  async function closeAnimatedDialog(dialogEl, surfaceSelector = ".glass-modal-surface") {
    if (!dialogEl || !dialogEl.open || dialogEl.classList.contains("is-closing")) return;
    dialogEl.classList.add("is-closing");
    const surface = dialogEl.querySelector(surfaceSelector);
    await animateDialogDismiss(
      dialogEl,
      surface,
      ".glass-modal-backdrop",
      { opacity: 0, transform: "translateY(10px) scale(.97)" },
      170,
      false
    );
    dialogEl.classList.remove("is-closing");
    syncNativeBackState();
  }

  function openGlassSelectSheet({ title = "请选择", subtitle = "", options = [], value = "", port = null, onSelect = null }) {
    const dialog = $("glass-select-dialog");
    const listEl = $("glass-select-list");
    const titleEl = $("glass-select-title");
    const subEl = $("glass-select-sub");
    if (!dialog || !listEl) return;
    if (titleEl) titleEl.textContent = title;
    if (subEl) {
      subEl.textContent = subtitle || "";
      subEl.classList.toggle("hidden", !subtitle);
    }
    const portInput = $("glass-select-port-input");
    $("glass-select-port").classList.toggle("hidden", port === null);
    if (port !== null) portInput.value = port;
    listEl.innerHTML = options
      .map((opt, idx) => {
        const sel = String(opt.value) === String(value);
        return `
          <button type="button" class="glass-select-option ${sel ? "is-selected" : ""}" role="option" aria-selected="${sel ? "true" : "false"}" data-opt-idx="${idx}">
            <div>
              <div class="glass-select-opt-main">${escapeHtml(opt.label)}</div>
              ${opt.meta ? `<div class="glass-select-opt-meta">${escapeHtml(opt.meta)}</div>` : ""}
            </div>
            ${sel ? '<span class="glass-select-check" aria-hidden="true">✓</span>' : ""}
          </button>
        `;
      })
      .join("");
    listEl.querySelectorAll(".glass-select-option").forEach((btn) => {
      btn.addEventListener("click", async () => {
        if (dialog.classList.contains("is-closing")) return;
        const chosen = options[Number(btn.dataset.optIdx)];
        if (port !== null && !portInput.reportValidity()) return;
        const chosenPort = port === null ? null : portInput.valueAsNumber;
        triggerHapticTick(4);
        await closeAnimatedDialog(dialog);
        if (chosen) onSelect?.(chosen.value, chosen, chosenPort);
      });
    });
    if (!dialog.open) {
      dialog.showModal();
      syncNativeBackState();
    }
  }

  function openTrainingIndexInfoModal() {
    const dialog = $("training-info-dialog");
    const body = $("training-info-body");
    if (!dialog || !body) return;

    const buckets = detailDataCache?.metric === "training_index" ? (detailDataCache.buckets || []) : [];
    const latestB = [...buckets].reverse().find((b) => b.tsb != null || b.ctl != null) || null;
    const tInfo = overviewCache?.athletic_summary?.training_index || {};
    const tsb = latestB?.tsb ?? tInfo.tsb;
    const ctl = latestB?.ctl ?? tInfo.ctl;
    const atl = latestB?.atl ?? tInfo.atl;
    const acwr = latestB?.acwr ?? tInfo.acwr;
    const stLbl = latestB?.status ?? tInfo.status ?? "-";

    const tsbBands = [
      { label: "状态巅峰 / 竞赛窗口", range: "+5 ~ +25 分", color: "var(--apple-green)", match: tsb != null && tsb >= 5 && tsb <= 25 },
      { label: "维持与稳态适应", range: "-10 ~ +5 分", color: "var(--apple-blue)", match: tsb != null && tsb >= -10 && tsb < 5 },
      { label: "有效负荷积累期", range: "-30 ~ -10 分", color: "var(--apple-orange)", match: tsb != null && tsb >= -30 && tsb < -10 },
      { label: "过度疲劳 / 减量恢复", range: "< -30 分", color: "var(--apple-red)", match: tsb != null && tsb < -30 },
      { label: "长期停训 / 体能回落", range: "> +25 分", color: "var(--text-2)", match: tsb != null && tsb > 25 },
    ];
    const acwrBands = [
      { label: "负荷偏低 / 保持", range: "< 0.80", color: "var(--text-2)", match: acwr != null && acwr < 0.8 },
      { label: "黄金增能甜点区", range: "0.80 ~ 1.30", color: "var(--apple-green)", match: acwr != null && acwr >= 0.8 && acwr <= 1.3 },
      { label: "进阶冲刺（留意恢复）", range: "1.30 ~ 1.50", color: "var(--apple-orange)", match: acwr != null && acwr > 1.3 && acwr <= 1.5 },
      { label: "过载高风险区", range: "> 1.50", color: "var(--apple-red)", match: acwr != null && acwr > 1.5 },
    ];

    const renderBands = (bands) =>
      `<div class="ti-band-list">${bands
        .map(
          (b) => `
        <div class="ti-band-row ${b.match ? "is-current" : ""}">
          <span class="ti-band-left"><span class="ti-band-dot" style="background:${b.color}"></span>${escapeHtml(b.label)}${b.match ? '<span class="ti-current-pill">当前</span>' : ""}</span>
          <span class="ti-band-right">${escapeHtml(b.range)}</span>
        </div>
      `
        )
        .join("")}</div>`;

    body.innerHTML = `
      <div class="ti-live-grid">
        <div class="ti-live-tile">
          <div class="ti-live-lbl">训练指数</div>
          <div class="ti-live-val">${tsb != null ? `${tsb >= 0 ? "+" : ""}${fmtNum(tsb, 1)}` : "-"} 分</div>
        </div>
        <div class="ti-live-tile">
          <div class="ti-live-lbl">当前训练状态</div>
          <div class="ti-live-val" style="font-size:16px;">${escapeHtml(stLbl)}</div>
        </div>
        <div class="ti-live-tile">
          <div class="ti-live-lbl">体能 CTL / 疲劳 ATL</div>
          <div class="ti-live-val" style="font-size:16px;">${ctl != null ? fmtNum(ctl, 1) : "-"} / ${atl != null ? fmtNum(atl, 1) : "-"}</div>
        </div>
        <div class="ti-live-tile">
          <div class="ti-live-lbl">负荷比</div>
          <div class="ti-live-val">${acwr != null ? fmtNum(acwr, 2) : "-"}</div>
        </div>
      </div>

      <div class="ti-section">
        <div class="ti-section-head">
          <span class="ti-section-title">训练指数</span>
          <span class="ti-section-tag">TSB = CTL − ATL</span>
        </div>
        <p class="ti-section-desc">衡量当前竞技状态与疲劳储备的净差值：正值代表疲劳消退、身体处于轻盈待发状态；适度负值说明正在有效叠加训练刺激。</p>
        ${renderBands(tsbBands)}
      </div>

      <div class="ti-section">
        <div class="ti-section-head">
          <span class="ti-section-title">体能指数 与疲劳指数</span>
          <span class="ti-section-tag">42 天 / 7 天 EMA</span>
        </div>
        <p class="ti-section-desc"><strong>体能指数</strong> 反映过去约 42 天指数加权积累的有氧与肌耐力底座，提升稳健且消退较慢；<strong>疲劳指数</strong> 反映近 7 天的急性负荷压力，对近期高强度训练或连续休息敏感。</p>
      </div>

      <div class="ti-section">
        <div class="ti-section-head">
          <span class="ti-section-title">急慢性负荷比</span>
          <span class="ti-section-tag">7日 / 28日</span>
        </div>
        <p class="ti-section-desc">对比最近 1 周与近 4 周周均负荷的增长速率，用于预警短期突击加量带来的伤病风险。</p>
        ${renderBands(acwrBands)}
      </div>

      <div class="ti-section">
        <div class="ti-section-head">
          <span class="ti-section-title">单次训练负荷口径</span>
        </div>
        <p class="ti-section-desc">优先采用设备记录的运动负荷；当部分训练未返回原始负荷值时，自动按运动时长与储备心率百分比（Banister TRIMP 模型）估算补充。</p>
      </div>
    `;
    if (!dialog.open) {
      dialog.showModal();
      syncNativeBackState();
    }
  }

  $("glass-select-close")?.addEventListener("click", () => closeAnimatedDialog($("glass-select-dialog")));
  $("glass-select-dialog")?.addEventListener("cancel", (e) => {
    e.preventDefault();
    closeAnimatedDialog($("glass-select-dialog"));
  });
  $("glass-select-dialog")?.addEventListener("click", (e) => {
    if (e.target === $("glass-select-dialog")) closeAnimatedDialog($("glass-select-dialog"));
  });

  $("training-info-close")?.addEventListener("click", () => closeAnimatedDialog($("training-info-dialog")));
  $("training-info-dialog")?.addEventListener("cancel", (e) => {
    e.preventDefault();
    closeAnimatedDialog($("training-info-dialog"));
  });
  $("training-info-dialog")?.addEventListener("click", (e) => {
    if (e.target === $("training-info-dialog")) closeAnimatedDialog($("training-info-dialog"));
  });

  document.addEventListener("click", (e) => {
    const infoBtn = e.target.closest("[data-info-modal]");
    if (!infoBtn) return;
    e.preventDefault();
    e.stopPropagation();
    triggerHapticTick(4);
    if (infoBtn.dataset.infoModal === "training_index") {
      openTrainingIndexInfoModal();
    }
  });

  function renderMetricCardsGrid(gridEl, cards) {
    if (!gridEl) return;
    gridEl.innerHTML = cards
      .map(
        (c, idx) => `
      <div class="metric-card stagger-card" style="--card-idx:${idx};--metric-label:${c.color}" data-idx="${idx}" data-metric="${escapeHtml(c.metric)}" data-scope="${escapeHtml(c.scope || "")}" role="button" tabindex="0">
        <div class="metric-card-head">
          <span class="metric-title">
            <span class="metric-icon-inline">${appleCategoryIconSvg(c.metric)}</span>
            ${escapeHtml(c.title)}
            ${c.metric === "training_index" ? infoIconBtnHtml("training_index", "查看训练指数说明") : ""}
          </span>
          <span class="metric-date-chev">${escapeHtml(c.dateLabel)} ›</span>
        </div>
        <div class="metric-card-body">
          <div class="metric-left">
            <div class="metric-num-row">
              ${
                c.valueHtml
                  ? c.valueHtml
                  : `<span class="metric-num">${escapeHtml(c.value)}</span>${c.unit ? `<span class="metric-unit">${escapeHtml(c.unit)}</span>` : ""}`
              }
            </div>
            <div class="metric-sub">${escapeHtml(c.sub)}</div>
          </div>
          <div class="metric-spark">${c.svg}</div>
        </div>
      </div>
    `
      )
      .join("");

    gridEl.querySelectorAll(".metric-card").forEach((el) => {
      const c = cards[Number(el.dataset.idx)];
      el.addEventListener("click", (e) => {
        if (e.target.closest("[data-info-modal]")) return;
        openMetricDetail(c.metric, { scope: c.scope, fromTab: "summary" }, el);
      });
    });
  }

  function drawAvg7HighlightSvg(hl, accentHex, unitLabel) {
    const p = getThemePalette();
    const days = hl?.days || [];
    const vals = days.map((d) => d.val).filter((v) => v != null).map(Number);
    if (!vals.length) {
      return '<div class="card-note">最近 7 天暂无足够记录</div>';
    }
    const avgV = hl.avg != null ? Number(hl.avg) : null;
    const maxV = Math.max(...vals, avgV || 0, 1) * 1.15;
    const W = 320;
    const H = 144;
    const pLeft = 4;
    const pRight = 276;
    const pTop = 12;
    const pBot = 116;
    const plotH = pBot - pTop;
    const mapY = (v) => pBot - (Math.max(0, Number(v)) / maxV) * plotH;
    const stepW = (pRight - pLeft) / Math.max(days.length, 1);
    const barW = Math.min(20, stepW * 0.56);
    const muted = p.dark ? "rgba(152,152,157,0.34)" : "rgba(142,142,147,0.26)";

    const gridLevels = [0, maxV / 2, maxV / 1.15];
    const gridSvg = gridLevels
      .map((t) => {
        const y = mapY(t).toFixed(1);
        const lbl = t >= 1000 ? `${(t / 1000).toFixed(1).replace(/\.0$/, "")}k` : `${t < 10 && t > 0 ? t.toFixed(1) : Math.round(t)}`;
        return `
          <line x1="${pLeft}" y1="${y}" x2="${pRight}" y2="${y}" stroke="${p.grid}" stroke-width="1"/>
          <text x="${W - 4}" y="${(Number(y) + 3.5).toFixed(1)}" text-anchor="end" font-size="10" font-weight="600" fill="${p.text2}">${lbl}</text>
        `;
      })
      .join("");

    const barsSvg = days
      .map((d, idx) => {
        const cx = pLeft + (idx + 0.5) * stepW;
        const tick = `<text x="${cx.toFixed(1)}" y="${H - 7}" text-anchor="middle" font-size="10" font-weight="600" fill="${d.is_today ? p.text : p.text2}">${escapeHtml(d.tick || "")}</text>`;
        if (d.val == null || Number(d.val) <= 0) return tick;
        const yT = mapY(d.val);
        const bh = Math.max(4, pBot - yT);
        const fill = d.is_today ? accentHex : muted;
        return `
          <rect x="${(cx - barW / 2).toFixed(1)}" y="${yT.toFixed(1)}" width="${barW.toFixed(1)}" height="${bh.toFixed(1)}" rx="5" fill="${fill}"/>
          ${tick}
        `;
      })
      .join("");

    let avgLineSvg = "";
    if (avgV != null && avgV > 0) {
      const ay = mapY(avgV);
      avgLineSvg = `
        <line x1="${pLeft}" y1="${ay.toFixed(1)}" x2="${pRight}" y2="${ay.toFixed(1)}" stroke="${p.text2}" stroke-width="1.3" stroke-dasharray="4 3" opacity="0.82"/>
        <rect x="${pLeft + 2}" y="${(ay - 15).toFixed(1)}" width="30" height="14" rx="4" fill="${p.surfaceSolid}" opacity="0.88"/>
        <text x="${pLeft + 6}" y="${(ay - 4.5).toFixed(1)}" font-size="9.5" font-weight="700" fill="${p.text2}">平均</text>
      `;
    }

    return `
      <svg class="apple-svg-chart" viewBox="0 0 ${W} ${H}" aria-hidden="true">
        ${gridSvg}
        ${barsSvg}
        ${avgLineSvg}
      </svg>
    `;
  }

  function drawStepsPacingHighlightSvg(sp, accentHex) {
    const p = getThemePalette();
    const todayCum = sp?.today_cum || [];
    const avgCum = sp?.avg_cum || [];
    if (!todayCum.length && !avgCum.length) {
      return '<div class="card-note">暂无分时步数积累曲线</div>';
    }
    const maxV = Math.max(...todayCum, ...avgCum, 1000) * 1.12;
    const W = 320;
    const H = 144;
    const pLeft = 4;
    const pRight = 276;
    const pTop = 12;
    const pBot = 116;
    const plotW = pRight - pLeft;
    const plotH = pBot - pTop;
    const mapX = (h) => pLeft + (Math.min(23, Math.max(0, h)) / 23) * plotW;
    const mapY = (v) => pBot - (Math.max(0, Number(v)) / maxV) * plotH;

    const yLevels = [0, maxV / 2, maxV / 1.12];
    const gridSvg = yLevels
      .map((t) => {
        const y = mapY(t).toFixed(1);
        const lbl = t >= 1000 ? `${(t / 1000).toFixed(1).replace(/\.0$/, "")}k` : `${Math.round(t)}`;
        return `
          <line x1="${pLeft}" y1="${y}" x2="${pRight}" y2="${y}" stroke="${p.grid}" stroke-width="1"/>
          <text x="${W - 4}" y="${(Number(y) + 3.5).toFixed(1)}" text-anchor="end" font-size="10" font-weight="600" fill="${p.text2}">${lbl}</text>
        `;
      })
      .join("");

    const xTicks = [0, 6, 12, 18, 23]
      .map((h) => {
        const x = mapX(h).toFixed(1);
        const lbl = h === 23 ? "24时" : `${h}时`;
        return `<text x="${x}" y="${H - 7}" text-anchor="${h === 0 ? "start" : h === 23 ? "end" : "middle"}" font-size="10" font-weight="600" fill="${p.text2}">${lbl}</text>`;
      })
      .join("");

    let avgSvg = "";
    if (avgCum.length > 1) {
      const avgPts = avgCum.map((v, h) => ({ x: mapX(h), y: mapY(v) }));
      const avgD = buildSmoothSvgPath(avgPts, 0.2);
      const areaD = `${avgD} L${avgPts[avgPts.length - 1].x.toFixed(1)} ${pBot} L${avgPts[0].x.toFixed(1)} ${pBot} Z`;
      const avgStroke = p.dark ? "rgba(152,152,157,0.5)" : "rgba(142,142,147,0.45)";
      const avgFill = p.dark ? "rgba(152,152,157,0.12)" : "rgba(142,142,147,0.10)";
      avgSvg = `
        <path d="${areaD}" fill="${avgFill}"/>
        <path d="${avgD}" fill="none" stroke="${avgStroke}" stroke-width="1.9" stroke-linecap="round"/>
      `;
    }

    let todaySvg = "";
    if (todayCum.length >= 1) {
      const tPts = todayCum.map((v, h) => ({ x: mapX(h), y: mapY(v) }));
      const td = buildSmoothSvgPath(tPts, 0.2);
      const lastPt = tPts[tPts.length - 1];
      todaySvg = `
        <path d="${td}" fill="none" stroke="${accentHex}" stroke-width="2.8" stroke-linecap="round"/>
        <circle cx="${lastPt.x.toFixed(1)}" cy="${lastPt.y.toFixed(1)}" r="4.2" fill="${accentHex}" stroke="${p.surfaceSolid}" stroke-width="1.8"/>
      `;
    }

    return `
      <svg class="apple-svg-chart" viewBox="0 0 ${W} ${H}" aria-hidden="true">
        ${gridSvg}
        ${xTicks}
        ${avgSvg}
        ${todaySvg}
      </svg>
    `;
  }

  function renderSummaryHighlights(data, refDate) {
    const stack = $("summary-highlights-stack");
    if (!stack) return;
    const p = getThemePalette();
    const sh = data.summary_highlights || {};
    const ae = sh.active_energy_7d || {};
    const ds = sh.distance_7d || {};
    const sp = sh.steps_pacing || {};

    const cards = [
      {
        metric: "active_energy",
        scope: "W",
        title: "活动能量",
        color: METRIC_META.active_energy.colorVar,
        dateTxt: "过去7天 ›",
        stmt: ae.text || "过去 7 天活动能量消耗趋势。",
        chartHtml: drawAvg7HighlightSvg(ae, METRIC_META.active_energy.colorVar, "千卡"),
        footLeft: ae.avg != null ? `日均 ${fmtNum(ae.avg, 0)} 千卡` : "",
        footRight: ae.today_val != null ? `今天 ${fmtNum(ae.today_val, 0)} 千卡` : "",
      },
      {
        metric: "distance",
        scope: "W",
        title: "距离",
        color: METRIC_META.distance.colorVar,
        dateTxt: "过去7天 ›",
        stmt: ds.text || "过去 7 天每日步行与跑步距离。",
        chartHtml: drawAvg7HighlightSvg(ds, METRIC_META.distance.colorVar, "公里"),
        footLeft: ds.avg != null ? `日均 ${fmtNum(ds.avg, 1)} 公里` : "",
        footRight: ds.today_val != null ? `今天 ${fmtNum(ds.today_val, 2)} 公里` : "",
      },
      {
        metric: "steps",
        scope: "D",
        title: "步数",
        color: "var(--apple-orange)",
        dateTxt: `${fmtRelDate(sp.date || refDate, refDate)} ›`,
        stmt: sp.headline ? `${sp.headline} ${sp.text || ""}` : (sp.text || "今日步数积累曲线对比。"),
        chartHtml: drawStepsPacingHighlightSvg(sp, p.orange),
        footLeft: sp.today_steps ? `今天 ${fmtNum(sp.today_steps, 0)} 步` : "",
        footRight: sp.avg_full_day ? `28日全天均 ${fmtNum(sp.avg_full_day, 0)} 步` : "",
      },
    ];

    stack.innerHTML = cards
      .map(
        (c, idx) => `
      <div class="hl-insight-card" data-metric="${c.metric}" data-scope="${c.scope}" data-idx="${idx}" role="button" tabindex="0">
        <div class="hl-in-head">
          <span class="hl-in-cat" style="color:${c.color}">
            ${appleCategoryIconSvg(c.metric)}
            ${escapeHtml(c.title)}
          </span>
          <span class="hl-in-date">${escapeHtml(c.dateTxt)}</span>
        </div>
        <p class="hl-in-stmt">${escapeHtml(c.stmt)}</p>
        <div class="hl-in-div"></div>
        <div class="hl-in-chart">${c.chartHtml}</div>
        ${
          c.footLeft || c.footRight
            ? `<div class="hl-in-foot"><span>${escapeHtml(c.footLeft)}</span><span>${escapeHtml(c.footRight)}</span></div>`
            : ""
        }
      </div>
    `
      )
      .join("");

    stack.querySelectorAll(".hl-insight-card").forEach((el) => {
      el.addEventListener("click", () => {
        openMetricDetail(el.dataset.metric, { scope: el.dataset.scope, fromTab: "summary" }, el);
      });
    });
  }

  function renderAllHealthView(data) {
    const body = $("all-health-body");
    if (!body || !data || data.empty) return;
    const p = getThemePalette();
    const days14 = data.recent_14d && data.recent_14d.length ? data.recent_14d : (data.daily_series || []).slice(-14);
    const daysDesc = [...days14].reverse();
    const latest = data.latest_day || daysDesc[0] || {};
    const refDate = latest.date || data.window?.end_date || "";

    const hrPick = pickLatestValid(daysDesc, (d) => d.hr_last ?? d.hr_avg ?? d.hr_rest);
    const rhrPick = pickLatestValid(daysDesc, (d) => d.hr_rest);
    const hrvPick = pickLatestValid(daysDesc, (d) => d.hrv_avg ?? d.hrv_last);
    const slpPick = pickLatestValid(daysDesc, (d) => d.sleep_total_min);
    const stepPick = pickLatestValid(daysDesc, (d) => d.steps);
    const aePick = pickLatestValid(daysDesc, (d) => d.calories_kcal);
    const bePick = pickLatestValid(daysDesc, (d) => d.basal_metabolism_kcal);
    const distPick = pickLatestValid(daysDesc, (d) => d.distance_m);
    const spo2Pick = pickLatestValid(daysDesc, (d) => d.spo2_avg);
    const altPick = pickLatestValid(daysDesc, (d) => d.altitude_last_m ?? d.altitude_avg_m ?? d.altitude_max_m);
    const stressPick = pickLatestValid(daysDesc, (d) => d.stress_avg);

    const hrRow = hrPick.row || latest;
    const ath = data.athletic_summary || {};
    const vInfo = ath.vo2max || {};
    const tInfo = ath.training_index || {};
    const rInfo = ath.running_index || {};

    const todayCards = [
      {
        metric: "active_energy",
        scope: "D",
        title: "活动能量",
        color: METRIC_META.active_energy.colorVar,
        dateLabel: fmtRelDate(aePick.row?.date, refDate),
        subTop: "",
        valueHtml: fmtSplitValHtml(fmtNum(aePick.value, 0), "千卡"),
        svg: renderAppleBarsMiniSvg(days14.map((d) => d.calories_kcal), METRIC_META.active_energy.colorVar),
      },
      {
        metric: "basal_energy",
        scope: "W",
        title: "静息能量",
        color: METRIC_META.basal_energy.colorVar,
        dateLabel: fmtRelDate(bePick.row?.date, refDate),
        subTop: "",
        valueHtml: fmtSplitValHtml(fmtNum(bePick.value, 0), "千卡"),
        svg: renderAppleBarsMiniSvg(days14.map((d) => d.basal_metabolism_kcal), METRIC_META.basal_energy.colorVar),
      },
      {
        metric: "steps",
        scope: "D",
        title: "步数",
        color: "var(--apple-orange)",
        dateLabel: fmtRelDate(stepPick.row?.date, refDate),
        subTop: "",
        valueHtml: fmtSplitValHtml(fmtNum(stepPick.value, 0), "步"),
        svg: renderAppleBarsMiniSvg(days14.map((d) => d.steps), p.orange),
      },
      {
        metric: "distance",
        scope: "D",
        title: "距离",
        color: METRIC_META.distance.colorVar,
        dateLabel: fmtRelDate(distPick.row?.date, refDate),
        subTop: "",
        valueHtml: fmtSplitValHtml(distPick.value != null ? fmtNum(distPick.value / 1000, 2) : "-", "公里"),
        svg: renderAppleBarsMiniSvg(days14.map((d) => (d.distance_m != null ? d.distance_m / 1000 : null)), METRIC_META.distance.colorVar),
      },
      {
        metric: "heart_rate",
        scope: "D",
        title: "心率",
        color: "var(--apple-red)",
        dateLabel: fmtRelDate(hrPick.row?.date, refDate),
        subTop: "最新",
        valueHtml: fmtSplitValHtml(fmtNum(hrPick.value, 0), "次/分"),
        svg: renderHeartRateWeekMiniSvg(days14, p.red),
      },
      {
        metric: "resting_hr",
        scope: "W",
        title: "静息心率",
        color: "var(--apple-red)",
        dateLabel: fmtRelDate(rhrPick.row?.date, refDate),
        subTop: "",
        valueHtml: fmtSplitValHtml(fmtNum(rhrPick.value, 0), "次/分"),
        svg: renderAppleHollowLineMiniSvg(days14.map((d) => d.hr_rest ?? null), p.red),
      },
      {
        metric: "hrv",
        scope: "W",
        title: "心率变异性",
        color: "var(--apple-green)",
        dateLabel: fmtRelDate(hrvPick.row?.date, refDate),
        subTop: "",
        valueHtml: fmtSplitValHtml(fmtNum(hrvPick.value, 0), "毫秒"),
        svg: renderAppleHollowLineMiniSvg(days14.map((d) => d.hrv_avg ?? d.hrv_last ?? null), p.green),
      },
      {
        metric: "sleep",
        scope: "D",
        title: "睡眠",
        color: "var(--apple-indigo)",
        dateLabel: fmtRelDate(data.latest_night_sleep?.date || slpPick.row?.date, refDate),
        subTop: sleepScoreSubtitle(data, slpPick.row),
        valueHtml: fmtSplitHmHtml(data.latest_night_sleep?.total_sleep_min ?? slpPick.value),
        svg: renderAppleSleepMiniHypnoSvg(data.latest_night_stages, days14),
      },
      {
        metric: "spo2",
        scope: "W",
        title: "血氧饱和度",
        color: "var(--apple-teal)",
        dateLabel: fmtRelDate(spo2Pick.row?.date, refDate),
        subTop: "最新",
        valueHtml: fmtSplitValHtml(fmtNum(spo2Pick.value, 0), "%"),
        svg: renderAppleHollowLineMiniSvg(days14.map(d => d.spo2_avg ?? d.spo2_last), p.teal),
      },
      {
        metric: "altitude",
        scope: "D",
        title: "全天海拔",
        color: "var(--apple-blue)",
        dateLabel: fmtRelDate(altPick.row?.date, refDate),
        subTop: altPick.row?.altitude_min_m != null && altPick.row?.altitude_max_m != null ? `${fmtNum(altPick.row.altitude_min_m, 0)}–${fmtNum(altPick.row.altitude_max_m, 0)}m` : "最新",
        valueHtml: fmtSplitValHtml(fmtNum(altPick.value, 0), "米"),
        svg: renderAppleHollowLineMiniSvg(days14.map((d) => d.altitude_avg_m ?? d.altitude_last_m ?? (d.altitude_min_m != null && d.altitude_max_m != null ? (Number(d.altitude_min_m) + Number(d.altitude_max_m)) / 2 : null)), p.blue),
      },
      {
        metric: "stress",
        scope: "D",
        title: "压力与心理状态",
        color: "var(--apple-purple)",
        dateLabel: fmtRelDate(stressPick.row?.date, refDate),
        subTop: "",
        valueHtml: fmtSplitValHtml(fmtNum(stressPick.value, 0), "分"),
        svg: renderAppleHollowLineMiniSvg(days14.map((d) => d.stress_avg ?? null), p.purple),
      },
    ];

    const athCards = [
      {
        metric: "activity",
        scope: "D",
        title: "健身记录 · 活动",
        color: "var(--ring-move)",
        dateLabel: fmtRelDate(refDate, refDate),
        subTop: "今日活动环",
        valueHtml: fmtSplitValHtml(fmtNum(latest.calories_kcal, 0), "千卡"),
        svg: renderAppleBarsMiniSvg(days14.map((d) => d.calories_kcal), p.move),
      },
      {
        metric: "vo2max",
        scope: "6M",
        title: "最大摄氧量",
        color: "var(--apple-red)",
        dateLabel: fmtRelDate(vInfo.date, refDate),
        subTop: vInfo.level ? `有氧适能 · ${vInfo.level}` : "",
        valueHtml: fmtSplitValHtml(vInfo.latest != null ? fmtNum(vInfo.latest, 1) : "-", "mL/kg·min"),
        svg: renderAppleHollowLineMiniSvg(vInfo.series || [], p.red),
      },
      {
        metric: "training_index",
        scope: "M",
        title: "训练指数",
        color: "var(--apple-blue)",
        dateLabel: fmtRelDate(tInfo.date, refDate),
        subTop: tInfo.status || "",
        valueHtml: fmtSplitValHtml(tInfo.tsb != null ? `${tInfo.tsb >= 0 ? "+" : ""}${fmtNum(tInfo.tsb, 1)}` : "-", "分"),
        svg: renderAppleHollowLineMiniSvg(tInfo.series || [], p.blue),
      },
      {
        metric: "running_index",
        scope: "6M",
        title: "跑步指数",
        color: "var(--apple-green)",
        dateLabel: fmtRelDate(rInfo.date, refDate),
        subTop: rInfo.tier || "",
        valueHtml: fmtSplitValHtml(rInfo.latest != null ? fmtNum(rInfo.latest, 1) : "-", "分"),
        svg: renderAppleHollowLineMiniSvg(rInfo.series || [], p.green),
      },
    ];

    const renderGroup = (title, list) => `
      <div class="ah-section-title">${escapeHtml(title)}</div>
      <div class="ah-list">
        ${list
          .map(
            (c) => `
          <div class="ah-card" style="--metric-label:${c.color}" data-metric="${c.metric}" data-scope="${c.scope}" role="button" tabindex="0">
            <div class="ah-card-head">
              <span class="metric-title">
                <span class="metric-icon-inline">${appleCategoryIconSvg(c.metric)}</span>
                ${escapeHtml(c.title)}
                ${c.metric === "training_index" ? infoIconBtnHtml("training_index", "查看训练指数说明") : ""}
              </span>
              <span class="metric-date-chev">${escapeHtml(c.dateLabel)} ›</span>
            </div>
            <div class="ah-card-body">
              <div class="metric-left">
                ${c.subTop ? `<div class="ah-sub-lbl">${escapeHtml(c.subTop)}</div>` : ""}
                <div class="ah-val-row">${c.valueHtml}</div>
              </div>
              <div class="ah-spark">${c.svg}</div>
            </div>
          </div>
        `
          )
          .join("")}
      </div>
    `;

    const bodyCard = bodyCompositionCard(data);
    body.innerHTML = `${renderGroup("今天", todayCards)}${bodyCard ? renderGroup("身体测量", [bodyCard]) : ""}${renderGroup("体能与跑力", athCards)}`;
    body.querySelectorAll(".ah-card").forEach((el) => {
      el.addEventListener("click", (e) => {
        if (e.target.closest("[data-info-modal]")) return;
        openMetricDetail(el.dataset.metric, { scope: el.dataset.scope, fromTab: "all-health" }, el);
      });
    });
    allHealthRenderedRef = data;
  }

  function renderInlineDisclosureHtml(label, metaText, innerHtml) {
    return `
      <div class="apple-disclosure-wrap">
        <button class="apple-disclosure-btn" type="button" aria-expanded="false">
          <span>${escapeHtml(label)}</span>
          <span class="apple-disclosure-meta">${metaText ? `${escapeHtml(metaText)} ` : ""}<span class="chev-rot">▾</span></span>
        </button>
        <div class="accordion-drawer">
          <div class="accordion-inner">
            <div class="apple-disclosure-body">${innerHtml}</div>
          </div>
        </div>
      </div>
    `;
  }

  function renderSectionDisclosureHtml(label, metaText, innerHtml) {
    return `
      <div class="apple-section-disclosure">
        <button class="all-data-btn" type="button" aria-expanded="false">
          <span>${escapeHtml(label)}</span>
          <span class="card-note">${metaText ? `${escapeHtml(metaText)} ` : ""}<span class="chev-rot">▾</span></span>
        </button>
        <div class="accordion-drawer">
          <div class="accordion-inner">${innerHtml}</div>
        </div>
      </div>
    `;
  }

  function bindAppleDisclosures(rootEl) {
    if (!rootEl) return;
    rootEl.querySelectorAll(".apple-disclosure-btn, .apple-section-disclosure > .all-data-btn").forEach((btn) => {
      btn.addEventListener("click", () => {
        const nextOpen = !btn.classList.contains("open");
        btn.classList.toggle("open", nextOpen);
        btn.setAttribute("aria-expanded", nextOpen ? "true" : "false");
        const drawer = btn.nextElementSibling;
        if (drawer && drawer.classList.contains("accordion-drawer")) {
          drawer.classList.toggle("open", nextOpen);
        }
      });
    });
  }

  function renderReadinessSummaryCard(data) {
    const card = $("summary-readiness-card");
    const browseVal = $("browse-readiness-val");
    const rd = data?.readiness;
    if (browseVal) {
      browseVal.textContent = rd?.score != null ? `${rd.score} 分` : "";
    }
    if (!card) return;

    const refDate = data?.latest_day?.date || rd?.date || "";
    if (!rd || rd.score == null) {
      card.innerHTML = `
        <div class="ah-card-head">
          <span class="metric-title" style="color:var(--apple-green)">
            <span class="metric-icon-inline">${appleCategoryIconSvg("readiness")}</span>
            准备度
          </span>
          <span class="metric-date-chev">›</span>
        </div>
        <div class="ah-card-body">
          <div class="metric-left">
            <div class="ah-val-row">${fmtSplitValHtml("-", "分")}</div>
          </div>
          <div class="ah-spark">${renderAppleHollowLineMiniSvg([], getThemePalette().green)}</div>
        </div>
      `;
      card.onclick = () => openProInsightsView("load", "summary", card);
      return;
    }

    const p = getThemePalette();
    const col = rd.color || p.green;
    const trendVals = (rd.trend_14d || []).map((t) => t.score);
    card.innerHTML = `
      <div class="ah-card-head">
        <span class="metric-title" style="color:var(--apple-green)">
          <span class="metric-icon-inline">${appleCategoryIconSvg("readiness")}</span>
          准备度
        </span>
        <span class="metric-date-chev">${escapeHtml(fmtRelDate(rd.date, refDate))} ›</span>
      </div>
      <div class="ah-card-body">
        <div class="metric-left">
          <div class="ah-val-row">${fmtSplitValHtml(fmtNum(rd.score, 0), "分")}</div>
        </div>
        <div class="ah-spark">${renderAppleHollowLineMiniSvg(trendVals, col)}</div>
      </div>
    `;
    card.onclick = () => openProInsightsView("load", "summary", card);
  }

  function renderProInsightsView(data) {
    const body = $("pro-insights-body");
    if (!body || !data || data.empty) return;
    const p = getThemePalette();
    const tabs = [
      { id: "load", label: "训练与恢复" },
      { id: "sleep", label: "睡眠与关联" },
      { id: "aerobic", label: "有氧效率" },
    ];

    if (body.dataset.mountedPro !== "1" || !$("pro-tab-content")) {
      body.innerHTML = `
        <div id="pro-seg-bar" class="scope-seg pro-seg" role="group" aria-label="专业分析维度">
          ${tabs.map((t) => `<button class="scope-btn ${proInsightsTab === t.id ? "active" : ""}" data-ptab="${t.id}" aria-pressed="${proInsightsTab === t.id}" type="button">${t.label}</button>`).join("")}
        </div>
        <div id="pro-tab-content" class="detail-body"></div>
      `;
      body.dataset.mountedPro = "1";
      body.querySelectorAll("#pro-seg-bar .scope-btn").forEach((b) => {
        b.addEventListener("click", () => {
          if (proInsightsTab === b.dataset.ptab) return;
          proInsightsTab = b.dataset.ptab;
          selectGlassSegment($("pro-seg-bar"), b);
          if (proInsightsCache) {
            renderProTabContent($("pro-tab-content"), proInsightsCache, p, true);
          }
        });
      });
    } else {
      selectGlassSegment($("pro-seg-bar"), body.querySelector(`[data-ptab="${proInsightsTab}"]`));
    }

    renderProTabContent($("pro-tab-content"), data, p, false);
    proInsightsRenderedRef = data;
  }

  function renderProTabContent(container, data, p, animate) {
    if (!container) return;
    proInsightsRenderedTab = proInsightsTab;
    container.dataset.insightsTab = proInsightsTab;
    if (proInsightsTab === "sleep") {
      renderProSleepTab(container, data, p);
    } else if (proInsightsTab === "aerobic") {
      renderProAerobicTab(container, data, p);
    } else {
      renderProLoadTab(container, data, p);
    }
    if (proInsightsOpen) {
      (data?.aerobic_lab?.ef_series || []).slice(-4).reverse().forEach((r) => queueWorkoutPreload(r.workout_id));
    }
    if (animate) triggerChartMotion(container, "chart-crossfade");
  }

  function getReadinessTier(score) {
    const v = Number(score);
    if (!Number.isFinite(v)) return { status: "", color: "#32ADE6" };
    if (v >= 82) return { status: "状态巅峰", color: "#30D158" };
    if (v >= 68) return { status: "恢复良好", color: "#32ADE6" };
    if (v >= 52) return { status: "适度调整", color: "#FF9F0A" };
    return { status: "建议休养", color: "#FF3B30" };
  }

  function buildReadinessTrendLayout(pts) {
    const W = 320;
    const H = 132;
    const pL = 6;
    const pR = 282;
    const pT = 12;
    const pB = 108;
    const mapX = (i) => pL + (i / Math.max(pts.length - 1, 1)) * (pR - pL);
    const mapY = (v) => pB - ((Math.max(20, Math.min(100, Number(v))) - 20) / 80) * (pB - pT);
    const coords = pts.map((pt, idx) => ({ idx, x: mapX(idx), y: mapY(pt.score), pt }));
    return { W, H, pL, pR, pT, pB, mapX, mapY, coords };
  }

  function drawReadinessTrendSvg(pts, accentHex, p) {
    if (!pts || pts.length < 2) return '<div class="card-note">最近 14 天样本积累中</div>';
    const { W, H, pL, pR, pT, pB, mapX, mapY, coords } = buildReadinessTrendLayout(pts);
    const dPath = buildSmoothSvgPath(coords, 0.22);
    const areaD = `${dPath} L${coords[coords.length - 1].x.toFixed(1)} ${pB} L${coords[0].x.toFixed(1)} ${pB} Z`;
    const grid = [40, 60, 80, 100]
      .map((t) => {
        const y = mapY(t).toFixed(1);
        return `<line x1="${pL}" y1="${y}" x2="${pR}" y2="${y}" stroke="${p.grid}" stroke-width="1"/><text x="${W - 4}" y="${(Number(y) + 3.5).toFixed(1)}" text-anchor="end" font-size="10" font-weight="600" fill="${p.text2}">${t}</text>`;
      })
      .join("");
    const ticks = [0, Math.floor((pts.length - 1) / 2), pts.length - 1]
      .filter((v, idx, arr) => arr.indexOf(v) === idx)
      .map((i) => `<text x="${mapX(i).toFixed(1)}" y="${H - 5}" text-anchor="${i === 0 ? "start" : i === pts.length - 1 ? "end" : "middle"}" font-size="10" font-weight="600" fill="${p.text2}">${escapeHtml(pts[i].date.slice(5))}</text>`)
      .join("");
    const dots = coords.map((c, idx) => `<circle data-rd-idx="${idx}" cx="${c.x.toFixed(1)}" cy="${c.y.toFixed(1)}" r="${idx === coords.length - 1 ? "4" : "2.4"}" fill="${idx === coords.length - 1 ? accentHex : p.surfaceSolid}" stroke="${accentHex}" stroke-width="1.8"/>`).join("");
    return `
      <svg class="apple-svg-chart" viewBox="0 0 ${W} ${H}" role="img" aria-label="近 14 天准备度趋势">
        ${grid}${ticks}
        <path d="${areaD}" fill="${accentHex}" fill-opacity="0.14"/>
        <path d="${dPath}" fill="none" stroke="${accentHex}" stroke-width="2.4" stroke-linecap="round"/>
        ${dots}
        <g class="scrub-cursor-line" opacity="0">
          <line x1="0" y1="${pT}" x2="0" y2="${pB}" stroke="${p.text2}" stroke-width="1.5"/>
        </g>
        <circle class="readiness-scrub-dot" cx="0" cy="0" r="4.8" fill="${accentHex}" stroke="${p.surfaceSolid}" stroke-width="2" opacity="0"/>
      </svg>
    `;
  }

  function bindReadinessTrendScrub(wrapEl, pts, rd, p) {
    if (!wrapEl || !pts || pts.length < 2) return;
    const svgEl = wrapEl.querySelector("svg");
    if (!svgEl) return;
    const lineEl = svgEl.querySelector(".scrub-cursor-line");
    const dotEl = svgEl.querySelector(".readiness-scrub-dot");
    const pointDots = svgEl.querySelectorAll("[data-rd-idx]");
    svgEl.addEventListener("contextmenu", (e) => e.preventDefault());

    const { W, coords } = buildReadinessTrendLayout(pts);
    const defDate = rd.date || "-";
    const defScore = rd.score != null ? String(rd.score) : "-";
    const defStatus = rd.status || "";
    const defColor = rd.color || p.green;
    let lastIdx = -1;
    let cursorVisible = false;

    const applyReadout = (dateStr, scoreStr, statusStr, colorStr) => {
      const dateEl = $("pro-readiness-date");
      const scoreEl = $("pro-readiness-score");
      const statusEl = $("pro-readiness-status");
      const dotBadge = $("pro-readiness-dot");
      if (dateEl) dateEl.textContent = dateStr;
      if (scoreEl) scoreEl.textContent = scoreStr;
      if (statusEl) {
        statusEl.textContent = statusStr;
        statusEl.style.color = colorStr;
      }
      if (dotBadge) dotBadge.style.background = colorStr;
    };

    const reset = () => {
      lastIdx = -1;
      cursorVisible = false;
      if (lineEl) lineEl.setAttribute("opacity", "0");
      if (dotEl) dotEl.setAttribute("opacity", "0");
      pointDots.forEach((el) => el.setAttribute("opacity", "1"));
      applyReadout(defDate, defScore, defStatus, defColor);
    };

    const pickAtClientX = (clientX, pointerType) => {
      if (!coords.length) return;
      const rect = svgEl.getBoundingClientRect();
      const svgX = ((clientX - rect.left) / Math.max(rect.width, 1)) * W;
      let best = coords[0];
      let bestDist = Infinity;
      for (let i = 0; i < coords.length; i += 1) {
        const d = Math.abs(coords[i].x - svgX);
        if (d < bestDist) {
          bestDist = d;
          best = coords[i];
        }
      }
      if (!best) return;
      if (lineEl) {
        if (!cursorVisible) {
          lineEl.classList.add("no-glide");
          lineEl.style.transform = `translateX(${best.x.toFixed(1)}px)`;
          void lineEl.getBoundingClientRect();
          lineEl.classList.remove("no-glide");
          cursorVisible = true;
        } else {
          lineEl.style.transform = `translateX(${best.x.toFixed(1)}px)`;
        }
        lineEl.setAttribute("opacity", "1");
      }
      const tier = getReadinessTier(best.pt.score);
      if (dotEl) {
        dotEl.setAttribute("cx", best.x.toFixed(1));
        dotEl.setAttribute("cy", best.y.toFixed(1));
        dotEl.setAttribute("fill", tier.color);
        dotEl.setAttribute("opacity", "1");
      }
      pointDots.forEach((el) => {
        el.setAttribute("opacity", Number(el.dataset.rdIdx) === best.idx ? "1" : "0.35");
      });
      if (lastIdx !== best.idx) {
        if (pointerType !== "mouse") triggerHapticTick(lastIdx === -1 ? 10 : 8);
        lastIdx = best.idx;
      }
      applyReadout(best.pt.date || "-", String(best.pt.score), tier.status, tier.color);
    };

    bindChartScrubGesture(svgEl, pickAtClientX, reset);
  }

  function renderProLoadTab(container, data, p) {
    const rd = data.readiness || {};
    const wc = data.weekly_coach;
    const pol = (data.polarization && data.polarization[polarWindow]) || data.polarization?.["30d"] || {};
    const hm = data.heatmap || {};
    const cellsAll = hm.cells || [];
    const spanWeeks = heatmapSpan === "52w" ? 52 : 26;
    const minWeekIdx = Math.max(0, (hm.weeks || 52) - spanWeeks);
    const visibleCells = cellsAll.filter((c) => c.week_idx >= minWeekIdx);
    const defaultSel = selectedHeatmapDate && visibleCells.find((c) => c.date === selectedHeatmapDate)
      ? visibleCells.find((c) => c.date === selectedHeatmapDate)
      : [...visibleCells].reverse().find((c) => c.workouts > 0) || visibleCells[visibleCells.length - 1];
    selectedHeatmapDate = defaultSel ? defaultSel.date : null;

    const lvlColors = p.dark
      ? ["#2C2C2E", "#194D2B", "#267340", "#30A14E", "#30D158"]
      : ["#E5E5EA", "#B7E9C4", "#6FD489", "#30B856", "#1C7D36"];

    const colW = 11.4;
    const boxS = 9.2;
    const hmLeft = 18;
    const svgW = hmLeft + spanWeeks * colW + 4;
    const svgH = 7 * colW + 18;
    const dayLbls = [{ dow: 0, lbl: "一" }, { dow: 2, lbl: "三" }, { dow: 4, lbl: "五" }]
      .map((d) => `<text x="0" y="${(d.dow * colW + 10).toFixed(1)}" font-size="9" font-weight="600" fill="${p.text2}">${d.lbl}</text>`)
      .join("");
    let prevM = "";
    const monthLbls = [];
    visibleCells.forEach((c) => {
      if (c.dow === 0) {
        const m = c.date.slice(5, 7);
        if (m !== prevM) {
          prevM = m;
          const x = hmLeft + (c.week_idx - minWeekIdx) * colW;
          monthLbls.push(`<text x="${x.toFixed(1)}" y="${svgH - 3}" font-size="9" font-weight="600" fill="${p.text2}">${Number(m)}月</text>`);
        }
      }
    });
    const rects = visibleCells
      .map((c) => {
        const x = hmLeft + (c.week_idx - minWeekIdx) * colW;
        const y = 2 + c.dow * colW;
        const sel = c.date === selectedHeatmapDate ? "selected" : "";
        return `<rect class="heatmap-cell ${sel}" data-hdate="${c.date}" x="${x.toFixed(1)}" y="${y.toFixed(1)}" width="${boxS}" height="${boxS}" rx="2.3" fill="${lvlColors[c.level] || lvlColors[0]}"/>`;
      })
      .join("");

    const formatHmReadout = (c) => {
      if (!c) return "点击任意日期方块查看当日负荷";
      const parts = [
        `<strong>${escapeHtml(c.date)}</strong>`,
        c.workouts > 0 ? `${c.workouts} 次训练 · ${c.distance_km} km · 负荷 ${c.load}` : `休息日 · 负荷 ${c.load}`,
        c.sleep_min != null ? `睡 ${fmtMinHm(c.sleep_min)}` : "",
        c.hrv != null ? `HRV ${c.hrv}ms` : "",
      ].filter(Boolean);
      const sessions=(hm.sessions||[]).filter(w=>!loadSport || w.sport===loadSport);
      const day=Date.parse(c.date), mean=n=>sessions.filter(w=>Date.parse(w.date)<=day && Date.parse(w.date)>day-n*86400000).reduce((sum,w)=>sum+w.load,0)/n;
      const list=sessions.filter(w=>w.date===c.date);
      const days=Array.from({length:28},(_,i)=>day-(27-i)*86400000);
      const trend=n=>days.map(end=>sessions.filter(w=>Date.parse(w.date)<=end && Date.parse(w.date)>end-n*86400000).reduce((sum,w)=>sum+w.load,0)/n);
      const weekly=trend(7),monthly=trend(28),max=Math.max(1,...weekly,...monthly);
      const line=values=>values.map((v,i)=>(i?"L":"M")+(8+i*10)+" "+(62-55*v/max).toFixed(1)).join(" ");
      const chart=`<svg role="img" aria-label="近四周训练负荷日均趋势" viewBox="0 0 286 70" width="100%"><path d="${line(monthly)}" fill="none" stroke="var(--text-secondary,#888)" stroke-width="2" stroke-dasharray="4 3"/><path d="${line(weekly)}" fill="none" stroke="var(--apple-blue)" stroke-width="2.5"/></svg><small>实线 7 日均值 · 虚线 28 日均值</small>`;
      return parts.join(" · ")+chart+`<div class="kv-row"><span>训练负荷 · 日均</span><strong>7天 ${mean(7).toFixed(1)} / 28天 ${mean(28).toFixed(1)}</strong></div><small>按单次训练负荷汇总；设备值缺失时按时长和心率估算</small>`+list.map(w=>`<button type="button" class="grouped-row" data-load-session="${w.id}"><span>${escapeHtml(w.sport)}</span><strong>${w.load.toFixed(1)} ›</strong></button>`).join("");

    };

    const factors = rd.factors || [];
    const risk = rd.risk_alert;
    const readinessDetailHtml = `
      ${
        factors.length
          ? `<div class="kv-list">
              ${factors
                .map(
                  (f) => `
                <div class="kv-row">
                  <span class="kv-k">${escapeHtml(f.label)}</span>
                  <span class="kv-v">${escapeHtml(f.display)}${f.delta ? ` <span class="kv-meta-muted">· ${escapeHtml(f.delta)}</span>` : ""} <strong style="margin-left:6px;">${escapeHtml(f.score)}</strong></span>
                </div>
              `
                )
                .join("")}
            </div>`
          : ""
      }
      ${
        risk
          ? `<div class="pro-risk-inline ${escapeHtml(risk.level || "ok")}">
              <span class="risk-dot"></span>
              <span><strong>${escapeHtml(risk.title)}</strong>：${escapeHtml(risk.text)}</span>
            </div>`
          : ""
      }
      ${rd.advice ? `<p class="pro-note-text">${escapeHtml(rd.advice)}</p>` : ""}
    `;

    const zones = pol.zones || [];
    const maxZoneMin = Math.max(...zones.map((z) => Number(z.duration_min || 0)), 1);
    const polarDetailHtml = `
      ${
        zones.length
          ? `<div class="hr-zones-list" style="margin-top:4px;padding-top:4px;border-top:none;">
              ${zones
                .map(
                  (z) => `
                <div class="hr-zone-row">
                  <div class="hr-zone-meta">
                    <div class="hr-zone-name" style="color:${z.color}">Z${z.zone} · ${escapeHtml(z.name)}</div>
                    <div class="hr-zone-bpm">${fmtNum(z.pct, 1)}%</div>
                  </div>
                  <div class="hr-zone-track">
                    <div class="hr-zone-fill" style="width:${z.duration_min > 0 ? Math.max(4, Math.round((z.duration_min / maxZoneMin) * 100)) : 0}%;background:${z.color}"></div>
                  </div>
                  <div class="hr-zone-dur">${fmtNum(z.duration_min, 0)}m</div>
                </div>
              `
                )
                .join("")}
            </div>`
          : ""
      }
      ${pol.diagnosis ? `<p class="pro-note-text">${escapeHtml(pol.diagnosis)}</p>` : ""}
    `;

    let weeklySectionHtml = "";
    if (wc) {
      const deltaTxt = wc.load_delta_pct != null ? `${wc.load_delta_pct >= 0 ? "+" : ""}${wc.load_delta_pct}%` : "-";
      const tips = wc.tips || [];
      const weeklyBodyHtml = `
        <div class="card">
          <div class="kv-list">
            <div class="kv-row"><span class="kv-k">统计周期</span><span class="kv-v">${escapeHtml(wc.range || "-")}</span></div>
            <div class="kv-row"><span class="kv-k">训练次数</span><span class="kv-v">${fmtNum(wc.workouts_count, 0)} 次</span></div>
            <div class="kv-row"><span class="kv-k">累计距离</span><span class="kv-v">${fmtNum(wc.distance_km, 1)} km</span></div>
            <div class="kv-row"><span class="kv-k">周负荷变化</span><span class="kv-v">${escapeHtml(deltaTxt)}</span></div>
            <div class="kv-row"><span class="kv-k">日均睡眠</span><span class="kv-v">${wc.avg_sleep_min != null ? fmtMinHm(wc.avg_sleep_min) : "-"}</span></div>
            <div class="kv-row"><span class="kv-k">均 HRV / 静息心率</span><span class="kv-v">${wc.avg_hrv != null ? fmtNum(wc.avg_hrv, 0) : "-"} ms / ${wc.avg_rhr != null ? fmtNum(wc.avg_rhr, 0) : "-"} bpm</span></div>
          </div>
          ${
            tips.length
              ? `<ul class="coach-tips" style="margin-top:12px;padding-top:10px;border-top:1px solid var(--hairline);">
                  ${tips.map((t) => `<li class="coach-tip-item"><span class="coach-tip-dot"></span><span>${escapeHtml(t)}</span></li>`).join("")}
                </ul>`
              : ""
          }
        </div>
      `;
      weeklySectionHtml = renderSectionDisclosureHtml(
        "近 7 天复盘与建议",
        `${fmtNum(wc.workouts_count, 0)} 次 · ${fmtNum(wc.distance_km, 1)} km`,
        weeklyBodyHtml
      );
    }

    renderWithGlassSegments(container, `
      <div class="card readiness-detail-card">
        <div class="card-header" style="margin-bottom:4px;">
          <h3 class="card-title"><span id="pro-readiness-dot" class="dot-badge" style="background:${rd.color || p.green}"></span>准备度</h3>
          <span id="pro-readiness-date" class="card-note">${escapeHtml(rd.date || "-")}</span>
        </div>
        <div class="pro-hero-row">
          <span id="pro-readiness-score" class="pro-hero-num">${rd.score != null ? escapeHtml(rd.score) : "-"}</span>
          <span class="pro-hero-unit">分</span>
          <span id="pro-readiness-status" class="pro-hero-status" style="color:${rd.color || p.green}">${escapeHtml(rd.status || "")}</span>
        </div>
        <div id="pro-readiness-chart-wrap" class="svg-chart-wrap">
          ${drawReadinessTrendSvg(rd.trend_14d || [], "var(--apple-green)", p)}
        </div>
        ${renderInlineDisclosureHtml("生理构成与建议", factors.length ? `${factors.length} 项指标` : "", readinessDetailHtml)}
      </div>

      <div class="card intensity-detail-card">
        <div class="card-header" style="margin-bottom:6px;">
          <h3 class="card-title"><span class="dot-badge" style="background:var(--apple-orange)"></span>80/20 强度分布</h3>
          <div class="mini-pill-seg" role="group" aria-label="强度分布周期">
            <button class="mini-pill-btn ${polarWindow === "30d" ? "active" : ""}" data-pol="30d" aria-pressed="${polarWindow === "30d"}" type="button">30天</button>
            <button class="mini-pill-btn ${polarWindow === "90d" ? "active" : ""}" data-pol="90d" aria-pressed="${polarWindow === "90d"}" type="button">90天</button>
          </div>
        </div>
        <div class="apple-stat-strip">
          <div>
            <div class="apple-stat-lbl">低强度 · Z1–2</div>
            <div class="apple-stat-val">${fmtNum(pol.low_pct, 1)}%</div>
          </div>
          <div>
            <div class="apple-stat-lbl">灰区 · Z3</div>
            <div class="apple-stat-val">${fmtNum(pol.mid_pct, 1)}%</div>
          </div>
          <div>
            <div class="apple-stat-lbl">高强度 · Z4–5</div>
            <div class="apple-stat-val">${fmtNum(pol.high_pct, 1)}%</div>
          </div>
        </div>
        <div class="polar-bar">
          <div class="polar-seg-piece" style="width:${Math.max(2, pol.low_pct || 0)}%;background:#30D158"></div>
          <div class="polar-seg-piece" style="width:${Math.max(2, pol.mid_pct || 0)}%;background:#FFD60A"></div>
          <div class="polar-seg-piece" style="width:${Math.max(2, pol.high_pct || 0)}%;background:#FF375F"></div>
        </div>
        ${renderInlineDisclosureHtml("心率区间明细与分析", `${fmtNum(pol.workouts_count || 0)} 次 · ${fmtNum(pol.total_min || 0)}m`, polarDetailHtml)}
      </div>

      <div class="card heatmap-card">
        <div class="card-header" style="margin-bottom:6px;">
          <h3 class="card-title"><span class="dot-badge" style="background:var(--apple-green)"></span>训练日历</h3>
          <div class="mini-pill-seg" role="group" aria-label="训练日历周期">
            <button class="mini-pill-btn ${heatmapSpan === "26w" ? "active" : ""}" data-hspan="26w" aria-pressed="${heatmapSpan === "26w"}" type="button">半年</button>
            <button class="mini-pill-btn ${heatmapSpan === "52w" ? "active" : ""}" data-hspan="52w" aria-pressed="${heatmapSpan === "52w"}" type="button">全年</button>
          </div>
        </div>
        <div class="apple-stat-strip">
          <div>
            <div class="apple-stat-lbl">运动日</div>
            <div class="apple-stat-val">${fmtNum(hm.active_days || 0)}<span class="unit-sm">天</span></div>
          </div>
          <div>
            <div class="apple-stat-lbl">总距离</div>
            <div class="apple-stat-val">${fmtNum(hm.total_km || 0, 1)}<span class="unit-sm">km</span></div>
          </div>
          <div>
            <div class="apple-stat-lbl">最长连续</div>
            <div class="apple-stat-val">${fmtNum(hm.longest_streak || 0)}<span class="unit-sm">天</span></div>
          </div>
        </div>
        <div class="heatmap-scroll">
          <svg viewBox="0 0 ${svgW.toFixed(1)} ${svgH.toFixed(1)}" ${spanWeeks === 52 ? `width="${Math.round(svgW)}" height="${Math.round(svgH)}"` : 'class="apple-svg-chart"'}>
            ${dayLbls}${monthLbls.join("")}${rects}
          </svg>
        </div>
        <div class="load-filter-row">
          <span class="load-filter-lbl">训练负荷分类</span>
          <button id="load-filter-btn" class="glass-select-trigger" type="button" aria-haspopup="dialog">
            <span id="load-filter-val">${escapeHtml(loadSport || "所有运动")}</span>
            <svg class="glass-select-chev" viewBox="0 0 16 16" width="13" height="13" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><polyline points="5 6 8 3 11 6"/><polyline points="5 10 8 13 11 10"/></svg>
          </button>
        </div>
        <div id="heatmap-readout" class="heatmap-readout">${formatHmReadout(defaultSel)}</div>
      </div>

      ${weeklySectionHtml}
    `, ".mini-pill-seg");

    bindAppleDisclosures(container);
    bindReadinessTrendScrub($("pro-readiness-chart-wrap"), rd.trend_14d || [], rd, p);
    container.querySelectorAll("[data-pol]").forEach((b) => {
      b.onclick = () => {
        if (polarWindow === b.dataset.pol) return;
        polarWindow = b.dataset.pol;
        renderProLoadTab(container, data, getThemePalette());
      };
    });
    container.querySelectorAll("[data-hspan]").forEach((b) => {
      b.onclick = () => {
        if (heatmapSpan === b.dataset.hspan) return;
        heatmapSpan = b.dataset.hspan;
        renderProLoadTab(container, data, getThemePalette());
      };
    });
    $("heatmap-readout").onclick=e=>{const row=e.target.closest("[data-load-session]");if(row)switchTab("workouts",{openDetailId:Number(row.dataset.loadSession),originEl:row});};
    const sportStats = new Map();
    let totalLoadAll = 0;
    (hm.sessions || []).forEach((w) => {
      totalLoadAll += Number(w.load || 0);
      const cur = sportStats.get(w.sport) || { count: 0, load: 0 };
      cur.count += 1;
      cur.load += Number(w.load || 0);
      sportStats.set(w.sport, cur);
    });
    const loadFilterOptions = [
      { value: "", label: "所有运动", meta: `${(hm.sessions || []).length} 次训练 · 累计负荷 ${fmtNum(totalLoadAll, 0)}` },
      ...[...sportStats.entries()]
        .sort((a, b) => b[1].load - a[1].load || b[1].count - a[1].count)
        .map(([name, st]) => ({ value: name, label: name, meta: `${st.count} 次 · 累计负荷 ${fmtNum(st.load, 0)}` })),
    ];
    $("load-filter-btn")?.addEventListener("click", () => {
      triggerHapticTick(4);
      openGlassSelectSheet({
        title: "选择运动负荷分类",
        subtitle: "切换热力图与近 4 周负荷趋势口径",
        options: loadFilterOptions,
        value: loadSport || "",
        onSelect: (nextSport) => {
          loadSport = nextSport;
          if ($("load-filter-val")) $("load-filter-val").textContent = loadSport || "所有运动";
          const ro = $("heatmap-readout");
          if (ro) ro.innerHTML = formatHmReadout(visibleCells.find((c) => c.date === selectedHeatmapDate));
        },
      });
    });
    container.querySelectorAll(".heatmap-cell").forEach((rect) => {
      rect.addEventListener("click", () => {
        const ds = rect.dataset.hdate;
        selectedHeatmapDate = ds;
        container.querySelectorAll(".heatmap-cell").forEach((r) => r.classList.toggle("selected", r.dataset.hdate === ds));
        const obj = visibleCells.find((c) => c.date === ds);
        const ro = $("heatmap-readout");
        if (ro) ro.innerHTML = formatHmReadout(obj);
      });
    });
  }

  function renderProSleepTab(container, data, p) {
    const sr = data.sleep_rhythm || {};
    const bal = sr.nightly_balance_14d || [];
    const corrs = data.correlations || [];

    const W = 320;
    const H = 156;
    const pL = 6;
    const pR = 280;
    const pT = 14;
    const pB = 128;
    const midY = (pT + pB) / 2;
    const maxDelta = Math.max(90, ...bal.map((b) => Math.abs(b.delta_min || 0)));
    const maxDebt = Math.max(120, ...bal.map((b) => b.cum_debt_min || 0));
    const stepW = (pR - pL) / Math.max(bal.length, 1);
    const barW = Math.max(6, Math.min(14, stepW * 0.56));
    const halfH = (pB - pT) * 0.42;

    const barsSvg = bal
      .map((b, i) => {
        const cx = pL + (i + 0.5) * stepW;
        const tick = i % 3 === 0 || i === bal.length - 1
          ? `<text x="${cx.toFixed(1)}" y="${H - 6}" text-anchor="middle" font-size="9.5" font-weight="600" fill="${p.text2}">${escapeHtml(b.date.slice(5))}</text>`
          : "";
        if (b.delta_min == null) return tick;
        const h = Math.max(3, (Math.abs(b.delta_min) / maxDelta) * halfH);
        const isPos = b.delta_min >= 0;
        const y = isPos ? midY - h : midY;
        const col = isPos ? p.indigo : p.orange;
        return `<rect x="${(cx - barW / 2).toFixed(1)}" y="${y.toFixed(1)}" width="${barW.toFixed(1)}" height="${h.toFixed(1)}" rx="3" fill="${col}" opacity="0.82"/>${tick}`;
      })
      .join("");

    const debtPts = bal.map((b, i) => ({
      x: pL + (i + 0.5) * stepW,
      y: pB - (b.cum_debt_min / maxDebt) * (pB - pT - 6),
    }));
    const debtLineSvg = debtPts.length > 1
      ? `<path d="${buildSmoothSvgPath(debtPts, 0.22)}" fill="none" stroke="${p.purple}" stroke-width="2.2" stroke-linecap="round"/>`
      : "";

    const sleepDetailHtml = `
      <div class="kv-list">
        <div class="kv-row"><span class="kv-k">工作日均入睡</span><span class="kv-v">${escapeHtml(sr.weekday_bed_hm || "-")}</span></div>
        <div class="kv-row"><span class="kv-k">周末均入睡</span><span class="kv-v">${escapeHtml(sr.weekend_bed_hm || "-")}</span></div>
        <div class="kv-row"><span class="kv-k">社会时差</span><span class="kv-v">${sr.social_jetlag_h != null ? `${sr.social_jetlag_h} 小时` : "-"}</span></div>
      </div>
      ${sr.verdict ? `<p class="pro-note-text">${escapeHtml(sr.verdict)}</p>` : ""}
    `;

    const corrsInnerHtml = corrs.length
      ? `<div class="highlights-stack">${corrs
          .map(
            (c) => `
          <div class="highlight-card">
            <div class="highlight-top">
              <span class="highlight-badge" style="color:${escapeHtml(c.accent || p.indigo)}">
                <span class="dot-badge" style="background:${escapeHtml(c.accent || p.indigo)}"></span>
                ${escapeHtml(c.title)}
              </span>
              <span class="card-note">${escapeHtml(c.badge || "")}</span>
            </div>
            <p class="highlight-insight">${escapeHtml(c.insight)}</p>
            <div class="hl-bars">
              ${(c.bars || [])
                .map(
                  (b) => `
                <div class="hl-bar-row">
                  <div class="hl-bar-head">
                    <span class="hl-lbl">${escapeHtml(b.label)}</span>
                    <span class="hl-val">${escapeHtml(b.display)}</span>
                  </div>
                  <div class="hl-track">
                    <div class="hl-fill ${b.primary ? "" : "muted-fill"}" style="width:${b.pct}%;${b.primary ? `background:${escapeHtml(c.accent || p.indigo)}` : ""}"></div>
                  </div>
                </div>
              `
                )
                .join("")}
            </div>
          </div>
        `
          )
          .join("")}</div>`
      : '<div class="card"><div class="card-note">全量相关性洞察需更多连续睡眠与 HRV 样本。</div></div>';

    container.innerHTML = `
      <div class="card">
        <div class="card-header" style="margin-bottom:6px;">
          <h3 class="card-title"><span class="dot-badge" style="background:var(--apple-indigo)"></span>作息规律性与睡眠债</h3>
        </div>
        <div class="apple-stat-strip cols-2">
          <div>
            <div class="apple-stat-lbl">作息规律性</div>
            <div class="apple-stat-val">${sr.sri_score ?? "-"}<span class="unit-sm">分</span></div>
          </div>
          <div>
            <div class="apple-stat-lbl">14 日睡眠债</div>
            <div class="apple-stat-val">${escapeHtml(fmtMinHmCn(sr.debt_14d_min))}</div>
          </div>
        </div>
        <svg class="apple-svg-chart" viewBox="0 0 ${W} ${H}" aria-hidden="true">
          <line x1="${pL}" y1="${midY.toFixed(1)}" x2="${pR}" y2="${midY.toFixed(1)}" stroke="${p.grid}" stroke-width="1" stroke-dasharray="3 3"/>
          <text x="${W - 4}" y="${(pT + 6).toFixed(1)}" text-anchor="end" font-size="9.5" font-weight="600" fill="${p.text2}">+睡足</text>
          <text x="${W - 4}" y="${(midY + 3).toFixed(1)}" text-anchor="end" font-size="9.5" font-weight="600" fill="${p.text2}">8h线</text>
          <text x="${W - 4}" y="${(pB - 2).toFixed(1)}" text-anchor="end" font-size="9.5" font-weight="600" fill="${p.text2}">欠眠</text>
          ${barsSvg}${debtLineSvg}
        </svg>
        <div class="chart-legend-row" style="margin-top:6px;">
          <span class="chart-legend-item"><span class="ring-swatch" style="background:${p.indigo}"></span>超出 8h</span>
          <span class="chart-legend-item"><span class="ring-swatch" style="background:${p.orange}"></span>低于 8h</span>
          <span class="chart-legend-item"><span class="ring-swatch" style="background:${p.purple}"></span>累计睡眠债曲线</span>
        </div>
        ${renderInlineDisclosureHtml("作息明细与解读", sr.social_jetlag_h != null ? `时差 ${sr.social_jetlag_h}h` : "", sleepDetailHtml)}
      </div>

      ${renderSectionDisclosureHtml("个人关联发现", corrs.length ? `${corrs.length} 项结论` : "", corrsInnerHtml)}
    `;

    bindAppleDisclosures(container);
  }

  function renderProAerobicTab(container, data, p) {
    const lab = data.aerobic_lab || {};
    const series = lab.ef_series || [];

    const W = 320;
    const H = 148;
    const pL = 6;
    const pR = 278;
    const pT = 14;
    const pB = 122;

    let chartHtml = '<div class="empty-inline-box">积累至少 2 次带距离与心率的跑步训练即可绘制有氧效率曲线。</div>';
    if (series.length >= 2) {
      const efs = series.map((s) => Number(s.ef));
      const [yLo, yHi, yTicks] = niceBounds(efs, 0.8, 2.2);
      const mapX = (i) => pL + (i / Math.max(series.length - 1, 1)) * (pR - pL);
      const mapY = (v) => pB - ((Number(v) - yLo) / Math.max(yHi - yLo, 1e-6)) * (pB - pT);
      const coords = series.map((s, i) => ({ x: mapX(i), y: mapY(s.ef) }));
      const pathD = buildSmoothSvgPath(coords, 0.22);
      const areaD = `${pathD} L${coords[coords.length - 1].x.toFixed(1)} ${pB} L${coords[0].x.toFixed(1)} ${pB} Z`;
      const grid = yTicks
        .filter((t) => t >= yLo && t <= yHi)
        .map((t) => `<line x1="${pL}" y1="${mapY(t).toFixed(1)}" x2="${pR}" y2="${mapY(t).toFixed(1)}" stroke="${p.grid}" stroke-width="1"/><text x="${W - 4}" y="${(mapY(t) + 3.5).toFixed(1)}" text-anchor="end" font-size="9.5" font-weight="600" fill="${p.text2}">${Number(t).toFixed(2)}</text>`)
        .join("");
      const dots = coords.map((c, idx) => `<circle cx="${c.x.toFixed(1)}" cy="${c.y.toFixed(1)}" r="${idx === coords.length - 1 ? "4" : "2.6"}" fill="${idx === coords.length - 1 ? p.green : p.surfaceSolid}" stroke="${p.green}" stroke-width="1.8"/>`).join("");
      const ticks = [0, series.length - 1]
        .filter((v, idx, a) => a.indexOf(v) === idx)
        .map((i) => `<text x="${mapX(i).toFixed(1)}" y="${H - 5}" text-anchor="${i === 0 ? "start" : "end"}" font-size="9.5" font-weight="600" fill="${p.text2}">${escapeHtml(series[i].date.slice(5))}</text>`)
        .join("");
      chartHtml = `
        <svg class="apple-svg-chart" viewBox="0 0 ${W} ${H}" aria-hidden="true">
          ${grid}${ticks}
          <path d="${areaD}" fill="${p.green}" fill-opacity="0.14"/>
          <path d="${pathD}" fill="none" stroke="${p.green}" stroke-width="2.4" stroke-linecap="round"/>
          ${dots}
        </svg>
      `;
    }

    const deltaTxt = lab.ef_delta_pct != null ? `${lab.ef_delta_pct >= 0 ? "+" : ""}${lab.ef_delta_pct}%` : "-";
    const decTxt = lab.avg_decoupling_pct != null ? `${lab.avg_decoupling_pct > 0 ? "+" : ""}${lab.avg_decoupling_pct}%` : "-";
    const recentRuns = [...series].reverse().slice(0, 12);

    const runsDetailHtml = `
      ${lab.summary_text ? `<p class="pro-note-text" style="margin-top:2px;margin-bottom:8px;">${escapeHtml(lab.summary_text)}</p>` : ""}
      <div style="margin:0 -16px -6px;">
        ${
          recentRuns.length
            ? recentRuns
                .map((r) => {
                  const dec = r.decoupling_pct;
                  return `
                  <button class="aerobic-run-row" data-wid="${r.workout_id}" type="button">
                    <div>
                      <div style="font-weight:700;font-size:14px;">${escapeHtml(r.sport_name)} · ${fmtNum(r.distance_km, 2)} km</div>
                      <div class="grouped-sub">${escapeHtml(r.date)} · ${r.pace_s ? fmtWorkoutPace(r, r.pace_s) : `${r.duration_min}m`} · 均心率 ${fmtNum(r.hr_avg, 0)}</div>
                    </div>
                    <div style="text-align:right;">
                      <div style="font-weight:700;font-size:14px;font-variant-numeric:tabular-nums;">EF ${r.ef}</div>
                      <div class="grouped-meta" style="font-weight:600;">${dec != null ? `解耦 ${dec > 0 ? "+" : ""}${dec}%` : "详情"} ›</div>
                    </div>
                  </button>
                `;
                })
                .join("")
            : '<div style="padding:12px 16px;" class="card-note">暂无跑步记录</div>'
        }
      </div>
    `;

    container.innerHTML = `
      <div class="card">
        <div class="card-header" style="margin-bottom:6px;">
          <h3 class="card-title"><span class="dot-badge" style="background:var(--apple-green)"></span>有氧效率</h3>
          ${lab.ef_30d_avg != null ? `<span class="card-note">30日均 ${lab.ef_30d_avg}</span>` : ""}
        </div>
        <div class="apple-stat-strip">
          <div>
            <div class="apple-stat-lbl">最近 EF</div>
            <div class="apple-stat-val">${lab.latest_ef ?? "-"}</div>
          </div>
          <div>
            <div class="apple-stat-lbl">30日变化</div>
            <div class="apple-stat-val">${escapeHtml(deltaTxt)}</div>
          </div>
          <div>
            <div class="apple-stat-lbl">平均解耦</div>
            <div class="apple-stat-val">${escapeHtml(decTxt)}</div>
          </div>
        </div>
        ${chartHtml}
        ${renderInlineDisclosureHtml("单次跑步解耦与说明", `${recentRuns.length} 次跑步`, runsDetailHtml)}
      </div>
    `;

    bindAppleDisclosures(container);
    container.querySelectorAll(".aerobic-run-row").forEach((btn) => {
      btn.addEventListener("click", () => {
        selectedWorkoutId = Number(btn.dataset.wid);
        switchTab("workouts", { openDetailId: selectedWorkoutId, originEl: btn });
      });
    });
  }

  function renderSummaryTab(data) {
    if (!restoringNavigation) $("tab-summary")?.classList.remove("no-anim-replay");
    const days14 = data.recent_14d && data.recent_14d.length ? data.recent_14d : (data.daily_series || []).slice(-14);
    const daysDesc = [...days14].reverse();
    const latest = data.latest_day || daysDesc[0] || {};
    const refDate = latest.date || data.window?.end_date || "";

    // Hero 1: Activity Rings
    const cal = Number(latest.calories_kcal || 0);
    const calGoal = Number(latest.calorie_goal_kcal || 300);
    const exMin = latest.moderate_high_min ?? null;
    const exGoal = Number(latest.exercise_goal_min) || 25;
    const actHrs = Number(latest.active_hours || 0);
    const actGoal = Number(latest.active_goal_hours) || 12;

    const heroRingsEl = $("hero-rings-card");
    Object.assign(heroRingsEl.dataset, {metric: "activity", scope: "D", endDate: refDate});
    heroRingsEl.innerHTML = `
      <div class="hero-top">
        <span class="hero-cat" style="color:var(--ring-move)">
          <span class="cat-dot" style="background:rgba(255,45,85,0.12);color:var(--apple-red)">
            <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.4" stroke-linecap="round"><path d="M12 2a10 10 0 1 0 10 10"/></svg>
          </span>
          每日健身圆环
        </span>
        <span class="hero-meta-date">${escapeHtml(fmtRelDate(latest.date, refDate))} ›</span>
      </div>
      <div class="rings-body">
        <div class="rings-svg-wrap">
          ${renderActivityRingsSvg(cal / Math.max(calGoal, 1), exMin / exGoal, actHrs / actGoal)}
        </div>
        <div class="rings-legend">
          <div class="ring-stat-row">
            <span class="ring-lbl" style="color:var(--ring-move)"><span class="ring-swatch" style="background:var(--ring-move)"></span>活动</span>
            <span class="ring-val">${fmtNum(cal, 0)} <span class="ring-goal">/ ${fmtNum(calGoal, 0)} 千卡</span></span>
          </div>
          <div class="ring-stat-row">
            <span class="ring-lbl" style="color:var(--ring-ex)"><span class="ring-swatch" style="background:var(--ring-ex)"></span>锻炼</span>
            <span class="ring-val">${fmtNum(exMin, 0)} <span class="ring-goal">/ ${exGoal} 分钟</span></span>
          </div>
          <div class="ring-stat-row">
            <span class="ring-lbl" style="color:var(--ring-stand)"><span class="ring-swatch" style="background:var(--ring-stand)"></span>活跃</span>
            <span class="ring-val">${fmtNum(actHrs, 0)} <span class="ring-goal">/ ${actGoal} 小时</span></span>
          </div>
        </div>
      </div>
    `;
    heroRingsEl.onclick = () => openMetricDetail("activity", { scope: "D", endDate: refDate, fromTab: "summary" }, heroRingsEl);

    // Hero 2: Sleep Card
    const slpPick = pickLatestValid(daysDesc, (d) => d.sleep_total_min);
    const slp = data.latest_night_sleep || {};
    const slpDate = slp.date || refDate;
    const totalSlp = slp.total_sleep_min ?? latest.sleep_total_min;
    const deepM = Number(slp.deep_min ?? latest.sleep_deep_min ?? 0);
    const lightM = Number(slp.light_min ?? latest.sleep_light_min ?? 0);
    const remM = Number(slp.rem_min ?? latest.sleep_rem_min ?? 0);
    const awakeM = Number(slp.awake_min ?? latest.sleep_awake_min ?? 0);
    const stageSum = Math.max(deepM + lightM + remM + awakeM, 1);
    const slpHrv = slp.avg_hrv ?? pickLatestValid(daysDesc, (d) => d.hrv_avg ?? d.hrv_last).value;

    const heroSleepEl = $("hero-sleep-card");
    Object.assign(heroSleepEl.dataset, {metric: "sleep", scope: "D", endDate: slpDate});
    heroSleepEl.innerHTML = `
      <div class="hero-top">
        <span class="hero-cat" style="color:var(--apple-indigo)">
          <span class="cat-dot" style="background:rgba(88,86,214,0.12);color:var(--apple-indigo)">
            <svg viewBox="0 0 24 24" fill="currentColor"><path d="M21 12.79A9 9 0 1 1 11.21 3 7 7 0 0 0 21 12.79z"/></svg>
          </span>
          睡眠与分期
        </span>
        <span class="hero-meta-date">${escapeHtml(slpDate ? slpDate.slice(5) : "-")} ›</span>
      </div>
      <div class="sleep-hero-main">
        <div>
          <div class="sleep-big">${fmtMinHm(totalSlp)}</div>
          <div class="sleep-hero-time">${slp.start_iso ? `${slp.start_iso.slice(11, 16)} ~ ${slp.end_iso?.slice(11, 16) || ""}` : "睡眠时长"}</div>
        </div>
        <span class="sleep-score-pill"><span>睡眠评分</span> ${sleepScoreDisplay(data, slpPick.row)}</span>
      </div>
      <div class="stage-pill-bar">
        <div class="stage-seg" style="width:${((deepM / stageSum) * 100).toFixed(1)}%;background:var(--apple-deep)"></div>
        <div class="stage-seg" style="width:${((lightM / stageSum) * 100).toFixed(1)}%;background:var(--apple-light-sleep)"></div>
        <div class="stage-seg" style="width:${((remM / stageSum) * 100).toFixed(1)}%;background:var(--apple-cyan)"></div>
        ${awakeM > 0 ? `<div class="stage-seg" style="width:${((awakeM / stageSum) * 100).toFixed(1)}%;background:var(--apple-awake)"></div>` : ""}
      </div>
      <div hidden class="sleep-hero-foot">
        <span>深睡 ${fmtNum(deepM, 0)}m</span>
        <span>核心 ${fmtNum(lightM, 0)}m</span>
        <span>REM ${fmtNum(remM, 0)}m</span>
        ${slpHrv != null ? `<span>夜间 HRV ${fmtNum(slpHrv, 0)} ms</span>` : ""}
      </div>
    `;
    heroSleepEl.onclick = () => openMetricDetail("sleep", { scope: "D", endDate: slpDate, fromTab: "summary" }, heroSleepEl);

    renderReadinessSummaryCard(data);

    // iOS 18 Overnight Vitals Card
    const ov = data.overnight_vitals;
    const vitCard = $("summary-vitals-card");
    const vitTag = $("vitals-status-tag");
    if (vitCard && vitTag) {
      if (ov && (ov.items || []).length) {
        const hasOutlier = ov.items.some(it=>["low","high"].includes(it.status));
        vitTag.textContent = ov.summary_text || `${ov.in_range_count}/${ov.total_count} 正常`;
        vitTag.classList.toggle("warn", hasOutlier);
        vitCard.classList.remove("hidden");
        vitCard.innerHTML = `
          <div class="vitals-list">
            ${ov.items
              .map((it) => {
                const isOut = ["low","high"].includes(it.status);
                return `
                  <div class="vitals-row" data-metric="${it.metric}" role="button" tabindex="0">
                    <div>
                      <div class="vitals-name">${escapeHtml(it.label)}</div>
                      <div class="vitals-val ${isOut ? "outlier" : ""}">${escapeHtml(it.display)}</div>
                    </div>
                    <div class="vitals-bar-wrap">
                      <div class="vitals-bar-track">
                        <div class="vitals-typical-band"></div>
                        <div ${it.status==="pending"?"hidden":""} class="vitals-dot ${isOut ? "outlier" : ""}" style="left:${it.pos_pct}%"></div>
                      </div>
                    </div>
                    <div class="vitals-range-txt">${escapeHtml(it.range_display)}</div>
                  </div>
                `;
              })
              .join("")}
          </div>
        `;
        vitCard.querySelectorAll(".vitals-row").forEach((row) => {
          row.addEventListener("click", () => {
            openMetricDetail(row.dataset.metric, { scope: row.dataset.metric === "sleep" ? "D" : "W", fromTab: "summary" }, row);
          });
        });
      } else {
        vitTag.textContent = "暂无基线";
        vitCard.innerHTML = '<div class="card-note">昨晚暂无完整睡眠生命体征记录</div>';
      }
    }

    // Pinned Health Metric Cards (calm mixed typography + Apple micro-charts)
    const hrPick = pickLatestValid(daysDesc, (d) => d.hr_last ?? d.hr_avg ?? d.hr_rest);
    const hrvPick = pickLatestValid(daysDesc, (d) => d.hrv_avg ?? d.hrv_last);
    const stepPick = pickLatestValid(daysDesc, (d) => d.steps);
    const spo2Pick = pickLatestValid(daysDesc, (d) => d.spo2_avg);
    const altPick = pickLatestValid(daysDesc, (d) => d.altitude_last_m ?? d.altitude_avg_m ?? d.altitude_max_m);
    const stressPick = pickLatestValid(daysDesc, (d) => d.stress_avg);

    const kpis = data.kpis || {};
    const stepGoal = stepPick.row?.step_goal || 10000;
    const hrRow = daysDesc.find((d) => d.hr_min != null && d.hr_max != null) || latest;
    const emoRow = daysDesc.find((d) => (d.emotion_total_count || 0) > 0) || latest;
    const emoTot = Number(emoRow.emotion_total_count || 0);
    const emoPeacePct = emoTot > 0 ? Math.round((Number(emoRow.emotion_peace_count || 0) / emoTot) * 100) : null;
    const p = getThemePalette();

    const cards = [
      {
        metric: "heart_rate",
        scope: "D",
        title: "心率",
        color: "var(--apple-red)",
        dateLabel: fmtRelDate(hrPick.row?.date, refDate),
        valueHtml: fmtSplitValHtml(hrRow.hr_min != null && hrRow.hr_max != null ? `${fmtNum(hrRow.hr_min, 0)}–${fmtNum(hrRow.hr_max, 0)}` : fmtNum(hrPick.value, 0), "次/分"),
        sub: `静息 ${fmtNum(pickLatestValid(daysDesc, (d) => d.hr_rest).value, 0)} 次/分`,
        svg: renderHeartRateWeekMiniSvg(days14, p.red),
      },
      {
        metric: "hrv",
        scope: "W",
        title: "心率变异性",
        color: "var(--apple-green)",
        dateLabel: fmtRelDate(hrvPick.row?.date, refDate),
        valueHtml: fmtSplitValHtml(fmtNum(hrvPick.value, 0), "毫秒"),
        sub: `30日均值 ${fmtNum(kpis.hrv_avg?.current, 1)} 毫秒`,
        svg: renderAppleHollowLineMiniSvg(days14.map((d) => d.hrv_avg ?? d.hrv_last ?? null), p.green),
      },
      {
        metric: "steps",
        scope: "D",
        title: "步数",
        color: "var(--apple-orange)",
        dateLabel: fmtRelDate(stepPick.row?.date, refDate),
        valueHtml: fmtSplitValHtml(fmtNum(stepPick.value, 0), "步"),
        sub: `目标 ${fmtNum(stepGoal)} 步 · ${fmtNum((stepPick.row?.distance_m || 0) / 1000, 1)} 公里`,
        svg: renderAppleBarsMiniSvg(days14.map((d) => d.steps ?? 0), p.orange),
      },
      {
        metric: "sleep",
        scope: "W",
        title: "睡眠",
        color: "var(--apple-indigo)",
        dateLabel: fmtRelDate(data.latest_night_sleep?.date || slpPick.row?.date, refDate),
        valueHtml: fmtSplitHmHtml(data.latest_night_sleep?.total_sleep_min ?? slpPick.value),
        sub: sleepScoreSubtitle(data, slpPick.row),
        svg: renderAppleSleepMiniHypnoSvg(data.latest_night_stages, days14),
      },
      {
        metric: "spo2",
        scope: "W",
        title: "血氧饱和度",
        color: "var(--apple-teal)",
        dateLabel: fmtRelDate(spo2Pick.row?.date, refDate),
        valueHtml: fmtSplitValHtml(fmtNum(spo2Pick.value, 0), "%"),
        sub: `最低 ${fmtNum(spo2Pick.row?.spo2_min, 0)}% · 均值 ${fmtNum(kpis.spo2_avg?.current, 1)}%`,
        svg: renderAppleHollowLineMiniSvg(days14.map(d => d.spo2_avg ?? d.spo2_last), p.teal),
      },
      {
        metric: "stress",
        scope: "D",
        title: "压力与心理状态",
        color: "var(--apple-purple)",
        dateLabel: fmtRelDate(stressPick.row?.date, refDate),
        valueHtml: fmtSplitValHtml(fmtNum(stressPick.value, 0), "分"),
        sub: emoPeacePct !== null ? `平和情绪 ${emoPeacePct}% · 均值 ${fmtNum(kpis.stress_avg?.current, 1)}` : `均值 ${fmtNum(kpis.stress_avg?.current, 1)}`,
        svg: renderAppleHollowLineMiniSvg(days14.map((d) => d.stress_avg ?? null), p.purple),
      },
    ];

    const hasAltData = altPick.value != null;
    if (hasAltData) {
      const altRow = altPick.row || {};
      const altSub = altRow.altitude_min_m != null && altRow.altitude_max_m != null
        ? `范围 ${fmtNum(altRow.altitude_min_m, 0)}–${fmtNum(altRow.altitude_max_m, 0)} 米${altRow.altitude_avg_m != null ? ` · 均 ${fmtNum(altRow.altitude_avg_m, 0)} 米` : ""}`
        : "海拔记录";
      cards.push({
        metric: "altitude",
        scope: "D",
        title: "全天海拔",
        color: "var(--apple-blue)",
        dateLabel: fmtRelDate(altRow.date, refDate),
        valueHtml: fmtSplitValHtml(fmtNum(altPick.value, 0), "米"),
        sub: altSub,
        svg: renderAppleHollowLineMiniSvg(days14.map((d) => d.altitude_avg_m ?? d.altitude_last_m ?? (d.altitude_min_m != null && d.altitude_max_m != null ? (Number(d.altitude_min_m) + Number(d.altitude_max_m)) / 2 : null)), p.blue),
      });
    }
    const bodyCard = bodyCompositionCard(data);
    if (bodyCard) cards.push(bodyCard);
    const grid = $("summary-cards-grid");
    const editor = $("pin-editor");
    const defaults = cards.map((card) => card.metric);
    const catalog = new Map(cards.map((card) => [card.metric, card]));
    for (const item of getBrowseMetricItems(data)) {
      if (!catalog.has(item.metric)) {
        catalog.set(item.metric, { ...item, value: item.val, dateLabel: "", sub: "", svg: "" });
      }
    }

    let stored = {};
    try { stored = JSON.parse(localStorage.getItem("health-pins") || "{}") || {}; } catch {}
    const legacyOrder = Array.isArray(stored.order) ? stored.order : [];
    const legacyHidden = new Set(Array.isArray(stored.hidden) ? stored.hidden : []);
    const selected = Array.isArray(stored.selected)
      ? [
          ...stored.selected,
          ...(!stored.altitudeCustomized && hasAltData ? ["altitude"] : []),
          ...(!stored.bodyCompositionCustomized && bodyCard ? ["body_composition"] : []),
        ]
      : [...legacyOrder, ...defaults].filter((metric) => defaults.includes(metric) && !legacyHidden.has(metric));
    const pinned = [...new Set(selected.map(normalizeTemperatureMetric))].filter((metric) => catalog.has(metric));

    function drawPins() {
      renderMetricCardsGrid(grid, pinned.map((metric) => catalog.get(metric)));
      const available = [...catalog.values()].filter((card) => !pinned.includes(card.metric));
      editor.innerHTML = `
        <h3 class="pin-editor-section">已置顶</h3>
        ${pinned.length ? pinned.map((metric, i) => {
          const title = escapeHtml(catalog.get(metric).title);
          return `<div class="kv-row">
            <span>${title}</span>
            <div class="pin-editor-order">
              <button type="button" class="text-link-btn" data-pin-action="up" data-metric="${metric}" ${i === 0 ? "disabled" : ""} aria-label="上移${title}">上移</button>
              <button type="button" class="text-link-btn" data-pin-action="down" data-metric="${metric}" ${i === pinned.length - 1 ? "disabled" : ""} aria-label="下移${title}">下移</button>
              <button type="button" class="text-link-btn" data-pin-action="remove" data-metric="${metric}" aria-label="移除${title}">移除</button>
            </div>
          </div>`;
        }).join("") : '<p class="card-note">暂无置顶项目</p>'}
        <h3 class="pin-editor-section">可添加</h3>
        ${available.length ? available.map((card) => `<div class="kv-row">
          <span>${escapeHtml(card.title)}</span>
          <button type="button" class="text-link-btn" data-pin-action="add" data-metric="${card.metric}" aria-label="添加${escapeHtml(card.title)}">添加</button>
        </div>`).join("") : '<p class="card-note">所有项目均已置顶</p>'}
      `;
    }

    editor.onclick = (event) => {
      const button = event.target.closest("button[data-pin-action]");
      if (!button || button.disabled) return;
      const { metric, pinAction } = button.dataset;
      const index = pinned.indexOf(metric);
      const scrollTop = editor.scrollTop;
      if (pinAction === "add") pinned.push(metric);
      else if (pinAction === "remove") pinned.splice(index, 1);
      else {
        const target = index + (pinAction === "up" ? -1 : 1);
        [pinned[index], pinned[target]] = [pinned[target], pinned[index]];
      }
      try {
        const savedPins = [...pinned];
        if (!bodyCard && selected.includes("body_composition")) savedPins.push("body_composition");
        localStorage.setItem("health-pins", JSON.stringify({
          selected: savedPins,
          altitudeCustomized: Boolean(stored.altitudeCustomized || hasAltData),
          bodyCompositionCustomized: Boolean(stored.bodyCompositionCustomized || bodyCard),
        }));
      } catch {}
      drawPins();
      editor.scrollTop = scrollTop;
      const rowActions = [...editor.querySelectorAll(`button[data-metric="${metric}"]:enabled`)];
      const next = rowActions.find((item) => item.dataset.pinAction === pinAction) || rowActions[0];
      if (next) {
        // For add/remove the metric moves between sections. Keep the
        // viewport on the current section while the user edits other items.
        if (pinAction === "up" || pinAction === "down") next.focus({ preventScroll: true });
        else editor.querySelector(`button[data-pin-action="${pinAction}"]:enabled`)?.focus({ preventScroll: true });
      }
    };
    const pinDialog = $("pin-editor-dialog");
    const pinTrigger = $("edit-pins");
    const closePinEditor = async () => {
      if (!pinDialog.open || pinDialog.classList.contains("is-closing")) return;
      pinDialog.classList.add("is-closing");
      const surface = pinDialog.querySelector(".pin-editor-surface");
      await animateDialogDismiss(
        pinDialog,
        surface,
        ".pin-editor-backdrop",
        { opacity: 0, transform: "translateY(10px) scale(.97)" },
        180,
        false
      );
      pinDialog.classList.remove("is-closing");
      syncNativeBackState();
      pinTrigger.focus({ preventScroll: true });
    };
    pinTrigger.onclick = () => {
      if (!pinDialog.open) {
        pinDialog.showModal();
        syncNativeBackState();
      }
    };
    $("pin-editor-done").onclick = closePinEditor;
    pinDialog.oncancel = event => {
      event.preventDefault();
      closePinEditor();
    };
    pinDialog.onclick = event => {
      if (event.target === pinDialog) closePinEditor();
    };
    drawPins();
    renderSummaryHighlights(data, refDate);
    applyLayoutCustom("summary");

    // Athletic Performance Grid (VO2 Max, Training Index, Running Index)
    const ath = data.athletic_summary || {};
    const vInfo = ath.vo2max || {};
    const tInfo = ath.training_index || {};
    const rInfo = ath.running_index || {};
    const athCards = [
      {
        metric: "vo2max",
        scope: "6M",
        title: "最大摄氧量",
        color: "var(--apple-red)",
        dateLabel: fmtRelDate(vInfo.date, refDate),
        value: vInfo.latest != null ? fmtNum(vInfo.latest, 1) : "-",
        unit: "mL/kg·min",
        sub: vInfo.level ? `有氧适能等级 · ${vInfo.level}` : "需户外跑步数据",
        svg: renderSparklineSvg(vInfo.series || [], "var(--apple-red)", "rgba(255,45,85,0.14)"),
      },
      {
        metric: "training_index",
        scope: "M",
        title: "训练指数",
        color: "var(--apple-blue)",
        dateLabel: fmtRelDate(tInfo.date, refDate),
        value: tInfo.tsb != null ? `${tInfo.tsb >= 0 ? "+" : ""}${fmtNum(tInfo.tsb, 1)}` : "-",
        unit: "分",
        sub: tInfo.status ? `${tInfo.status} · 7天负荷 ${fmtNum(tInfo.load_7d, 0)}` : "急慢性负荷评估",
        svg: renderSparklineSvg(tInfo.series || [], "var(--apple-blue)", "rgba(0,122,255,0.15)"),
      },
      {
        metric: "running_index",
        scope: "6M",
        title: "跑步指数",
        color: "var(--apple-green)",
        dateLabel: fmtRelDate(rInfo.date, refDate),
        value: rInfo.latest != null ? fmtNum(rInfo.latest, 1) : "-",
        unit: "分",
        sub: rInfo.tier ? `${rInfo.tier} · 完赛能力评估` : "配速心率综合评估",
        svg: renderSparklineSvg(rInfo.series || [], "var(--apple-green)", "rgba(40,205,65,0.15)"),
      },
    ];
    renderMetricCardsGrid($("summary-athletic-grid"), athCards);

    // Recent Trends (7d vs 30d)
    const trendsBox = $("summary-trends-grid");
    const trendsList = data.trends || [];
    if (trendsBox) {
      if (!trendsList.length) {
        trendsBox.innerHTML = '<div class="card"><div class="card-note">近期趋势积累中</div></div>';
      } else {
        trendsBox.innerHTML = trendsList
          .map((t) => {
            const arrow = t.direction === "up" ? "↗" : t.direction === "down" ? "↘" : "→";
            const cmpTxt =
              t.direction === "flat"
                ? `与30日均 ${t.display_30d} 持平`
                : `${t.delta_pct > 0 ? "+" : ""}${t.delta_pct}% · 30日均 ${t.display_30d}`;
            return `
              <div class="trend-card interactive-card" data-metric="${t.metric}" role="button" tabindex="0">
                <div class="trend-arrow-badge ${t.sentiment}">${arrow}</div>
                <div class="trend-info">
                  <div class="trend-title" style="color:${METRIC_META[t.metric]?.colorVar || "var(--apple-blue)"}">${escapeHtml(t.label)}</div>
                  <div class="trend-main">${escapeHtml(t.display_7d)}</div>
                  <div class="trend-sub">${escapeHtml(cmpTxt)}</div>
                </div>
              </div>
            `;
          })
          .join("");
        trendsBox.querySelectorAll(".trend-card").forEach((el) => {
          el.addEventListener("click", () => {
            openMetricDetail(el.dataset.metric, { scope: "M", fromTab: "summary" }, el);
          });
        });
      }
    }

    // Recent Workouts
    const recBox = $("summary-recent-workouts");
    const recWos = data.recent_workouts || [];
    summaryRenderedRef = data;
    if (!recWos.length) {
      recBox.innerHTML = '<div style="padding:18px;" class="card-note">暂无最近体能训练</div>';
      return;
    }

    recBox.innerHTML = recWos.map((workout) => groupedWorkoutRow(workout,
      isJumpRopeWorkout(workout) && workout.steps > 0
        ? `${fmtNum(workout.steps, 0)} 次`
        : workout.distance_m ? `${(workout.distance_m / 1000).toFixed(2)} km` : fmtDurationSec(workout.duration_s)
    )).join("");

    recBox.querySelectorAll(".grouped-row").forEach((b) => {
      b.addEventListener("click", () => {
        selectedWorkoutId = Number(b.dataset.wid);
        switchTab("workouts", { openDetailId: selectedWorkoutId, originEl: b });
      });
    });
  }

  // -----------------------------------------------------------------------
  // Apple Health Metric Detail View & Interactive SVG Engine
  // -----------------------------------------------------------------------

  function getDefaultHeroSub(data) {
    if (!data) return "";
    if (data.metric === "sleep" && data.scope === "D" && data.sleep_detail) {
      const sd = data.sleep_detail;
      const fmtMs = (ms) => (ms ? new Date(Number(ms)).toLocaleTimeString("zh-CN", { hour: "2-digit", minute: "2-digit", hour12: false, timeZone: "Asia/Shanghai" }) : "");
      const s = sd.start_iso ? sd.start_iso.slice(11, 16) : (sd.stages?.[0]?.start_iso?.slice(11, 16) || fmtMs(sd.start_ms));
      const e = sd.end_iso ? sd.end_iso.slice(11, 16) : (sd.stages?.[sd.stages.length - 1]?.end_iso?.slice(11, 16) || fmtMs(sd.end_ms));
      if (s) return e ? `${s} 入睡 – ${e} 起床` : `${s} 入睡`;
    }
    if (data.metric === "sleep" && data.scope !== "D" && data.hero?.avg_bed_hm && data.hero.avg_bed_hm !== "-") {
      return `平均入睡 ${data.hero.avg_bed_hm} · 起床 ${data.hero.avg_wake_hm}`;
    }
    const rl = data.hero?.range_label || "";
    if (rl && rl !== data.range_label) return rl;
    return "";
  }

  function setScrubKicker(text, isSelection = false) {
    const kicker = $("scrub-kicker");
    kicker.textContent = text;
    kicker.classList.toggle("scrub-selection-date", isSelection);
  }

  function syncSleepBreakdownSlot(data, p) {
    const brSlot = $("md-sleep-breakdown-slot");
    if (!brSlot) return;
    brSlot.innerHTML = "";
  }

  function renderSleepRingCard(data, p, cardIdx, animCls) {
    const slp = data?.sleep_detail;
    if (!slp) return "";
    const stages = [
      { label: "深度睡眠", min: Number(slp.deep_min || 0), color: p.deep },
      { label: "核心睡眠", min: Number(slp.light_min || 0), color: p.lightSleep },
      { label: "快速眼动", min: Number(slp.rem_min || 0), color: p.rem },
      { label: "清醒", min: Number(slp.awake_min || 0), color: p.awake },
    ];
    const totalMin = stages.reduce((sum, s) => sum + s.min, 0);
    const positiveCount = stages.filter((s) => s.min > 0).length;
    let offset = 0;
    const stageSegments = totalMin > 0
      ? stages.map((s) => {
          const pct = (s.min / totalMin) * 100;
          if (pct <= 0) return "";
          const gap = positiveCount <= 1 ? 0 : Math.min(3.3, pct * 0.8);
          const ring = `<circle cx="64" cy="64" r="50" pathLength="100" stroke="${s.color}"
            stroke-dasharray="${(pct - gap).toFixed(3)} 100" stroke-dashoffset="${(-offset - gap / 2).toFixed(3)}"/>`;
          offset += pct;
          return ring;
        }).join("")
      : "";

    const rawScore = data?.hero?.score ?? slp.score;
    const hasScore = rawScore != null && Number.isFinite(Number(rawScore));
    const scoreVal = hasScore ? Math.max(0, Math.min(100, Math.round(Number(rawScore)))) : 0;
    const scoreColor = scoreVal >= 80 ? p.green : scoreVal >= 60 ? p.indigo : p.orange;
    const scoreRing = hasScore && scoreVal > 0
      ? `<circle cx="64" cy="64" r="50" pathLength="100" stroke="${scoreColor}"
          stroke-dasharray="${scoreVal} 100" stroke-dashoffset="0"/>`
      : "";

    const sleepTotalMin = Math.round(Number(slp.deep_min || 0) + Number(slp.light_min || 0) + Number(slp.rem_min || 0));
    const sleepHrs = sleepTotalMin > 0 ? `${Math.floor(sleepTotalMin / 60)}h ${sleepTotalMin % 60}m` : "—";
    const scoreGrade = !hasScore
      ? "暂无评分"
      : scoreVal >= 85
        ? "睡眠质量优秀"
        : scoreVal >= 70
          ? "睡眠质量良好"
          : scoreVal >= 60
            ? "睡眠质量一般"
            : "睡眠有待改善";
    const deepPct = totalMin > 0 ? Math.round((Number(slp.deep_min || 0) / totalMin) * 100) : 0;

    const fmtCompactHm = (m) => {
      const n = Math.max(0, Math.round(Number(m || 0)));
      const h = Math.floor(n / 60);
      const r = n % 60;
      return h > 0 ? `${h}h${r}m` : `${r}m`;
    };
    const legendHtml = stages.map((s) => {
      const pct = totalMin > 0 ? Math.round((s.min / totalMin) * 100) : 0;
      return `<div>
        <dt><span class="sleep-ring-dot" style="background:${s.color}"></span>${s.label}</dt>
        <dd><span class="sleep-ring-dur">${fmtCompactHm(s.min)}</span><span class="sleep-ring-pct">${pct}%</span></dd>
      </div>`;
    }).join("");

    const isDayScope = data?.scope === "D";
    return `<section class="card sleep-ring-card ${animCls}" style="--card-idx:${cardIdx}">
      <h3 class="card-title">睡眠构成与评分</h3>
      <div class="sleep-ring-section">
        <svg class="bc-donut sleep-ring-svg" viewBox="0 0 128 128" role="img" aria-label="各阶段睡眠时长占比环形图">
          <g transform="rotate(-90 64 64)" fill="none" stroke-width="9" stroke-linecap="round">
            <circle cx="64" cy="64" r="50" stroke="var(--border)"/>
            ${stageSegments}
          </g>
          <text x="64" y="57" class="bc-donut-caption">${isDayScope ? "总睡眠" : "日均睡眠"}</text>
          <text x="64" y="76" class="bc-donut-total sleep-ring-total-sm">${escapeHtml(sleepHrs)}</text>
        </svg>
        <dl class="bc-comp-legend sleep-ring-legend">${legendHtml}</dl>
      </div>
      <div class="sleep-ring-divider"></div>
      <div class="sleep-ring-section">
        <svg class="bc-donut sleep-ring-svg" viewBox="0 0 128 128" role="img" aria-label="睡眠评分环形图">
          <g transform="rotate(-90 64 64)" fill="none" stroke-width="9" stroke-linecap="round">
            <circle cx="64" cy="64" r="50" stroke="var(--border)"/>
            ${scoreRing}
          </g>
          <text x="64" y="57" class="bc-donut-caption">${isDayScope ? "睡眠评分" : "平均评分"}</text>
          <text x="64" y="78" class="bc-donut-total">${hasScore ? `${scoreVal}` : "—"}</text>
        </svg>
        <div class="sleep-score-meta">
          <div class="sleep-score-grade">${scoreGrade}</div>
        </div>
      </div>
    </section>`;
  }

  function signedTemperature(value) {
    return `${value > 0 ? "+" : ""}${fmtNum(value, 1)}`;
  }

  function renderTemperatureDetail(body, data) {
    const scope = data.scope || detailState.scope;
    const daily = scope === "D";
    const values = data.temperature_points || [];
    const formatAbsolute = (value) => Number.isFinite(value) ? `${fmtNum(value, 1)} °C` : "—";
    const formatWrist = (value) => Number.isFinite(value) ? `${signedTemperature(value)} °C` : "—";
    renderWithGlassSegments(body, `
      <div id="temperature-scope-bar" class="scope-seg" role="group" aria-label="时间范围">
        ${SCOPE_LABELS.map((item) => `<button class="scope-btn ${scope === item.id ? "active" : ""}" type="button"
          aria-pressed="${scope === item.id}" data-temp-scope="${item.id}">${item.label}</button>`).join("")}
      </div>
      <div class="apple-chart-card temperature-chart">
        <div class="period-stepper">
          <button class="stepper-arrow" type="button" data-temp-step="prev" aria-label="上一周期" ${data.prev_end ? "" : "disabled"}><svg viewBox="0 0 16 16" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M9.75 3.5L5.25 8l4.5 4.5"/></svg></button>
          <div class="stepper-label">${escapeHtml(data.range_label || data.title)}</div>
          <button class="stepper-arrow" type="button" data-temp-step="next" aria-label="下一周期" ${data.next_end ? "" : "disabled"}><svg viewBox="0 0 16 16" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M6.25 3.5L10.75 8l-4.5 4.5"/></svg></button>
        </div>
        <div class="temperature-readouts">
          <div class="temperature-body"><span>体温</span><strong id="temperature-body">—</strong></div>
          <div class="temperature-skin"><span>皮肤温度</span><strong id="temperature-skin">—</strong></div>
          <div class="temperature-wrist"><span>腕温基线偏差</span><strong id="temperature-wrist">—</strong></div>
        </div>
        <p class="card-note" id="temperature-label"></p>
        <div class="svg-chart-wrap" id="temperature-plot"></div>
      </div>
    `, "#temperature-scope-bar");
    body.querySelectorAll("[data-temp-scope]").forEach((button) => {
      button.onclick = () => {
        if (detailState.scope === button.dataset.tempScope) return;
        setMetricScopePreference(button.dataset.tempScope);
        selectGlassSegment($("temperature-scope-bar"), button);
        detailState.scope = button.dataset.tempScope;
        fetchAndRenderMetricDetail();
      };
    });
    body.querySelectorAll("[data-temp-step]").forEach((button) => {
      button.onclick = () => {
        detailState.endDate = data[`${button.dataset.tempStep}_end`];
        fetchAndRenderMetricDetail();
      };
    });

    const bodyReadout = $("temperature-body");
    const skinReadout = $("temperature-skin");
    const wristReadout = $("temperature-wrist");
    const label = $("temperature-label");
    const bodyValues = values.map((p) => p.body).concat(daily ? [data.daily_body] : []).filter(Number.isFinite);
    const skinValues = values.map((p) => p.skin).filter(Number.isFinite);
    const wristValues = values.map((p) => p.wrist).concat(daily ? [data.daily_wrist] : []).filter(Number.isFinite);
    if (!bodyValues.length && !skinValues.length && !wristValues.length) {
      label.textContent = "本周期暂无温度记录";
      return;
    }

    const width = 320, height = 188, left = 34, right = 284, top = 17, bottom = 162;
    const warm = "var(--apple-orange)", skin = "var(--apple-teal)", cool = "var(--apple-purple)";
    const x = (point, index) => daily
      ? left + point.minute / 1440 * (right - left)
      : values.length === 1 ? (left + right) / 2 : left + index * (right - left) / (values.length - 1);
    const absoluteValues = bodyValues.concat(skinValues);
    const absoluteLow = Math.min(35.5, ...absoluteValues), absoluteHigh = Math.max(37.5, ...absoluteValues);
    const absoluteTone = bodyValues.length ? warm : skin;
    const band = data.typical_band || [];
    const wristLimit = Math.max(1, ...wristValues.concat(band).map(Math.abs));
    const scale = (low, high) => (value) => bottom - (value - low) / (high - low) * (bottom - top);
    const yAbsolute = scale(absoluteLow, absoluteHigh), yWrist = scale(-wristLimit, wristLimit);
    function series(key, y, color, dashed = false) {
      let path = "";
      let connected = false;
      const dots = [];
      values.forEach((point, index) => {
        if (!Number.isFinite(point[key])) {
          connected = false;
          return;
        }
        const px = x(point, index), py = y(point[key]);
        path += `${connected && !daily ? "L" : "M"}${px},${py} `;
        connected = true;
        dots.push(`<circle cx="${px}" cy="${py}" r="${dashed ? 2.7 : 3.2}" fill="${color}"/>`);
      });
      return `<g data-temp-series="${key}">
        <path d="${path}" stroke="${color}" stroke-width="1.8" fill="none" ${dashed ? 'stroke-dasharray="4 3"' : ""}/>
        ${dots.join("")}
      </g>`;
    }
    const dailyLine = (value, y, color, key) => Number.isFinite(value)
      ? `<line data-temp-daily="${key}" x1="${left}" x2="${right}" y1="${y(value)}" y2="${y(value)}" stroke="${color}" stroke-width="1.8" stroke-dasharray="5 3"/>` : "";
    const ticks = daily
      ? [0, 360, 720, 1080, 1440].map((minute) => ({ px: x({ minute }), tick: `${minute / 60}时` }))
      : values.flatMap((point, index) => point.tick ? [{ px: x(point, index), tick: point.tick }] : []);
    const plot = $("temperature-plot");
    plot.innerHTML = `<svg viewBox="0 0 ${width} ${height}" role="img" aria-label="体温、皮肤温度及腕温基线偏差">
      ${absoluteValues.length ? `<text x="2" y="10" fill="${absoluteTone}" font-size="9">°C</text>` : ""}
      ${wristValues.length ? `<text x="316" y="10" fill="${cool}" text-anchor="end" font-size="9">Δ°C</text>` : ""}
      ${wristValues.length && band.length ? `<rect x="${left}" y="${yWrist(band[1])}" width="${right - left}"
        height="${Math.max(1, yWrist(band[0]) - yWrist(band[1]))}" fill="${cool}" opacity=".12"/>` : ""}
      ${[0, .25, .5, .75, 1].map((fraction) => {
        const y = bottom - fraction * (bottom - top);
        return `<line x1="${left}" x2="${right}" y1="${y}" y2="${y}" stroke="var(--border)"
          ${fraction === .5 && wristValues.length ? 'stroke-dasharray="4 3"' : ""}/>
          ${absoluteValues.length ? `<text x="2" y="${y + 3}" fill="${absoluteTone}" font-size="9">${fmtNum(absoluteLow + (absoluteHigh - absoluteLow) * fraction, 1)}</text>` : ""}
          ${wristValues.length ? `<text x="316" y="${y + 3}" fill="${cool}" text-anchor="end" font-size="9">${signedTemperature(wristLimit * (fraction * 2 - 1))}</text>` : ""}`;
      }).join("")}
      ${series("body", yAbsolute, warm)}
      ${series("skin", yAbsolute, skin)}
      ${daily && !values.some((point) => Number.isFinite(point.body)) ? dailyLine(data.daily_body, yAbsolute, warm, "body") : ""}
      ${daily ? dailyLine(data.daily_wrist, yWrist, cool, "wrist") : series("wrist", yWrist, cool, true)}
      <line id="temperature-cursor" y1="${top}" y2="${bottom}" stroke="var(--text-2)" opacity=".58" visibility="hidden"/>
      ${ticks.map(({px, tick}) => `<text x="${px}" y="180" text-anchor="middle" font-size="9" fill="var(--text-2)">${escapeHtml(tick)}</text>`).join("")}
    </svg>`;

    const svg = plot.querySelector("svg");
    let lastIndex = -2;
    function select(index, haptic) {
      if (index === lastIndex) return;
      lastIndex = index;
      const point = values[index];
      bodyReadout.textContent = formatAbsolute(point?.body ?? (daily && !values.some((p) => Number.isFinite(p.body)) ? data.daily_body : null));
      skinReadout.textContent = formatAbsolute(point?.skin);
      wristReadout.textContent = formatWrist(daily ? data.daily_wrist : point?.wrist);
      label.textContent = [point?.label || data.anchor_date, daily && wristValues.length ? "腕温虚线为当晚偏差" : ""].filter(Boolean).join(" · ");
      const cursor = $("temperature-cursor");
      if (!point) return;
      cursor.setAttribute("x1", x(point, index));
      cursor.setAttribute("x2", x(point, index));
      cursor.setAttribute("visibility", "visible");
      if (haptic) triggerHapticTick(8);
    }
    function scrub(event) {
      const rect = svg.getBoundingClientRect();
      const local = (event.clientX - rect.left) * width / rect.width;
      const closest = values.reduce((best, point, index) =>
        Math.abs(x(point, index) - local) < (best < 0 ? Infinity : Math.abs(x(values[best], best) - local))
          ? index : best, -1);
      select(closest, true);
    }
    svg.onpointerdown = (event) => { svg.setPointerCapture(event.pointerId); scrub(event); };
    svg.onpointermove = (event) => { if (svg.hasPointerCapture(event.pointerId)) scrub(event); };
    select(values.findLastIndex((point) => [point.body, point.skin, point.wrist].some(Number.isFinite)), false);
  }

  function ecgPreview(samples) {
    if (!samples?.length) return "";
    const peak = Math.max(.5, ...samples.map(Math.abs));
    const coordinates = samples.map((value, index) => `${index * 84 / Math.max(1, samples.length - 1)},${16 - value * 14 / peak}`);
    return `<svg class="ecg-preview" viewBox="0 0 84 32" aria-hidden="true">
      <polyline points="${coordinates.join(" ")}" fill="none" stroke="currentColor" stroke-width="1.2"/>
    </svg>`;
  }

  function renderEcgList(body, records) {
    const icon = `<span class="ecg-symbol">${appleCategoryIconSvg("ecg")}</span>`;
    const hasRecords = records.length > 0;
    body.innerHTML = `
      <header class="ecg-page-heading">
        ${icon}<div><h2 class="large-title">心电图</h2>
          ${hasRecords ? `<p class="card-note">${records.length} 条已同步记录</p>` : ""}</div>
      </header>`;
    if (!hasRecords) {
      body.insertAdjacentHTML("beforeend", `
        <section class="card ecg-empty">
          <h3 class="card-title">暂无心电图记录</h3>
          <p class="card-note">同步支持心电图的设备后，测量记录会显示在这里。</p>
          <button type="button" id="ecg-demo" class="liquid-pill pill-action-btn">查看示例波形</button>
        </section>`);
      $("ecg-demo").onclick = () => {
        const waveform = Array.from({ length: 15000 }, (_, index) => {
          const t = (index / 500) % .82;
          const wave = (center, width, height) => height * Math.exp(-((t - center) ** 2) / (2 * width ** 2));
          return wave(.12, .021, .12) + wave(.25, .012, -.14) + wave(.28, .013, 1.15) +
            wave(.32, .013, -.21) + wave(.52, .041, .31);
        });
        renderEcgRecord(body, { sample_rate_hz: 500, waveform_mv: waveform, classification: "示例波形",
          duration_s: 30, lead_count: 1, symptoms: [] }, true);
        window.scrollTo({ top: 0, behavior: "instant" });
      };
      return;
    }

    const months = new Map();
    records.forEach((row) => {
      const month = row.date.slice(0, 7);
      if (!months.has(month)) months.set(month, []);
      months.get(month).push(row);
    });
    for (const [month, rows] of months) {
      const [year, number] = month.split("-");
      body.insertAdjacentHTML("beforeend", `
        <section class="ecg-month-group" aria-label="${escapeHtml(month)}">
          <h3 class="ecg-section-label">${escapeHtml(year)} 年 ${Number(number)} 月</h3>
          <div class="card ecg-record-list">
            ${rows.map((row) => `
              <button type="button" class="ecg-list-row" data-ecg-id="${escapeHtml(row.start_ms)}">
                <span class="ecg-list-main"><strong>${escapeHtml(row.classification)}</strong>
                  <small>${escapeHtml(row.start_iso.slice(5, 16).replace("T", " "))}${row.avg_hr == null ? "" : ` · ${fmtNum(row.avg_hr, 0)} 次/分`}</small>
                </span>
                ${ecgPreview(row.preview_mv)}
                <span class="ecg-chevron" aria-hidden="true">›</span>
              </button>`).join("")}
          </div>
        </section>`);
    }
    body.querySelectorAll("[data-ecg-id]").forEach((button) => {
      button.onclick = () => openMetricDetail("ecg_record", { ecgId: button.dataset.ecgId, fromTab: detailState?.fromTab });
    });
  }

  const ECG_ALGO_DISCLAIMER = "基于单导联 R 波与 RR 间期特征的本地轻量算法分析，仅供参考，不构成医疗诊断。";

  function analyzeEcgWaveform(samples, sampleRateHz) {
    const res = (type, label, tone, summary, extra = {}) => ({
      type,
      label,
      tone,
      bpm: extra.bpm ?? null,
      beat_count: extra.beat_count ?? null,
      median_rr_ms: extra.median_rr_ms ?? null,
      cv_rr_pct: extra.cv_rr_pct ?? null,
      qrs_ms: extra.qrs_ms ?? null,
      premature_count: extra.premature_count ?? 0,
      summary,
      disclaimer: ECG_ALGO_DISCLAIMER,
    });
    const hz = Number(sampleRateHz);
    if (!Array.isArray(samples) || !samples.length || !Number.isFinite(hz) || hz < 100 || hz > 2000 || samples.length < Math.round(4 * hz)) {
      return res("signal_too_short", "采样过短 / 无法识别", "muted", "有效记录时长不足 4 秒，无法可靠识别节律。");
    }
    const quantile = (sorted, q) => {
      if (!sorted.length) return 0;
      if (sorted.length === 1) return sorted[0];
      const pos = Math.max(0, Math.min(1, q)) * (sorted.length - 1);
      const lo = Math.floor(pos);
      const hi = Math.min(sorted.length - 1, lo + 1);
      return sorted[lo] + (sorted[hi] - sorted[lo]) * (pos - lo);
    };
    const movingAvg = (arr, win) => {
      const len = arr.length;
      if (!len || win <= 1) return arr.slice();
      const half = win >> 1;
      const prefix = new Float64Array(len + 1);
      for (let i = 0; i < len; i++) prefix[i + 1] = prefix[i] + arr[i];
      const out = new Float64Array(len);
      for (let i = 0; i < len; i++) {
        const lo = i < half ? 0 : i - half;
        const hi = i + half + 1 > len ? len : i + half + 1;
        out[i] = (prefix[hi] - prefix[lo]) / (hi - lo);
      }
      return out;
    };

    const n = samples.length;
    const clean = new Float64Array(n);
    let badCount = 0;
    for (let i = 0; i < n; i++) {
      const v = samples[i];
      if (typeof v === "number" && Number.isFinite(v)) {
        clean[i] = v;
        if (Math.abs(v) > 4.5) badCount += 1;
      } else {
        badCount += 1;
      }
    }
    if (badCount / n > 0.10) {
      return res("poor_signal", "信号质量不佳", "warn", "检测到较多超量程或无效采样点，建议贴合电极后重测。");
    }

    const baseWin = Math.max(3, Math.round(0.20 * hz) | 1);
    const baseline = movingAvg(clean, baseWin);
    const hp = new Float64Array(n);
    for (let i = 0; i < n; i++) hp[i] = clean[i] - baseline[i];

    const edge = Math.min(n >> 2, Math.max(1, Math.round(0.25 * hz)));
    const limitHi = n - edge;
    let maxIntAmp = 0;
    for (let i = edge; i < limitHi; i++) {
      const a = Math.abs(hp[i]);
      if (a > maxIntAmp) maxIntAmp = a;
    }
    if (maxIntAmp < 0.08) {
      return res("poor_signal", "信号质量不佳", "warn", "波形幅值过弱或接近直线，未检测到有效心电信号。");
    }

    const lpWin = Math.max(1, Math.round(0.015 * hz) | 1);
    const smooth = movingAvg(hp, lpWin);
    const magD = new Float64Array(n);
    for (let i = 1; i < n; i++) {
      magD[i] = Math.abs(smooth[i] - smooth[i - 1]);
    }
    const intWin = Math.max(3, Math.round(0.10 * hz) | 1);
    const env = movingAvg(magD, intWin);

    const envInner = Array.from(env.subarray(edge, limitHi)).sort((a, b) => a - b);
    const medEnv = quantile(envInner, 0.50);
    const refEnv = quantile(envInner, 0.98);
    const thresh = Math.max(medEnv + 0.30 * (refEnv - medEnv), 0.28 * refEnv, 1e-5);

    const searchRad = Math.max(2, Math.round(0.08 * hz));
    const refrac = Math.max(10, Math.round(0.24 * hz));
    const rPeaks = [];
    for (let i = edge; i < limitHi; ) {
      if (env[i] < thresh) {
        i += 1;
        continue;
      }
      const segStart = i;
      let bestEnvIdx = i;
      let bestEnvVal = env[i];
      while (i < limitHi && env[i] >= thresh) {
        if (env[i] > bestEnvVal) {
          bestEnvVal = env[i];
          bestEnvIdx = i;
        }
        i += 1;
      }
      const winLo = Math.max(edge, Math.min(segStart, bestEnvIdx) - searchRad);
      const winHi = Math.min(limitHi - 1, Math.max(i - 1, bestEnvIdx) + searchRad);
      let rIdx = bestEnvIdx;
      let bestAmp = -1;
      for (let pos = winLo; pos <= winHi; pos++) {
        const a = Math.abs(hp[pos]);
        if (a > bestAmp) {
          bestAmp = a;
          rIdx = pos;
        }
      }
      if (!rPeaks.length || rIdx - rPeaks[rPeaks.length - 1] >= refrac) {
        rPeaks.push(rIdx);
      } else if (Math.abs(hp[rIdx]) > Math.abs(hp[rPeaks[rPeaks.length - 1]])) {
        rPeaks[rPeaks.length - 1] = rIdx;
      }
    }

    if (rPeaks.length < 4) {
      return res("inconclusive", "波形不明确 / 无法判定", "muted",
        `仅识别出 ${rPeaks.length} 个清晰 QRS 波峰，尚不足以判定节律类型。`,
        { beat_count: rPeaks.length });
    }

    const rawRr = [];
    const validRr = [];
    for (let k = 0; k < rPeaks.length - 1; k++) {
      const rr = (rPeaks[k + 1] - rPeaks[k]) * 1000 / hz;
      rawRr.push(rr);
      if (rr >= 240 && rr <= 2400) validRr.push(rr);
    }
    if (validRr.length < 3) {
      return res("inconclusive", "波形不明确 / 无法判定", "muted",
        "有效 RR 间期数量不足，无法稳定识别心律类型。",
        { beat_count: rPeaks.length });
    }

    const badRrRatio = (rawRr.length - validRr.length) / rawRr.length;
    const quietRad = Math.max(2, Math.round(0.12 * hz));
    let noiseSq = 0;
    let noiseN = 0;
    let peakPtr = 0;
    for (let pos = edge; pos < limitHi; pos++) {
      while (peakPtr < rPeaks.length && pos > rPeaks[peakPtr] + quietRad) peakPtr += 1;
      if (peakPtr < rPeaks.length && pos >= rPeaks[peakPtr] - quietRad && pos <= rPeaks[peakPtr] + quietRad) continue;
      noiseSq += hp[pos] * hp[pos];
      noiseN += 1;
    }
    const rAmps = rPeaks.map((p) => Math.abs(hp[p])).sort((a, b) => a - b);
    const medRAmp = quantile(rAmps, 0.50);
    const noiseRms = noiseN > 0 ? Math.sqrt(noiseSq / noiseN) : 0;
    if (badRrRatio > 0.30 || (noiseN >= hz && medRAmp > 0 && noiseRms > 0.45 * medRAmp)) {
      return res("poor_signal", "信号干扰较大 / 建议重测", "warn",
        "基线干扰或伪差较多，建议保持静止与干燥接触后重新采集。",
        { beat_count: rPeaks.length });
    }

    const sRr = validRr.slice().sort((a, b) => a - b);
    const medianRr = quantile(sRr, 0.50);
    const meanRr = validRr.reduce((acc, v) => acc + v, 0) / validRr.length;
    const stdRr = Math.sqrt(validRr.reduce((acc, v) => acc + (v - meanRr) ** 2, 0) / validRr.length);
    const cvRr = meanRr > 0 ? stdRr / meanRr : 0;
    const cvPct = Number((cvRr * 100).toFixed(1));
    const iqrRatio = medianRr > 0 ? (quantile(sRr, 0.75) - quantile(sRr, 0.25)) / medianRr : 0;
    const rangeRatio = medianRr > 0 ? (sRr[sRr.length - 1] - sRr[0]) / medianRr : 0;
    const diffs = [];
    for (let k = 0; k < validRr.length - 1; k++) diffs.push(Math.abs(validRr[k + 1] - validRr[k]));
    const rmssdRatio = diffs.length && medianRr > 0
      ? Math.sqrt(diffs.reduce((acc, d) => acc + d * d, 0) / diffs.length) / medianRr : 0;
    const irregularStepRatio = diffs.length && medianRr > 0
      ? diffs.filter((d) => d / medianRr > 0.15).length / diffs.length : 0;
    const bpm = medianRr > 0 ? Math.round(60000 / medianRr) : 0;
    const medianRrMs = Math.round(medianRr);

    const maxHalf = Math.max(3, Math.round(0.14 * hz));
    const beatQrs = rPeaks.map((p) => {
      const cutoff = 0.20 * Math.abs(hp[p]);
      let lo = p;
      while (lo > edge && p - lo < maxHalf && Math.abs(hp[lo - 1]) >= cutoff) lo -= 1;
      let hi = p;
      while (hi < limitHi - 1 && hi - p < maxHalf && Math.abs(hp[hi + 1]) >= cutoff) hi += 1;
      return Math.max(40, Math.min(220, (hi - lo) * 1000 / hz));
    });
    const medianQrs = Math.round(quantile(beatQrs.slice().sort((a, b) => a - b), 0.50));

    const tmplRad = Math.max(3, Math.round(0.06 * hz));
    const vecLen = tmplRad * 2 + 1;
    const beatVecs = rPeaks.map((p) => (p - tmplRad >= 0 && p + tmplRad < n ? hp.subarray(p - tmplRad, p + tmplRad + 1) : null));
    const validVecs = beatVecs.filter(Boolean);
    let tmpl = null;
    let tmplNorm = 0;
    if (validVecs.length) {
      tmpl = new Float64Array(vecLen);
      for (let k = 0; k < vecLen; k++) {
        tmpl[k] = quantile(validVecs.map((v) => v[k]).sort((a, b) => a - b), 0.50);
      }
      for (let k = 0; k < vecLen; k++) tmplNorm += tmpl[k] * tmpl[k];
      tmplNorm = Math.sqrt(tmplNorm);
    }
    const beatCorr = beatVecs.map((vec) => {
      if (!vec || !tmpl || tmplNorm <= 1e-9) return 1;
      let vecNorm = 0;
      let dot = 0;
      for (let k = 0; k < vecLen; k++) {
        vecNorm += vec[k] * vec[k];
        dot += vec[k] * tmpl[k];
      }
      vecNorm = Math.sqrt(vecNorm);
      return vecNorm <= 1e-9 ? 0 : dot / (vecNorm * tmplNorm);
    });

    let prematureCount = 0;
    let widePrematureCount = 0;
    const regularBaseline = iqrRatio < 0.14 && irregularStepRatio < 0.45;
    if (regularBaseline && medianRr > 0) {
      for (let idxRr = 0; idxRr < rawRr.length; idxRr++) {
        const rr = rawRr[idxRr];
        if (rr < 240 || rr > 2400) continue;
        if (rr < 0.80 * medianRr) {
          const nextRr = rawRr[idxRr + 1];
          const hasPause = idxRr + 1 < rawRr.length && nextRr >= 240 && nextRr <= 2400 && nextRr > 1.12 * medianRr;
          const bIdx = idxRr + 1;
          const beatAberrant = beatCorr[bIdx] < 0.72 || beatQrs[bIdx] >= 120 || beatQrs[bIdx] > 1.35 * medianQrs;
          if (hasPause || beatAberrant) {
            prematureCount += 1;
            if (beatAberrant) widePrematureCount += 1;
          }
        }
      }
    }

    const common = {
      bpm,
      beat_count: rPeaks.length,
      median_rr_ms: medianRrMs,
      cv_rr_pct: cvPct,
      qrs_ms: medianQrs,
      premature_count: prematureCount,
    };

    if (irregularStepRatio >= 0.45 && (cvRr >= 0.14 || rmssdRatio >= 0.18) && iqrRatio >= 0.12) {
      return res("afib_suspected", "疑似心房颤动（房颤）", "alert",
        `RR 间期呈现明显绝对不规整（节律变异 ${cvPct.toFixed(1)}%，相邻突变占比 ${Math.round(irregularStepRatio * 100)}%），提示房颤节律特征。`,
        common);
    }
    if (regularBaseline && prematureCount >= 1) {
      const isPvc = widePrematureCount >= 1;
      const desc = isPvc ? "伴畸形宽大 QRS 形态及代偿间歇" : "伴提前心搏及代偿间歇，QRS 形态与主导搏一致";
      return res("premature_beat", isPvc ? "疑似室性早搏（早搏）" : "疑似房性早搏（早搏）", "warn",
        `在规整基线心率（${bpm} 次/分）下检测到 ${prematureCount} 次提前搏动（${desc}）。`,
        common);
    }
    if (bpm >= 50 && bpm <= 100 && prematureCount === 0 && irregularStepRatio < 0.45 && (cvRr >= 0.10 || rangeRatio >= 0.22)) {
      return res("sinus_arrhythmia", "窦性心律不齐", "info",
        `心率 ${bpm} 次/分处于正常区间，RR 间期呈渐进周期性波动（变异度 ${cvPct.toFixed(1)}%），符合窦性心律不齐特征。`,
        common);
    }
    if (bpm < 50) {
      return res("sinus_bradycardia", "窦性心动过缓", bpm < 45 ? "warn" : "info",
        `识别平均心率约 ${bpm} 次/分（平均 RR ${medianRrMs} ms），节律规整，低于 50 次/分。`,
        common);
    }
    if (bpm > 100) {
      return res("sinus_tachycardia", "窦性心动过速", "warn",
        `识别平均心率约 ${bpm} 次/分（平均 RR ${medianRrMs} ms），节律规整，高于 100 次/分。`,
        common);
    }
    return res("sinus_rhythm", "窦性心律", "good",
      `心率 ${bpm} 次/分，RR 间期规整（变异度 ${cvPct.toFixed(1)}%），符合窦性心律特征。`,
      common);
  }

  function renderEcgRecord(body, record, example = false) {
    const samples = record.waveform_mv || [];
    const hz = Number(record.sample_rate_hz);
    const hasWave = samples.length > 0 && Number.isFinite(hz) && hz > 0;
    const analysis = hasWave ? (record.analysis || analyzeEcgWaveform(samples, hz)) : null;
    const dateLabel = (record.start_iso || "").slice(0, 16).replace("T", " ");
    const duration = record.duration_s ?? (hasWave ? samples.length / hz : null);
    const leadLabel = record.lead_count > 1 ? `${fmtNum(record.lead_count, 0)} 导联` : "I 导联";
    body.innerHTML = `
      ${example ? `<div class="ecg-example-bar">
        <span>示例 · 模拟数据</span>
        <button type="button" id="ecg-demo-back" class="text-link-btn">返回记录</button>
      </div>` : ""}
      <section class="card ecg-wave-card" aria-labelledby="ecg-wave-title">
        <div class="ecg-wave-head">
          <div><h2 class="card-title" id="ecg-wave-title">心电图波形</h2>
            <p class="card-note">${escapeHtml(dateLabel || (duration == null ? "" : `${fmtNum(duration, 0)} 秒记录`))}</p>
          </div>
          ${hasWave ? `<div class="ecg-zoom" role="group" aria-label="波形缩放">
            <button type="button" id="ecg-zoom-out" aria-label="缩小">−</button>
            <button type="button" id="ecg-zoom-in" aria-label="放大">+</button>
          </div>` : ""}
        </div>
        ${hasWave ? `
          <div class="ecg-grid-scroll" id="ecg-scroll" tabindex="0" aria-label="${escapeHtml(leadLabel)}波形">
            <div class="ecg-grid-track" id="ecg-track"><span id="ecg-cursor" hidden></span></div>
          </div>
          <div class="ecg-wave-footer"><span>${escapeHtml(leadLabel)} · 25 mm/s · 10 mm/mV</span>
            <output id="ecg-readout">0.00 s</output>
          </div>`
          : '<p class="card-note">这条记录没有可显示的波形。</p>'}
      </section>
      <section class="card ecg-result-card" aria-labelledby="ecg-result-title">
        <div class="ecg-result-heading">
          <span class="ecg-symbol">${appleCategoryIconSvg("ecg")}</span>
          <div><p class="ecg-section-label">${example ? "示例结果" : "记录结果"}</p>
            <h2 class="card-title" id="ecg-result-title">${escapeHtml(record.classification || "未提供分类")}</h2>
          </div>
          ${record.avg_hr == null ? "" : `<div class="ecg-result-rate"><strong>${fmtNum(record.avg_hr, 0)}</strong>
            <small>平均 · 次/分</small></div>`}
        </div>
        ${hasWave && !example ? '<button type="button" id="ecg-export-report" class="ecg-export-report">导出心电图报告 <span aria-hidden="true">›</span></button>' : ""}
      </section>
      ${analysis ? `<section class="card ecg-algo-card" aria-labelledby="ecg-algo-title">
        <div class="ecg-algo-head">
          <div class="ecg-algo-title-group">
            <div class="ecg-algo-kicker-row">
              <span class="ecg-algo-badge">波形算法识别</span>
              <span class="ecg-algo-dot tone-${escapeHtml(analysis.tone || "muted")}" aria-hidden="true"></span>
            </div>
            <h2 class="card-title ecg-algo-title" id="ecg-algo-title">${escapeHtml(analysis.label)}</h2>
          </div>
          ${analysis.bpm == null ? "" : `<div class="ecg-result-rate"><strong>${fmtNum(analysis.bpm, 0)}</strong>
            <small>识别 · 次/分</small></div>`}
        </div>
        ${analysis.beat_count != null ? `<div class="ecg-algo-grid">
          <div class="ecg-algo-stat"><span>检测心拍</span><strong>${fmtNum(analysis.beat_count, 0)} 次</strong></div>
          <div class="ecg-algo-stat"><span>平均 RR</span><strong>${analysis.median_rr_ms == null ? "—" : `${fmtNum(analysis.median_rr_ms, 0)} ms`}</strong></div>
          <div class="ecg-algo-stat"><span>节律变异</span><strong>${analysis.cv_rr_pct == null ? "—" : `${fmtNum(analysis.cv_rr_pct, 1)}%`}</strong></div>
          <div class="ecg-algo-stat"><span>${analysis.premature_count > 0 ? "早搏检出" : "QRS 宽度"}</span><strong>${analysis.premature_count > 0 ? `${fmtNum(analysis.premature_count, 0)} 次` : (analysis.qrs_ms == null ? "—" : `${fmtNum(analysis.qrs_ms, 0)} ms`)}</strong></div>
        </div>` : ""}
        <p class="ecg-algo-summary">${escapeHtml(analysis.summary || "")}</p>
        <p class="ecg-algo-disclaimer">${escapeHtml(analysis.disclaimer || "")}</p>
      </section>` : ""}
      ${example ? "" : `<section class="card ecg-details-card"><h2 class="card-title">记录详情</h2>
        <div class="kv-row"><span class="kv-k">记录时间</span><span class="kv-v">${escapeHtml(dateLabel || "—")}</span></div>
        <div class="kv-row"><span class="kv-k">时长</span><span class="kv-v">${duration == null ? "—" : `${fmtNum(duration, 0)} 秒`}</span></div>
        <div class="kv-row"><span class="kv-k">症状</span><span class="kv-v">${escapeHtml((record.symptoms || []).join("、") || "无记录")}</span></div>
      </section>`}`;
    if (example) $("ecg-demo-back").onclick = () => renderEcgList(body, []);
    if (!hasWave) return;

    const scroll = $("ecg-scroll");
    const track = $("ecg-track");
    const readout = $("ecg-readout");
    let zoom = 1;
    let cursor = null;
    let programmaticScroll = false;
    let lastDragAt = -Infinity;
    let lastTouchTapAt = -Infinity;
    const totalDuration = samples.length / hz;
    const pixelsPerSecond = () => 25 * (96 / 25.4) * zoom;
    const marker = $("ecg-cursor");
    const tiles = new Map();
    const tileWidth = 512;
    let totalWidth = 0;
    function updateViewportReadout() {
      if (!readout) return;
      const pps = pixelsPerSecond();
      const startSec = Math.max(0, Math.min(totalDuration, scroll.scrollLeft / pps));
      const viewW = scroll.clientWidth;
      if (viewW > 0) {
        const endSec = Math.max(startSec, Math.min(totalDuration, (scroll.scrollLeft + viewW) / pps));
        readout.textContent = `${startSec.toFixed(2)} – ${endSec.toFixed(2)} s`;
      } else {
        readout.textContent = `${startSec.toFixed(2)} s`;
      }
    }
    function hideCursor() {
      if (cursor === null && marker.hidden) return;
      cursor = null;
      marker.hidden = true;
      updateViewportReadout();
    }
    function moveCursor() {
      if (cursor === null) {
        marker.hidden = true;
        return;
      }
      marker.hidden = false;
      marker.style.transform = `translateX(${cursor / hz * pixelsPerSecond()}px)`;
    }
    function fillTiles() {
      // Each tile stays in waveform coordinates. While scrolling, the WebView
      // moves existing pixels and we only paint tiles entering the buffer.
      const viewportWidth = scroll.clientWidth || 320;
      const visibleStart = Math.floor(scroll.scrollLeft / tileWidth);
      const visibleEnd = Math.floor((scroll.scrollLeft + viewportWidth) / tileWidth);
      const first = Math.max(0, visibleStart - 2);
      const last = Math.min(Math.ceil(totalWidth / tileWidth) - 1, visibleEnd + 2);
      for (let index = first; index <= last; index++) {
        if (tiles.has(index)) continue;
        const start = index * tileWidth;
        const tile = document.createElement("canvas");
        tile.setAttribute("aria-hidden", "true");
        tile.style.left = `${start}px`;
        drawEcgWaveform(tile, samples, hz, zoom, false, {
          start,
          width: Math.min(tileWidth, totalWidth - start),
        });
        track.insertBefore(tile, marker);
        tiles.set(index, tile);
      }
      for (const [index, tile] of tiles) {
        if (index >= first && index <= last) continue;
        tiles.delete(index);
        tile.remove();
      }
    }

    function drawTrack(centerSeconds = null) {
      totalWidth = Math.ceil(samples.length / hz * pixelsPerSecond());
      track.style.width = `${totalWidth}px`;
      track.style.height = `${Math.round(50 * 96 / 25.4 * zoom) + 23}px`;
      if (centerSeconds !== null) {
        const maxLeft = Math.max(0, totalWidth - scroll.clientWidth);
        const nextLeft = Math.max(0, Math.min(maxLeft, centerSeconds * pixelsPerSecond() - scroll.clientWidth / 2));
        programmaticScroll = true;
        scroll.scrollLeft = nextLeft;
        requestAnimationFrame(() => { programmaticScroll = false; });
      }
      for (const tile of tiles.values()) tile.remove();
      tiles.clear();
      fillTiles();
      moveCursor();
      if (cursor === null) updateViewportReadout();
    }
    drawTrack();

    function changeZoom(next) {
      const nextZoom = Math.max(.75, Math.min(2.5, next));
      if (nextZoom === zoom) return;
      const middle = (scroll.scrollLeft + scroll.clientWidth / 2) / pixelsPerSecond();
      zoom = nextZoom;
      drawTrack(middle);
    }
    $("ecg-zoom-in").onclick = () => changeZoom(zoom * 1.25);
    $("ecg-zoom-out").onclick = () => changeZoom(zoom / 1.25);
    function read(event, haptic = false) {
      const rect = scroll.getBoundingClientRect();
      const x = event.clientX - rect.left - scroll.clientLeft + scroll.scrollLeft;
      const index = Math.min(samples.length - 1, Math.max(0, Math.round(x / pixelsPerSecond() * hz)));
      if (readout) readout.textContent = `${(index / hz).toFixed(2)} s · ${samples[index].toFixed(3)} mV`;
      const changed = cursor !== index || marker.hidden;
      cursor = index;
      moveCursor();
      if (haptic && changed) triggerHapticTick(6);
    }
    let redrawFrame = 0;
    scroll.addEventListener("scroll", () => {
      if (!programmaticScroll) {
        lastDragAt = performance.now();
        hideCursor();
      }
      if (redrawFrame) return;
      redrawFrame = requestAnimationFrame(() => {
        redrawFrame = 0;
        if (!track.isConnected) return;
        fillTiles();
        if (cursor === null) updateViewportReadout();
      });
    }, { passive: true });
    track.onclick = (event) => {
      const now = performance.now();
      if (now - lastTouchTapAt < 450 || now - lastDragAt < 350) return;
      read(event, true);
    };
    const pinchDistance = (touches) => Math.hypot(
      touches[0].clientX - touches[1].clientX, touches[0].clientY - touches[1].clientY);
    let pinch = null;
    let tap = null;
    scroll.addEventListener("touchstart", (event) => {
      if (event.touches.length === 2) {
        tap = null;
        pinch = { distance: pinchDistance(event.touches), zoom };
        lastDragAt = performance.now();
        hideCursor();
        return;
      }
      if (event.touches.length === 1) {
        const pt = event.changedTouches[0] || event.touches[0];
        if (pt) {
          tap = { id: pt.identifier, x: pt.clientX, y: pt.clientY, scrollLeft: scroll.scrollLeft, moved: false };
        }
      }
    }, { passive: true });
    scroll.addEventListener("touchmove", (event) => {
      if (pinch && event.touches.length === 2 && pinch.distance > 0) {
        lastDragAt = performance.now();
        hideCursor();
        const zoomTo = pinch.zoom * pinchDistance(event.touches) / pinch.distance;
        if (Math.abs(zoom - zoomTo) >= .035) changeZoom(zoomTo);
        return;
      }
      if (tap) {
        for (const pt of event.changedTouches) {
          if (pt.identifier !== tap.id) continue;
          if (Math.hypot(pt.clientX - tap.x, pt.clientY - tap.y) > 8 || Math.abs(scroll.scrollLeft - tap.scrollLeft) > 2) {
            tap.moved = true;
            lastDragAt = performance.now();
            hideCursor();
          }
          break;
        }
      }
    }, { passive: true });
    scroll.addEventListener("touchend", (event) => {
      if (event.touches.length < 2) pinch = null;
      if (tap) {
        for (const pt of event.changedTouches) {
          if (pt.identifier !== tap.id) continue;
          const curTap = tap;
          tap = null;
          if (!curTap.moved && Math.abs(scroll.scrollLeft - curTap.scrollLeft) <= 2) {
            lastTouchTapAt = performance.now();
            read(pt, true);
          } else if (curTap.moved) {
            lastDragAt = performance.now();
          }
          break;
        }
      }
    }, { passive: true });
    scroll.addEventListener("touchcancel", () => {
      pinch = null;
      tap = null;
    }, { passive: true });
    const exportButton = $("ecg-export-report");
    if (exportButton) exportButton.onclick = () => openGlassSelectSheet({
      title: "导出心电图报告",
      options: [
        { value: "PDF", label: "PDF", meta: "适合阅读与打印的波形报告" },
        { value: "PNG", label: "PNG", meta: "完整波形图片" },
        { value: "CSV", label: "CSV", meta: "时间与电压采样值" },
      ],
      onSelect: (format) => {
        const exportCanvas = document.createElement("canvas");
        if (format !== "CSV") drawEcgWaveform(exportCanvas, samples, hz, 1, true);
        window.__panelNative?.exportEcg?.(String(record.archive_id ?? record.start_ms), format,
          format === "CSV" ? "" : exportCanvas.toDataURL("image/png").split(",")[1]);
      },
    });
  }

  function drawEcgWaveform(canvas, samples, hz, zoom, forExport = false, viewport = null) {
    const mm = 96 / 25.4 * zoom;
    const sec = mm * 25;
    const width = viewport?.width || Math.ceil(samples.length / hz * sec);
    const start = viewport?.start || 0;
    const height = Math.round(mm * 50);
    const dpr = Math.min(devicePixelRatio || 1, 2, 6144 / width);
    const pixelWidth = Math.max(1, Math.round(width * dpr));
    const axisHeight = forExport ? 0 : 23;
    const pixelHeight = Math.max(1, Math.round((height + axisHeight) * dpr));
    if (canvas.width !== pixelWidth) canvas.width = pixelWidth;
    if (canvas.height !== pixelHeight) canvas.height = pixelHeight;
    canvas.style.width = `${width}px`;
    canvas.style.height = `${height + axisHeight}px`;
    const ctx = canvas.getContext("2d");
    if (!ctx) return;
    ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
    const dark = !forExport && getTheme() === "dark";
    ctx.fillStyle = forExport ? "#fff8fa" : dark ? "#171a23" : "#fffafb";
    ctx.fillRect(0, 0, width, height + axisHeight);
    for (const major of [false, true]) {
      const gap = mm * (major ? 5 : 1);
      ctx.strokeStyle = major ? (dark ? "#4b3440" : "#e8c5d0") : (dark ? "#292632" : "#f6e2e8");
      ctx.lineWidth = major ? 1 : .6;
      ctx.beginPath();
      for (let x = -(start % gap); x < width; x += gap) { ctx.moveTo(x, 0); ctx.lineTo(x, height); }
      for (let y = 0; y < height; y += gap) { ctx.moveTo(0, y); ctx.lineTo(width, y); }
      ctx.stroke();
    }
    ctx.save();
    ctx.beginPath();
    ctx.rect(0, 0, width, height);
    ctx.clip();
    ctx.strokeStyle = forExport ? "#592131" : dark ? "#ff6c8e" : "#d62654";
    ctx.lineWidth = 1.55;
    ctx.beginPath();
    const first = Math.max(0, Math.floor(start / sec * hz));
    const last = Math.min(samples.length - 1, Math.ceil((start + width) / sec * hz));
    for (let index = first; index <= last; index++) {
      const x = index / hz * sec - start;
      const y = height / 2 - samples[index] * mm * 10;
      if (index === first) ctx.moveTo(x, y); else ctx.lineTo(x, y);
    }
    ctx.stroke();
    ctx.restore();
    if (axisHeight) {
      ctx.fillStyle = dark ? "#aaa4b5" : "#726473";
      ctx.font = "11px system-ui";
      ctx.textBaseline = "middle";
      for (let index = Math.max(0, Math.floor(start / sec)); index * sec < start + width; index++) {
        const x = index * sec - start;
        ctx.fillRect(x, height, 1, 4);
        ctx.fillText(`${index} s`, x + 3, height + 13);
      }
    }
  }

  function queueContextualMetricPreloads(data, navDir) {
    if (!data?.metric || RESEARCH_PANELS[data.metric] || navDir === "resize" || !detailState) return;
    if (data.metric === "ecg") {
      queueEcgRecordPreloads(data.records || [], 4, true);
      return;
    }
    if (data.metric === "ecg_record") return;
    if (data.metric === "body_composition") {
      for (const id of [data.previous?.start_ms, data.next_start_ms]) {
        if (id != null) queueMetricPreload(data.metric, "W", { bodyCompId: id, high: true });
      }
      return;
    }
    const anchorOrEmpty = data.anchor_date || detailState.endDate || "";
    if (data.prev_end) {
      queueMetricPreload(data.metric, data.scope, { endDate: data.prev_end });
    }
    const adjScopes = data.scope === "D" ? ["W"] : data.scope === "W" ? ["D", "M"] : data.scope === "M" ? ["W", "6M"] : [];
    adjScopes.forEach((sc) => queueMetricPreload(data.metric, sc, { endDate: anchorOrEmpty }));
    if (data.metric === "heart_rate" && data.latest_ecg?.start_ms != null) {
      queueMetricPreload("ecg", "W", { endDate: "" });
    }
  }

  // Body scale overview and detail
  let bodyWeightUnitOverride = null;
  function bodyWeightUnit() {
    if (bodyWeightUnitOverride) return bodyWeightUnitOverride;
    try {
      if (localStorage.getItem("health-body-weight-unit") === "kg") return "kg";
    } catch {}
    return "斤";
  }

  function bodyMassValue(kg, unit) {
    return kg == null ? null : kg * (unit === "斤" ? 2 : 1);
  }

  function formatBodyWeight(kg, unit) {
    return fmtNum(bodyMassValue(kg, unit), unit === "斤" ? 1 : 2);
  }

  function bodyCompositionCard(data) {
    const summary = data.body_composition;
    if (!summary) return null;
    const unit = bodyWeightUnit();
    const value = formatBodyWeight(summary.weight_kg, unit);
    const meta = METRIC_META.body_composition;
    const labels = [
      summary.body_fat_pct != null ? `脂肪率 ${fmtNum(summary.body_fat_pct, 1)}%` : "",
      summary.body_score != null ? `得分 ${fmtNum(summary.body_score, 0)}` : "",
    ].filter(Boolean);
    return {
      metric: "body_composition", scope: "W", title: meta.title, color: meta.colorVar,
      dateLabel: fmtRelDate(summary.date, data.window?.end_date), value, unit,
      valueHtml: fmtSplitValHtml(value, unit), sub: labels.join(" · "), subTop: labels.join(" · "),
      svg: renderAppleHollowLineMiniSvg(summary.series, meta.colorVar, 14),
    };
  }

  function updateBodyCompositionEntryUnits(unit) {
    const kg = overviewCache?.body_composition?.weight_kg;
    if (kg == null) return;
    const value = formatBodyWeight(kg, unit);
    document.querySelectorAll('[data-metric="body_composition"]').forEach((card) => {
      const amount = card.querySelector(".metric-num-row, .ah-val-row");
      if (amount) amount.innerHTML = fmtSplitValHtml(value, unit);
      const groupedValue = card.querySelector(".grouped-val");
      if (groupedValue) groupedValue.textContent = `${value} ${unit}`;
    });
  }

  function bodyMeasurementDate(stamp, includeYear = false) {
    const [date, time] = String(stamp).split("T");
    const [year, month, day] = date.split("-").map(Number);
    const weekday = new Date(Date.UTC(year, month - 1, day)).getUTCDay();
    return `${includeYear ? `${year}年` : ""}${month}月${day}日周${"日一二三四五六"[weekday]} ${time?.slice(0, 5) || ""}`;
  }

  function bodyDeltaHtml(deltaKg, unit, digits) {
    if (deltaKg == null) return "";
    const delta = bodyMassValue(deltaKg, unit);
    const direction = delta > 0 ? "rise" : delta < 0 ? "fall" : "flat";
    const arrow = delta > 0 ? "↑" : delta < 0 ? "↓" : "–";
    return `<span class="bc-delta bc-${direction}"><span aria-hidden="true">${arrow}</span> ${fmtNum(Math.abs(delta), digits)}</span>`;
  }

  function bodyMetricTile(metric, unit) {
    const displayUnit = metric.unit === "kg" ? unit : metric.unit;
    const value = metric.display_value ?? metric.value;
    const reading = typeof value === "string" ? value :
      value == null ? "—" : fmtNum(metric.unit === "kg" ? bodyMassValue(value, unit) : value, metric.digits);
    const delta = bodyDeltaHtml(metric.delta_kg, unit, unit === "斤" ? 1 : 2);
    return `
      <div class="card bc-metric-tile" data-bc-metric="${metric.key}">
        <div class="bc-tile-label">${escapeHtml(metric.label)}</div>
        <div class="bc-tile-reading">
          <strong>${escapeHtml(reading)}</strong>
          ${value != null && displayUnit ? `<span class="bc-unit">${escapeHtml(displayUnit)}</span>` : ""}
          ${delta}
        </div>
        ${metric.status_label ? `<span class="bc-tone bc-${metric.status_tone}">${escapeHtml(metric.status_label)}</span>` : ""}
      </div>`;
  }

  function renderBodyCompositionDonut(data, unit) {
    const parts = data.composition;
    const total = parts.reduce((sum, part) => sum + (part.mass_kg || 0), 0);
    if (!total) return "";
    const scale = Math.max(total, data.record.weight_kg);
    let offset = 0;
    const segments = parts.map((part) => {
      const size = 100 * part.mass_kg / scale;
      if (size <= 0) return "";
      const gap = Math.min(3.3, size * .8);
      const ring = `<circle class="bc-part-${part.key}" cx="64" cy="64" r="50" pathLength="100"
        stroke-dasharray="${(size - gap).toFixed(3)} 100" stroke-dashoffset="${(-offset - gap / 2).toFixed(3)}"/>`;
      offset += size;
      return ring;
    }).join("");
    return `
      <section class="card bc-comp-card">
        <h2>人体成分</h2>
        <div class="bc-comp-body">
          <svg class="bc-donut" viewBox="0 0 128 128" role="img" aria-label="人体成分环形图">
            <g transform="rotate(-90 64 64)" fill="none" stroke-width="9" stroke-linecap="round">
              <circle cx="64" cy="64" r="50" stroke="var(--border)"/>
              ${segments}
            </g>
            <text x="64" y="59" class="bc-donut-caption">体重</text>
            <text x="64" y="77" class="bc-donut-total">${formatBodyWeight(data.record.weight_kg, unit)}</text>
          </svg>
          <dl class="bc-comp-legend">
            ${parts.map((part) => {
              const mass = unit === "斤" ? part.display_jin : part.mass_kg;
              return `<div><dt><i class="bc-dot bc-part-${part.key}"></i>${escapeHtml(part.label)}</dt>
                <dd>${mass == null ? "—" : fmtNum(mass, 2)}</dd></div>`;
            }).join("")}
          </dl>
        </div>
        <p class="bc-caption">组成（${unit}）＝ 水分 ＋ 蛋白质 ＋ 脂肪量 ＋ 骨盐量</p>
      </section>`;
  }

  const BODY_SEGMENT_ART = {
    right_arm: { line: "M126 56 L114 46 H14", x: 14, y: 40 },
    left_arm: { line: "M194 56 L206 46 H306", x: 306, y: 40, mirror: true },
    trunk: { line: "M138 96 H14", x: 14, y: 90 },
    right_leg: { line: "M138 158 L122 170 H14", x: 14, y: 164 },
    left_leg: { line: "M182 158 L198 170 H306", x: 306, y: 164, mirror: true },
  };

  function renderBodySegments(kind, data, unit) {
    const isFat = kind === "fat";
    const title = isFat ? "脂肪" : "骨骼肌";
    const parts = data.segments[kind];
    if (!parts.some((part) => part.mass_kg != null)) return "";
    const total = isFat ? data.record.fat_mass_kg : data.record.skeletal_muscle_kg;
    const mass = unit === "斤" && isFat ? data.segments.fat_total_display_jin : bodyMassValue(total, unit);
    const valueOf = (part) => unit === "斤" ? part.display_jin : part.mass_kg;
    const anatomy = window.BODY_ANATOMY_PATHS || {};
    const pathGroup = (paths, cls) =>
      `<g class="${cls}">${(paths || []).map((d) => `<path d="${d}"/>`).join("")}</g>`;
    const segmentGroups = parts.map((part) =>
      pathGroup(anatomy[part.key], `bc-anat-seg bc-${part.status_tone || "unknown"}`)
    ).join("");
    const callouts = parts.map((part) => {
      const { line, x, y, mirror } = BODY_SEGMENT_ART[part.key];
      const value = valueOf(part);
      return `<g text-anchor="${mirror ? "end" : "start"}">
        <path class="bc-callout-line" d="${line}"/>
        <text class="bc-callout-label" x="${x}" y="${y}">${escapeHtml(part.label)}</text>
        <text class="bc-callout-value" x="${x}" y="${y + 21}">${value == null ? "—" : fmtNum(value, 1)}</text>
      </g>`;
    }).join("");
    const description = parts.map((part) => {
      const value = valueOf(part);
      return value == null ? `${part.label}无记录` :
        `${part.label} ${fmtNum(value, 1)} ${unit} ${part.status_label || ""}`;
    }).join("，");
    return `
      <section class="card bc-segment-card">
        <h2>${title}${mass == null ? "" : ` <span class="bc-segment-total">${fmtNum(mass, 1)} ${unit}</span>`}</h2>
        <svg class="bc-segment-figure" viewBox="0 0 320 226" role="img" aria-label="${escapeHtml(`${title}分布，${description}`)}">
          ${callouts}
          <g transform="translate(101.6 -4.1) scale(0.1613)">
            ${anatomy.outline ? `<path class="bc-anat-outline" d="${anatomy.outline}"/>` : ""}
            ${pathGroup(anatomy.head, "bc-anat-head")}
            ${segmentGroups}
          </g>
        </svg>
        <div class="bc-legend">
          <span><i class="bc-dot bc-low"></i>偏低</span>
          <span><i class="bc-dot bc-normal"></i>标准</span>
          <span><i class="bc-dot bc-high"></i>偏高</span>
        </div>
      </section>`;
  }

  function renderBodyPeerComparison(rows, unit) {
    if (!rows.length) return "";
    const bar = (value, position, className, format) => {
      if (value == null) return '<span class="bc-peer-no-value">—</span>';
      return `<span class="bc-peer-bar ${className}" style="--bc-bar-width:${(position * 100).toFixed(2)}%">${format(value)}</span>`;
    };
    return `
      <section class="card bc-peer-card">
        <h2>同龄人对比</h2>
        <div class="bc-peer-grid">
          <span class="bc-peer-heading">指标</span>
          <div class="bc-peer-zones"><span>偏低</span><span>标准</span><span>偏高</span></div>
          ${rows.map((row) => {
            const format = (value) => fmtNum(row.unit === "kg" ? bodyMassValue(value, unit) : value, 1);
            const displayUnit = row.unit === "kg" ? unit : row.unit;
            return `<div class="bc-peer-label">${escapeHtml(row.label)}
              ${displayUnit ? `<small>${escapeHtml(displayUnit)}</small>` : ""}</div>
              <div class="bc-peer-bars" aria-label="${escapeHtml(row.label)}，当前值 ${row.current == null ? "无记录" : format(row.current)}，平均值 ${row.average == null ? "无参考值" : format(row.average)}">
                ${bar(row.current, row.current_position, "bc-peer-current", format)}
                ${bar(row.average, row.average_position, "bc-peer-average", format)}
              </div>`;
          }).join("")}
        </div>
        <div class="bc-legend"><span><i class="bc-dot bc-peer-current"></i>当前值</span>
          <span><i class="bc-dot bc-peer-average"></i>平均值</span></div>
        <p class="bc-caption">平均值按年龄、性别及身高估算</p>
      </section>`;
  }

  const BODY_TREND_SERIES = [
    { key: "weight_kg", label: "体重", color: "var(--bc-accent)" },
    { key: "body_fat_pct", label: "脂肪率", color: "var(--bc-fat)" },
    { key: "skeletal_muscle_kg", label: "骨骼肌量", color: "var(--bc-normal)" },
  ];

  function renderBodyTrendChart(container, data, unit, series) {
    container.closest(".bc-trend-card").style.setProperty("--metric-label", series.color);
    const displayUnit = series.key === "body_fat_pct" ? "%" : unit;
    const points = [...data.trend_history].reverse().filter((row) => row[series.key] != null).map((row) => ({
      ...row, value: displayUnit === "%" ? row[series.key] : bodyMassValue(row[series.key], unit),
    }));
    if (!points.length) {
      container.innerHTML = '<p class="card-note">这个时间段没有该指标的记录。</p>';
      return;
    }
    const [low, high, ticks] = niceBounds(points.map((point) => point.value), 0, 100);
    const tickDigits = ticks.some((value) => Math.abs(value * 10 - Math.round(value * 10)) > .001) ? 2 : 1;
    const chartWidth = 344;
    const left = 8, right = 299, top = 10, bottom = 117;
    const timeStart = points[0].start_ms;
    const timeSpan = points.at(-1).start_ms - timeStart;
    const xAt = (timestamp) => timeSpan ? left + (timestamp - timeStart) / timeSpan * (right - left) : (left + right) / 2;
    const yAt = (v) => bottom - (v - low) / (high - low) * (bottom - top);
    for (const point of points) {
      point.x = xAt(point.start_ms);
      point.y = yAt(point.value);
    }
    const dates = timeSpan ? [
      { point: points[0], anchor: "start" }, { point: points.at(-1), anchor: "end" },
    ] : [{ point: points[0], anchor: "middle" }];
    const path = buildSmoothSvgPath(points, .15);
    const area = points.length > 1 ? `<path d="${path} L${points.at(-1).x} ${bottom} L${points[0].x} ${bottom} Z"
      fill="${series.color}" fill-opacity=".10"/>` : "";
    container.innerHTML = `
      <div class="bc-trend-readout">
        <div class="scrub-main-row"><strong class="scrub-value" data-bc-trend-value></strong><span class="scrub-unit">${displayUnit}</span></div>
        <span class="bc-caption" data-bc-trend-date></span>
      </div>
      <div class="svg-chart-wrap">
        <svg class="apple-svg-chart" viewBox="0 0 ${chartWidth} 140" role="img" tabindex="0"
             aria-label="${series.label}历史趋势，可用方向键选择记录">
          ${ticks.map((tick) => `<line x1="${left}" x2="${right}" y1="${yAt(tick)}" y2="${yAt(tick)}" stroke="var(--chart-grid)"/>
            <text x="${chartWidth - 3}" y="${yAt(tick) + 3.5}" text-anchor="end">${fmtNum(tick, tickDigits)}</text>`).join("")}
          ${dates.map(({ point, anchor }) => `<text x="${point.x}" y="136" text-anchor="${anchor}">${escapeHtml(point.date.slice(5))}</text>`).join("")}
          ${area}
          <path d="${path}" fill="none" stroke="${series.color}" stroke-width="2.2" stroke-linecap="round"/>
          ${points.map((point) => `<circle cx="${point.x}" cy="${point.y}" r="2.2" fill="${series.color}"/>`).join("")}
          <g class="scrub-cursor-line"><line y1="${top}" y2="${bottom}" stroke="var(--text-3)" stroke-width="1.3"/></g>
          <circle data-bc-trend-dot r="4.5" fill="${series.color}" stroke="var(--surface-solid)" stroke-width="1.5"/>
        </svg>
      </div>
      <div class="bc-trend-footer">
        <span class="bc-caption">长按并拖动查看读数</span>
        <button type="button" class="liquid-pill bc-control" data-bc-trend-open>查看此记录</button>
      </div>`;
    const svg = container.querySelector("svg");
    const cursor = svg.querySelector(".scrub-cursor-line");
    const dot = svg.querySelector("[data-bc-trend-dot]");
    const readout = container.querySelector("[data-bc-trend-value]");
    const readoutDate = container.querySelector("[data-bc-trend-date]");
    const openButton = container.querySelector("[data-bc-trend-open]");
    let picked = points.find((point) => point.start_ms === data.record.start_ms) || points.at(-1);
    const show = (point) => {
      picked = point;
      cursor.setAttribute("transform", `translate(${point.x},0)`);
      dot.setAttribute("cx", point.x);
      dot.setAttribute("cy", point.y);
      readout.textContent = series.key === "weight_kg" ? formatBodyWeight(point.weight_kg, unit) : fmtNum(point.value, 1);
      readoutDate.textContent = bodyMeasurementDate(point.ts_iso);
      openButton.disabled = point.start_ms === data.record.start_ms;
    };
    show(picked);
    bindChartScrubGesture(svg, (clientX, pointer) => {
      const box = svg.getBoundingClientRect();
      if (!box.width) return;
      const x = (clientX - box.left) * chartWidth / box.width;
      const nearest = points.reduce((best, point) => Math.abs(point.x - x) < Math.abs(best.x - x) ? point : best);
      if (nearest !== picked && pointer === "touch") triggerHapticTick(8);
      show(nearest);
    }, () => {});
    svg.addEventListener("keydown", (event) => {
      if (!["ArrowLeft", "ArrowRight", "Home", "End"].includes(event.key)) return;
      event.preventDefault();
      const index = points.indexOf(picked);
      const next = { ArrowLeft: Math.max(0, index - 1), ArrowRight: Math.min(points.length - 1, index + 1),
        Home: 0, End: points.length - 1 }[event.key];
      show(points[next]);
    });
    openButton.onclick = () => selectBodyMeasurement(picked.start_ms);
  }

  async function selectBodyMeasurement(id, focusControl) {
    const state = detailState;
    if (state?.metric !== "body_composition" || id === detailDataCache?.record?.start_ms) return;
    const request = ++metricRequest;
    const status = () => $("metric-detail-body")?.querySelector(".bc-load-status");
    if (status()) status().textContent = "正在载入记录…";
    try {
      const data = await fetchMetricData({ ...state, bodyCompId: id });
      if (state !== detailState || request !== metricRequest) return;
      state.bodyCompId = id;
      detailDataCache = data;
      navigationRoute.metricOptions = { ...navigationRoute.metricOptions, bodyCompId: id };
      history.replaceState({ healthSession: navigationSession, route: navigationRoute }, "");
      renderMetricDetailScreen(data, "crossfade");
      if (focusControl) $("metric-detail-body").querySelector(`[data-bc-action="${focusControl}"]`)?.focus({ preventScroll: true });
    } catch {
      if (state === detailState && request === metricRequest && status()) {
        status().textContent = "暂时无法载入这条记录，请重试。";
      }
    }
  }

  function openBodyMeasurementHistory(data, unit) {
    const state = detailState;
    const showPage = (page, previousPages) => {
      if (state !== detailState || data !== detailDataCache) return;
      const options = page.history.map((row) => ({
        value: row.start_ms, label: bodyMeasurementDate(row.ts_iso, true),
        meta: `${formatBodyWeight(row.weight_kg, unit)} ${unit}`,
      }));
      if (previousPages.length) options.unshift({ value: "newer", label: "查看较新的记录 ↑" });
      if (page.history_before) options.push({ value: "older", label: "查看更多早期记录 ↓" });
      openGlassSelectSheet({
        title: "历史称重记录", subtitle: `共 ${data.total_count} 条`, options, value: data.record.start_ms,
        onSelect: async (choice) => {
          if (state !== detailState || data !== detailDataCache) return;
          if (choice === "newer") {
            showPage(previousPages.at(-1), previousPages.slice(0, -1));
          } else if (choice === "older") {
            try {
              const next = await apiJson(`/api/v1/dashboard/body-composition?before=${page.history_before}`);
              showPage(next, [...previousPages, page]);
            } catch {
              const status = $("metric-detail-body")?.querySelector(".bc-load-status");
              if (state === detailState && status) status.textContent = "暂时无法载入更早的记录，请重试。";
            }
          } else {
            selectBodyMeasurement(choice, "history");
          }
        },
      });
      $("glass-select-list").scrollTop = 0;
    };
    showPage(data, []);
  }

  function renderBodyCompositionDetail(body, data) {
    body.dataset.mountedMetric = data.metric;
    if (!data.record) {
      body.innerHTML = '<div class="card"><p class="card-note">暂无身体测量记录</p></div>';
      return;
    }
    const record = data.record;
    const unit = bodyWeightUnit();
    const delta = bodyDeltaHtml(data.previous?.weight_delta_kg, unit, 2);
    const seriesKey = detailState?.bodyTrendKey || "weight_kg";
    renderWithGlassSegments(body, `
      <div class="bc-detail">
        <div class="bc-toolbar">
          <button type="button" class="liquid-pill bc-control bc-history" data-bc-action="history" aria-haspopup="dialog">
            <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" aria-hidden="true">
              <circle cx="12" cy="12" r="8.5"/><path d="M12 7v5l3 2"/>
            </svg>
            <time datetime="${escapeHtml(record.ts_iso)}">${escapeHtml(bodyMeasurementDate(record.ts_iso))}</time>
            <span aria-hidden="true">⌄</span>
          </button>
          <div class="scope-seg bc-unit-switch" role="group" aria-label="重量单位">
            ${["斤", "kg"].map((option) => `<button type="button" class="scope-btn ${unit === option ? "active" : ""}"
              aria-pressed="${unit === option}" data-bc-unit="${option}">${option}</button>`).join("")}
          </div>
        </div>
        <div class="bc-history-nav" aria-label="切换称重记录">
          <button type="button" class="liquid-pill bc-control" data-bc-action="previous" ${data.previous ? "" : "disabled"}>‹ 上一次</button>
          <button type="button" class="liquid-pill bc-control" data-bc-action="next" ${data.next_start_ms ? "" : "disabled"}>下一次 ›</button>
          <span class="bc-load-status" role="status"></span>
        </div>
        <div class="bc-weight">
          <div class="bc-weight-reading"><strong>${formatBodyWeight(record.weight_kg, unit)}</strong><span>${unit}</span></div>
          ${delta ? `<div class="bc-weight-delta">${delta}<span class="bc-caption">较上一次</span></div>` : ""}
        </div>
        <section class="card bc-score-card">
          <div class="bc-score"><h2>身体得分</h2>
            <div>${record.body_score == null ? "—" : `<strong>${fmtNum(record.body_score, 0)}</strong> <span>分</span>`}</div>
          </div>
          <p>${escapeHtml(data.advice)}</p>
        </section>
        <div class="bc-metrics-grid" aria-label="核心指标">
          ${data.metrics.map((metric) => bodyMetricTile(metric, unit)).join("")}
        </div>
        ${renderBodyCompositionDonut(data, unit)}
        ${data.segments.has_segmental ? renderBodySegments("fat", data, unit) + renderBodySegments("muscle", data, unit) : ""}
        ${renderBodyPeerComparison(data.peer_comparison, unit)}
        <section class="card bc-trend-card">
          <h2>历史趋势</h2>
          <div class="scope-seg bc-trend-switch" role="group" aria-label="趋势指标">
            ${BODY_TREND_SERIES.map((series) => `<button type="button" class="scope-btn ${series.key === seriesKey ? "active" : ""}"
              aria-pressed="${series.key === seriesKey}" data-bc-series="${series.key}">${series.label}</button>`).join("")}
          </div>
          <div class="bc-trend-content"></div>
        </section>
      </div>`, ".bc-unit-switch, .bc-trend-switch");
    body.querySelector('[data-bc-action="history"]').onclick = () => openBodyMeasurementHistory(data, unit);
    body.querySelector('[data-bc-action="previous"]').onclick = () => selectBodyMeasurement(data.previous.start_ms, "previous");
    body.querySelector('[data-bc-action="next"]').onclick = () => selectBodyMeasurement(data.next_start_ms, "next");
    body.querySelectorAll("[data-bc-unit]").forEach((button) => {
      button.onclick = () => {
        const option = button.dataset.bcUnit;
        if (option === unit) return;
        bodyWeightUnitOverride = option;
        try { localStorage.setItem("health-body-weight-unit", option); } catch {}
        renderBodyCompositionDetail(body, data);
        updateBodyCompositionEntryUnits(option);
        body.querySelector(`[data-bc-unit="${option}"]`).focus({ preventScroll: true });
      };
    });
    const trend = body.querySelector(".bc-trend-content");
    const seriesButtons = body.querySelectorAll("[data-bc-series]");
    const showSeries = (key) => renderBodyTrendChart(trend, data, unit, BODY_TREND_SERIES.find((item) => item.key === key));
    showSeries(seriesKey);
    seriesButtons.forEach((button) => {
      button.onclick = () => {
        const key = button.dataset.bcSeries;
        if (detailState) detailState.bodyTrendKey = key;
        selectGlassSegment(button.parentElement, button);
        showSeries(key);
      };
    });
  }

  const HR_ARRHYTHMIA_LABELS = {0: "未见心律异常", 1: "不规则心律", 4: "疑似房颤", 8: "疑似早搏"};
  const HR_ARRHYTHMIA_COLORS = {0: "var(--apple-green)", 1: "var(--apple-yellow, #EAB620)", 4: "var(--apple-red)", 8: "var(--apple-orange)"};
  const HR_ARRHYTHMIA_CATEGORIES = [0, 8, 4, 1];

  function heartRateArrhythmiaRows(data) {
    const source = data?.pulse_arrhythmia || {};
    const rows = (source.detections || [])
      .filter(row => row && row.time != null && Number.isFinite(Number(row.time)))
      .map(row => ({ time: Number(row.time), value: row.value, code: row.code }))
      .sort((a, b) => a.time - b.time);
    return { rows, details: source.details || {} };
  }

  const HEART_PPG_RANGE_KEY = "hwh_ppg_range";

  function readHeartPpgRange() {
    try {
      const raw = JSON.parse(localStorage.getItem(HEART_PPG_RANGE_KEY) || "null");
      if (raw && typeof raw.start === "string" && typeof raw.end === "string"
          && /^\d{4}-\d{2}-\d{2}$/.test(raw.start) && /^\d{4}-\d{2}-\d{2}$/.test(raw.end)) {
        return { start: raw.start, end: raw.end };
      }
    } catch (_) {}
    return null;
  }

  function saveHeartPpgRange(start, end) {
    try { localStorage.setItem(HEART_PPG_RANGE_KEY, JSON.stringify({ start, end })); } catch (_) {}
  }

  const HEART_PPG_THRESHOLD_KEY = "hwh_ppg_thresholds";

  function readHeartPpgThresholds() {
    try {
      const raw = JSON.parse(localStorage.getItem(HEART_PPG_THRESHOLD_KEY) || "null");
      if (raw && Number.isFinite(Number(raw.normalMax)) && Number.isFinite(Number(raw.attentionMax))) {
        const normalMax = Math.max(1, Math.min(98, Math.round(Number(raw.normalMax))));
        const attentionMax = Math.max(normalMax + 1, Math.min(99, Math.round(Number(raw.attentionMax))));
        return { normalMax, attentionMax };
      }
    } catch (_) {}
    return { normalMax: 5, attentionMax: 20 };
  }

  function saveHeartPpgThresholds(thresholds) {
    try { localStorage.setItem(HEART_PPG_THRESHOLD_KEY, JSON.stringify(thresholds)); } catch (_) {}
  }

  function heartRateArrhythmiaRange(rows) {
    const dateKey = time => new Date(time).toLocaleDateString("sv-SE");
    const latest = rows.at(-1);
    const earliest = rows[0];
    const maxKey = dateKey(latest.time);
    const minKey = dateKey(earliest.time);
    const saved = detailState?.ppgStart && detailState?.ppgEnd
      ? { start: detailState.ppgStart, end: detailState.ppgEnd }
      : readHeartPpgRange();
    let start;
    let end;
    if (saved && saved.start <= saved.end) {
      start = saved.start;
      end = saved.end;
      if (end < minKey || start > maxKey) {
        start = maxKey;
        end = maxKey;
      } else {
        if (start < minKey) start = minKey;
        if (end > maxKey) end = maxKey;
      }
    } else {
      // 默认只显示最新有测量的一天，不默认展开一周；用户选择过的范围会持久保存。
      start = maxKey;
      end = maxKey;
    }
    return { start, end, minKey, maxKey };
  }

  function heartRateArrhythmiaDevice(data) {
    const device = data?.pulse_arrhythmia?.device || {};
    if (device.kind === "band") return "手环";
    if (device.kind === "watch") return "手表";
    if (device.label && device.label !== "穿戴设备") return device.label;
    if (device.name) {
      const name = String(device.name);
      if (/band|手环/i.test(name)) return "手环";
      if (/watch|手表|gt\s*\d|ultimate/i.test(name)) return "手表";
    }
    return "穿戴设备";
  }

  function heartRateArrhythmiaSource(data) {
    const local = data?.pulse_arrhythmia?.source === "watch_independent_700004";
    return {
      local,
      caption: local
        ? "本软件算法 · 直接读取自穿戴设备"
        : `华为运动健康 · ${heartRateArrhythmiaDevice(data)} PPG 自动测量`,
      detail: local
        ? "本软件按 RR 间期与心率规则独立计算，不代表华为运动健康结论，仅供参考。"
        : "华为运动健康脉搏波心律失常分析结果，仅供参考。",
      disclaimer: local
        ? "结果由本软件根据穿戴设备原始脉搏波独立计算，仅供参考，不作为医疗诊断依据。"
        : "脉搏波心律失常分析由穿戴设备 PPG 自动测量，结果仅供参考，不作为医疗诊断依据。",
    };
  }

  function renderHeartRateArrhythmiaCard(data) {
    const { rows } = heartRateArrhythmiaRows(data);
    const source = heartRateArrhythmiaSource(data);
    const dateKey = time => new Date(time).toLocaleDateString("sv-SE");
    const timeKey = time => new Date(time).toLocaleTimeString("zh-CN", { hour: "2-digit", minute: "2-digit", hour12: false });
    const dateTimeKey = time => new Date(time).toLocaleString("zh-CN", { hour12: false });
    const details = data?.pulse_arrhythmia?.details || {};
    if (!rows.length) {
      return `<div class="card" data-heart-rate-block="ppg" id="heart-rate-ppg">
        <div class="card-header" style="margin-bottom:6px">
          <div>
            <h3 class="card-title"><span class="dot-badge" style="background:var(--apple-teal)"></span>脉搏波心律失常分析</h3>
            <p class="card-note">${escapeHtml(source.caption)}</p>
          </div>
        </div>
        <p class="card-note">暂无脉搏波心律失常分析记录，同步华为运动健康数据后显示。</p>
      </div>`;
    }
    const range = heartRateArrhythmiaRange(rows);
    const startDate = new Date(range.start + "T00:00:00");
    const endDate = new Date(range.end + "T00:00:00");
    const endExclusive = new Date(endDate);
    endExclusive.setDate(endExclusive.getDate() + 1);
    const rangeDays = Math.max(1, Math.round((+endDate - +startDate) / 86400000) + 1);
    const rangeRows = rows.filter(row => row.time >= +startDate && row.time < +endExclusive);
    const rangeLabel = range.start === range.end ? range.start : `${range.start} 至 ${range.end}`;
    const header = `<div class="card-header" style="margin-bottom:6px;align-items:flex-start">
      <div>
        <h3 class="card-title"><span class="dot-badge" style="background:var(--apple-teal)"></span>脉搏波心律失常分析</h3>
        <p class="card-note">${escapeHtml(source.caption)}</p>
      </div>
      <button type="button" class="mini-pill-btn heart-ppg-range-btn" data-ppg-range-btn aria-haspopup="dialog">${escapeHtml(range.start === range.end ? range.start : `${range.start} 至 ${range.end}`)} ⌄</button>
    </div>`;
    if (!rangeRows.length) {
      return `<div class="card" data-heart-rate-block="ppg" id="heart-rate-ppg">
        ${header}
        <p class="card-note" style="margin-top:10px">所选时间区间 ${escapeHtml(rangeLabel)} 内暂无测量记录。</p>
        <p class="card-note" style="margin-top:8px">${escapeHtml(source.disclaimer)}</p>
      </div>`;
    }
    const latest = rangeRows.at(-1);
    const latestLabel = HR_ARRHYTHMIA_LABELS[latest.code] || "分类待识别";
    const latestTone = HR_ARRHYTHMIA_COLORS[latest.code] || "var(--text-2)";
    const counts = {0: 0, 1: 0, 4: 0, 8: 0};
    let unknown = 0;
    for (const row of rangeRows) {
      if (row.code in counts) counts[row.code] += 1;
      else unknown += 1;
    }
    let bucketCount;
    let bucketOf;
    let xLabels = "";
    if (rangeDays === 1) {
      bucketCount = 24;
      bucketOf = row => new Date(row.time).getHours();
    } else if (rangeDays <= 31) {
      bucketCount = rangeDays;
      bucketOf = row => Math.floor((new Date(row.time).setHours(0, 0, 0, 0) - +startDate) / 86400000);
    } else {
      bucketCount = Math.ceil(rangeDays / 7);
      bucketOf = row => Math.floor((new Date(row.time).setHours(0, 0, 0, 0) - +startDate) / 86400000 / 7);
    }
    const buckets = Array.from({ length: bucketCount }, () => ({ 0: 0, 1: 0, 4: 0, 8: 0, total: 0 }));
    for (const row of rangeRows) {
      const index = bucketOf(row);
      if (index < 0 || index >= bucketCount) continue;
      const bucket = buckets[index];
      bucket.total += 1;
      if (row.code in bucket) bucket[row.code] += 1;
    }
    const maxTotal = Math.max(1, ...buckets.map(bucket => bucket.total));
    const left = 18, right = 296, top = 12, base = 74, plotHeight = base - top;
    const step = (right - left) / bucketCount;
    const barWidth = Math.max(2, Math.min(16, step * 0.58));
    const bucketLabel = index => {
      if (rangeDays === 1) return `${String(index).padStart(2, "0")}:00–${String(index + 1).padStart(2, "0")}:00`;
      if (rangeDays <= 31) {
        const day = new Date(+startDate + index * 86400000);
        return dateKey(+day).slice(5);
      }
      const fromDay = new Date(+startDate + index * 7 * 86400000);
      const toDay = new Date(Math.min(+endDate, +fromDay + 6 * 86400000));
      return `${dateKey(+fromDay).slice(5)}–${dateKey(+toDay).slice(5)}`;
    };
    const bars = buckets.map((bucket, index) => {
      const x = left + step * index + (step - barWidth) / 2;
      let y = base;
      const rects = HR_ARRHYTHMIA_CATEGORIES.map(code => {
        const count = bucket[code] || 0;
        if (!count) return "";
        const height = count / maxTotal * plotHeight;
        y -= height;
        return `<rect x="${x.toFixed(1)}" y="${y.toFixed(1)}" width="${barWidth.toFixed(1)}"
          height="${Math.max(1, height).toFixed(1)}" rx="1.3" fill="${HR_ARRHYTHMIA_COLORS[code]}"/>`;
      }).join("");
      return `<g data-slot="${index}" data-base-op="1" data-total="${bucket.total}" data-c0="${bucket[0] || 0}" data-c1="${bucket[1] || 0}" data-c4="${bucket[4] || 0}" data-c8="${bucket[8] || 0}" data-label="${escapeHtml(bucketLabel(index))}">${rects}</g>`;
    }).join("");
    const grid = [maxTotal, maxTotal / 2, 0].map((value, index) => {
      const y = index === 0 ? top : index === 1 ? top + plotHeight / 2 : base;
      const text = Number.isInteger(value) ? String(value) : String(Math.round(value));
      return `<line x1="${left}" x2="${right}" y1="${y}" y2="${y}" stroke="var(--border)"/>
        <text x="${right + 4}" y="${y + 3}" fill="var(--text-2)" font-size="9">${text}</text>`;
    }).join("");
    if (rangeDays === 1) {
      xLabels = [0, 6, 12, 18, 24].map(hour => {
        const x = left + (right - left) * hour / 24;
        return `<text x="${x.toFixed(1)}" y="94" text-anchor="${hour === 0 ? "start" : hour === 24 ? "end" : "middle"}" fill="var(--text-2)" font-size="9">${String(hour).padStart(2, "0")}:00</text>`;
      }).join("");
    } else if (rangeDays <= 31) {
      const picks = [];
      const maxLabels = 6;
      for (let i = 0; i < Math.min(rangeDays, maxLabels); i++) {
        picks.push(Math.round(i * (rangeDays - 1) / Math.max(1, Math.min(rangeDays, maxLabels) - 1)));
      }
      xLabels = [...new Set(picks)].map(index => {
        const day = new Date(+startDate + index * 86400000);
        const x = left + step * (index + 0.5);
        return `<text x="${x.toFixed(1)}" y="94" text-anchor="middle" fill="var(--text-2)" font-size="9">${dateKey(+day).slice(5)}</text>`;
      }).join("");
    } else {
      const picks = Math.min(bucketCount, 6);
      for (let i = 0; i < picks; i++) {
        const index = Math.round(i * (bucketCount - 1) / Math.max(1, picks - 1));
        const day = new Date(+startDate + index * 7 * 86400000);
        const x = left + step * (index + 0.5);
        xLabels += `<text x="${x.toFixed(1)}" y="94" text-anchor="middle" fill="var(--text-2)" font-size="9">${dateKey(+day).slice(5)}</text>`;
      }
    }
    const legend = HR_ARRHYTHMIA_CATEGORIES.map(code =>
      `<span class="chart-legend-item"><span class="ring-swatch" style="background:${HR_ARRHYTHMIA_COLORS[code]}"></span>${HR_ARRHYTHMIA_LABELS[code]}</span>`).join("");
    const breakdown = HR_ARRHYTHMIA_CATEGORIES.map(code => {
      const count = counts[code] || 0;
      return `<div class="kv-row"><span class="kv-k" style="color:${HR_ARRHYTHMIA_COLORS[code]}">${HR_ARRHYTHMIA_LABELS[code]}</span>
        <strong class="kv-v">${count} 次</strong></div>`;
    }).join("") + (unknown ? `<div class="kv-row"><span class="kv-k">分类待识别</span><strong class="kv-v">${unknown} 次</strong></div>` : "");
    const abnormalRows = rangeRows.filter(row => row.code !== 0);
    const listRows = abnormalRows.slice(-5).reverse();
    const recentRows = listRows.map(row => {
      const label = HR_ARRHYTHMIA_LABELS[row.code] || "分类待识别";
      const tone = HR_ARRHYTHMIA_COLORS[row.code] || "var(--text-2)";
      const actionable = row.code !== 0 && Boolean(details?.[row.time]);
      const tag = actionable ? "button" : "div";
      const hr = Number(row.value);
      return `<${tag} class="grouped-row" ${actionable ? `type="button" data-ppg-time="${row.time}" aria-haspopup="dialog"` : ""}>
        <span><strong style="color:${tone}">${escapeHtml(label)}</strong>
        <small class="seg-time" style="color:var(--text-2)">${escapeHtml(dateTimeKey(row.time))}</small></span>
        <strong class="grouped-val">${hr > 0 ? fmtNum(hr, 0) + " 次/分" : "—"}${actionable ? " ›" : ""}</strong>
      </${tag}>`;
    }).join("");
    const recentAbnormal = abnormalRows.length;
    const recentTotal = rangeRows.length;
    const abnormalRatio = recentTotal ? recentAbnormal / recentTotal : 0;
    const afCount = abnormalRows.filter(row => row.code === 4).length;
    const thresholds = readHeartPpgThresholds();
    const normalLimit = thresholds.normalMax / 100;
    const attentionLimit = thresholds.attentionMax / 100;
    const ratioText = `${fmtNum(abnormalRatio * 100, 1)}%`;
    const ratioDetail = `${ratioText}（${recentAbnormal}/${recentTotal}）`;
    // 异常测量占比分级（可在预警范围设置中自定义）：默认 <5% 偶发、5%–<20% 关注、≥20% 咨询；
    // 检出疑似房颤任意 1 次即提示咨询医生。
    let warningLevel = "normal";
    let warningText = "未见异常";
    let warningTitle = `所选区间共 ${recentTotal} 次测量，未见异常记录。`;
    let warningColor = "var(--apple-green)";
    if (afCount > 0) {
      warningLevel = "high";
      warningText = `检出疑似房颤 ${afCount} 次 · 建议咨询医生`;
      warningTitle = `所选区间共 ${recentTotal} 次测量，检出疑似房颤 ${afCount} 次。建议尽快复测并咨询医生。`;
      warningColor = "var(--apple-red)";
    } else if (recentAbnormal > 0) {
      if (abnormalRatio < normalLimit) {
        warningLevel = "normal";
        warningText = `异常占比 ${ratioDetail} · 偶发，常见范围`;
        warningTitle = `所选区间共 ${recentTotal} 次测量，异常 ${recentAbnormal} 次（${ratioText}）。当前设置 <${thresholds.normalMax}% 为偶发常见范围，建议保持观察。`;
        warningColor = "var(--apple-green)";
      } else if (abnormalRatio < attentionLimit) {
        warningLevel = "attention";
        warningText = `异常占比 ${ratioDetail} · 建议关注`;
        warningTitle = `所选区间共 ${recentTotal} 次测量，异常 ${recentAbnormal} 次（${ratioText}）。当前设置 ${thresholds.normalMax}%–${thresholds.attentionMax}% 建议关注，可继续监测并注意休息。`;
        warningColor = "var(--apple-orange)";
      } else {
        warningLevel = "high";
        warningText = `异常占比 ${ratioDetail} · 建议咨询医生`;
        warningTitle = `所选区间共 ${recentTotal} 次测量，异常 ${recentAbnormal} 次（${ratioText}）。当前设置 ≥${thresholds.attentionMax}% 建议咨询医生并进一步检查。`;
        warningColor = "var(--apple-red)";
      }
    }
    const expandByDefault = warningLevel === "high";
    const abnormalCard = `
      <div class="heart-abnormal-card" data-ppg-abnormal>
        <button type="button" class="heart-abnormal-head" data-ppg-toggle aria-expanded="${expandByDefault}" ${abnormalRows.length ? "" : 'disabled aria-disabled="true"'}>
          <span class="heart-abnormal-title">异常记录</span>
          <span class="heart-abnormal-note" style="color:${warningColor}" title="${escapeHtml(warningTitle)}">${escapeHtml(warningText)}</span>
          <svg class="heart-abnormal-arrow" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M6 9l6 6 6-6"/></svg>
        </button>
        ${abnormalRows.length ? `<div class="heart-abnormal-list grouped-card ${expandByDefault ? "" : "hidden"}" data-ppg-list>${recentRows}</div>` : ""}
      </div>`;
    return `<div class="card" data-heart-rate-block="ppg" id="heart-rate-ppg">
      ${header}
      <div style="display:flex;justify-content:space-between;align-items:flex-end;gap:12px;margin:2px 0 4px">
        <div>
          <p class="card-note">最新检测 ${escapeHtml(dateKey(latest.time))} ${escapeHtml(timeKey(latest.time))}</p>
          <strong style="font-size:20px;color:${latestTone}">${escapeHtml(latestLabel)}</strong>
        </div>
        <div style="text-align:right">
          <p class="card-note">平均心率</p>
          <strong style="font-size:20px">${Number(latest.value) > 0 ? fmtNum(latest.value, 0) : "—"} <small class="scrub-unit">次/分</small></strong>
        </div>
      </div>
      <p class="card-note" style="margin-top:8px" data-ppg-readout data-ppg-default="${escapeHtml(rangeLabel)} · 共 ${rangeRows.length} 次测量">${escapeHtml(rangeLabel)} · 共 ${rangeRows.length} 次测量</p>
      <svg class="apple-svg-chart" viewBox="0 0 324 104" role="img" aria-label="脉搏波心律失常分析分类柱状图">
        ${grid}${bars}${xLabels}${scrubCursorLine(10, 76)}
      </svg>
      <div class="chart-legend-row">${legend}</div>
      <div class="kv-list" style="margin-top:8px">${breakdown}</div>
      ${abnormalCard}
      <p class="card-note" style="margin-top:6px">异常占比 = 异常测量次数 ÷ 所选区间总测量次数：&lt;${thresholds.normalMax}% 多为偶发（常见范围），${thresholds.normalMax}%–${thresholds.attentionMax}% 建议关注，≥${thresholds.attentionMax}% 或检出疑似房颤建议咨询医生。长按上方提示文字可调整范围。</p>
      <p class="card-note" style="margin-top:8px">${escapeHtml(source.disclaimer)}</p>
    </div>`;
  }

  function ppgPresetRange(preset, minKey, maxKey) {
    const shift = (key, days) => {
      const d = new Date(key + "T00:00:00");
      d.setDate(d.getDate() + days);
      return d.toLocaleDateString("sv-SE");
    };
    if (preset === "day") return { start: maxKey, end: maxKey };
    if (preset === "week") return { start: shift(maxKey, -6), end: maxKey };
    if (preset === "month") return { start: shift(maxKey, -29), end: maxKey };
    return { start: minKey, end: maxKey };
  }

  function replaceHeartPpgCard(data) {
    const box = $("heart-rate-ppg");
    if (!box) return;
    const wrapper = document.createElement("div");
    wrapper.innerHTML = renderHeartRateArrhythmiaCard(data);
    const next = wrapper.firstElementChild;
    if (!next) return;
    box.replaceWith(next);
    applyLayoutCustom("heart_rate");
    bindHeartRateArrhythmia(data);
  }

  function applyHeartPpgRange(start, end, data) {
    saveHeartPpgRange(start, end);
    if (detailState) {
      detailState.ppgStart = start;
      detailState.ppgEnd = end;
    }
    replaceHeartPpgCard(data);
  }

  function renderPpgThresholdDialog(data) {
    const content = $("ppg-threshold-content");
    if (!content) return;
    let thresholds = readHeartPpgThresholds();
    content.innerHTML = `
      <div class="ppg-threshold-preview">
        <div class="ppg-threshold-bar" aria-hidden="true">
          <span data-threshold-seg="normal" style="background:var(--apple-green)"></span>
          <span data-threshold-seg="attention" style="background:var(--apple-orange)"></span>
          <span data-threshold-seg="high" style="background:var(--apple-red)"></span>
        </div>
        <div class="ppg-threshold-scale">
          <span data-threshold-label="normal"></span>
          <span data-threshold-label="attention"></span>
          <span data-threshold-label="high"></span>
        </div>
      </div>
      <div class="ai-settings-section-title">状态与占比区间</div>
      <div class="layout-card ppg-threshold-card">
        <div class="layout-row ppg-threshold-row">
          <div class="layout-row-left">
            <span class="ring-swatch" style="background:var(--apple-green)"></span>
            <div>
              <div class="layout-row-title">偶发，常见范围</div>
              <div class="row-sub" data-threshold-rule="normal"></div>
            </div>
          </div>
          <div class="ppg-threshold-stepper">
            <button type="button" data-threshold-step="-1" data-threshold-field="normalMax" aria-label="减小偶发上限">−</button>
            <label class="ppg-threshold-input-wrap"><input type="number" inputmode="numeric" min="1" max="98" step="1" data-threshold-input="normalMax" aria-label="偶发范围上限"><span>%</span></label>
            <button type="button" data-threshold-step="1" data-threshold-field="normalMax" aria-label="增加偶发上限">+</button>
          </div>
        </div>
        <div class="layout-row ppg-threshold-row">
          <div class="layout-row-left">
            <span class="ring-swatch" style="background:var(--apple-orange)"></span>
            <div>
              <div class="layout-row-title">建议关注</div>
              <div class="row-sub" data-threshold-rule="attention"></div>
            </div>
          </div>
          <div class="ppg-threshold-stepper">
            <button type="button" data-threshold-step="-1" data-threshold-field="attentionMax" aria-label="减小关注上限">−</button>
            <label class="ppg-threshold-input-wrap"><input type="number" inputmode="numeric" min="2" max="99" step="1" data-threshold-input="attentionMax" aria-label="关注范围上限"><span>%</span></label>
            <button type="button" data-threshold-step="1" data-threshold-field="attentionMax" aria-label="增加关注上限">+</button>
          </div>
        </div>
        <div class="layout-row ppg-threshold-row">
          <div class="layout-row-left">
            <span class="ring-swatch" style="background:var(--apple-red)"></span>
            <div>
              <div class="layout-row-title">建议咨询医生</div>
              <div class="row-sub" data-threshold-rule="high"></div>
            </div>
          </div>
          <span class="ppg-threshold-fixed">含疑似房颤</span>
        </div>
      </div>
      <div class="ai-settings-note">调整后立即生效并保存在本机。异常占比 = 异常测量次数 ÷ 所选区间总测量次数；检出疑似房颤时始终提示咨询医生。长按异常占比文字可随时再次调整。</div>`;
    const syncThresholdUi = () => {
      content.querySelector('[data-threshold-input="normalMax"]').value = thresholds.normalMax;
      content.querySelector('[data-threshold-input="attentionMax"]').value = thresholds.attentionMax;
      content.querySelector('[data-threshold-label="normal"]').textContent = `< ${thresholds.normalMax}%`;
      content.querySelector('[data-threshold-label="attention"]').textContent = `${thresholds.normalMax}% – < ${thresholds.attentionMax}%`;
      content.querySelector('[data-threshold-label="high"]').textContent = `≥ ${thresholds.attentionMax}%`;
      content.querySelector('[data-threshold-seg="normal"]').style.width = `${thresholds.normalMax}%`;
      content.querySelector('[data-threshold-seg="attention"]').style.width = `${thresholds.attentionMax - thresholds.normalMax}%`;
      content.querySelector('[data-threshold-seg="high"]').style.width = `${100 - thresholds.attentionMax}%`;
      content.querySelector('[data-threshold-rule="normal"]').textContent = `异常占比 < ${thresholds.normalMax}%`;
      content.querySelector('[data-threshold-rule="attention"]').textContent = `异常占比 ${thresholds.normalMax}% – < ${thresholds.attentionMax}%`;
      content.querySelector('[data-threshold-rule="high"]').textContent = `异常占比 ≥ ${thresholds.attentionMax}%`;
    };
    const applyThresholds = (field, rawValue) => {
      const current = readHeartPpgThresholds();
      let { normalMax, attentionMax } = current;
      const value = Math.round(Number(rawValue));
      if (!Number.isFinite(value)) {
        syncThresholdUi();
        return;
      }
      if (field === "normalMax") {
        normalMax = Math.max(1, Math.min(98, value));
        if (normalMax >= attentionMax) attentionMax = Math.min(99, normalMax + 1);
      } else {
        attentionMax = Math.max(2, Math.min(99, value));
        if (attentionMax <= normalMax) normalMax = Math.max(1, attentionMax - 1);
      }
      thresholds = { normalMax, attentionMax };
      saveHeartPpgThresholds(thresholds);
      replaceHeartPpgCard(data);
      syncThresholdUi();
    };
    content.querySelectorAll("[data-threshold-step]").forEach(button => {
      button.onclick = () => {
        const field = button.dataset.thresholdField;
        const delta = Number(button.dataset.thresholdStep) || 0;
        applyThresholds(field, thresholds[field] + delta);
        triggerHapticTick(5);
      };
    });
    content.querySelectorAll("[data-threshold-input]").forEach(input => {
      input.onchange = () => applyThresholds(input.dataset.thresholdInput, input.value);
    });
    syncThresholdUi();
  }

  function openPpgThresholdDialog(data) {
    const dialog = $("ppg-threshold-dialog");
    if (!dialog) return;
    renderPpgThresholdDialog(data);
    if (!dialog.open) {
      dialog.showModal();
      syncNativeBackState();
    }
  }

  function renderPpgRangeDialog(data) {
    const content = $("ppg-range-content");
    if (!content) return;
    const { rows } = heartRateArrhythmiaRows(data);
    if (!rows.length) return;
    const range = heartRateArrhythmiaRange(rows);
    const startDate = new Date(range.start + "T00:00:00");
    const endDate = new Date(range.end + "T00:00:00");
    const endExclusive = new Date(endDate);
    endExclusive.setDate(endExclusive.getDate() + 1);
    const count = rows.filter(row => row.time >= +startDate && row.time < +endExclusive).length;
    const rangeLabel = range.start === range.end ? range.start : `${range.start} 至 ${range.end}`;
    const presets = [
      { id: "day", label: "今天" },
      { id: "week", label: "近7天" },
      { id: "month", label: "近30天" },
      { id: "all", label: "全部" },
    ];
    const activeIdx = presets.findIndex(preset => {
      const p = ppgPresetRange(preset.id, range.minKey, range.maxKey);
      return p.start === range.start && p.end === range.end;
    });
    content.innerHTML = `
      <div class="ai-settings-section-title">快捷范围</div>
      <div class="scope-seg has-thumb ppg-preset-seg" role="group" aria-label="快捷时间范围">
        <div class="seg-thumb" style="--seg-count:4;--seg-idx:${activeIdx < 0 ? 0 : activeIdx};${activeIdx < 0 ? "opacity:0" : ""}" aria-hidden="true"></div>
        ${presets.map((preset, index) => `<button type="button" class="scope-btn ${index === activeIdx ? "active" : ""}" data-ppg-preset="${preset.id}" aria-pressed="${index === activeIdx}">${preset.label}</button>`).join("")}
      </div>
      <div class="ai-settings-section-title">自定义日期</div>
      <div class="layout-card ppg-date-card">
        <div class="layout-row">
          <div class="layout-row-title">开始日期</div>
          <input class="ppg-range-date" type="date" data-ppg-start value="${escapeHtml(range.start)}" min="${escapeHtml(range.minKey)}" max="${escapeHtml(range.maxKey)}" aria-label="开始日期">
        </div>
        <div class="layout-row">
          <div class="layout-row-title">结束日期</div>
          <input class="ppg-range-date" type="date" data-ppg-end value="${escapeHtml(range.end)}" min="${escapeHtml(range.minKey)}" max="${escapeHtml(range.maxKey)}" aria-label="结束日期">
        </div>
      </div>
      <div class="ppg-range-summary">
        <span class="dot-badge" style="background:var(--apple-teal)"></span>
        <span>${escapeHtml(rangeLabel)}</span>
        <span class="ppg-range-summary-count">共 ${count} 次测量</span>
      </div>
      <div class="ai-settings-note">可选择任意起止日期（精确到天）。单日按 0–24 小时显示柱状图，多日按天显示；数据仅供参考。</div>`;
    content.querySelectorAll("[data-ppg-preset]").forEach(button => {
      button.onclick = () => {
        const preset = ppgPresetRange(button.dataset.ppgPreset, range.minKey, range.maxKey);
        applyHeartPpgRange(preset.start, preset.end, data);
        renderPpgRangeDialog(data);
        triggerHapticTick(6);
      };
    });
    const startInput = content.querySelector("[data-ppg-start]");
    const endInput = content.querySelector("[data-ppg-end]");
    const commit = (changedInput) => {
      let start = startInput.value;
      let end = endInput.value;
      if (!start || !end) return;
      if (start > end) {
        if (changedInput === endInput) start = end;
        else end = start;
      }
      if (start < range.minKey) start = range.minKey;
      if (end > range.maxKey) end = range.maxKey;
      if (start > end) start = end;
      applyHeartPpgRange(start, end, data);
      renderPpgRangeDialog(data);
      triggerHapticTick(6);
    };
    startInput.onchange = () => commit(startInput);
    endInput.onchange = () => commit(endInput);
  }

  function openPpgRangeDialog(data) {
    const dialog = $("ppg-range-dialog");
    if (!dialog) return;
    renderPpgRangeDialog(data);
    if (!dialog.open) {
      dialog.showModal();
      syncNativeBackState();
    }
  }

  function bindHeartRateArrhythmia(data) {
    const box = $("heart-rate-ppg");
    if (!box) return;
    const { rows, details } = heartRateArrhythmiaRows(data);
    const source = heartRateArrhythmiaSource(data);
    box.querySelectorAll("[data-ppg-toggle]").forEach(button => {
      button.onclick = () => {
        const list = box.querySelector("[data-ppg-list]");
        if (!list) return;
        const expanded = button.getAttribute("aria-expanded") === "true";
        button.setAttribute("aria-expanded", String(!expanded));
        list.classList.toggle("hidden", expanded);
      };
    });
    box.querySelectorAll("[data-ppg-time]").forEach(button => {
      const row = rows.find(item => String(item.time) === button.dataset.ppgTime);
      if (!row) return;
      const label = HR_ARRHYTHMIA_LABELS[row.code] || "分类待识别";
      button.onclick = () => showHeartDetection(
        { ...row, value: row.value }, label, details[String(row.time)],
        source.detail
      );
    });
    const rangeBtn = box.querySelector("[data-ppg-range-btn]");
    if (rangeBtn) rangeBtn.onclick = () => openPpgRangeDialog(data);
    const abnormalNote = box.querySelector(".heart-abnormal-note");
    if (abnormalNote) {
      let pressTimer = 0;
      let pressX = 0;
      let pressY = 0;
      let longPressFired = false;
      const cancelPress = () => {
        if (pressTimer) { clearTimeout(pressTimer); pressTimer = 0; }
      };
      abnormalNote.addEventListener("pointerdown", (event) => {
        if (event.pointerType === "mouse" && event.button !== 0) return;
        longPressFired = false;
        pressX = event.clientX;
        pressY = event.clientY;
        cancelPress();
        pressTimer = setTimeout(() => {
          pressTimer = 0;
          longPressFired = true;
          triggerHapticTick(12);
          openPpgThresholdDialog(data);
        }, 550);
      });
      abnormalNote.addEventListener("pointermove", (event) => {
        if (pressTimer && Math.hypot(event.clientX - pressX, event.clientY - pressY) > 8) cancelPress();
      });
      ["pointerup", "pointercancel", "pointerleave"].forEach(type => abnormalNote.addEventListener(type, cancelPress));
      abnormalNote.addEventListener("contextmenu", (event) => event.preventDefault());
      abnormalNote.addEventListener("click", (event) => {
        if (!longPressFired) return;
        event.preventDefault();
        event.stopPropagation();
        longPressFired = false;
      });
    }
    const svgEl = box.querySelector("svg.apple-svg-chart");
    const groups = [...(svgEl?.querySelectorAll("[data-slot]") || [])];
    if (svgEl && groups.length) {
      const left = 18, right = 296;
      const step = (right - left) / groups.length;
      const readout = box.querySelector("[data-ppg-readout]");
      const defaultReadout = readout?.dataset.ppgDefault || readout?.textContent || "";
      attachSimpleSvgScrub(svgEl, groups.map((group, index) => ({
        index, cx: left + step * (index + 0.5), group,
      })), {
        onPick: slot => {
          const group = slot.group;
          const total = Number(group.dataset.total) || 0;
          const c0 = Number(group.dataset.c0) || 0;
          const c4 = Number(group.dataset.c4) || 0;
          const c8 = Number(group.dataset.c8) || 0;
          groups.forEach((el, index) => {
            el.classList.toggle("scrub-hit", index === slot.index);
            el.classList.toggle("scrub-dim", index !== slot.index);
          });
          if (readout) {
            readout.textContent = `${group.dataset.label} · 共 ${total} 次 · ${HR_ARRHYTHMIA_LABELS[0]} ${c0} · ${HR_ARRHYTHMIA_LABELS[8]} ${c8} · ${HR_ARRHYTHMIA_LABELS[4]} ${c4} · ${HR_ARRHYTHMIA_LABELS[1]} ${group.dataset.c1 || 0}`;
          }
        },
        onReset: () => {
          groups.forEach(el => el.classList.remove("scrub-hit", "scrub-dim"));
          if (readout) readout.textContent = defaultReadout;
        },
      });
    }
  }

  $("ppg-range-done")?.addEventListener("click", () => closeAnimatedDialog($("ppg-range-dialog")));
  $("ppg-range-dialog")?.addEventListener("cancel", (event) => {
    event.preventDefault();
    closeAnimatedDialog($("ppg-range-dialog"));
  });
  $("ppg-range-dialog")?.addEventListener("click", (event) => {
    if (event.target === $("ppg-range-dialog")) closeAnimatedDialog($("ppg-range-dialog"));
  });
  $("ppg-range-dialog")?.nextElementSibling?.addEventListener("click", () => closeAnimatedDialog($("ppg-range-dialog")));
  $("ppg-threshold-done")?.addEventListener("click", () => closeAnimatedDialog($("ppg-threshold-dialog")));
  $("ppg-threshold-dialog")?.addEventListener("cancel", (event) => {
    event.preventDefault();
    closeAnimatedDialog($("ppg-threshold-dialog"));
  });
  $("ppg-threshold-dialog")?.addEventListener("click", (event) => {
    if (event.target === $("ppg-threshold-dialog")) closeAnimatedDialog($("ppg-threshold-dialog"));
  });
  $("ppg-threshold-dialog")?.nextElementSibling?.addEventListener("click", () => closeAnimatedDialog($("ppg-threshold-dialog")));

  function renderMetricDetailScreen(data, navDir = "initial") {
    const body = $("metric-detail-body");
    const customMetric = data?.metric === "research_heart" || data?.metric === "heart_rate";
    const customBtn = $("detail-custom-btn");
    if (customBtn) {
      customBtn.classList.toggle("hidden", !customMetric);
      if (data?.metric === "heart_rate") customBtn.setAttribute("aria-label", "自定义心率页可选板块");
      else if (data?.metric === "research_heart") customBtn.setAttribute("aria-label", "自定义心脏健康研究板块");
    }
    body.classList.toggle("no-anim-replay", navDir === "resize");
    queueContextualMetricPreloads(data, navDir);
    if (data?.metric === "body_composition") {
      renderBodyCompositionDetail(body, data);
      return;
    }
    if (data?.metric === "research_breath") {
      renderRespiratoryOverview(body, data);
      return;
    }
    if (data?.metric === "research_vascular") {
      renderVascularOverview(body, data);
      return;
    }
    if (RESEARCH_PANELS[data?.metric]) {
      if (data.metric === "research_sleep") renderSleepApneaDetail(body, data);
      else if (data.metric === "research_heart") renderHeartResearchDetail(body, data);
      else renderResearchDetail(body, data);
      appendResearchSections(body, data);
      if (data.metric === "research_heart") {
        applyLayoutCustom("heart");
        decorateHeartBlocks(body);
        collapseHeartBlocksByDefault(body);
      }
      return;
    }
    if (data?.metric === "ecg" || data?.metric === "ecg_record") {
      body.dataset.mountedMetric = data.metric;
      if (data.metric === "ecg_record") renderEcgRecord(body, data);
      else renderEcgList(body, data.records || []);
      return;
    }
    if (data?.metric === "temperature") {
      body.dataset.mountedMetric = data.metric;
      renderTemperatureDetail(body, data);
      return;
    }
    const recentEcg = data?.latest_ecg;
    const showEcg = data?.metric === "heart_rate" && data.has_ecg !== false
      && (data.has_ecg === true || Boolean(recentEcg));
    if (!data || data.empty) {
      body.removeAttribute("data-mounted-metric");
      body.innerHTML = '<div class="card"><div class="card-note">暂无可用健康数据。</div></div>';
      if (showEcg) {
        const button = document.createElement("button");
        button.className = "liquid-pill pill-action-btn";
        button.textContent = "查看心电图记录";
        button.onclick = () => openMetricDetail("ecg", { fromTab: detailState?.fromTab });
        body.firstElementChild.append(button);
      }
      return;
    }

    if (data.metric === "activity") {
      renderActivityDetailView(body, data, navDir);
      return;
    }

    const meta = METRIC_META[data.metric] || METRIC_META.heart_rate;
    const labelColor = meta.colorVar;
    const p = getThemePalette();
    const isSleep = data.metric === "sleep";
    const isStress = data.metric === "stress";
    const isHrMetric = data.metric === "heart_rate";
    const ecgEntry = showEcg ? `<div class="card" data-heart-rate-block="ecg">
      <button type="button" id="heart-detail-ecg" class="grouped-row ecg-link">
        <span><strong>心电图</strong><small>${recentEcg
          ? escapeHtml(`${recentEcg.classification} · ${recentEcg.date}${recentEcg.avg_hr == null ? "" : ` · ${fmtNum(recentEcg.avg_hr, 0)} 次/分`}`)
          : "查看已同步的心电图"}</small></span>
        <span class="ecg-row-meta">${ecgPreview(recentEcg?.preview_mv)}<span class="grouped-val">查看记录 ›</span></span>
      </button>
    </div>` : "";
    const arrhythmiaEntry = isHrMetric ? renderHeartRateArrhythmiaCard(data) : "";
    const hrOptionalHtml = isHrMetric
      ? `<div id="detail-heart-rate-optional" class="detail-body">${ecgEntry}${arrhythmiaEntry}</div>`
      : "";
    const isTrainingIdx = data.metric === "training_index";

    const statusBadge = data.baseline?.status
      ? `<span class="status-pill" style="color:${p.green}">${escapeHtml(data.baseline.status)}</span>`
      : data.classification?.label
        ? `<span class="status-pill" style="color:${escapeHtml(data.classification.color || p.green)}">${escapeHtml(data.classification.label)}</span>`
        : !isSleep && data.hero?.score != null
          ? `<span class="status-pill sleep-score-badge"><span>睡眠评分</span>${fmtNum(data.hero.score, 0)}</span>`
          : "";

    const fallbackNote =
      data.scope === "D" && data.hourly_available === false && data.metric !== "sleep"
        ? '<span class="status-pill">该日仅存汇总值（无分时采样）</span>'
        : "";

    const prevPrimaryText = detailState?.prevPrimaryText;
    const nextPrimaryText = data.hero?.primary || "-";
    if (detailState) detailState.prevPrimaryText = nextPrimaryText;

    const isMounted = body.dataset.mountedMetric === data.metric && Boolean($("detail-chart-card")) && Boolean($("detail-scope-bar"));
    const lowerAnimCls = isMounted ? (navDir === "resize" ? "" : "chart-crossfade") : "stagger-card";
    let cardSeq = 1;

    const napsList = (isSleep && data.scope === "D" && data.sleep_detail?.naps) ? data.sleep_detail.naps : [];
    const napsHtml = napsList.length
      ? `
        <div class="nap-card ${lowerAnimCls}" style="--card-idx:${cardSeq++}">
          <div class="nap-head">
            <span class="nap-badge">
              <span class="dot-badge" style="background:var(--apple-purple)"></span>
              零星小睡
            </span>
            <span class="card-note">${napsList.length} 次</span>
          </div>
          ${napsList
            .map(
              (n) => `
            <div class="nap-row">
              <div>
                <div class="nap-label">${escapeHtml(n.label || "零星小睡")}</div>
                <div class="nap-time">${n.start_iso ? `${escapeHtml(n.start_iso.slice(11, 16))} – ${escapeHtml((n.end_iso || "").slice(11, 16))}` : "日间小睡汇总"}</div>
              </div>
              <div class="nap-dur">${fmtNum(n.duration_min, 0)} 分钟</div>
            </div>
          `
            )
            .join("")}
        </div>
      `
      : "";

    const emotionHtml =
      data.metric === "stress" && data.emotion && data.emotion.total > 0
        ? renderEmotionBreakdownCard(data.emotion, cardSeq++, lowerAnimCls)
        : "";
    const rhythmHtml = isStress ? renderEmotionRhythmCard(data.emotion_rhythm_30d, cardSeq++, lowerAnimCls) : "";

    const racePredHtml =
      data.metric === "running_index" && (data.race_predictions || []).length > 0
        ? `
          <div class="card ${lowerAnimCls}" style="--card-idx:${cardSeq++}">
            <div class="card-header" style="margin-bottom:10px;">
              <div>
                <h3 class="card-title"><span class="dot-badge" style="background:var(--apple-green)"></span>完赛成绩预测</h3>
                <p class="card-note">基于当前跑步能力指数推算</p>
              </div>
            </div>
            <div class="race-pred-grid">
              ${data.race_predictions
                .map(
                  (rp) => `
                <div class="race-pred-tile">
                  <div class="race-pred-dist">${escapeHtml(rp.distance)}</div>
                  <div class="race-pred-time">${escapeHtml(rp.time)}</div>
                  <div class="race-pred-pace">均速 ${escapeHtml(rp.pace)}</div>
                </div>
              `
                )
                .join("")}
            </div>
          </div>
        `
        : "";

    const highlightsHtml = (data.highlights || []).length
      ? `
        ${isStress ? "" : '<div class="highlights-section-title">亮点</div>'}
        ${data.highlights
          .map(
            (h) => `
          <div class="${isStress ? "card stress-load-card" : "highlight-card"} ${lowerAnimCls}" style="--card-idx:${cardSeq++}">
            ${isStress ? `<h3 class="card-title">${escapeHtml(h.title)}</h3>` : `<div class="highlight-top">
              <span class="highlight-badge" style="color:${labelColor}">
                <span class="dot-badge" style="background:${meta.colorVar}"></span>
                ${escapeHtml(h.title)}
              </span>
              <span class="card-note">${isSleep ? "" : escapeHtml(h.badge || "")}</span>
            </div>
            ${h.insight ? `<p class="highlight-insight">${escapeHtml(h.insight)}</p>` : ""}`}
            ${
              isSleep && h.chart_type === "bedtime_line" && Array.isArray(h.bedtime_series) && h.bedtime_series.length
                ? (() => {
                    const series = h.bedtime_series;
                    const avgH = h.avg_bed_h != null ? Number(h.avg_bed_h) : null;
                    const W = 310;
                    const H = 152;
                    const pLeft = 38;
                    const pRight = W - 10;
                    const pTop = 22;
                    const pBot = 122;
                    const plotW = pRight - pLeft;
                    const plotH = pBot - pTop;
                    const validPts = series
                      .map((s, idx) => ({ ...s, idx }))
                      .filter((s) => s.hour != null && Number.isFinite(Number(s.hour)));
                    if (!validPts.length) return "";
                    const allHs = validPts.map((s) => Number(s.hour));
                    if (avgH != null) allHs.push(avgH);
                    let yMin = Math.floor(Math.min(...allHs) - 0.5);
                    let yMax = Math.ceil(Math.max(...allHs) + 0.5);
                    if (yMax - yMin < 2) { yMin -= 1; yMax += 1; }
                    const n = series.length;
                    const slotW = plotW / Math.max(n, 1);
                    const mapX = (i) => pLeft + (i + 0.5) * slotW;
                    const mapY = (hr) => pTop + ((hr - yMin) / Math.max(yMax - yMin, 1e-6)) * plotH;
                    const fmtHr = (hr) => `${String(((Math.round(hr) % 24) + 24) % 24).padStart(2, "0")}:00`;
                    const yTicks = [yMin, (yMin + yMax) / 2, yMax];
                    const gridSvg = yTicks
                      .map((hr, gi) => {
                        const y = mapY(hr);
                        return `
                          <line x1="${pLeft}" y1="${y.toFixed(1)}" x2="${pRight}" y2="${y.toFixed(1)}" stroke="${p.grid}" stroke-width="1" stroke-dasharray="${gi === 2 ? "none" : "2 3"}"/>
                          <text x="${pLeft - 5}" y="${(y + 3.5).toFixed(1)}" text-anchor="end" font-size="9.5" font-weight="600" fill="${p.text2}">${fmtHr(hr)}</text>
                        `;
                      })
                      .join("");
                    const coords = validPts.map((pt) => ({ ...pt, x: mapX(pt.idx), y: mapY(Number(pt.hour)) }));
                    let pathD = `M ${coords[0].x.toFixed(1)} ${coords[0].y.toFixed(1)}`;
                    for (let i = 0; i < coords.length - 1; i++) {
                      const p0 = coords[Math.max(0, i - 1)];
                      const p1 = coords[i];
                      const p2 = coords[i + 1];
                      const p3 = coords[Math.min(coords.length - 1, i + 2)];
                      const cp1x = p1.x + (p2.x - p0.x) / 6;
                      const cp1y = Math.max(pTop, Math.min(pBot, p1.y + (p2.y - p0.y) / 6));
                      const cp2x = p2.x - (p3.x - p1.x) / 6;
                      const cp2y = Math.max(pTop, Math.min(pBot, p2.y - (p3.y - p1.y) / 6));
                      pathD += ` C ${cp1x.toFixed(1)} ${cp1y.toFixed(1)}, ${cp2x.toFixed(1)} ${cp2y.toFixed(1)}, ${p2.x.toFixed(1)} ${p2.y.toFixed(1)}`;
                    }
                    const areaD = `${pathD} L ${coords[coords.length - 1].x.toFixed(1)} ${pBot} L ${coords[0].x.toFixed(1)} ${pBot} Z`;
                    const gradId = `bed-grad-${++svgUid}`;
                    let avgLineSvg = "";
                    if (avgH != null) {
                      const ay = mapY(avgH);
                      avgLineSvg = `
                        <line x1="${pLeft}" y1="${ay.toFixed(1)}" x2="${pRight}" y2="${ay.toFixed(1)}" stroke="${p.orange}" stroke-width="1.5" stroke-dasharray="4 3"/>
                        <text x="${pRight - 2}" y="${(ay - 5).toFixed(1)}" text-anchor="end" font-size="9.5" font-weight="700" fill="${p.orange}">均值 ${escapeHtml(h.avg_bed_hm || "")}</text>
                      `;
                    }
                    const dotsSvg = coords
                      .map((c) => `
                        <circle cx="${c.x.toFixed(1)}" cy="${c.y.toFixed(1)}" r="${c.is_current ? "4.2" : "2.8"}" fill="${c.is_current ? meta.colorVar : p.indigo}" stroke="var(--bg)" stroke-width="1.5"/>
                        ${c.is_current && c.hm ? `<text x="${c.x.toFixed(1)}" y="${(c.y - 8).toFixed(1)}" text-anchor="middle" font-size="10" font-weight="700" fill="${p.text}">${escapeHtml(c.hm)}</text>` : ""}
                      `)
                      .join("");
                    const xLabelsSvg = series
                      .map((s, idx) => `<text x="${mapX(idx).toFixed(1)}" y="${H - 8}" text-anchor="middle" font-size="9.5" font-weight="${s.is_current ? "700" : "600"}" fill="${s.is_current ? p.text : p.text2}">${escapeHtml(s.label || "")}</text>`)
                      .join("");
                    return `<svg class="hl-compare-chart" viewBox="0 0 ${W} ${H}" role="img" aria-label="近7天入睡时间趋势">
                      <defs><linearGradient id="${gradId}" x1="0" y1="0" x2="0" y2="1"><stop offset="0%" stop-color="${meta.colorVar}" stop-opacity="0.28"/><stop offset="100%" stop-color="${meta.colorVar}" stop-opacity="0.01"/></linearGradient></defs>
                      ${gridSvg}
                      <path d="${areaD}" fill="url(#${gradId})"/>
                      <path d="${pathD}" fill="none" stroke="${meta.colorVar}" stroke-width="2.4" stroke-linecap="round" stroke-linejoin="round"/>
                      ${avgLineSvg}
                      ${dotsSvg}
                      ${xLabelsSvg}
                    </svg>`;
                  })()
                : isSleep && Array.isArray(h.recent_series) && h.recent_series.length
                ? (() => {
                    const series = h.recent_series;
                    const avgMin = h.avg_min != null ? Number(h.avg_min) : null;
                    const W = 310;
                    const H = 148;
                    const pLeft = 8;
                    const pRight = W - 8;
                    const pTop = 24;
                    const pBot = 120;
                    const plotW = pRight - pLeft;
                    const plotH = pBot - pTop;
                    const vals = series.map((s) => Number(s.min || 0));
                    const maxV = Math.max(...vals, avgMin || 0, 60) * 1.12;
                    const n = series.length;
                    const slotW = plotW / n;
                    const barW = Math.max(4, Math.min(22, slotW * (n > 14 ? 0.62 : 0.52)));
                    const showBarVals = n <= 8;
                    const tickStride = n <= 7 ? 1 : Math.ceil(n / 5);
                    const gridY = [pTop, pTop + plotH * 0.5, pBot];
                    const gridSvg = gridY
                      .map((y) => `<line x1="${pLeft}" y1="${y.toFixed(1)}" x2="${pRight}" y2="${y.toFixed(1)}" stroke="${p.grid}" stroke-width="1" stroke-dasharray="${y === pBot ? "none" : "2 3"}"/>`)
                      .join("");
                    const barsSvg = series
                      .map((s, idx) => {
                        const v = Number(s.min || 0);
                        const bh = v > 0 ? Math.max(5, (v / maxV) * plotH) : 3;
                        const cx = pLeft + (idx + 0.5) * slotW;
                        const x = cx - barW / 2;
                        const y = pBot - bh;
                        const fill = s.is_current ? meta.colorVar : p.indigo;
                        const op = s.is_current ? "0.96" : (v > 0 ? "0.42" : "0.14");
                        const hrsText = showBarVals && v > 0 ? `${(v / 60).toFixed(1)}h` : "";
                        const showTick = idx % tickStride === 0;
                        const tickSvg = showTick && s.label
                          ? `<text x="${cx.toFixed(1)}" y="${H - 8}" text-anchor="middle" font-size="10" font-weight="${s.is_current ? "700" : "600"}" fill="${s.is_current ? p.text : p.text2}">${escapeHtml(s.label)}</text>`
                          : "";
                        return `
                          <rect x="${x.toFixed(1)}" y="${y.toFixed(1)}" width="${barW.toFixed(1)}" height="${bh.toFixed(1)}" rx="${Math.min(barW / 2, 6).toFixed(1)}" fill="${fill}" opacity="${op}"/>
                          ${hrsText ? `<text x="${cx.toFixed(1)}" y="${(y - 5).toFixed(1)}" text-anchor="middle" font-size="9.5" font-weight="${s.is_current ? "700" : "600"}" fill="${s.is_current ? p.text : p.text2}">${hrsText}</text>` : ""}
                          ${tickSvg}
                        `;
                      })
                      .join("");
                    let avgLineSvg = "";
                    if (avgMin != null && avgMin > 0) {
                      const ay = pBot - (avgMin / maxV) * plotH;
                      const avgLbl = `均值 ${(avgMin / 60).toFixed(1)}h`;
                      avgLineSvg = `
                        <line x1="${pLeft}" y1="${ay.toFixed(1)}" x2="${pRight}" y2="${ay.toFixed(1)}" stroke="${p.orange}" stroke-width="1.6" stroke-dasharray="4 3"/>
                        <text x="${pRight - 2}" y="${(ay - 5).toFixed(1)}" text-anchor="end" font-size="10" font-weight="700" fill="${p.orange}">${avgLbl}</text>
                      `;
                    }
                    return `<svg class="hl-compare-chart" viewBox="0 0 ${W} ${H}" role="img" aria-label="近7天睡眠时长与平均趋势">${gridSvg}${barsSvg}${avgLineSvg}</svg>`;
                  })()
                : `<div class="hl-bars">
              ${(h.bars || [])
                .map(
                  (b) => `
                <div class="hl-bar-row">
                  <div class="hl-bar-head">
                    <span class="hl-lbl">${escapeHtml(b.label)}</span>
                    <span class="hl-val">${escapeHtml(b.display)}</span>
                  </div>
                  <div class="hl-track">
                    <div class="hl-fill ${b.color === "muted" ? "muted-fill" : ""}" style="width:${b.pct}%;${b.color === "muted" ? "" : `background:${meta.colorVar}`}"></div>
                  </div>
                </div>
              `
                )
                .join("")}
            </div>`
            }
          </div>
        `
          )
          .join("")}
      `
      : "";

    const subMetricsHtml = !isStress && (data.sub_metrics || []).length
      ? `
        <div class="card ${lowerAnimCls}" style="--card-idx:${cardSeq++}">
          <div class="card-header" style="margin-bottom:6px;"><h3 class="card-title">相关细节</h3></div>
          <div class="kv-list">
            ${data.sub_metrics.map((m) => `<div class="kv-row"><span class="kv-k">${escapeHtml(m.label)}</span><span class="kv-v">${escapeHtml(m.value)}</span></div>`).join("")}
          </div>
        </div>
      `
      : "";

    const stressMode = detailState?.stressMode || "emotion";
    if (!isMounted) {
      const scopeHtml = `
        <div id="detail-scope-bar" class="scope-seg" role="group" aria-label="时间颗粒度">
          ${SCOPE_LABELS.map((s) => `<button class="scope-btn ${data.scope === s.id ? "active" : ""}" data-scope="${s.id}" aria-pressed="${data.scope === s.id}" type="button">${s.label}</button>`).join("")}
        </div>
      `;

      const chartModeToggleHtml = isSleep
        ? `
          <div id="sleep-mode-seg" class="sleep-mode-seg${data.scope === "D" ? " hidden" : ""}" role="group" aria-label="睡眠图表视图">
            <button class="seg-btn ${detailState?.sleepMode !== "summary" ? "active" : ""}" data-smode="stages" aria-pressed="${detailState?.sleepMode !== "summary"}" type="button">作息时间</button>
            <button class="seg-btn ${detailState?.sleepMode === "summary" ? "active" : ""}" data-smode="summary" aria-pressed="${detailState?.sleepMode === "summary"}" type="button">时长构成</button>
          </div>
        `
        : isHrMetric
          ? `
            <div id="hr-mode-seg" class="sleep-mode-seg" role="group" aria-label="心率图表视图">
              <button class="seg-btn ${detailState?.hrMode !== "line" ? "active" : ""}" data-hrmode="range" aria-pressed="${detailState?.hrMode !== "line"}" type="button">范围胶囊</button>
              <button class="seg-btn ${detailState?.hrMode === "line" ? "active" : ""}" data-hrmode="line" aria-pressed="${detailState?.hrMode === "line"}" type="button">折线视图</button>
            </div>
          `
          : isStress ? `
            <div id="stress-mode-seg" class="sleep-mode-seg" role="group" aria-label="情绪与压力图表">
              <button class="seg-btn ${stressMode === "emotion" ? "active" : ""}" aria-pressed="${stressMode === "emotion"}" data-stress-mode="emotion" type="button">情绪</button>
              <button class="seg-btn ${stressMode === "stress" ? "active" : ""}" aria-pressed="${stressMode === "stress"}" data-stress-mode="stress" type="button">压力</button>
            </div>`
            : "";

      const sleepRingHtml = isSleep ? renderSleepRingCard(data, p, 1, lowerAnimCls) : "";
      const showBreakdown = false;
      const chartCardHtml = `
        <div id="detail-chart-card" class="apple-chart-card stagger-card metric-chart-card ${isStress ? "stress-chart-card" : ""}" style="--card-idx:0;--metric-label:${labelColor}">
          <div id="md-period-stepper" class="period-stepper">
            <button id="md-prev-btn" class="stepper-arrow" type="button" aria-label="上一周期" ${data.prev_end ? "" : "disabled"}><svg viewBox="0 0 16 16" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M9.75 3.5L5.25 8l4.5 4.5"/></svg></button>
            <div id="md-stepper-label" class="stepper-label">${escapeHtml(data.range_label || "")}</div>
            <button id="md-next-btn" class="stepper-arrow" type="button" aria-label="下一周期" ${data.next_end ? "" : "disabled"}><svg viewBox="0 0 16 16" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M6.25 3.5L10.75 8l-4.5 4.5"/></svg></button>
          </div>
          ${isStress ? '<div id="stress-hero" class="stress-hero"></div>' : `<div id="md-scrub-hero" class="scrub-hero">
            <div class="scrub-kicker-row">
              <span id="scrub-kicker" class="scrub-kicker">${escapeHtml(data.hero?.kicker || "")}</span>
              ${isTrainingIdx ? infoIconBtnHtml("training_index", "查看训练指数说明") : ""}
            </div>
            <div class="scrub-main-row">
              <span id="scrub-value" class="scrub-value">${escapeHtml(nextPrimaryText)}</span>
              <span id="scrub-unit" class="scrub-unit">${escapeHtml(data.hero?.unit || "")}</span>
            </div>
            <div class="scrub-sub-row">
              <span id="scrub-sub">${escapeHtml(getDefaultHeroSub(data))}</span>
              <span id="scrub-badges">${statusBadge}${fallbackNote}</span>
            </div>
          </div>`}
          <div id="apple-svg-wrap" class="svg-chart-wrap"></div>
          <div id="md-sleep-mode-slot">${chartModeToggleHtml}</div>
          <div id="md-sleep-breakdown-slot">${showBreakdown ? renderSleepStageBreakdownHtml(data.sleep_detail, p) : ""}</div>
        </div>
      `;

      body.innerHTML = `${scopeHtml}${chartCardHtml}<div id="detail-lower-stack" class="detail-body" style="--metric-label:${labelColor}">${sleepRingHtml}${hrOptionalHtml}${napsHtml}${emotionHtml}${racePredHtml}${highlightsHtml}${rhythmHtml}${subMetricsHtml}</div>`;
      body.dataset.mountedMetric = data.metric;

      body.querySelectorAll("#detail-scope-bar .scope-btn").forEach((b) => {
        b.addEventListener("click", () => {
          if (!detailState || detailState.scope === b.dataset.scope) return;
          setMetricScopePreference(b.dataset.scope);
          selectGlassSegment($("detail-scope-bar"), b);
          detailState.scope = b.dataset.scope;
          detailState.pendingDir = "crossfade";
          fetchAndRenderMetricDetail();
        });
      });

      const prevB = $("md-prev-btn");
      const nextB = $("md-next-btn");
      if (prevB) {
        prevB.addEventListener("click", () => {
          const cur = detailDataCache;
          if (cur?.prev_end && detailState) {
            detailState.endDate = cur.prev_end;
            detailState.pendingDir = "prev";
            fetchAndRenderMetricDetail();
          }
        });
      }
      if (nextB) {
        nextB.addEventListener("click", () => {
          const cur = detailDataCache;
          if (cur?.next_end && detailState) {
            detailState.endDate = cur.next_end;
            detailState.pendingDir = "next";
            fetchAndRenderMetricDetail();
          }
        });
      }

      body.querySelectorAll("#sleep-mode-seg .seg-btn").forEach((b) => {
        b.addEventListener("click", () => {
          if (!detailState || detailState.sleepMode === b.dataset.smode) return;
          detailState.sleepMode = b.dataset.smode;
          selectGlassSegment($("sleep-mode-seg"), b);
          if (detailDataCache) {
            const themePal = getThemePalette();
            syncSleepBreakdownSlot(detailDataCache, themePal);
            drawDetailSvgChart($("apple-svg-wrap"), detailDataCache, themePal);
            triggerChartMotion($("apple-svg-wrap"), "chart-crossfade");
          }
        });
      });

      body.querySelectorAll("[data-stress-mode]").forEach((button) => {
        button.onclick = () => {
          if (!detailState || detailState.stressMode === button.dataset.stressMode || !detailDataCache) return;
          detailState.stressMode = button.dataset.stressMode;
          selectGlassSegment(button.parentElement, button);
          const wrap = $("apple-svg-wrap");
          drawStressChart(wrap, detailDataCache);
          triggerChartMotion(wrap, "chart-crossfade");
        };
      });

      body.querySelectorAll("#hr-mode-seg .seg-btn").forEach((b) => {
        b.addEventListener("click", () => {
          if (!detailState || detailState.hrMode === b.dataset.hrmode) return;
          detailState.hrMode = setHrChartMode(b.dataset.hrmode);
          selectGlassSegment($("hr-mode-seg"), b);
          triggerHapticTick(4);
          if (detailDataCache) {
            drawDetailSvgChart($("apple-svg-wrap"), detailDataCache, getThemePalette());
            triggerChartMotion($("apple-svg-wrap"), "chart-crossfade");
          }
        });
      });
    } else {
      // Persistent Shell: keep #detail-scope-bar & #sleep-mode-seg intact to prevent double animation!
      selectGlassSegment($("detail-scope-bar"), body.querySelector(`[data-scope="${data.scope}"]`));

      const prevB = $("md-prev-btn");
      const nextB = $("md-next-btn");
      const lbl = $("md-stepper-label");
      if (prevB) prevB.disabled = !data.prev_end;
      if (nextB) nextB.disabled = !data.next_end;
      if (lbl) lbl.textContent = data.range_label || "";

      if (!isStress) {
        setScrubKicker(data.hero?.kicker || "");
        $("scrub-unit").textContent = data.hero?.unit || "";
        $("scrub-sub").textContent = getDefaultHeroSub(data);
        const badgesEl = $("scrub-badges");
        if (badgesEl) badgesEl.innerHTML = `${statusBadge}${fallbackNote}`;

        const valEl = $("scrub-value");
        if (valEl) {
          if (navDir !== "resize" && prevPrimaryText && prevPrimaryText !== nextPrimaryText) {
            animateHeroNumber(valEl, prevPrimaryText, nextPrimaryText, 340);
          } else {
            valEl.textContent = nextPrimaryText;
          }
        }
      }

      if (isSleep) {
        const segEl = $("sleep-mode-seg");
        if (segEl) segEl.classList.toggle("hidden", data.scope === "D");
        const stBtn = body.querySelector('#sleep-mode-seg .seg-btn[data-smode="stages"]');
        const suBtn = body.querySelector('#sleep-mode-seg .seg-btn[data-smode="summary"]');
        if (stBtn) stBtn.textContent = "作息时间";
        if (suBtn) suBtn.textContent = "时长构成";
        if (data.scope !== "D") {
          selectGlassSegment(segEl, detailState?.sleepMode === "summary" ? suBtn : stBtn);
        }
      } else if (isHrMetric) {
        const mode = detailState?.hrMode === "line" ? "line" : "range";
        selectGlassSegment($("hr-mode-seg"), body.querySelector(`[data-hrmode="${mode}"]`));
      }

      if (navDir !== "resize") {
        syncSleepBreakdownSlot(data, p);
      }
      const lowerStack = $("detail-lower-stack");
      if (lowerStack && navDir !== "resize") {
        const sleepRingHtml = isSleep ? renderSleepRingCard(data, p, 1, lowerAnimCls) : "";
        lowerStack.innerHTML = `${sleepRingHtml}${hrOptionalHtml}${napsHtml}${emotionHtml}${racePredHtml}${highlightsHtml}${rhythmHtml}${subMetricsHtml}`;
      }
    }

    if (isHrMetric) {
      applyLayoutCustom("heart_rate");
      bindHeartRateArrhythmia(data);
    }
    const ecgLink = $("heart-detail-ecg");
    if (ecgLink) ecgLink.onclick = () => openMetricDetail("ecg", { fromTab: detailState?.fromTab });

    // Draw the SVG chart & apply directional micro-motion on navigation
    const wrapEl = $("apple-svg-wrap");
    drawDetailSvgChart(wrapEl, data, p);
    if (navDir === "prev") triggerChartMotion(wrapEl, "chart-slide-prev");
    else if (navDir === "next") triggerChartMotion(wrapEl, "chart-slide-next");
    else if (navDir === "crossfade") triggerChartMotion(wrapEl, "chart-crossfade");
  }

  function renderSleepStageBreakdownHtml(slp, p) {
    if (!slp) return "";
    const deep = Number(slp.deep_min || 0);
    const light = Number(slp.light_min || 0);
    const rem = Number(slp.rem_min || 0);
    const awake = Number(slp.awake_min || 0);
    const tot = Math.max(deep + light + rem + awake, 1);
    return `
      <div class="sleep-stage-pills">
        ${[
          { lbl: "深度睡眠", m: deep, c: p.deep },
          { lbl: "核心睡眠", m: light, c: p.lightSleep },
          { lbl: "快速眼动", m: rem, c: p.rem },
          { lbl: "清醒", m: awake, c: p.awake },
        ]
          .map(
            (s) => `
          <div class="stage-legend-item">
            <span class="ring-swatch" style="background:${s.c}"></span>
            <span><b>${fmtNum(s.m, 0)}m</b> <span class="stage-label">${s.lbl}</span> <span class="card-note">(${Math.round((s.m / tot) * 100)}%)</span></span>
          </div>
        `
          )
          .join("")}
      </div>
    `;
  }

  const EMOTION_SERIES = [
    { key: "pleasant", value: 3, label: "愉悦", color: "var(--emotion-pleasant)" },
    { key: "peace", value: 2, label: "平静", color: "var(--emotion-peace)" },
    { key: "unpleasant", value: 1, label: "不愉悦", color: "var(--emotion-unpleasant)" },
  ];

  const STRESS_LEVELS = [
    { min: 1, label: "放松", color: "var(--stress-relaxed)" },
    { min: 30, label: "正常", color: "var(--emotion-peace)" },
    { min: 60, label: "中等", color: "var(--stress-medium)" },
    { min: 80, label: "偏高", color: "var(--stress-high)" },
  ];

  function stressLevel(value) {
    if (value == null || value < 1 || value > 100) return null;
    let match = STRESS_LEVELS[0];
    for (const level of STRESS_LEVELS) {
      if (value < level.min) break;
      match = level;
    }
    return match;
  }

  function dominantEmotion(emo) {
    return emo?.total
      ? EMOTION_SERIES.reduce((best, series) => emo[series.key] > emo[best.key] ? series : best)
      : null;
  }

  function emotionPercent(emo, key) {
    return emo?.total ? 100 * Number(emo[key] || 0) / emo.total : 0;
  }

  function formatStressValue(value) {
    return value == null ? "—" : fmtNum(value, Number.isInteger(value) ? 0 : 1);
  }

  function stressLegendDot(series) {
    return `<span class="stress-swatch" style="background:${series.color}" aria-hidden="true"></span>`;
  }

  function drawStressChart(wrap, data) {
    const daily = data.scope === "D";
    const mood = detailState?.stressMode !== "stress";
    const lanes = daily && mood;
    const series = mood ? EMOTION_SERIES : STRESS_LEVELS;
    const title = mood ? (lanes ? "情绪时间分布" : "各周期情绪占比") : "压力趋势";
    const raw = (mood ? data.emotion_points : data.stress_points) || [];
    const buckets = data.buckets || [];
    const latestEmotion = raw.at(-1);
    const moodStatus = lanes ? series.find((item) => item.value === latestEmotion?.value) : dominantEmotion(data.emotion);
    const describeStress = (value) => [`${formatStressValue(value)} 分`, stressLevel(value)?.label].filter(Boolean).join(" · ");
    const readout = (label, value, time) => {
      const level = stressLevel(value);
      return `<div class="stress-readout">
        <div><strong>${formatStressValue(value)}</strong><span>${level?.label || ""}</span></div>
        <span class="stress-readout-label"><span style="color:${level?.color || "var(--text-2)"}">${label}</span>${time ? ` ${escapeHtml(time)}` : ""}</span>
      </div>`;
    };
    $("stress-hero").innerHTML = mood
      ? `<div class="stress-readout">
          <div><strong class="stress-emotion-name">${moodStatus?.label || "—"}</strong>${moodStatus ? stressLegendDot(moodStatus) : ""}</div>
          <span class="stress-readout-label"><span style="color:${moodStatus?.color || "var(--text-2)"}">${lanes
            ? (latestEmotion ? "最新值" : "暂无情绪采样") : "占比最高情绪"}</span>${lanes
            ? (latestEmotion ? ` ${escapeHtml(latestEmotion.time)}` : "")
            : ` · ${fmtNum(data.emotion?.total || 0)} 条记录`}</span>
        </div>`
      : readout(daily ? "压力均值" : "本期均值", data.stress_average)
        + (daily ? readout("最新值", data.stress_latest?.value, data.stress_latest?.time) : "");

    const width = Math.max(288, wrap.clientWidth || 340);
    const height = isNarrowPhone() ? 214 : 238;
    const left = 4;
    const right = width - (lanes ? 3 : 36);
    const top = 9;
    const bottom = height - 25;
    const plotHeight = bottom - top;
    const plotWidth = right - left;
    const slotWidth = plotWidth / Math.max(1, buckets.length);
    const xAt = (fraction) => left + fraction * plotWidth;
    const yAt = (value) => bottom - Math.max(0, Math.min(100, value)) * plotHeight / 100;
    const gridValues = lanes ? [0, 100 / 3, 200 / 3, 100] : [0, 25, 50, 75, 100];
    const horizontalGrid = gridValues.map((value) => {
      const y = yAt(value);
      return `<path d="M${left} ${y}H${right}" class="stress-chart-grid"/>${lanes ? "" :
        `<text x="${right + 7}" y="${y + 4}">${value}${mood ? "%" : ""}</text>`}`;
    }).join("");
    const verticalGrid = daily
      ? [0, 6, 12, 18, 24].map((hour) => {
          const x = xAt(hour / 24);
          return `<path d="M${x} ${top}V${bottom}" class="stress-chart-grid ${hour > 0 && hour < 24 ? "dashed" : ""}"/>
            ${hour < 24 ? `<text x="${x + (hour ? 0 : 1)}" y="${height - 6}" text-anchor="${hour ? "middle" : "start"}">${String(hour).padStart(2, "0")}:00</text>` : ""}`;
        }).join("")
      : buckets.map((bucket, index) => bucket.tick ? `<text x="${left + (index + .5) * slotWidth}"
          y="${height - 6}" text-anchor="middle">${escapeHtml(bucket.tick)}</text>` : "").join("");
    const hasPoints = daily ? raw.length > 0 : buckets.some((bucket) => mood ? bucket.emotion?.total : bucket.avg != null);
    const chartId = `stress-plot-${svgUid++}`;
    const dailySlotWidth = plotWidth / 48;
    const barWidth = daily
      ? (lanes ? 4.5 : Math.max(3, Math.min(6.5, dailySlotWidth * .62)))
      : Math.min(19, slotWidth * .57);
    const bars = [];
    const slots = [];

    const addStressBar = (x, value) => {
      const y = yAt(value);
      const color = stressLevel(value)?.color || "var(--text-3)";
      if (value > 0) bars.push(`<rect x="${x - barWidth / 2}" y="${y}" width="${barWidth}"
        height="${bottom - y}" rx="${barWidth / 2}" fill="${color}"/>`);
      else bars.push(`<path d="M${x - barWidth / 2} ${bottom}h${barWidth}" stroke="${color}" stroke-width="2" stroke-linecap="round"/>`);
    };
    if (daily && lanes) {
      const sorted = [...raw].sort((a, b) => a.minute - b.minute);
      const laneSegments = [];
      sorted.forEach((point) => {
        const emotion = series.find((item) => item.value === point.value);
        if (!emotion) return;
        const x = xAt(point.minute / 1440);
        const prev = laneSegments.at(-1);
        const closeEnough = prev
          && prev.emotion.value === emotion.value
          && (point.minute - prev.endMinute <= 45 || (x - prev.endX) <= barWidth + 2.5);
        if (closeEnough) {
          prev.endMinute = point.minute;
          prev.endX = x;
        } else {
          laneSegments.push({ emotion, startMinute: point.minute, endMinute: point.minute, startX: x, endX: x });
        }
        slots.push({ x, label: point.time, detail: emotion.label });
      });
      laneSegments.forEach((seg) => {
        const y = top + (series.indexOf(seg.emotion) + .5) * plotHeight / 3;
        const segW = Math.max(barWidth, (seg.endX - seg.startX) + barWidth);
        bars.push(`<rect x="${(seg.startX - barWidth / 2).toFixed(2)}" y="${(y - 13).toFixed(2)}" width="${segW.toFixed(2)}" height="26"
          rx="${(barWidth / 2).toFixed(2)}" fill="${seg.emotion.color}"/>`);
      });
    } else if (daily) {
      // Bucket raw stress samples into 48 uniform 30-min slots so bar widths & gaps are strictly uniform
      const halfHourBuckets = new Map();
      raw.forEach((point) => {
        const slotIdx = Math.min(47, Math.max(0, Math.floor(point.minute / 30)));
        let bucket = halfHourBuckets.get(slotIdx);
        if (!bucket) {
          bucket = { slotIdx, sum: 0, count: 0, lastTime: point.time, lastMinute: point.minute };
          halfHourBuckets.set(slotIdx, bucket);
        }
        bucket.sum += point.value;
        bucket.count += 1;
        if (point.minute >= bucket.lastMinute) {
          bucket.lastMinute = point.minute;
          bucket.lastTime = point.time;
        }
      });
      [...halfHourBuckets.values()].sort((a, b) => a.slotIdx - b.slotIdx).forEach((bucket) => {
        const avgVal = bucket.sum / bucket.count;
        const x = left + (bucket.slotIdx + .5) * dailySlotWidth;
        addStressBar(x, avgVal);
        slots.push({ x, label: bucket.lastTime, detail: describeStress(avgVal) });
      });
    } else {
      buckets.forEach((bucket, index) => {
        const x = left + (index + .5) * slotWidth;
        const emotion = bucket.emotion;
        let detail = "暂无记录";
        if (mood && emotion?.total) {
          const clipId = `${chartId}-${index}`;
          const rectangle = `x="${x - barWidth / 2}" width="${barWidth}"`;
          let y = top;
          const segments = series.map((item) => {
            const size = emotionPercent(emotion, item.key) * plotHeight / 100;
            const rect = size > 0 ? `<rect ${rectangle} y="${y}" height="${size}" fill="${item.color}"/>` : "";
            y += size;
            return rect;
          }).join("");
          bars.push(`<clipPath id="${clipId}"><rect ${rectangle} y="${top}" height="${plotHeight}" rx="${barWidth / 2}"/></clipPath>
            <g clip-path="url(#${clipId})">${segments}</g>`);
          detail = series.map((item) => `${item.label} ${Math.round(emotionPercent(emotion, item.key))}%`).join(" · ");
        } else if (!mood && bucket.avg != null) {
          addStressBar(x, bucket.avg);
          detail = describeStress(bucket.avg);
        }
        slots.push({ x, label: bucket.scrub_title, detail });
      });
    }

    wrap.innerHTML = `<svg class="apple-svg-chart stress-plot" viewBox="0 0 ${width} ${height}" role="img"
        aria-label="${title}" ${hasPoints ? 'tabindex="0"' : ""}>
        <defs><clipPath id="${chartId}"><rect x="${left - 2}" y="${top}" width="${plotWidth + 4}" height="${plotHeight + 2}"/></clipPath></defs>
        <rect width="${width}" height="${height}" fill="transparent"/>
        ${horizontalGrid}${verticalGrid}
        <g clip-path="url(#${chartId})">${bars.join("")}</g>
        <path class="stress-plot-cursor" visibility="hidden"/>
        ${hasPoints ? "" : `<text class="stress-plot-empty" x="${(left + right) / 2}" y="${(top + bottom) / 2}"
          text-anchor="middle">${daily ? "当日" : "本期"}暂无${mood ? "情绪" : "压力"}采样</text>`}
      </svg>
      <div class="stress-plot-readout" aria-live="polite"></div>
      <div class="stress-legend">${series.map((item) => `<span>${stressLegendDot(item)}${item.label}</span>`).join("")}</div>`;
    if (!hasPoints) return;

    const svg = wrap.querySelector(".stress-plot");
    const cursor = svg.querySelector(".stress-plot-cursor");
    const caption = wrap.querySelector(".stress-plot-readout");
    let selected = -1;
    const select = (index) => {
      if (index === selected) return;
      selected = index;
      const slot = slots[index];
      cursor.setAttribute("visibility", slot ? "visible" : "hidden");
      if (slot) cursor.setAttribute("d", `M${slot.x} ${top}V${bottom}`);
      caption.textContent = slot ? `${slot.label}  ·  ${slot.detail}` : "";
    };
    const pick = (clientX) => {
      const rect = svg.getBoundingClientRect();
      const x = (clientX - rect.left) * width / rect.width;
      const { index } = slots.reduce((best, slot, index) => {
        const distance = Math.abs(slot.x - x);
        return distance < best.distance ? { index, distance } : best;
      }, { index: -1, distance: Infinity });
      select(index);
    };
    bindChartScrubGesture(svg, pick, (event) => {
      if (event.type === "pointercancel" || (event.type === "pointerleave" && event.pointerType !== "touch")) select(-1);
    }, { tapToPick: true });
    svg.oncontextmenu = (event) => event.preventDefault();
    svg.onblur = () => select(-1);
    svg.onkeydown = (event) => {
      if (event.key === "Escape") select(-1);
      else if (event.key === "ArrowLeft") select(Math.max(0, selected - 1));
      else if (event.key === "ArrowRight") select(Math.min(slots.length - 1, selected + 1));
      else return;
      event.preventDefault();
    };
  }

  function renderEmotionBreakdownCard(emo, cardIdx, animCls) {
    const dom = dominantEmotion(emo);
    const positiveCount = EMOTION_SERIES.filter((item) => emotionPercent(emo, item.key) > 0).length;
    let offset = 0;
    const segments = EMOTION_SERIES.map((item) => {
      const size = emotionPercent(emo, item.key);
      if (size <= 0) return "";
      const gap = positiveCount <= 1 ? 0 : Math.min(3.3, size * .8);
      const ring = `<circle cx="64" cy="64" r="50" pathLength="100" stroke="${item.color}"
        stroke-dasharray="${(size - gap).toFixed(3)} 100" stroke-dashoffset="${(-offset - gap / 2).toFixed(3)}"/>`;
      offset += size;
      return ring;
    }).join("");
    return `<section class="card stress-analysis-card ${animCls}" style="--card-idx:${cardIdx}">
      <h3 class="card-title">情绪占比</h3>
      <div class="bc-comp-body stress-comp-body">
        <svg class="bc-donut" viewBox="0 0 128 128" role="img" aria-label="情绪占比环形图">
          <g transform="rotate(-90 64 64)" fill="none" stroke-width="9" stroke-linecap="round">
            <circle cx="64" cy="64" r="50" stroke="var(--border)"/>
            ${segments}
          </g>
          <text x="64" y="59" class="bc-donut-caption">占比最高</text>
          <text x="64" y="77" class="bc-donut-total">${dom?.label || "—"}</text>
        </svg>
        <dl class="bc-comp-legend stress-comp-legend">${EMOTION_SERIES.map((item) => `<div>
          <dt>${stressLegendDot(item)}${item.label}</dt><dd>${fmtNum(emotionPercent(emo, item.key), 1)}%</dd>
        </div>`).join("")}</dl>
      </div>
    </section>`;
  }

  function renderEmotionRhythmCard(rhythm, cardIdx, animCls) {
    const sections = [
      { label: "最愉悦时间段", period: rhythm?.most_pleasant, series: EMOTION_SERIES[0], radius: 76 },
      { label: "最不愉悦时间段", period: rhythm?.most_unpleasant, series: EMOTION_SERIES[2], radius: 63 },
    ];
    const dialPoint = (hour, radius) => {
      const angle = hour * Math.PI / 12;
      return [108 + radius * Math.sin(angle), 108 - radius * Math.cos(angle)].map((v) => Number(v.toFixed(2)));
    };
    const ticks = Array.from({ length: 24 }, (_, hour) => {
      const major = hour % 6 === 0;
      const [x, y] = dialPoint(hour, 99);
      return `<path d="M${dialPoint(hour, major ? 83 : 87).join(" ")}L${dialPoint(hour, 91).join(" ")}"
        class="emotion-clock-tick ${major ? "major" : ""}"/>${major
        ? `<text x="${x}" y="${y + 3.5}" text-anchor="middle">${String(hour).padStart(2, "0")}</text>` : ""}`;
    }).join("");
    const arcs = sections.map(({ period, series, radius }) => {
      if (!period) return "";
      const { start_hour: start, end_hour: end } = period;
      const first = dialPoint(start, radius), last = dialPoint(end, radius);
      const mid = dialPoint(start + ((end - start + 24) % 24) / 2, 45);
      return `<g style="color:${series.color}">
        <path d="M${first.join(" ")}A${radius} ${radius} 0 0 1 ${last.join(" ")}" class="emotion-clock-arc"/>
        <circle cx="${first[0]}" cy="${first[1]}" r="1.7" class="emotion-clock-endpoint"/>
        <circle cx="${last[0]}" cy="${last[1]}" r="1.7" class="emotion-clock-endpoint"/>
        <path d="M108 108L${mid.join(" ")}" class="emotion-clock-hand"/>
      </g>`;
    }).join("");
    return `<section class="card emotion-rhythm-card ${animCls}" style="--card-idx:${cardIdx}">
      <h3 class="card-title">近 30 天情绪节律</h3>
      ${rhythm?.sample_count ? `<div class="emotion-rhythm-body">
        <svg class="emotion-clock" viewBox="0 0 216 216" aria-hidden="true">
          <circle cx="108" cy="108" r="76" class="emotion-clock-ring"/>
          <circle cx="108" cy="108" r="63" class="emotion-clock-ring"/>
          <circle cx="108" cy="108" r="44" class="emotion-clock-inner"/>
          ${ticks}${arcs}<circle cx="108" cy="108" r="5" class="emotion-clock-hub"/>
          <circle cx="108" cy="108" r="2" fill="var(--text-2)"/>
        </svg>
        <div class="emotion-rhythm-legend">
          ${sections.map(({ label, period, series }) => `<div class="emotion-rhythm-row">
            <div>${stressLegendDot(series)}${label}</div>
            <strong>${period ? escapeHtml(period.label) : "暂无可识别时段"}</strong>
            ${period ? `<small>${series.label}占 ${fmtNum(period.ratio_pct, 1)}% · ${fmtNum(period.count)} / ${fmtNum(period.sample_count)} 条</small>` : ""}
          </div>`).join("")}
          <p class="card-note">近 30 天共 ${fmtNum(rhythm.sample_count)} 条情绪记录</p>
        </div>
      </div>` : '<p class="card-note">这 30 天内暂无情绪采样，积累记录后即可查看。</p>'}
    </section>`;
  }

  // -----------------------------------------------------------------------
  // Custom Pixel-Accurate SVG Chart Engine + Pointer Scrubbing
  // -----------------------------------------------------------------------

  function niceBounds(vals, fallbackMin, fallbackMax) {
    if (!vals.length) return [fallbackMin, fallbackMax, [fallbackMin, (fallbackMin + fallbackMax) / 2, fallbackMax]];
    let mn = Math.min(...vals);
    let mx = Math.max(...vals);
    if (mn === mx) {
      mn -= 5;
      mx += 5;
    }
    const span = mx - mn;
    const rawStep = span / 3;
    const pow10 = Math.pow(10, Math.floor(Math.log10(rawStep || 1)));
    const frac = rawStep / pow10;
    const step = (frac <= 1 ? 1 : frac <= 2 ? 2 : frac <= 5 ? 5 : 10) * pow10;
    const lo = Math.floor(mn / step) * step;
    const hi = Math.ceil(mx / step) * step;
    const ticks = [];
    for (let v = lo; v <= hi + step * 0.01; v += step) {
      ticks.push(Math.round(v * 100) / 100);
    }
    return [lo, hi, ticks];
  }

  function smoothNumericSeries(vals, passes = 2) {
    if (!vals || vals.length < 3) return vals ? [...vals] : [];
    const kernel = [1, 2, 3, 2, 1];
    let cur = vals.map(Number);
    const n = cur.length;
    for (let p = 0; p < passes; p += 1) {
      cur = cur.map((v, i) => {
        if (i === 0 || i === n - 1) return v;
        let sw = 0;
        let sv = 0;
        for (let k = -2; k <= 2; k += 1) {
          const j = i + k;
          if (j >= 0 && j < n) {
            const w = kernel[k + 2];
            sw += w;
            sv += cur[j] * w;
          }
        }
        return sv / sw;
      });
    }
    return cur;
  }

  function buildSmoothSvgPath(pts, tension = 0.22) {
    if (!pts || !pts.length) return "";
    if (pts.length === 1) return `M${pts[0].x.toFixed(1)} ${pts[0].y.toFixed(1)}`;
    if (pts.length === 2) return `M${pts[0].x.toFixed(1)} ${pts[0].y.toFixed(1)} L${pts[1].x.toFixed(1)} ${pts[1].y.toFixed(1)}`;
    let d = `M${pts[0].x.toFixed(1)} ${pts[0].y.toFixed(1)}`;
    const n = pts.length;
    for (let i = 0; i < n - 1; i += 1) {
      const p0 = pts[Math.max(0, i - 1)];
      const p1 = pts[i];
      const p2 = pts[i + 1];
      const p3 = pts[Math.min(n - 1, i + 2)];
      const segDx = Math.max(0, p2.x - p1.x);
      const cp1x = p1.x + Math.max(0, Math.min(segDx * 0.45, (p2.x - p0.x) * tension));
      let cp1y = p1.y + (p2.y - p0.y) * tension;
      const cp2x = p2.x - Math.max(0, Math.min(segDx * 0.45, (p3.x - p1.x) * tension));
      let cp2y = p2.y - (p3.y - p1.y) * tension;
      const minY = Math.min(p1.y, p2.y);
      const maxY = Math.max(p1.y, p2.y);
      cp1y = Math.max(minY, Math.min(maxY, cp1y));
      cp2y = Math.max(minY, Math.min(maxY, cp2y));
      d += ` C${cp1x.toFixed(1)} ${cp1y.toFixed(1)}, ${cp2x.toFixed(1)} ${cp2y.toFixed(1)}, ${p2.x.toFixed(1)} ${p2.y.toFixed(1)}`;
    }
    return d;
  }

  function bindChartScrubGesture(svgEl, onPickX, onReset, { tapToPick = false } = {}) {
    let active = false;
    let touchMode = "idle";
    let startX = 0;
    let startY = 0;
    let holdTimer = null;

    const clearHold = () => {
      if (holdTimer) {
        clearTimeout(holdTimer);
        holdTimer = null;
      }
    };

    svgEl.addEventListener("pointerdown", (e) => {
      if (e.pointerType === "touch") {
        clearHold();
        active = false;
        touchMode = "pending";
        startX = e.clientX;
        startY = e.clientY;
        holdTimer = setTimeout(() => {
          holdTimer = null;
          if (touchMode === "pending") {
            touchMode = "scrub";
            active = true;
            onPickX(startX, "touch");
          }
        }, 110);
      } else {
        active = true;
        onPickX(e.clientX, e.pointerType);
      }
    });

    svgEl.addEventListener("pointermove", (e) => {
      if (e.pointerType === "touch") {
        if (touchMode === "scroll") return;
        if (touchMode === "pending") {
          const dx = Math.abs(e.clientX - startX);
          const dy = Math.abs(e.clientY - startY);
          if (dy > 6 && dy >= dx) {
            clearHold();
            touchMode = "scroll";
            return;
          }
          if (dx > 6 && dx > dy) {
            clearHold();
            touchMode = "scrub";
            active = true;
            onPickX(e.clientX, e.pointerType);
          }
          return;
        }
        if (active) onPickX(e.clientX, e.pointerType);
      } else if (active || e.pointerType === "mouse") {
        onPickX(e.clientX, e.pointerType);
      }
    });

    const endScrub = (e) => {
      clearHold();
      if (tapToPick && touchMode === "pending" && e.type === "pointerup") onPickX(e.clientX, "touch");
      const wasActive = active;
      active = false;
      touchMode = "idle";
      if (e.pointerType !== "touch" || wasActive) {
        onReset(e);
      }
    };

    svgEl.addEventListener("pointerup", endScrub);
    svgEl.addEventListener("pointercancel", endScrub);
    svgEl.addEventListener("pointerleave", endScrub);
  }

  function attachScrubHandlers(svgEl, slotZones, defaultHero, onScrubSlot) {
    const lineEl = svgEl.querySelector(".scrub-cursor-line");
    const items = svgEl.querySelectorAll("[data-slot]");
    const bridges = svgEl.querySelectorAll("[data-bprev]");
    const glows = svgEl.querySelectorAll("[data-glow-slot]");
    let lastIdx = -1;
    let cursorVisible = false;

    const reset = () => {
      lastIdx = -1;
      cursorVisible = false;
      if (lineEl) lineEl.setAttribute("opacity", "0");
      items.forEach((el) => {
        el.classList.remove("scrub-hit", "scrub-dim");
        el.setAttribute("opacity", el.dataset.baseOp || "1");
      });
      bridges.forEach((b) => {
        b.classList.remove("scrub-hit", "scrub-dim");
      });
      glows.forEach((g) => {
        g.classList.remove("scrub-glow-hit", "scrub-glow-dim");
        g.setAttribute("opacity", g.dataset.baseOp || "0.28");
      });
      setScrubKicker(defaultHero.kicker);
      $("scrub-value").textContent = defaultHero.primary;
      $("scrub-unit").textContent = defaultHero.unit;
      $("scrub-sub").textContent = defaultHero.sub;
    };

    const pickAtClientX = (clientX, pointerType) => {
      if (!slotZones.length) return;
      const rect = svgEl.getBoundingClientRect();
      const vb = svgEl.viewBox.baseVal;
      const svgX = ((clientX - rect.left) / Math.max(rect.width, 1)) * vb.width;
      let best = slotZones[0];
      let bestDist = Infinity;
      for (let i = 0; i < slotZones.length; i += 1) {
        const d = Math.abs(svgX - slotZones[i].cx);
        if (d < bestDist) {
          bestDist = d;
          best = slotZones[i];
        }
      }
      if (!best) return;
      if (lineEl) {
        if (!cursorVisible) {
          lineEl.classList.add("no-glide");
          lineEl.style.transform = `translateX(${best.cx.toFixed(1)}px)`;
          void lineEl.getBoundingClientRect();
          lineEl.classList.remove("no-glide");
          cursorVisible = true;
        } else {
          lineEl.style.transform = `translateX(${best.cx.toFixed(1)}px)`;
        }
        lineEl.setAttribute("opacity", "1");
      }
      if (lastIdx !== best.index) {
        if (lastIdx !== -1 && pointerType !== "mouse") triggerHapticTick(8);
        lastIdx = best.index;
      }
      items.forEach((el) => {
        const isHit = Number(el.dataset.slot) === best.index;
        el.classList.toggle("scrub-hit", isHit);
        el.classList.toggle("scrub-dim", !isHit);
      });
      bridges.forEach((b) => {
        b.classList.add("scrub-dim");
      });
      glows.forEach((g) => {
        const isHit = Number(g.dataset.glowSlot) === best.index;
        g.classList.toggle("scrub-glow-hit", isHit);
        g.classList.toggle("scrub-glow-dim", !isHit);
      });
      const chosen=best.bucket?.date || best.bucket?.end_date || best.bucket?.end || best.bucket?.key;
      if(detailState && /^\d{4}-\d{2}-\d{2}$/.test(chosen)) detailState.endDate=chosen;
      const readout = onScrubSlot(best);
      setScrubKicker(readout.kicker, true);
      $("scrub-value").textContent = readout.primary;
      $("scrub-unit").textContent = readout.unit;
      const sub=$("scrub-sub");
      if(best.stage){
        const parts=(best.stage.vitals||"").split(" · ");
        sub.innerHTML=["心率","血氧","HRV"].map(name=>{
          const value=parts.find(p=>p.startsWith(name+" "))?.slice(name.length+1) || "—";
          return `<span class="sleep-reading"><small>${name}</small><strong>${escapeHtml(value.replace(/(\d+(?:\.\d+)?)–\1(?=\s)/,"$1"))}</strong></span>`;
        }).join("");
      }else sub.textContent=readout.sub;
    };

    bindChartScrubGesture(svgEl, pickAtClientX, reset);
  }

  // Scrubbing for custom detail charts whose SVG uses a fixed 324-wide viewBox.
  // `slots` are [{ index, cx, ... }] in SVG user units; the vertical cursor line
  // and readout are driven by the same long-press / drag gesture as heart rate.
  function attachSimpleSvgScrub(svgEl, slots, { onPick, onReset } = {}) {
    if (!svgEl || !slots?.length) return;
    svgEl.style.touchAction = "pan-y";
    svgEl.addEventListener("contextmenu", event => event.preventDefault());
    const lineEl = svgEl.querySelector(".scrub-cursor-line");
    let lastIdx = -1;
    const reset = () => {
      lastIdx = -1;
      if (lineEl) lineEl.setAttribute("opacity", "0");
      onReset?.();
    };
    bindChartScrubGesture(svgEl, (clientX, pointerType) => {
      const rect = svgEl.getBoundingClientRect();
      const vbWidth = svgEl.viewBox?.baseVal?.width || 324;
      const svgX = ((clientX - rect.left) / Math.max(rect.width, 1)) * vbWidth;
      let best = slots[0];
      let bestDist = Infinity;
      for (const slot of slots) {
        const dist = Math.abs(svgX - slot.cx);
        if (dist < bestDist) {
          bestDist = dist;
          best = slot;
        }
      }
      if (lastIdx !== best.index) {
        if (lineEl) {
          if (lineEl.getAttribute("opacity") !== "1") lineEl.classList.add("no-glide");
          lineEl.style.transform = `translateX(${Number(best.cx).toFixed(2)}px)`;
          lineEl.setAttribute("opacity", "1");
          if (lineEl.classList.contains("no-glide")) {
            void lineEl.getBoundingClientRect();
            lineEl.classList.remove("no-glide");
          }
        }
        if (lastIdx !== -1 && pointerType !== "mouse") triggerHapticTick(8);
        lastIdx = best.index;
        onPick?.(best, pointerType);
      }
    }, reset);
  }

  function scrubCursorLine(top, bottom, stroke = "var(--text-2)") {
    return `<g class="scrub-cursor-line" opacity="0"><line x1="0" y1="${top}" x2="0" y2="${bottom}" stroke="${stroke}" stroke-width="1.3" stroke-linecap="round"/></g>`;
  }

  function renderSafeXTicksSvg(buckets, pLeft, slotW, pTop, pBot, H, p) {
    const estWidth = (str) => {
      let w = 0;
      for (const ch of String(str)) {
        w += ch.charCodeAt(0) > 127 ? 10.5 : 6.2;
      }
      return w;
    };
    const items = [];
    buckets.forEach((b, i) => {
      if (b && b.tick) {
        const text = String(b.tick);
        items.push({
          i,
          text,
          cx: pLeft + (i + 0.5) * slotW,
          w: estWidth(text),
        });
      }
    });
    if (!items.length) return "";

    const minGap = 7;
    // If every bucket has a tick (e.g. 12 months in year view) and labels would crowd,
    // use a uniform stride so spacing stays even instead of getting tighter on 10月/11月/12月.
    let candidates = items;
    if (items.length >= 8 && items.length >= buckets.length * 0.8) {
      const maxW = Math.max(...items.map((it) => it.w));
      const stride = Math.max(1, Math.ceil((maxW + minGap) / Math.max(slotW, 1)));
      if (stride > 1) {
        candidates = items.filter((_, idx) => idx % stride === 0);
      }
    }

    let lastRight = -Infinity;
    const out = [];
    candidates.forEach((it) => {
      const left = it.cx - it.w / 2;
      if (left < lastRight + minGap) return;
      lastRight = it.cx + it.w / 2;
      const x = it.cx.toFixed(1);
      out.push(`
        <line x1="${x}" y1="${pTop}" x2="${x}" y2="${pBot}" stroke="${p.grid}" stroke-width="1" stroke-dasharray="2 3"/>
        <text x="${x}" y="${H - 6}" text-anchor="middle" font-size="10.5" font-weight="600" fill="${p.text2}">${escapeHtml(it.text)}</text>
      `);
    });
    return out.join("");
  }

  function drawSleepScheduleSvg(wrapEl, data, p) {
    const buckets = data.buckets || [];
    const allH = [];
    buckets.forEach((b) => {
      if (b.bed_h != null) allH.push(Number(b.bed_h));
      if (b.wake_h != null) allH.push(Number(b.wake_h));
    });

    if (!allH.length) {
      wrapEl.innerHTML = '<div class="empty-inline-box">当前周期暂无作息时间记录（可切换 时长构成 查看总时长）</div>';
      return;
    }

    const uid = ++svgUid;
    const W = Math.max(300, Math.round(wrapEl.clientWidth || 340));
    const H = isNarrowPhone() ? 215 : 240;
    const pLeft = 4;
    const pRight = W - 44;
    const pTop = 12;
    const pBot = H - 24;
    const plotW = Math.max(100, pRight - pLeft);
    const plotH = Math.max(90, pBot - pTop);
    const n = Math.max(buckets.length, 1);
    const slotW = plotW / n;
    const barW = Math.max(5, Math.min(18, slotW * 0.52));

    let yLo = Math.floor((Math.min(...allH) - 0.25) / 2) * 2;
    let yHi = Math.ceil((Math.max(...allH) + 0.25) / 2) * 2;
    if (yHi - yLo < 8) yHi = yLo + 8;

    const mapY = (h) => pTop + ((Number(h) - yLo) / Math.max(yHi - yLo, 1e-6)) * plotH;
    const stepH = (yHi - yLo) <= 14 ? 2 : 4;
    const gridLines = [];
    for (let h = yLo; h <= yHi + 0.01; h += stepH) {
      const y = mapY(h).toFixed(1);
      const dispH = Math.round(h) % 24;
      const lbl = `${String(dispH).padStart(2, "0")}:00`;
      gridLines.push(`
        <line x1="${pLeft}" y1="${y}" x2="${pRight}" y2="${y}" stroke="${p.grid}" stroke-width="1"/>
        <text x="${W - 2}" y="${(Number(y) + 3.5).toFixed(1)}" text-anchor="end" font-size="10.5" font-weight="600" fill="${p.text2}">${lbl}</text>
      `);
    }

    const xTicksSvg = renderSafeXTicksSvg(buckets, pLeft, slotW, pTop, pBot, H, p);

    const colMap = { a: p.awake, r: p.rem, l: p.lightSleep, d: p.deep };
    const clipDefs = [];
    const shapes = [];
    const slotZones = [];

    buckets.forEach((b, i) => {
      const cx = pLeft + (i + 0.5) * slotW;
      const staggerMs = Math.min(240, Math.round((i / Math.max(n, 1)) * 200));
      slotZones.push({ index: i, cx, bucket: b });

      if (b.bed_h == null || b.wake_h == null) return;
      const yTop = mapY(b.bed_h);
      const yBot = mapY(b.wake_h);
      const spanH = Math.max(6, yBot - yTop);
      const xL = cx - barW / 2;
      const rad = Math.min(barW / 2, spanH / 2);
      const segs = b.stage_segs || [];
      if (segs.length) {
        const clipId = `slp-sched-${uid}-${i}`;
        clipDefs.push(`<clipPath id="${clipId}"><rect x="${xL.toFixed(1)}" y="${yTop.toFixed(1)}" width="${barW.toFixed(1)}" height="${spanH.toFixed(1)}" rx="${rad.toFixed(1)}"/></clipPath>`);
        const segRects = segs
          .map((s) => {
            const c = colMap[s[0]] || p.lightSleep;
            const sy1 = mapY(s[1]);
            const sy2 = mapY(s[2]);
            const sh = Math.max(1.2, sy2 - sy1 + 0.35);
            return `<rect x="${xL.toFixed(1)}" y="${sy1.toFixed(1)}" width="${barW.toFixed(1)}" height="${sh.toFixed(1)}" fill="${c}"/>`;
          })
          .join("");
        shapes.push(`
          <g class="svg-cap-expand" style="--stagger:${staggerMs}ms" data-slot="${i}" data-base-op="0.96" opacity="0.96" clip-path="url(#${clipId})">
            <rect x="${xL.toFixed(1)}" y="${yTop.toFixed(1)}" width="${barW.toFixed(1)}" height="${spanH.toFixed(1)}" fill="${p.lightSleep}" fill-opacity="0.22"/>
            ${segRects}
          </g>
        `);
      } else {
        shapes.push(`<rect class="svg-cap-expand" style="--stagger:${staggerMs}ms" data-slot="${i}" data-base-op="0.88" opacity="0.88" x="${xL.toFixed(1)}" y="${yTop.toFixed(1)}" width="${barW.toFixed(1)}" height="${spanH.toFixed(1)}" rx="${rad.toFixed(1)}" fill="${p.indigo}"/>`);
      }
    });

    const hasDetailedSegs = buckets.some((b) => (b.stage_segs || []).length > 0);
    const legendHtml = hasDetailedSegs
      ? `
        <div class="chart-legend-row" style="margin-top:8px;">
          <span class="chart-legend-item"><span class="ring-swatch" style="background:${p.deep}"></span>深睡</span>
          <span class="chart-legend-item"><span class="ring-swatch" style="background:${p.lightSleep}"></span>核心</span>
          <span class="chart-legend-item"><span class="ring-swatch" style="background:${p.rem}"></span>快速眼动</span>
          <span class="chart-legend-item"><span class="ring-swatch" style="background:${p.awake}"></span>清醒</span>
        </div>
      `
      : "";

    wrapEl.innerHTML = `
      <svg class="apple-svg-chart" viewBox="0 0 ${W} ${H}">
        ${clipDefs.length ? `<defs>${clipDefs.join("")}</defs>` : ""}
        ${gridLines.join("")}
        ${xTicksSvg}
        ${shapes.join("")}
        <g class="scrub-cursor-line" opacity="0">
          <line x1="0" y1="${pTop}" x2="0" y2="${pBot}" stroke="${p.text2}" stroke-width="1.5"/>
          <circle cx="0" cy="${pTop}" r="3.5" fill="${p.indigo}" stroke="${p.surfaceSolid}" stroke-width="1.4"/>
        </g>
      </svg>
      ${legendHtml}
    `;

    const defaultHero = {
      kicker: data.hero?.kicker || "",
      primary: data.hero?.primary || "-",
      unit: data.hero?.unit || "",
      sub: getDefaultHeroSub(data),
    };
    const svgEl = wrapEl.querySelector("svg");
    attachScrubHandlers(svgEl, slotZones, defaultHero, ({ bucket: b }) => ({
      kicker: b.scrub_title,
      primary: b.bed_hm && b.bed_hm !== "-" ? `${b.bed_hm} – ${b.wake_hm}` : (b.val != null ? fmtMinHmCn(b.val) : "-"),
      unit: "",
      sub: b.val != null ? `总睡眠 ${fmtMinHmCn(b.val)}${b.score != null ? ` · 评分 ${fmtNum(b.score, 0)}` : ""}` : "无睡眠数据",
    }));
  }

  function dailyRestingHeartRate(data) {
    const value = data.resting_hr;
    return data.metric === "heart_rate" && data.scope === "D" && Number.isFinite(value)
      && value >= 20 && value <= 220 ? value : null;
  }

  function restingHeartRateReferenceSvg(value, left, right, mapY, top) {
    if (value == null) return "";
    const y = mapY(value).toFixed(1);
    return `<g class="hr-rest-reference">
      <line x1="${left}" x2="${right}" y1="${y}" y2="${y}" stroke-dasharray="4 3"/>
      <text x="${right - 3}" y="${Number(y) - top < 12 ? Number(y) + 11 : Number(y) - 4}" text-anchor="end">静息 ${fmtNum(value, 0)}</text>
    </g>`;
  }

  function drawHeartRateLineChartSvg(wrapEl, data, p) {
    if (!wrapEl) return;
    const accent = METRIC_META.heart_rate.colorVar;
    const W = Math.max(300, Math.round(wrapEl.clientWidth || 340));
    const H = isNarrowPhone() ? 205 : 235;
    const pLeft = 4;
    const pRight = W - 40;
    const pTop = 14;
    const pBot = H - 24;
    const plotW = Math.max(100, pRight - pLeft);
    const plotH = Math.max(80, pBot - pTop);
    const defaultHero = {
      kicker: data.hero?.kicker || "心率范围",
      primary: data.hero?.primary || "-",
      unit: data.hero?.unit || "次/分",
      sub: getDefaultHeroSub(data),
    };

    const yLo = 20;
    const yHi = 220;
    const yTicks = [20, 70, 120, 170, 220];
    const mapY = (v) => pTop + ((yHi - Math.max(yLo, Math.min(yHi, Number(v)))) / (yHi - yLo)) * plotH;
    const restingHr = dailyRestingHeartRate(data);
    const restRefSvg = restingHeartRateReferenceSvg(restingHr, pLeft, pRight, mapY, pTop);
    const hrSeries = data.scope === "D" ? (data.hr_series || []) : [];
    if (data.scope === "D" && hrSeries.length >= 2) {
      const mapX = (m) => pLeft + (Math.max(0, Math.min(1440, Number(m))) / 1440) * plotW;

      const gridSvg = yTicks
        .map((t) => {
          const y = mapY(t).toFixed(1);
          return `<line x1="${pLeft}" y1="${y}" x2="${pRight}" y2="${y}" stroke="${p.grid}" stroke-width="1"/><text x="${W - 2}" y="${(Number(y) + 3.5).toFixed(1)}" text-anchor="end" font-size="10.5" font-weight="600" fill="${p.text2}">${Math.round(t)}</text>`;
        })
        .join("");
      const xTicksSvg = [0, 360, 720, 1080, 1440]
        .map((m) => {
          const x = mapX(m).toFixed(1);
          const lbl = m === 1440 ? "24时" : `${Math.round(m / 60)}时`;
          const anchor = m === 0 ? "start" : m === 1440 ? "end" : "middle";
          return `<line x1="${x}" y1="${pTop}" x2="${x}" y2="${pBot}" stroke="${p.grid}" stroke-width="1" stroke-dasharray="2 3"/><text x="${x}" y="${H - 6}" text-anchor="${anchor}" font-size="10.5" font-weight="600" fill="${p.text2}">${lbl}</text>`;
        })
        .join("");

      const pts = hrSeries.map((pt) => ({ x: mapX(pt.m), y: mapY(pt.v), rawY: Number(pt.v), pt }));
      const groups = [];
      for (const node of pts) {
        const cur = groups.at(-1);
        if (!cur || node.pt.m - cur.at(-1).pt.m > 65) groups.push([node]);
        else cur.push(node);
      }
      const linePaths = groups.map((g) => buildSmoothSvgPath(g, 0.16)).filter(Boolean);
      const areaPaths = groups.map((g, idx) => `${linePaths[idx]} L${g.at(-1).x.toFixed(1)} ${pBot} L${g[0].x.toFixed(1)} ${pBot} Z`).join(" ");
      const lowPt = pts.reduce((a, b) => (a.rawY <= b.rawY ? a : b));
      const highPt = pts.reduce((a, b) => (a.rawY >= b.rawY ? a : b));
      const uid = ++svgUid;

      wrapEl.innerHTML = `
        <svg class="apple-svg-chart" viewBox="0 0 ${W} ${H}">
          <defs>
            <linearGradient id="hr-day-grad-${uid}" x1="0" y1="0" x2="0" y2="1">
              <stop offset="0%" stop-color="${accent}" stop-opacity="0.28"/>
              <stop offset="100%" stop-color="${accent}" stop-opacity="0.02"/>
            </linearGradient>
          </defs>
          ${gridSvg}
          ${xTicksSvg}
          ${restRefSvg}
          <path class="svg-line-draw" d="${areaPaths}" fill="url(#hr-day-grad-${uid})"/>
          ${linePaths.map((lp) => `<path class="svg-line-draw" d="${lp}" fill="none" stroke="${accent}" stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round"/>`).join("")}
          ${extremeDots(lowPt, highPt, accent, (k) => k.x, (k) => k.y, false)}
          <line id="hr-day-cursor-${uid}" x1="0" y1="${pTop}" x2="0" y2="${pBot}" stroke="${p.text2}" stroke-width="1.4" opacity="0"/>
          <circle id="hr-day-dot-${uid}" cx="0" cy="0" r="4.2" fill="${accent}" stroke="${p.surfaceSolid}" stroke-width="1.6" opacity="0"/>
        </svg>
        <div class="chart-legend-row">
          <span class="chart-legend-item"><span class="ring-swatch" style="background:${accent}"></span>连续心率轨迹</span>
        </div>
      `;

      const svgEl = wrapEl.querySelector("svg");
      const cursorLine = $(`hr-day-cursor-${uid}`);
      const cursorDot = $(`hr-day-dot-${uid}`);
      let lastHitPt = null;
      bindChartScrubGesture(
        svgEl,
        (clientX, pointerType) => {
          const rect = svgEl.getBoundingClientRect();
          const svgX = Math.max(pLeft, Math.min(pRight, ((clientX - rect.left) * W) / Math.max(rect.width, 1)));
          let best = pts[0];
          let bestDist = Infinity;
          for (let i = 0; i < pts.length; i += 1) {
            const d = Math.abs(pts[i].x - svgX);
            if (d < bestDist) {
              bestDist = d;
              best = pts[i];
            }
          }
          if (!best) return;
          cursorLine.setAttribute("x1", best.x.toFixed(1));
          cursorLine.setAttribute("x2", best.x.toFixed(1));
          cursorLine.setAttribute("opacity", "1");
          cursorDot.setAttribute("cx", best.x.toFixed(1));
          cursorDot.setAttribute("cy", best.y.toFixed(1));
          cursorDot.setAttribute("opacity", "1");
          if (pointerType !== "mouse" && lastHitPt && lastHitPt !== best) {
            triggerHapticTick(8);
          }
          lastHitPt = best;
          setScrubKicker(`${data.anchor_end || ""} ${best.pt.t}`.trim(), true);
          $("scrub-value").textContent = `${Math.round(best.rawY)}`;
          $("scrub-unit").textContent = "次/分";
          $("scrub-sub").textContent = "连续心率采样";
        },
        () => {
          lastHitPt = null;
          cursorLine.setAttribute("opacity", "0");
          cursorDot.setAttribute("opacity", "0");
          setScrubKicker(defaultHero.kicker);
          $("scrub-value").textContent = defaultHero.primary;
          $("scrub-unit").textContent = defaultHero.unit;
          $("scrub-sub").textContent = defaultHero.sub;
        }
      );
      return;
    }

    const buckets = data.buckets || [];
    const n = Math.max(buckets.length, 1);
    const slotW = plotW / n;

    const gridSvg = yTicks
      .map((t) => {
        const y = mapY(t).toFixed(1);
        return `<line x1="${pLeft}" y1="${y}" x2="${pRight}" y2="${y}" stroke="${p.grid}" stroke-width="1"/><text x="${W - 2}" y="${(Number(y) + 3.5).toFixed(1)}" text-anchor="end" font-size="10.5" font-weight="600" fill="${p.text2}">${Math.round(t)}</text>`;
      })
      .join("");
    const xTicksSvg = renderSafeXTicksSvg(buckets, pLeft, slotW, pTop, pBot, H, p);

    const avgGroups = [];
    const envGroups = [];
    const restGroups = [];
    const dotShapes = [];
    const slotZones = [];
    let prevAvg = false;
    let prevEnv = false;
    let prevRest = false;

    buckets.forEach((b, i) => {
      const cx = pLeft + (i + 0.5) * slotW;
      slotZones.push({ index: i, cx, bucket: b });
      const avgVal = b.avg ?? (b.min != null && b.max != null ? (Number(b.min) + Number(b.max)) / 2 : b.rest);
      const staggerMs = Math.min(260, Math.round((i / n) * 220));
      if (avgVal != null) {
        const pt = { x: cx, y: mapY(avgVal) };
        if (!prevAvg) avgGroups.push([]);
        avgGroups.at(-1).push(pt);
        prevAvg = true;
        const rad = Math.max(2.8, Math.min(4.8, slotW * 0.16));
        dotShapes.push(`<circle class="svg-cap-expand" style="--stagger:${staggerMs}ms" data-slot="${i}" data-base-op="1" opacity="1" cx="${cx.toFixed(1)}" cy="${pt.y.toFixed(1)}" r="${rad.toFixed(1)}" fill="${accent}" stroke="${p.surfaceSolid}" stroke-width="1.4"/>`);
      } else {
        prevAvg = false;
      }

      if (b.min != null && b.max != null) {
        const entry = { x: cx, yTop: mapY(b.max), yBot: mapY(b.min) };
        if (!prevEnv) envGroups.push([]);
        envGroups.at(-1).push(entry);
        prevEnv = true;
      } else {
        prevEnv = false;
      }

      if (b.rest != null) {
        const rPt = { x: cx, y: mapY(b.rest) };
        if (!prevRest) restGroups.push([]);
        restGroups.at(-1).push(rPt);
        prevRest = true;
      } else {
        prevRest = false;
      }
    });

    const envSvg = envGroups
      .map((g) => {
        if (g.length < 2) return "";
        const topPts = g.map((e) => `${e.x.toFixed(1)},${e.yTop.toFixed(1)}`);
        const botPts = [...g].reverse().map((e) => `${e.x.toFixed(1)},${e.yBot.toFixed(1)}`);
        return `<polygon points="${topPts.concat(botPts).join(" ")}" fill="${accent}" fill-opacity="0.14"/>`;
      })
      .join("");
    const lineSvg = avgGroups
      .filter((g) => g.length > 1)
      .map((g) => `<path class="svg-line-draw" d="${buildSmoothSvgPath(g)}" fill="none" stroke="${accent}" stroke-width="2.4" stroke-linecap="round" stroke-linejoin="round"/>`)
      .join("");
    const restLineSvg = restGroups
      .filter((g) => g.length > 1)
      .map((g) => `<path class="svg-line-draw" d="${buildSmoothSvgPath(g)}" fill="none" stroke="${p.text2}" stroke-width="1.5" stroke-dasharray="4 3" opacity="0.72"/>`)
      .join("");

    wrapEl.innerHTML = `
      <svg class="apple-svg-chart" viewBox="0 0 ${W} ${H}">
        ${gridSvg}
        ${xTicksSvg}
        ${envSvg}
        ${restRefSvg}
        ${restLineSvg}
        ${lineSvg}
        ${dotShapes.join("")}
        <g class="scrub-cursor-line" opacity="0">
          <line x1="0" y1="${pTop}" x2="0" y2="${pBot}" stroke="${p.text2}" stroke-width="1.5"/>
          <circle cx="0" cy="${pTop}" r="3.5" fill="${accent}" stroke="${p.surfaceSolid}" stroke-width="1.4"/>
        </g>
      </svg>
      <div class="chart-legend-row">
        <span class="chart-legend-item"><span class="ring-swatch" style="background:${accent}"></span>均值折线</span>
        <span class="chart-legend-item"><span class="ring-swatch" style="background:${accent};opacity:0.25"></span>高低波动带</span>
        ${data.scope !== "D" ? `<span class="chart-legend-item"><span class="ring-swatch" style="background:${p.text2};opacity:0.7"></span>静息心率</span>` : ""}
      </div>
    `;

    attachScrubHandlers(wrapEl.querySelector("svg"), slotZones, defaultHero, ({ bucket: b }) => {
      const avgVal = b.avg ?? (b.min != null && b.max != null ? Math.round((Number(b.min) + Number(b.max)) / 2) : null);
      const rngTxt = b.min != null && b.max != null ? `范围 ${b.min}–${b.max} bpm` : "";
      const restTxt = b.rest != null ? `静息 ${b.rest} bpm` : "";
      return {
        kicker: b.scrub_title,
        primary: avgVal != null ? `${fmtNum(avgVal, 1)}` : "-",
        unit: "次/分",
        sub: [rngTxt, restTxt].filter(Boolean).join(" · ") || "暂无记录",
      };
    });
  }

  function drawAltitudeLineChartSvg(wrapEl, data, p) {
    if (!wrapEl) return;
    const accent = METRIC_META.altitude.colorVar;
    const W = Math.max(300, Math.round(wrapEl.clientWidth || 340));
    const H = isNarrowPhone() ? 205 : 235;
    const pLeft = 4;
    const pRight = W - 44;
    const pTop = 14;
    const pBot = H - 24;
    const plotW = Math.max(100, pRight - pLeft);
    const plotH = Math.max(80, pBot - pTop);
    const defaultHero = {
      kicker: data.hero?.kicker || "海拔范围",
      primary: data.hero?.primary || "-",
      unit: data.hero?.unit || "米",
      sub: getDefaultHeroSub(data),
    };
    const series = data.altitude_series || [];
    const vals = series.map((pt) => Number(pt.v));
    const rawMin = Math.min(...vals);
    const rawMax = Math.max(...vals);
    const pad = Math.max(5, (rawMax - rawMin) * 0.15);
    const [yLo, yHi, yTicks] = niceBounds([rawMin - pad, rawMax + pad], 0, 100);
    const mapX = (m) => pLeft + (Math.max(0, Math.min(1440, Number(m))) / 1440) * plotW;
    const mapY = (v) => pTop + ((yHi - Number(v)) / Math.max(yHi - yLo, 1e-6)) * plotH;

    const gridSvg = yTicks
      .filter((t) => t >= yLo && t <= yHi)
      .map((t) => {
        const y = mapY(t).toFixed(1);
        return `<line x1="${pLeft}" y1="${y}" x2="${pRight}" y2="${y}" stroke="${p.grid}" stroke-width="1"/><text x="${W - 2}" y="${(Number(y) + 3.5).toFixed(1)}" text-anchor="end" font-size="10.5" font-weight="600" fill="${p.text2}">${Math.round(t)}m</text>`;
      })
      .join("");
    const xTicksSvg = [0, 360, 720, 1080, 1440]
      .map((m) => {
        const x = mapX(m).toFixed(1);
        const lbl = m === 1440 ? "24时" : `${Math.round(m / 60)}时`;
        const anchor = m === 0 ? "start" : m === 1440 ? "end" : "middle";
        return `<line x1="${x}" y1="${pTop}" x2="${x}" y2="${pBot}" stroke="${p.grid}" stroke-width="1" stroke-dasharray="2 3"/><text x="${x}" y="${H - 6}" text-anchor="${anchor}" font-size="10.5" font-weight="600" fill="${p.text2}">${lbl}</text>`;
      })
      .join("");

    const pts = series.map((pt) => ({ x: mapX(pt.m), y: mapY(pt.v), rawY: Number(pt.v), pt }));
    const groups = [];
    for (const node of pts) {
      const cur = groups.at(-1);
      if (!cur || node.pt.m - cur.at(-1).pt.m > 65) groups.push([node]);
      else cur.push(node);
    }
    const linePaths = groups.map((g) => buildSmoothSvgPath(g, 0.16)).filter(Boolean);
    const areaPaths = groups.map((g, idx) => `${linePaths[idx]} L${g.at(-1).x.toFixed(1)} ${pBot} L${g[0].x.toFixed(1)} ${pBot} Z`).join(" ");
    const lowPt = pts.reduce((a, b) => (a.rawY <= b.rawY ? a : b));
    const highPt = pts.reduce((a, b) => (a.rawY >= b.rawY ? a : b));
    const uid = ++svgUid;

    wrapEl.innerHTML = `
      <svg class="apple-svg-chart" viewBox="0 0 ${W} ${H}">
        <defs>
          <linearGradient id="alt-day-grad-${uid}" x1="0" y1="0" x2="0" y2="1">
            <stop offset="0%" stop-color="${accent}" stop-opacity="0.28"/>
            <stop offset="100%" stop-color="${accent}" stop-opacity="0.02"/>
          </linearGradient>
        </defs>
        ${gridSvg}
        ${xTicksSvg}
        <path class="svg-line-draw" d="${areaPaths}" fill="url(#alt-day-grad-${uid})"/>
        ${linePaths.map((lp) => `<path class="svg-line-draw" d="${lp}" fill="none" stroke="${accent}" stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round"/>`).join("")}
        ${extremeDots(lowPt, highPt, accent, (k) => k.x, (k) => k.y, false)}
        <line id="alt-day-cursor-${uid}" x1="0" y1="${pTop}" x2="0" y2="${pBot}" stroke="${p.text2}" stroke-width="1.4" opacity="0"/>
        <circle id="alt-day-dot-${uid}" cx="0" cy="0" r="4.2" fill="${accent}" stroke="${p.surfaceSolid}" stroke-width="1.6" opacity="0"/>
      </svg>
      <div class="chart-legend-row">
        <span class="chart-legend-item"><span class="ring-swatch" style="background:${accent}"></span>全天海拔曲线</span>
      </div>
    `;

    const svgEl = wrapEl.querySelector("svg");
    const cursorLine = $(`alt-day-cursor-${uid}`);
    const cursorDot = $(`alt-day-dot-${uid}`);
    let lastHitPt = null;
    bindChartScrubGesture(
      svgEl,
      (clientX, pointerType) => {
        const rect = svgEl.getBoundingClientRect();
        const svgX = Math.max(pLeft, Math.min(pRight, ((clientX - rect.left) * W) / Math.max(rect.width, 1)));
        let best = pts[0];
        let bestDist = Infinity;
        for (let i = 0; i < pts.length; i += 1) {
          const d = Math.abs(pts[i].x - svgX);
          if (d < bestDist) {
            bestDist = d;
            best = pts[i];
          }
        }
        if (!best) return;
        cursorLine.setAttribute("x1", best.x.toFixed(1));
        cursorLine.setAttribute("x2", best.x.toFixed(1));
        cursorLine.setAttribute("opacity", "1");
        cursorDot.setAttribute("cx", best.x.toFixed(1));
        cursorDot.setAttribute("cy", best.y.toFixed(1));
        cursorDot.setAttribute("opacity", "1");
        if (lastHitPt !== best.pt) {
          if (pointerType === "touch") hapticLight();
          lastHitPt = best.pt;
          updateDetailHero({
            kicker: `${data.end_date || ""} ${best.pt.t}`,
            primary: `${fmtNum(best.pt.v, 1)}`,
            unit: "米",
            sub: `当日区间 ${data.hero?.primary || "-"} 米`,
          });
        }
      },
      () => {
        lastHitPt = null;
        cursorLine.setAttribute("opacity", "0");
        cursorDot.setAttribute("opacity", "0");
        updateDetailHero(defaultHero);
      }
    );
  }

  function drawDetailSvgChart(wrapEl, data, p) {
    if (!wrapEl) return;
    if (data.metric === "stress") {
      drawStressChart(wrapEl, data);
      return;
    }
    if (data.metric === "altitude" && data.scope === "D" && (data.altitude_series || []).length >= 2) {
      drawAltitudeLineChartSvg(wrapEl, data, p);
      return;
    }
    if (data.metric === "heart_rate" && detailState?.hrMode === "line") {
      drawHeartRateLineChartSvg(wrapEl, data, p);
      return;
    }
    if (data.metric === "sleep" && data.scope === "D") {
      drawSleepHypnogramSvg(wrapEl, data, p);
      return;
    }
    if (data.metric === "sleep" && detailState?.sleepMode !== "summary") {
      drawSleepScheduleSvg(wrapEl, data, p);
      return;
    }

    const buckets = data.buckets || [];
    const W = Math.max(300, Math.round(wrapEl.clientWidth || 340));
    const H = isNarrowPhone() ? 205 : 235;
    const pLeft = 4;
    const pRight = W - 40;
    const pTop = 14;
    const pBot = H - 24;
    const plotW = Math.max(100, pRight - pLeft);
    const plotH = Math.max(80, pBot - pTop);
    const n = Math.max(buckets.length, 1);
    const slotW = plotW / n;
    const barW = Math.max(4, Math.min(20, slotW * 0.54));

    const defaultHero = {
      kicker: data.hero?.kicker || "",
      primary: data.hero?.primary || "-",
      unit: data.hero?.unit || "",
      sub: getDefaultHeroSub(data),
    };

    const isBarMetric =
      data.metric === "steps" ||
      data.metric === "active_energy" ||
      data.metric === "basal_energy" ||
      data.metric === "distance";
    const isHollowLine = data.metric === "resting_hr";

    // Determine Y bounds across metrics
    let vals = [];
    if (isBarMetric) {
      vals = buckets.map((b) => b.val).filter((v) => v != null).map(Number);
      if (data.scope !== "D" && data.goal) vals.push(Number(data.goal));
      vals.push(0);
    } else if (data.metric === "sleep") {
      vals = buckets.map((b) => b.val).filter((v) => v != null).map(Number);
      if (data.goal_min) vals.push(Number(data.goal_min));
      vals.push(0);
    } else if (data.metric === "spo2") {
      vals = buckets.flatMap((b) => [b.min, b.max, b.avg]).filter((v) => v != null).map(Number);
      vals.push(95, 100);
    } else if (data.metric === "hrv" || isHollowLine) {
      vals = buckets.flatMap((b) => [b.min, b.max, b.avg]).filter((v) => v != null).map(Number);
      if (data.metric === "hrv" && data.baseline) vals.push(data.baseline.low, data.baseline.high);
    } else if (data.metric === "vo2max" || data.metric === "running_index") {
      vals = buckets.flatMap((b) => [b.min, b.max, b.avg]).filter((v) => v != null).map(Number);
      if (data.metric === "vo2max" && vals.length) vals.push(Math.min(...vals) - 3, Math.max(...vals) + 3, 52);
    } else if (data.metric === "training_index") {
      vals = buckets.flatMap((b) => [b.ctl, b.atl]).filter((v) => v != null).map(Number);
      vals.push(0);
    } else {
      vals = buckets.flatMap((b) => [b.min, b.max, b.rest, b.avg]).filter((v) => v != null).map(Number);
    }

    const fallbackMin =
      isBarMetric || data.metric === "sleep" || data.metric === "training_index" || data.metric === "altitude"
        ? 0
        : data.metric === "vo2max" || data.metric === "running_index"
          ? 35
          : 40;
    const fallbackMax =
      data.metric === "spo2"
        ? 100
        : data.metric === "altitude"
          ? 100
          : data.metric === "steps"
          ? 10000
          : data.metric === "active_energy"
            ? 600
            : data.metric === "basal_energy"
              ? 2200
              : data.metric === "distance"
                ? 10
                : data.metric === "vo2max" || data.metric === "running_index"
                  ? 65
                  : data.metric === "training_index"
                    ? 60
                    : 120;
    const restingHr = dailyRestingHeartRate(data);
    if (restingHr != null) vals.push(restingHr);
    const [rawLo, rawHi, yTicks] = niceBounds(vals, fallbackMin, fallbackMax);
    const yLo = isBarMetric || data.metric === "sleep" || data.metric === "training_index" ? 0 : rawLo;
    const yHi = data.metric === "spo2" ? Math.min(100, Math.max(rawHi, 100)) : rawHi;
    const mapY = (v) => pTop + ((yHi - Number(v)) / Math.max(yHi - yLo, 1e-6)) * plotH;

    // Horizontal Y grid + right-aligned Y labels
    const gridSvg = yTicks
      .filter((t) => t >= yLo && t <= yHi)
      .map((t) => {
        const y = mapY(t).toFixed(1);
        const lbl = data.metric === "sleep"
          ? `${Math.round(t / 60)}h`
          : t >= 10000
            ? `${(t / 1000).toFixed(0)}k`
            : data.metric === "distance" && t < 10 && t % 1 !== 0
              ? t.toFixed(1)
              : `${t}`;
        return `
          <line x1="${pLeft}" y1="${y}" x2="${pRight}" y2="${y}" stroke="${p.grid}" stroke-width="1"/>
          <text x="${W - 2}" y="${(Number(y) + 3.5).toFixed(1)}" text-anchor="end" font-size="10.5" font-weight="600" fill="${p.text2}">${lbl}</text>
        `;
      })
      .join("");

    // X ticks + faint vertical week/day markers
    const xTicksSvg = renderSafeXTicksSvg(buckets, pLeft, slotW, pTop, pBot, H, p);

    let extraLayer = restingHeartRateReferenceSvg(restingHr, pLeft, pRight, mapY, pTop);
    const shapes = [];
    const slotZones = [];

    if (data.metric === "hrv" && data.baseline) {
      const byTop = mapY(Math.min(yHi, data.baseline.high));
      const byBot = mapY(Math.max(yLo, data.baseline.low));
      extraLayer += `
        <rect x="${pLeft}" y="${byTop.toFixed(1)}" width="${plotW.toFixed(1)}" height="${Math.max(4, byBot - byTop).toFixed(1)}" rx="6" fill="${p.baselineBand}"/>
        <text x="${pLeft + 6}" y="${(byTop + 12).toFixed(1)}" font-size="10" font-weight="700" fill="${p.green}">个人基线</text>
      `;
    }

    if (data.metric === "vo2max" && (data.classification_bands || []).length) {
      data.classification_bands.forEach((band) => {
        const bLo = Math.max(yLo, band.min);
        const bHi = Math.min(yHi, band.max);
        if (bHi <= bLo) return;
        const yT = mapY(bHi);
        const yB = mapY(bLo);
        const bh = yB - yT;
        extraLayer += `<rect x="${pLeft}" y="${yT.toFixed(1)}" width="${plotW.toFixed(1)}" height="${bh.toFixed(1)}" fill="${band.color}" fill-opacity="0.09"/>`;
        if (bh >= 14) {
          extraLayer += `<text x="${pLeft + 6}" y="${(yT + 12).toFixed(1)}" font-size="9.5" font-weight="700" fill="${band.color}" opacity="0.85">${escapeHtml(band.label)}</text>`;
        }
      });
    }

    if (data.metric === "spo2") {
      const ry = mapY(95).toFixed(1);
      extraLayer += `
        <line x1="${pLeft}" y1="${ry}" x2="${pRight}" y2="${ry}" stroke="${p.teal}" stroke-width="1.2" stroke-dasharray="4 3" opacity="0.7"/>
      `;
    }

    const accent = METRIC_META[data.metric].colorVar;
    if ((data.metric === "steps" || data.metric === "active_energy") && data.scope !== "D" && data.goal) {
      const gy = mapY(data.goal).toFixed(1);
      extraLayer += `<line x1="${pLeft}" y1="${gy}" x2="${pRight}" y2="${gy}" stroke="${accent}" stroke-width="1.3" stroke-dasharray="4 3" opacity="0.8"/>`;
    }

    if (data.metric === "sleep" && data.goal_min) {
      const gy = mapY(data.goal_min).toFixed(1);
      extraLayer += `<line x1="${pLeft}" y1="${gy}" x2="${pRight}" y2="${gy}" stroke="${p.indigo}" stroke-width="1.3" stroke-dasharray="4 3" opacity="0.8"/>`;
    }

    const hrvLinePts = [];
    const trendPts = [];
    const ctlPts = [];
    const atlPts = [];
    const maxLoad = data.metric === "training_index"
      ? Math.max(...buckets.map((b) => Number(b.load || 0)), 1)
      : 1;

    buckets.forEach((b, i) => {
      const cx = pLeft + (i + 0.5) * slotW;
      const staggerMs = Math.min(260, Math.round((i / Math.max(n, 1)) * 220));
      const isSparse = data.metric === "vo2max" || data.metric === "running_index";
      if (!isSparse || b.avg != null) {
        slotZones.push({ index: i, cx, bucket: b });
      }

      if (isBarMetric) {
        if (b.val == null || b.val <= 0) return;
        const yT = mapY(b.val);
        const h = Math.max(3, pBot - yT);
        const hitGoal = data.scope !== "D" && data.goal && b.val >= data.goal;
        const op = hitGoal || (data.metric === "basal_energy" && i === n - 1) ? "0.96" : "0.74";
        shapes.push(`<rect class="svg-bar-grow" style="--stagger:${staggerMs}ms" data-slot="${i}" data-base-op="${op}" opacity="${op}" x="${(cx - barW / 2).toFixed(1)}" y="${yT.toFixed(1)}" width="${barW.toFixed(1)}" height="${h.toFixed(1)}" rx="${Math.min(5, barW / 2).toFixed(1)}" fill="${accent}"/>`);
      } else if (data.metric === "sleep") {
        if (b.val == null || b.val <= 0) return;
        if (detailState?.sleepMode === "summary") {
          let cursor = pBot;
          const parts = [
            { v: b.deep || 0, c: p.deep },
            { v: b.light || 0, c: p.lightSleep },
            { v: b.rem || 0, c: p.rem },
            { v: b.awake || 0, c: p.awake },
          ];
          const sumStages = parts.reduce((acc, s) => acc + s.v, 0) || b.val;
          const totalPx = Math.max(4, pBot - mapY(b.val));
          parts.forEach((seg) => {
            if (seg.v <= 0) return;
            const sh = (seg.v / sumStages) * totalPx;
            cursor -= sh;
            shapes.push(`<rect class="svg-bar-grow" style="--stagger:${staggerMs}ms" data-slot="${i}" data-base-op="0.95" opacity="0.95" x="${(cx - barW / 2).toFixed(1)}" y="${cursor.toFixed(1)}" width="${barW.toFixed(1)}" height="${Math.max(1.5, sh - 0.8).toFixed(1)}" rx="2" fill="${seg.c}"/>`);
          });
        } else {
          const yT = mapY(b.val);
          const h = Math.max(4, pBot - yT);
          shapes.push(`<rect class="svg-bar-grow" style="--stagger:${staggerMs}ms" data-slot="${i}" data-base-op="0.92" opacity="0.92" x="${(cx - barW / 2).toFixed(1)}" y="${yT.toFixed(1)}" width="${barW.toFixed(1)}" height="${h.toFixed(1)}" rx="${Math.min(5, barW / 2).toFixed(1)}" fill="${accent}"/>`);
        }
      } else if (isHollowLine) {
        if (b.avg == null) return;
        const cy = mapY(b.avg);
        hrvLinePts.push({ x: cx, y: cy });
        const rad = Math.min(4.6, Math.max(3, barW * 0.32));
        shapes.push(`<circle class="svg-cap-expand" style="--stagger:${staggerMs}ms" data-slot="${i}" data-base-op="1" opacity="1" cx="${cx.toFixed(1)}" cy="${cy.toFixed(1)}" r="${rad.toFixed(1)}" fill="${p.surfaceSolid}" stroke="${accent}" stroke-width="2"/>`);
      } else if (data.metric === "hrv") {
        if (b.avg == null && b.min == null) return;
        if (b.min != null && b.max != null && b.max > b.min) {
          const yT = mapY(b.max);
          const yB = mapY(b.min);
          const wW = Math.max(3, Math.min(8, barW * 0.6));
          shapes.push(`<rect class="svg-cap-expand" style="--stagger:${staggerMs}ms" data-slot="${i}" data-base-op="0.28" opacity="0.28" x="${(cx - wW / 2).toFixed(1)}" y="${yT.toFixed(1)}" width="${wW.toFixed(1)}" height="${Math.max(wW, yB - yT).toFixed(1)}" rx="${(wW / 2).toFixed(1)}" fill="${accent}"/>`);
        }
        const av = b.avg ?? b.min;
        if (av != null) {
          const cy = mapY(av);
          hrvLinePts.push({ x: cx, y: cy });
          shapes.push(`<circle class="svg-cap-expand" style="--stagger:${staggerMs}ms" data-slot="${i}" data-base-op="1" opacity="1" cx="${cx.toFixed(1)}" cy="${cy.toFixed(1)}" r="${Math.min(5, Math.max(3, barW * 0.35)).toFixed(1)}" fill="${accent}" stroke="${p.surfaceSolid}" stroke-width="1.3"/>`);
        }
      } else if (isSparse) {
        if (b.avg == null) return;
        const cy = mapY(b.avg);
        trendPts.push({ x: cx, y: cy });
        shapes.push(`<circle class="svg-cap-expand" style="--stagger:${staggerMs}ms" data-slot="${i}" data-base-op="1" opacity="1" cx="${cx.toFixed(1)}" cy="${cy.toFixed(1)}" r="${Math.min(5.2, Math.max(3.6, barW * 0.4)).toFixed(1)}" fill="${accent}" stroke="${p.surfaceSolid}" stroke-width="1.4"/>`);
      } else if (data.metric === "training_index") {
        if (b.load != null && b.load > 0) {
          const bh = Math.max(3, (b.load / maxLoad) * plotH * 0.56);
          shapes.push(`<rect class="svg-bar-grow" style="--stagger:${staggerMs}ms" data-slot="${i}" data-base-op="0.28" opacity="0.28" x="${(cx - barW / 2).toFixed(1)}" y="${(pBot - bh).toFixed(1)}" width="${barW.toFixed(1)}" height="${bh.toFixed(1)}" rx="${Math.min(4, barW / 2).toFixed(1)}" fill="${accent}"/>`);
        }
        if (b.ctl != null) ctlPts.push({ x: cx, y: mapY(b.ctl), slot: i });
        if (b.atl != null) atlPts.push({ x: cx, y: mapY(b.atl), slot: i });
      } else {
        // Range capsules for heart_rate and spo2
        const lo = b.min ?? b.avg;
        const hi = b.max ?? b.avg;
        if (lo == null || hi == null) return;
        const yT = mapY(hi);
        const yB = mapY(lo);
        const capW = Math.max(4.5, Math.min(16, barW));
        const h = Math.max(capW, yB - yT);
        const yRect = yB - yT < capW ? (yT + yB) / 2 - capW / 2 : yT;
        shapes.push(`<rect class="svg-cap-expand" style="--stagger:${staggerMs}ms" data-slot="${i}" data-base-op="0.88" opacity="0.88" x="${(cx - capW / 2).toFixed(1)}" y="${yRect.toFixed(1)}" width="${capW.toFixed(1)}" height="${h.toFixed(1)}" rx="${(capW / 2).toFixed(1)}" fill="${accent}"/>`);
        if (data.metric === "heart_rate" && b.rest != null) {
          shapes.push(`<circle class="svg-cap-expand" style="--stagger:${staggerMs}ms" data-slot="${i}" data-base-op="1" opacity="1" cx="${cx.toFixed(1)}" cy="${mapY(b.rest).toFixed(1)}" r="2.2" fill="${p.surfaceSolid}"/>`);
        }
      }
    });

    if (!slotZones.length) {
      buckets.forEach((b, i) => slotZones.push({ index: i, cx: pLeft + (i + 0.5) * slotW, bucket: b }));
    }

    const hrvLineSvg = hrvLinePts.length > 1
      ? `<path class="svg-line-draw" d="${buildSmoothSvgPath(hrvLinePts)}" fill="none" stroke="${accent}" stroke-width="${isHollowLine ? "2" : "1.8"}" stroke-linecap="round" stroke-linejoin="round" opacity="${isHollowLine ? "0.86" : "0.72"}"/>`
      : "";

    let trendOverlaySvg = "";
    if (trendPts.length > 1) {
      const td = buildSmoothSvgPath(trendPts);
      const areaD = `${td} L${trendPts[trendPts.length - 1].x.toFixed(1)} ${pBot} L${trendPts[0].x.toFixed(1)} ${pBot} Z`;
      trendOverlaySvg = `
        <path class="svg-line-draw" d="${areaD}" fill="${accent}" fill-opacity="0.12"/>
        <path class="svg-line-draw" d="${td}" fill="none" stroke="${accent}" stroke-width="2.4" stroke-linecap="round" stroke-linejoin="round"/>
      `;
    } else if (data.metric === "training_index") {
      if (ctlPts.length > 1) {
        trendOverlaySvg += `<path class="svg-line-draw" d="${buildSmoothSvgPath(ctlPts)}" fill="none" stroke="${p.teal}" stroke-width="2.4" stroke-linecap="round" stroke-linejoin="round"/>`;
      }
      if (atlPts.length > 1) {
        trendOverlaySvg += `<path class="svg-line-draw" d="${buildSmoothSvgPath(atlPts)}" fill="none" stroke="${p.orange}" stroke-width="2.1" stroke-linecap="round" stroke-linejoin="round"/>`;
      }
    }

    const legendStrip =
      data.metric === "training_index"
        ? `
          <div class="chart-legend-row">
            <span class="chart-legend-item"><span class="ring-swatch" style="background:${p.teal}"></span>体能</span>
            <span class="chart-legend-item"><span class="ring-swatch" style="background:${p.orange}"></span>疲劳</span>
            <span class="chart-legend-item"><span class="ring-swatch" style="background:${accent};opacity:0.45"></span>训练负荷</span>
          </div>
        `
        : "";

    wrapEl.innerHTML = `
      <svg class="apple-svg-chart" viewBox="0 0 ${W} ${H}">
        ${gridSvg}
        ${xTicksSvg}
        ${extraLayer}
        ${hrvLineSvg}
        ${trendOverlaySvg}
        ${shapes.join("")}
        <g class="scrub-cursor-line" opacity="0">
          <line x1="0" y1="${pTop}" x2="0" y2="${pBot}" stroke="${p.text2}" stroke-width="1.5"/>
          <circle cx="0" cy="${pTop}" r="3.5" fill="${accent}" stroke="${p.surfaceSolid}" stroke-width="1.4"/>
        </g>
      </svg>
      ${legendStrip}
    `;

    const svgEl = wrapEl.querySelector("svg");
    attachScrubHandlers(svgEl, slotZones, defaultHero, ({ bucket: b }) => {
      if (data.metric === "steps") {
        const subTxt = data.scope === "D" ? "小时累计" : (data.scope === "6M" || data.scope === "Y" ? `总 ${fmtNum(b.sum, 0)} 步` : "当日合计");
        return {
          kicker: b.scrub_title,
          primary: b.val != null ? fmtNum(b.val, 0) : "0",
          unit: "步",
          sub: subTxt,
        };
      }
      if (data.metric === "active_energy" || data.metric === "basal_energy") {
        return {
          kicker: b.scrub_title,
          primary: b.val != null ? fmtNum(b.val, 0) : "-",
          unit: "千卡",
          sub: data.metric === "basal_energy" ? "每日基础代谢" : (data.scope === "D" ? "小时消耗" : "每日活动消耗"),
        };
      }
      if (data.metric === "distance") {
        return {
          kicker: b.scrub_title,
          primary: b.val != null ? fmtNum(b.val, 2) : "0",
          unit: "公里",
          sub: data.scope === "D" ? "小时估算距离" : (data.scope === "6M" || data.scope === "Y" ? `总 ${fmtNum(b.sum, 1)} 公里` : "当日距离"),
        };
      }
      if (data.metric === "resting_hr") {
        return {
          kicker: b.scrub_title,
          primary: b.avg != null ? fmtNum(b.avg, 1) : "-",
          unit: "次/分",
          sub: b.min != null && b.max != null && b.min !== b.max ? `范围 ${fmtNum(b.min, 0)}–${fmtNum(b.max, 0)} 次/分` : "静息心率",
        };
      }
      if (data.metric === "sleep") {
        return {
          kicker: b.scrub_title,
          primary: b.val != null ? fmtMinHmCn(b.val) : "-",
          unit: "",
          sub: b.score != null ? `评分 ${fmtNum(b.score, 0)} · 深睡 ${fmtNum(b.deep, 0)}m · REM ${fmtNum(b.rem, 0)}m` : "无睡眠数据",
        };
      }
      if (data.metric === "hrv") {
        return {
          kicker: b.scrub_title,
          primary: b.avg != null ? fmtNum(b.avg, 1) : "-",
          unit: "毫秒",
          sub: b.min != null && b.max != null ? `区间 ${fmtNum(b.min, 0)}–${fmtNum(b.max, 0)} 毫秒` : "暂无记录",
        };
      }
      if (data.metric === "spo2") {
        return {
          kicker: b.scrub_title,
          primary: b.min != null && b.max != null ? (b.min === b.max ? `${b.min}%` : `${b.min}–${b.max}%`) : "-",
          unit: "",
          sub: b.avg != null ? `平均血氧 ${b.avg}%` : "暂无记录",
        };
      }
      if (data.metric === "altitude") {
        return {
          kicker: b.scrub_title,
          primary: b.min != null && b.max != null
            ? (Math.round(b.min) === Math.round(b.max) ? `${Math.round(b.min)}` : `${Math.round(b.min)}–${Math.round(b.max)}`)
            : (b.avg != null ? `${fmtNum(b.avg, 1)}` : "-"),
          unit: "米",
          sub: b.avg != null ? `平均海拔 ${fmtNum(b.avg, 1)} 米` : "暂无记录",
        };
      }
      if (data.metric === "vo2max") {
        return {
          kicker: b.scrub_title,
          primary: b.avg != null ? fmtNum(b.avg, 1) : "-",
          unit: "mL/kg·min",
          sub: b.level ? `有氧适能等级 · ${b.level}` : "本时段无评估",
        };
      }
      if (data.metric === "training_index") {
        return {
          kicker: b.scrub_title,
          primary: b.tsb != null ? `${b.tsb >= 0 ? "+" : ""}${fmtNum(b.tsb, 1)}` : "-",
          unit: "分",
          sub: b.ctl != null ? `体能 ${b.ctl} · 疲劳 ${b.atl} · 负荷 ${Math.round(b.load || 0)}` : "暂无记录",
        };
      }
      if (data.metric === "running_index") {
        return {
          kicker: b.scrub_title,
          primary: b.avg != null ? fmtNum(b.avg, 1) : "-",
          unit: "分",
          sub: b.tier ? `跑力等级 · ${b.tier}` : "本时段无测算",
        };
      }
      // heart_rate
      return {
        kicker: b.scrub_title,
        primary: b.min != null && b.max != null ? (b.min === b.max ? `${b.min}` : `${b.min}–${b.max}`) : "-",
        unit: "次/分",
        sub: b.rest != null ? `静息心率 ${b.rest} bpm` : (b.avg != null ? `时段均心率 ${b.avg} bpm` : "暂无记录"),
      };
    });
  }

  function sleepBlockPath(x, y, w, h, rTL, rTR, rBR, rBL) {
    const maxR = Math.min(w / 2, h / 2);
    const tl = Math.max(0, Math.min(rTL, maxR));
    const tr = Math.max(0, Math.min(rTR, maxR));
    const br = Math.max(0, Math.min(rBR, maxR));
    const bl = Math.max(0, Math.min(rBL, maxR));
    return [
      `M${(x + tl).toFixed(2)},${y.toFixed(2)}`,
      `H${(x + w - tr).toFixed(2)}`,
      tr > 0 ? `A${tr.toFixed(2)},${tr.toFixed(2)} 0 0 1 ${(x + w).toFixed(2)},${(y + tr).toFixed(2)}` : "",
      `V${(y + h - br).toFixed(2)}`,
      br > 0 ? `A${br.toFixed(2)},${br.toFixed(2)} 0 0 1 ${(x + w - br).toFixed(2)},${(y + h).toFixed(2)}` : "",
      `H${(x + bl).toFixed(2)}`,
      bl > 0 ? `A${bl.toFixed(2)},${bl.toFixed(2)} 0 0 1 ${x.toFixed(2)},${(y + h - bl).toFixed(2)}` : "",
      `V${(y + tl).toFixed(2)}`,
      tl > 0 ? `A${tl.toFixed(2)},${tl.toFixed(2)} 0 0 1 ${(x + tl).toFixed(2)},${y.toFixed(2)}` : "",
      "Z",
    ].join("");
  }

  // Pixel-Exact iOS 17/18 Sleep Stages Hypnogram with Seamless Edge-Aligned Gradient Connectors
  function drawSleepHypnogramSvg(wrapEl, data, p) {
    const slp = data.sleep_detail;
    const stages = (slp?.stages || []).filter((s) => ["awake", "rem", "light", "deep"].includes(s.stage));
    if (!stages.length) {
      wrapEl.innerHTML = '<div class="empty-inline-box">当晚暂无夜间精细睡眠分期明细（可切换 周/月 查看趋势）</div>';
      return;
    }

    const uid = ++svgUid;
    const W = Math.max(300, Math.round(wrapEl.clientWidth || 340));
    const H = 216;
    const pLeft = 8;
    const pRight = W - 54;
    const pTop = 12;
    const pBot = H - 24;
    const plotH = pBot - pTop;
    const laneH = plotH / 4;
    const rowH = 22;
    // The bridge gradient interpolates hex colors, so resolve deep sleep's CSS token first.
    const deepColor = getComputedStyle(document.documentElement).getPropertyValue("--apple-indigo").trim();

    const stageCfg = {
      awake: { row: 0, label: "清醒", color: p.awake, topC: p.dark ? "#FF8B70" : "#FF7A5C", botC: p.awake },
      rem: { row: 1, label: "快速眼动", color: p.rem, topC: p.dark ? "#70D7FF" : "#48C8F5", botC: p.rem },
      light: { row: 2, label: "核心睡眠", color: p.lightSleep, topC: p.dark ? "#529BFF" : "#1E88FF", botC: p.lightSleep },
      deep: { row: 3, label: "深度睡眠", color: deepColor, topC: deepColor, botC: deepColor },
    };
    const rowLabels = [
      { row: 0, label: "清醒", color: p.awake },
      { row: 1, label: "快速眼动", color: p.rem },
      { row: 2, label: "核心", color: p.lightSleep },
      { row: 3, label: "深度", color: p.deep },
    ];

    const tMin = Math.min(...stages.map((s) => Number(s.start_ms)));
    const tMax = Math.max(...stages.map((s) => Number(s.end_ms)));
    const tSpan = Math.max(tMax - tMin, 60000);
    const mapX = (ms) => pLeft + ((Number(ms) - tMin) / tSpan) * (pRight - pLeft);
    const rowY = (r) => pTop + r * laneH + (laneH - rowH) / 2;

    // Build clean 2-hour (or 1-hour on short nights) time ticks aligned to local hours
    const spanHours = tSpan / 3600000;
    const stepHours = spanHours <= 4.5 ? 1 : 2;
    const stepMs = stepHours * 3600000;
    const firstTickMs = Math.ceil(tMin / stepMs) * stepMs;

    const timeTicks = [];
    let lastTickX = -999;
    for (let tm = firstTickMs; tm <= tMax; tm += stepHours * 3600000) {
      const tx = mapX(tm);
      if (tx >= pLeft + 10 && tx <= pRight - 10 && tx - lastTickX >= 42) {
        lastTickX = tx;
        const dtStr = new Date(tm).toLocaleTimeString("zh-CN", { hour: "2-digit", minute: "2-digit", hour12: false, timeZone: "Asia/Shanghai" });
        timeTicks.push(`
          <line x1="${tx.toFixed(1)}" y1="${pTop}" x2="${tx.toFixed(1)}" y2="${pBot + 4}" stroke="${p.grid}" stroke-width="1" stroke-dasharray="2.5 3"/>
          <text x="${tx.toFixed(1)}" y="${H - 5}" text-anchor="middle" font-size="10.5" font-weight="600" fill="${p.text2}">${dtStr}</text>
        `);
      }
    }

    // Horizontal divider hairlines
    const dividersSvg = [0, 1, 2, 3, 4]
      .map((idx) => {
        const dy = (pTop + idx * laneH).toFixed(1);
        return `<line x1="${pLeft}" y1="${dy}" x2="${pRight}" y2="${dy}" stroke="${p.grid}" stroke-width="1"/>`;
      })
      .join("");

    const labelsSvg = rowLabels
      .map((rl) => {
        const cy = pTop + (rl.row + 0.5) * laneH + 3.8;
        return `<text x="${W - 2}" y="${cy.toFixed(1)}" text-anchor="end" font-size="10.5" font-weight="700" fill="${rl.color}">${rl.label}</text>`;
      })
      .join("");

    const defsParts = [
      `<filter id="slp-glow-${uid}" x="-25%" y="-35%" width="150%" height="190%">
         <feGaussianBlur stdDeviation="4.5"/>
       </filter>`,
    ];
    Object.entries(stageCfg).forEach(([k, sc]) => {
      defsParts.push(`
        <linearGradient id="slp-fill-${uid}-${k}" x1="0" y1="0" x2="0" y2="1">
          <stop offset="0%" stop-color="${sc.topC}"/>
          <stop offset="100%" stop-color="${sc.botC}"/>
        </linearGradient>
      `);
    });

    const glowSvg = [];
    const bridgesSvg = [];
    const blocksSvg = [];
    const slotZones = [];
    const maxGapMs = 20 * 60 * 1000;
    const rFree = 5.5;
    const bridgeW = 2.0;
    const halfB = bridgeW / 2;

    // 1. Pre-compute monotonically non-overlapping screen X intervals [rawX1, rawX2] with min width 1.4px
    const rawCoords = stages.map((st) => {
      const x1 = mapX(st.start_ms);
      const x2 = Math.max(x1 + 1.4, mapX(st.end_ms));
      return { x1, x2 };
    });
    for (let i = 1; i < rawCoords.length; i += 1) {
      const gapMs = Number(stages[i].start_ms) - Number(stages[i - 1].end_ms);
      if (gapMs <= maxGapMs) {
        // Snap contiguous transition boundary so block[i-1].x2 === block[i].x1
        const midX = rawCoords[i - 1].x2;
        rawCoords[i].x1 = midX;
        if (rawCoords[i].x2 < midX + 1.4) {
          rawCoords[i].x2 = midX + 1.4;
        }
      }
    }

    for (let i = 0; i < stages.length; i += 1) {
      const st = stages[i];
      const cfg = stageCfg[st.stage] || stageCfg.light;
      let x1 = rawCoords[i].x1;
      let x2 = rawCoords[i].x2;
      const y = rowY(cfg.row);

      let rTL = rFree;
      let rTR = rFree;
      let rBR = rFree;
      let rBL = rFree;

      if (i > 0) {
        const prev = stages[i - 1];
        const prevCfg = stageCfg[prev.stage] || stageCfg.light;
        if (cfg.row !== prevCfg.row && Number(st.start_ms) - Number(prev.end_ms) <= maxGapMs) {
          x1 -= halfB;
          if (prevCfg.row < cfg.row) rTL = 0;
          else rBL = 0;
        }
      }

      if (i < stages.length - 1) {
        const nxt = stages[i + 1];
        const nxtCfg = stageCfg[nxt.stage] || stageCfg.light;
        const gapMs = Number(nxt.start_ms) - Number(st.end_ms);
        if (cfg.row !== nxtCfg.row && gapMs <= maxGapMs) {
          const xTrans = rawCoords[i].x2;
          x2 = xTrans + halfB;
          if (nxtCfg.row > cfg.row) rBR = 0;
          else rTR = 0;

          const topCfg = cfg.row < nxtCfg.row ? cfg : nxtCfg;
          const botCfg = cfg.row < nxtCfg.row ? nxtCfg : cfg;
          const gapTop = rowY(topCfg.row) + rowH;
          const gapBot = rowY(botCfg.row);
          const gradId = `slp-g-${uid}-${i}`;
          const cTop = topCfg.botC;
          const cBot = botCfg.topC;
          const cMix25 = blendHex(cTop, cBot, 0.25);
          const cMix50 = blendHex(cTop, cBot, 0.50);
          const cMix75 = blendHex(cTop, cBot, 0.75);
          defsParts.push(`
            <linearGradient id="${gradId}" gradientUnits="userSpaceOnUse" x1="0" y1="${gapTop.toFixed(2)}" x2="0" y2="${gapBot.toFixed(2)}">
              <stop offset="0%" stop-color="${cTop}" stop-opacity="1"/>
              <stop offset="25%" stop-color="${cMix25}" stop-opacity="0.96"/>
              <stop offset="50%" stop-color="${cMix50}" stop-opacity="0.94"/>
              <stop offset="75%" stop-color="${cMix75}" stop-opacity="0.96"/>
              <stop offset="100%" stop-color="${cBot}" stop-opacity="1"/>
            </linearGradient>
          `);
          const gyTop = gapTop - 0.6;
          const gyBot = gapBot + 0.6;
          const bx = xTrans - halfB;
          const bh = Math.max(2, gyBot - gyTop);
          const staggerMs = Math.min(280, Math.round((i / Math.max(stages.length, 1)) * 240));
          bridgesSvg.push(`<rect class="svg-sleep-bridge" style="--stagger:${staggerMs}ms" data-bprev="${i}" data-bnext="${i + 1}" x="${bx.toFixed(2)}" y="${gyTop.toFixed(2)}" width="${bridgeW.toFixed(2)}" height="${bh.toFixed(2)}" fill="url(#${gradId})"/>`);
        }
      }

      const bw = Math.max(bridgeW, x2 - x1);
      const dPath = sleepBlockPath(x1, y, bw, rowH, rTL, rTR, rBR, rBL);
      const blockStaggerMs = Math.min(280, Math.round((i / Math.max(stages.length, 1)) * 240));
      const glowOp = p.dark ? "0.55" : "0.44";
      glowSvg.push(`<path class="svg-sleep-glow" style="--stagger:${blockStaggerMs}ms;--glow-op:${glowOp}" data-glow-slot="${i}" data-base-op="${glowOp}" opacity="${glowOp}" transform="translate(0, 1.8)" d="${dPath}" fill="${cfg.color}"/>`);
      blocksSvg.push(`<path class="svg-sleep-block" style="--stagger:${blockStaggerMs}ms" data-slot="${i}" data-base-op="1" opacity="1" d="${dPath}" fill="url(#slp-fill-${uid}-${st.stage})"/>`);
      slotZones.push({
        index: i,
        cx: (x1 + x2) / 2,
        stage: st,
        label: cfg.label,
      });
    }

    const defaultHero = {
      kicker: data.hero?.kicker || "夜间睡眠总时长",
      primary: data.hero?.primary || "-",
      unit: "",
      sub: getDefaultHeroSub(data),
    };

    wrapEl.innerHTML = `
      <svg class="apple-svg-chart" viewBox="0 0 ${W} ${H}">
        <defs>${defsParts.join("")}</defs>
        ${dividersSvg}
        ${timeTicks.join("")}
        ${labelsSvg}
        <g filter="url(#slp-glow-${uid})">${glowSvg.join("")}</g>
        ${bridgesSvg.join("")}
        ${blocksSvg.join("")}
        <g class="scrub-cursor-line" opacity="0">
          <line x1="0" y1="${pTop}" x2="0" y2="${pBot}" stroke="${p.text}" stroke-width="1.5"/>
          <circle cx="0" cy="${pTop}" r="3.5" fill="${p.indigo}" stroke="${p.surfaceSolid}" stroke-width="1.4"/>
        </g>
      </svg>
    `;

    const svgEl = wrapEl.querySelector("svg");
    attachScrubHandlers(svgEl, slotZones, defaultHero, (hit) => {
      const sIso = hit.stage.start_iso ? hit.stage.start_iso.slice(11, 16) : new Date(hit.stage.start_ms).toLocaleTimeString("zh-CN", { hour: "2-digit", minute: "2-digit", hour12: false, timeZone: "Asia/Shanghai" });
      const eIso = hit.stage.end_iso ? hit.stage.end_iso.slice(11, 16) : new Date(hit.stage.end_ms).toLocaleTimeString("zh-CN", { hour: "2-digit", minute: "2-digit", hour12: false, timeZone: "Asia/Shanghai" });
      return {
        kicker: `${hit.label} · ${sIso} – ${eIso}`,
        primary: fmtMinHmCn(hit.stage.min),
        unit: "",
        sub: hit.stage.vitals || "该阶段暂无分时体征采样",
      };
    });
  }

  function drawSleepSummaryBarsSvg(wrapEl, slp, p) {
    if (!slp) {
      wrapEl.innerHTML = '<div class="empty-inline-box">当晚暂无睡眠明细</div>';
      return;
    }
    const items = [
      { label: "核心睡眠", min: Number(slp.light_min || 0), color: p.lightSleep },
      { label: "深度睡眠", min: Number(slp.deep_min || 0), color: p.deep },
      { label: "快速眼动", min: Number(slp.rem_min || 0), color: p.rem },
      { label: "清醒", min: Number(slp.awake_min || 0), color: p.awake },
    ];
    const tot = Math.max(items.reduce((a, b) => a + b.min, 0), 1);
    wrapEl.innerHTML = `
      <div class="sleep-amount-list">
        ${items
          .map((it) => {
            const pct = Math.round((it.min / tot) * 100);
            const barW = Math.max(4, Math.min(100, (it.min / tot) * 100));
            return `
              <div class="sleep-amount-item">
                <div class="sleep-amount-head">
                  <span class="sleep-amount-left">
                    <span class="sleep-amount-dot" style="background:${it.color}"></span>
                    <span class="sleep-amount-name">${escapeHtml(it.label)}</span>
                  </span>
                  <span class="sleep-amount-val">${fmtMinHmCn(it.min)}<span class="sleep-amount-pct">(${pct}%)</span></span>
                </div>
                <div class="sleep-amount-track">
                  <div class="sleep-amount-fill" style="width:${barW.toFixed(1)}%;background:${it.color}"></div>
                </div>
              </div>
            `;
          })
          .join("")}
      </div>
    `;
  }

  // -----------------------------------------------------------------------
  // Apple Fitness Activity Rings Detail View (Week Strip + 24h Tri-Chart)
  // -----------------------------------------------------------------------

  function drawMini24hSvg(hours, getter, color, unitSuffix, p) {
    const W = 320;
    const H = 104;
    const pLeft = 4;
    const pRight = W - 26;
    const pTop = 8;
    const pBot = H - 18;
    const vals = hours.map((h) => Number(getter(h) || 0));
    const maxV = Math.max(...vals, 1);
    const slotW = (pRight - pLeft) / 24;
    const barW = Math.max(4, slotW * 0.58);

    const bars = vals
      .map((v, idx) => {
        const hPx = v > 0 ? Math.max(3, (v / maxV) * (pBot - pTop)) : 2;
        const x = (pLeft + (idx + 0.5) * slotW - barW / 2).toFixed(1);
        const y = (pBot - hPx).toFixed(1);
        const op = v > 0 ? "0.95" : "0.18";
        const staggerMs = idx * 10;
        return `<rect class="svg-bar-grow" data-slot="${idx}" data-base-op="${op}" style="--stagger:${staggerMs}ms" x="${x}" y="${y}" width="${barW.toFixed(1)}" height="${hPx.toFixed(1)}" rx="${(barW / 2).toFixed(1)}" fill="${v > 0 ? color : p.text3}" opacity="${op}"/>`;
      })
      .join("");

    const ticks = [0, 6, 12, 18]
      .map((h) => {
        const x = (pLeft + (h + 0.5) * slotW).toFixed(1);
        return `<text x="${x}" y="${H - 4}" text-anchor="middle" font-size="9.5" font-weight="600" fill="${p.text2}">${h}时</text>`;
      })
      .join("");

    return `
      <svg class="apple-svg-chart" viewBox="0 0 ${W} ${H}">
        <line x1="${pLeft}" y1="${pTop}" x2="${pRight}" y2="${pTop}" stroke="${p.grid}" stroke-width="1" stroke-dasharray="2 2"/>
        <text x="${W - 1}" y="${pTop + 4}" text-anchor="end" font-size="9.5" font-weight="600" fill="${p.text2}">${Math.round(maxV)}${unitSuffix}</text>
        ${bars}
        ${ticks}
        ${scrubCursorLine(pTop, pBot, p.text2)}
      </svg>
    `;
  }

  function bindActivityHourlyScrub(body, hours) {
    const configs = [
      { getter: h => h.move_kcal, format: v => `${fmtNum(v, 0)} 千卡` },
      { getter: h => h.ex_min, format: v => `${fmtNum(v, 0)} 分钟` },
      { getter: h => (h.stand ? 1 : 0), format: v => (v ? "活跃" : "不活跃") },
    ];
    const cards = [...body.querySelectorAll(".hourly-mini-card")];
    cards.forEach((card, index) => {
      const cfg = configs[index];
      const svg = card.querySelector("svg.apple-svg-chart");
      const readout = card.querySelector("[data-hourly-readout]");
      if (!cfg || !svg || !hours.length) return;
      const slots = Array.from({ length: 24 }, (_, hour) => ({
        index: hour, cx: 4 + (hour + 0.5) * (290 / 24), hour,
      }));
      const bars = [...svg.querySelectorAll("[data-slot]")];
      const defaultText = readout?.dataset.default || readout?.textContent || "";
      attachSimpleSvgScrub(svg, slots, {
        onPick: slot => {
          bars.forEach(el => {
            const hit = Number(el.dataset.slot) === slot.index;
            el.classList.toggle("scrub-hit", hit);
            el.classList.toggle("scrub-dim", !hit);
          });
          if (readout) {
            const value = Number(cfg.getter(hours[slot.hour] || {}) || 0);
            readout.textContent = `${String(slot.hour).padStart(2, "0")}:00–${String(slot.hour + 1).padStart(2, "0")}:00 · ${cfg.format(value)}`;
          }
        },
        onReset: () => {
          bars.forEach(el => el.classList.remove("scrub-hit", "scrub-dim"));
          if (readout) readout.textContent = defaultText;
        },
      });
    });
  }

  function activityRingRatios(day) {
    return [day.move_kcal / Math.max(day.move_goal, 1), day.ex_min / day.ex_goal, day.stand_hrs / day.stand_goal];
  }

  function renderActivityDetailView(body, data, navDir = "initial") {
    const p = getThemePalette();
    const rg = data.rings || {};
    const week = data.week_strip || [];
    const hours = data.hourly || [];
    const isUpdate = navDir !== "initial";
    const cardAnim = navDir === "resize" ? "" : (isUpdate ? "chart-crossfade" : "stagger-card");
    const weekCardAnim = navDir === "resize" || isUpdate ? "" : "stagger-card";
    const weekKey = week.map((day) => day.date).join(",");
    const mountedGrid = body.querySelector(".fitness-week-grid");
    const keepWeek = body.dataset.mountedMetric === "activity" && mountedGrid?.dataset.week === weekKey;

    const weekCardHtml = keepWeek ? "" : `
      <div class="fitness-week-card ${weekCardAnim}" style="--card-idx:0">
        <div class="period-stepper" style="margin-bottom:4px;">
          <button id="act-prev-wk" class="stepper-arrow" type="button" ${data.prev_week_end ? "" : "disabled"}><svg viewBox="0 0 16 16" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M9.75 3.5L5.25 8l4.5 4.5"/></svg></button>
          <div class="stepper-label">${escapeHtml(data.week_label || data.range_label)}</div>
          <button id="act-next-wk" class="stepper-arrow" type="button" ${data.next_week_end ? "" : "disabled"}><svg viewBox="0 0 16 16" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M6.25 3.5L10.75 8l-4.5 4.5"/></svg></button>
        </div>
        <div class="fitness-week-grid" data-week="${weekKey}" role="group" aria-label="健身记录日期">
          ${week
            .map(
              (d) => `
            <button class="week-day-btn ${d.is_selected ? "active" : ""}" data-date="${d.date}" aria-pressed="${d.is_selected}" ${d.is_future ? "disabled" : ""} type="button">
              <span class="wk-name">${escapeHtml(d.weekday)}</span>
              ${renderMiniRingIcon(...activityRingRatios(d))}
              <span class="wk-num">${d.day_num}</span>
            </button>
          `
            )
            .join("")}
        </div>
      </div>
    `;

    const bigRingsHtml = `
      <div class="fitness-big-rings-card ${cardAnim}" style="--card-idx:1">
        <div class="fitness-big-svg-wrap">
          ${renderActivityRingsSvg(rg.move_kcal / Math.max(rg.move_goal, 1), rg.ex_min / Math.max(rg.ex_goal, 1), rg.stand_hrs / Math.max(rg.stand_goal, 1))}
        </div>
        <div class="fitness-tri-stats">
          <div class="tri-stat-box">
            <div class="tri-stat-lbl" style="color:var(--ring-move)">活动</div>
            <div class="tri-stat-num">${fmtNum(rg.move_kcal, 0)}</div>
            <div class="tri-stat-goal">/ ${fmtNum(rg.move_goal, 0)} 千卡</div>
          </div>
          <div class="tri-stat-box">
            <div class="tri-stat-lbl" style="color:var(--ring-ex)">锻炼</div>
            <div class="tri-stat-num">${fmtNum(rg.ex_min, 0)}</div>
            <div class="tri-stat-goal">/ ${rg.ex_goal} 分钟</div>
          </div>
          <div class="tri-stat-box">
            <div class="tri-stat-lbl" style="color:var(--ring-stand)">活跃</div>
            <div class="tri-stat-num">${fmtNum(rg.stand_hrs, 0)}</div>
            <div class="tri-stat-goal">/ ${rg.stand_goal} 小时</div>
          </div>
        </div>
        <div class="sleep-hero-foot" style="justify-content:center;">
          <span>总步数 ${fmtNum(rg.steps)} 步</span>
          <span>距离 ${fmtNum(rg.distance_km, 2)} km</span>
          ${rg.basal_kcal ? `<span>静息基础消耗 ${fmtNum(rg.basal_kcal, 0)} kcal</span>` : ""}
        </div>
      </div>
    `;

    const hourlyHtml = data.hourly_available
      ? `
        <div class="hourly-triple-grid ${cardAnim}" style="--card-idx:2">
          <div class="hourly-mini-card">
            <div class="metric-title" style="color:var(--ring-move);margin-bottom:6px;">活动热量 · 逐时</div>
            ${drawMini24hSvg(hours, (h) => h.move_kcal, p.move, "", p)}
            <p class="card-note hourly-mini-readout" data-hourly-readout data-default="全天 ${fmtNum(hours.reduce((sum, h) => sum + Number(h.move_kcal || 0), 0), 0)} 千卡">全天 ${fmtNum(hours.reduce((sum, h) => sum + Number(h.move_kcal || 0), 0), 0)} 千卡</p>
          </div>
          <div class="hourly-mini-card">
            <div class="metric-title" style="color:var(--ring-ex);margin-bottom:6px;">${data.hourly_walking ? "有步数的分钟" : "中高强度锻炼"} · 逐时</div>
            ${drawMini24hSvg(hours, (h) => h.ex_min, p.ex, "m", p)}
            <p class="card-note hourly-mini-readout" data-hourly-readout data-default="全天 ${fmtNum(hours.reduce((sum, h) => sum + Number(h.ex_min || 0), 0), 0)} 分钟">全天 ${fmtNum(hours.reduce((sum, h) => sum + Number(h.ex_min || 0), 0), 0)} 分钟</p>
          </div>
          <div class="hourly-mini-card">
            <div class="metric-title" style="color:var(--ring-stand);margin-bottom:6px;">活跃小时 · 24h</div>
            ${drawMini24hSvg(hours, (h) => (h.stand ? 1 : 0), p.stand, "", p)}
            <p class="card-note hourly-mini-readout" data-hourly-readout data-default="活跃 ${hours.filter(h => h.stand).length} 小时">活跃 ${hours.filter(h => h.stand).length} 小时</p>
          </div>
        </div>
      `
      : `<div class="card ${cardAnim}" style="--card-idx:2"><div class="card-note">该历史日期仅存每日圆环汇总（分小时步数/热量仅保留近期约 32 天）。</div></div>`;

    const wos = data.workouts || [];
    const woCardHtml = `
      <div class="card grouped-card ${cardAnim}" style="--card-idx:3">
        <div class="card-header" style="padding:14px 18px 8px;margin-bottom:0;">
          <h3 class="card-title">当日体能训练</h3>
          <span class="card-note">${wos.length} 次</span>
        </div>
        ${
          wos.length
            ? wos.map((workout) => groupedWorkoutRow(workout,
                isJumpRopeWorkout(workout) && workout.steps > 0
                  ? `${fmtNum(workout.steps, 0)} 次`
                  : workout.distance_m
                    ? `${(workout.distance_m / 1000).toFixed(2)} km`
                    : `${fmtNum(workout.calories_kcal, 0)} kcal`)).join("")
            : '<div style="padding:14px 18px;" class="card-note">当日暂无独立记录的体能训练</div>'
        }
      </div>
    `;

    const dayHtml = bigRingsHtml + hourlyHtml + woCardHtml;
    if (keepWeek) {
      body.querySelector("#activity-day-detail").innerHTML = dayHtml;
      const buttons = [...mountedGrid.querySelectorAll(".week-day-btn")];
      week.forEach((day, i) => {
        const button = buttons[i];
        if (button.disabled !== day.is_future) button.disabled = day.is_future;
        const ratios = activityRingRatios(day);
        // A new sync may change totals within the mounted week.
        button.querySelectorAll(".ring-fg").forEach((ring, index) => {
          const circumference = 2 * Math.PI * Number(ring.getAttribute("r"));
          const offset = ringStrokeOffset(ratios[index], circumference);
          if (ring.getAttribute("stroke-dashoffset") !== offset) {
            ring.setAttribute("stroke-dashoffset", offset);
            ring.style.setProperty("--target-offset", offset);
          }
        });
      });
      selectGlassSegment(mountedGrid, buttons[week.findIndex((day) => day.is_selected)]);
      syncGlassSegThumb(mountedGrid);
    } else {
      body.innerHTML = `${weekCardHtml}<div id="activity-day-detail" class="detail-body">${dayHtml}</div>`;
      const grid = body.querySelector(".fitness-week-grid");
      grid.onclick = (event) => {
        const button = event.target.closest(".week-day-btn");
        if (!detailState || !button || button.disabled || button.classList.contains("active")) return;
        selectGlassSegment(grid, button);
        syncGlassSegThumb(grid);
        detailState.endDate = button.dataset.date;
        fetchAndRenderMetricDetail();
      };
    }
    body.dataset.mountedMetric = "activity";
    if (data.hourly_available) bindActivityHourlyScrub(body, hours);

    const pWk = $("act-prev-wk");
    const nWk = $("act-next-wk");
    for (const [button, end] of [[pWk, data.prev_week_end], [nWk, data.next_week_end]]) {
      button.disabled = !end;
      button.onclick = () => {
        if (!detailState || !end) return;
        detailState.endDate = end;
        fetchAndRenderMetricDetail();
      };
    }

    body.querySelectorAll(".grouped-row[data-wid]").forEach((b) => {
      b.addEventListener("click", () => {
        selectedWorkoutId = Number(b.dataset.wid);
        switchTab("workouts", { openDetailId: selectedWorkoutId, originEl: b });
      });
    });
  }

  // -----------------------------------------------------------------------
  // Tab 3: Browse Categories + Daily Snapshot
  // -----------------------------------------------------------------------

  function getBrowseMetricItems(data) {
    const latest = data.latest_day || {};
    const daysDesc = [...(data.recent_14d || data.daily_series || [])].reverse();

    const ringCompletion = [
      [latest.calories_kcal, Number(latest.calorie_goal_kcal) || 300],
      [latest.moderate_high_min, Number(latest.exercise_goal_min) || 25],
      [latest.active_hours, Number(latest.active_goal_hours) || 12],
    ].map(([value, goal]) => value == null ? "—" : `${Math.round(Number(value) / goal * 100)}%`).join(" / ");
    const ath = data.athletic_summary || {};
    const bodyCard = bodyCompositionCard(data);
    return [
      { metric: "activity", scope: "D", title: "三环", color: "var(--ring-move)", bg: "rgba(250,17,79,0.12)", val: ringCompletion },
      { metric: "active_energy", scope: "D", title: "活动能量", color: METRIC_META.active_energy.colorVar, bg: "rgba(255,59,48,0.12)", val: `${fmtNum(latest.calories_kcal, 0)} 千卡` },
      { metric: "basal_energy", scope: "W", title: "静息能量", color: METRIC_META.basal_energy.colorVar, bg: "rgba(255,107,0,0.12)", val: `${fmtNum(pickLatestValid(daysDesc, (d) => d.basal_metabolism_kcal).value, 0)} 千卡` },
      { metric: "steps", scope: "D", title: "步数", color: "var(--apple-orange)", bg: "rgba(255,149,0,0.12)", val: `${fmtNum(latest.steps, 0)} 步` },
      { metric: "distance", scope: "D", title: "距离", color: METRIC_META.distance.colorVar, bg: "rgba(255,107,0,0.12)", val: `${fmtNum((latest.distance_m || 0) / 1000, 2)} 公里` },
      { metric: "sleep", scope: "D", title: "睡眠", color: "var(--apple-indigo)", bg: "rgba(88,86,214,0.12)",
        val: fmtMinHmCn(data.latest_night_sleep?.total_sleep_min ?? latest.sleep_total_min) },
      { metric: "heart_rate", scope: "D", title: "心率", color: "var(--apple-red)", bg: "rgba(255,45,85,0.12)", val: `${fmtNum(pickLatestValid(daysDesc, (d) => d.hr_last ?? d.hr_avg ?? d.hr_rest).value, 0)} 次/分` },
      { metric: "ecg", scope: "W", title: "心电图", color: "var(--apple-red)", bg: "rgba(255,45,85,0.12)", val: "查看记录" },
      { metric: "temperature", scope: "W", title: "温度", color: "var(--apple-orange)", bg: "rgba(255,149,0,0.12)",
        val: [latest.temp_last == null ? "" : `体温 ${fmtNum(latest.temp_last, 1)} °C`,
          data.latest_skin_temperature == null ? "" : `皮肤 ${fmtNum(data.latest_skin_temperature, 1)} °C`,
          latest.skin_temp_baseline_delta == null ? "" : `腕温偏差 ${signedTemperature(latest.skin_temp_baseline_delta)} °C`].filter(Boolean).join(" · ") || "体温、皮肤温度与腕温偏差" },
      { metric: "resting_hr", scope: "W", title: "静息心率", color: "var(--apple-red)", bg: "rgba(255,45,85,0.12)", val: `${fmtNum(pickLatestValid(daysDesc, (d) => d.hr_rest).value, 0)} 次/分` },
      { metric: "hrv", scope: "W", title: "心率变异性", color: "var(--apple-green)", bg: "rgba(40,205,65,0.12)", val: `${fmtNum(pickLatestValid(daysDesc, (d) => d.hrv_avg ?? d.hrv_last).value, 1)} 毫秒` },
      { metric: "spo2", scope: "W", title: "血氧饱和度", color: "var(--apple-teal)", bg: "rgba(48,176,199,0.12)", val: `${fmtNum(pickLatestValid(daysDesc, (d) => d.spo2_avg).value, 1)}%` },
      { metric: "altitude", scope: "D", title: "全天海拔", color: "var(--apple-blue)", bg: "rgba(0,122,255,0.12)", val: `${fmtNum(pickLatestValid(daysDesc, (d) => d.altitude_last_m ?? d.altitude_avg_m ?? d.altitude_max_m).value, 0)} 米` },
      { metric: "stress", scope: "D", title: "压力与心理状态", color: "var(--apple-purple)", bg: "rgba(175,82,222,0.12)", val: `${fmtNum(pickLatestValid(daysDesc, (d) => d.stress_avg).value, 1)} 分` },
      { metric: "vo2max", scope: "6M", title: "最大摄氧量", color: "var(--apple-red)", bg: "rgba(255,59,48,0.12)", val: ath.vo2max?.latest != null ? `${fmtNum(ath.vo2max.latest, 1)} mL/kg·min` : "-" },
      { metric: "training_index", scope: "M", title: "训练指数", color: "var(--apple-blue)", bg: "rgba(0,122,255,0.12)", val: ath.training_index?.tsb != null ? `${ath.training_index.tsb >= 0 ? "+" : ""}${fmtNum(ath.training_index.tsb, 1)} 分` : "-" },
      { metric: "running_index", scope: "6M", title: "跑步指数", color: "var(--apple-green)", bg: "rgba(40,205,65,0.12)", val: ath.running_index?.latest != null ? `${fmtNum(ath.running_index.latest, 1)} 分` : "-" },
      ...(bodyCard ? [{ ...bodyCard, bg: "rgba(20,184,166,0.13)", val: `${bodyCard.value} ${bodyCard.unit}` }] : []),
    ];

  }

  function renderBrowseCategories(data) {
    const box = $("browse-categories");
    if (!box || !data) return;
    if (!restoringNavigation) $("tab-browse")?.classList.remove("no-anim-replay");
    const items = getBrowseMetricItems(data);
    const row = (item) => `
      <button class="grouped-row" data-metric="${item.metric}" data-scope="${item.scope}" type="button">
        <div class="grouped-row-left">
          <div class="cat-icon-box" style="background:${item.bg};color:${item.color}">
            ${appleCategoryIconSvg(item.metric)}
          </div>
          <div>
            <div class="grouped-title">${escapeHtml(item.title)}</div>
          </div>
        </div>
        <div class="grouped-row-right browse-row-value">
          <span class="grouped-val">${escapeHtml(item.val)}</span><span class="browse-arrow" aria-hidden="true">›</span>
        </div>
      </button>`;
    const bodyItem = items.find((item) => item.metric === "body_composition");
    const bodyGroup = $("browse-body-measurements");
    box.innerHTML = items.filter((item) => item !== bodyItem).map(row).join("");
    bodyGroup.classList.toggle("hidden", !bodyItem);
    bodyGroup.querySelector(".grouped-card").innerHTML = bodyItem ? row(bodyItem) : "";

    [...box.querySelectorAll(".grouped-row"), ...bodyGroup.querySelectorAll(".grouped-row")].forEach((b) => {
      b.addEventListener("click", () => {
        openMetricDetail(b.dataset.metric, { scope: b.dataset.scope, fromTab: "browse" }, b);
      });
    });
    browseRenderedRef = data;
    applyLayoutCustom("browse");
  }

  async function fetchDaySnapshotData(dateStr = "") {
    const key = dateStr || "";
    if (daySnapshotCache.has(key)) return daySnapshotCache.get(key);
    if (daySnapshotInflight.has(key)) return daySnapshotInflight.get(key);
    const epoch = preloadEpoch;
    const url = key ? `/api/v1/dashboard/day?date=${encodeURIComponent(key)}` : "/api/v1/dashboard/day";
    const req = apiJson(url)
      .then((data) => {
        if (epoch === preloadEpoch) {
          cacheMapSet(daySnapshotCache, key, data, 14);
          if (data?.date) cacheMapSet(daySnapshotCache, data.date, data, 14);
        }
        return data;
      })
      .finally(() => {
        if (daySnapshotInflight.get(key) === req) daySnapshotInflight.delete(key);
      });
    daySnapshotInflight.set(key, req);
    return req;
  }

  async function loadDaySnapshot(dateStr) {
    const data = await fetchDaySnapshotData(dateStr || "");
    dayCache = data;
    if (data.empty) return;

    selectedDay = data.date;
    $("day-picker").value = data.date;
    $("day-prev-btn").disabled = !data.prev_date;
    $("day-prev-btn").dataset.date = data.prev_date || "";
    $("day-next-btn").disabled = !data.next_date;
    $("day-next-btn").dataset.date = data.next_date || "";

    const seriesForPills = overviewCache?.recent_14d || overviewCache?.daily_series || [];
    if (seriesForPills.length) {
      const recent = seriesForPills.slice(-10).reverse();
      const buttons = recent.map((r) => `<button class="chip-pill ${r.date === data.date ? "active" : ""}" data-day="${r.date}"
        aria-pressed="${r.date === data.date}" type="button">${r.date.slice(5)}</button>`).join("");
      const pills = $("recent-day-pills");
      renderWithGlassSegments(pills, `<div class="chip-seg" role="group" aria-label="最近日期">${buttons}</div>`, ".chip-seg");
      pills.querySelectorAll(".chip-pill").forEach((b) => {
        b.onclick = () => loadDaySnapshot(b.dataset.day);
      });
    }

    const d = data.daily || {};
    const tiles = [
      { metric: "steps", color: "var(--apple-orange)", lbl: "步数", val: `${fmtNum(d.steps)} 步` },
      { metric: "activity", color: "var(--ring-move)", lbl: "活动热量", val: `${fmtNum(d.calories_kcal, 0)} 千卡` },
      { metric: "sleep", color: "var(--apple-indigo)", lbl: "睡眠 / 评分", val: `${fmtMinHm(d.sleep_total_min)} · ${fmtNum(d.sleep_score, 0)}` },
      { metric: "heart_rate", color: "var(--apple-red)", lbl: "心率 (静/极值)", val: `${fmtNum(d.hr_rest, 0)} (${fmtNum(d.hr_min, 0)}~${fmtNum(d.hr_max, 0)})` },
      { metric: "hrv", color: "var(--apple-green)", lbl: "HRV 均值", val: `${fmtNum(d.hrv_avg ?? d.hrv_last, 1)} 毫秒` },
      { metric: "spo2", color: "var(--apple-teal)", lbl: "血氧 均 / 低", val: `${fmtNum(d.spo2_avg, 1)}% / ${fmtNum(d.spo2_min, 0)}%` },
      { metric: "altitude", color: "var(--apple-blue)", lbl: "海拔 低 / 高", val: d.altitude_min_m != null && d.altitude_max_m != null ? `${fmtNum(d.altitude_min_m, 0)}~${fmtNum(d.altitude_max_m, 0)} 米` : `${fmtNum(d.altitude_avg_m, 0)} 米` },
      { metric: "stress", color: "var(--apple-purple)", lbl: "压力 均 / 峰", val: `${fmtNum(d.stress_avg, 1)} / ${fmtNum(d.stress_max, 0)}` },
      { metric: "activity", color: "var(--ring-ex)", lbl: "锻炼 / 活跃", val: `${fmtNum(d.moderate_high_min, 0)}分 · ${fmtNum(d.active_hours, 0)}小时` },
    ];
    $("day-strip").innerHTML = tiles
      .map(
        (t) => `
      <div class="day-tile interactive-card" data-metric="${t.metric}" role="button" tabindex="0">
        <div class="day-tile-lbl" style="color:${snapshotLabelColor(t.color)}"><span class="metric-icon-inline">${appleCategoryIconSvg(t.metric)}</span><span>${t.lbl}</span></div>
        <div class="day-tile-val">${t.val}</div>
      </div>
    `
      )
      .join("");

    $("day-strip").querySelectorAll(".day-tile").forEach((el) => {
      el.addEventListener("click", () => {
        openMetricDetail(el.dataset.metric, { scope: "D", endDate: selectedDay, fromTab: "browse" }, el);
      });
    });
    dayRenderedDate = data.date || "";
  }

  // -----------------------------------------------------------------------
  // Page layout customisation (摘要 / 浏览): show / hide and reorder blocks
  // -----------------------------------------------------------------------

  const LAYOUT_CUSTOM_DEFAULTS = {
    summary: {
      storage: "hwh_summary_custom",
      blocks: [
        { id: "hero", title: "健身圆环与睡眠", icon: "activity", color: "var(--ring-move)", bg: "rgba(250,17,79,0.12)" },
        { id: "readiness", title: "准备度", icon: "readiness", color: "var(--apple-green)", bg: "rgba(48,209,88,0.12)" },
        { id: "ai", title: "AI 解读", icon: "ai", color: "var(--apple-blue)", bg: "rgba(0,122,255,0.14)" },
        { id: "vitals", title: "昨夜生命体征", icon: "heart_rate", color: "var(--apple-red)", bg: "rgba(255,45,85,0.12)" },
        { id: "pins", title: "置顶", icon: "pins", color: "var(--apple-blue)", bg: "rgba(0,122,255,0.12)" },
        { id: "highlights", title: "提要", icon: "highlights", color: "var(--apple-indigo)", bg: "rgba(88,86,214,0.12)" },
        { id: "athletic", title: "体能与跑力", icon: "running_index", color: "var(--apple-green)", bg: "rgba(40,205,65,0.12)" },
        { id: "trends", title: "近期趋势", icon: "training_index", color: "var(--apple-blue)", bg: "rgba(0,122,255,0.12)" },
        { id: "workouts", title: "最近体能训练", icon: "distance", color: "var(--apple-orange)", bg: "rgba(255,149,0,0.12)" },
      ],
    },
    browse: {
      storage: "hwh_browse_custom",
      blocks: [
        { id: "pro", title: "准备度与洞察", icon: "readiness", color: "var(--apple-green)", bg: "rgba(48,209,88,0.12)" },
        { id: "categories", title: "健康类别", icon: "activity", color: "var(--ring-move)", bg: "rgba(250,17,79,0.12)" },
        { id: "body", title: "身体测量", icon: "body_composition", color: "var(--apple-teal)", bg: "rgba(20,184,166,0.13)" },
        { id: "research", title: "华为创新研究", icon: "heart_rate", color: "var(--apple-red)", bg: "rgba(255,45,85,0.12)" },
        { id: "snapshot", title: "单日全景快照", icon: "steps", color: "var(--apple-orange)", bg: "rgba(255,149,0,0.12)" },
      ],
    },
    heart: {
      storage: "hwh_heart_custom",
      blocks: [
        { id: "stats", title: "测量统计", icon: "heart_rate", color: "var(--apple-red)", bg: "rgba(255,45,85,0.12)" },
        { id: "records", title: "检测记录", icon: "ecg", color: "var(--apple-red)", bg: "rgba(255,45,85,0.12)" },
        { id: "risk", title: "心脏风险预测", icon: "readiness", color: "var(--apple-orange)", bg: "rgba(255,149,0,0.12)" },
        { id: "risk_stats", title: "预测统计", icon: "training_index", color: "var(--apple-orange)", bg: "rgba(255,149,0,0.12)" },
        { id: "risk_history", title: "预测历史", icon: "highlights", color: "var(--apple-orange)", bg: "rgba(255,149,0,0.12)" },
        { id: "periodic_rr", title: "周期 RR 检测", icon: "ecg", color: "var(--apple-red)", bg: "rgba(255,45,85,0.12)" },
        { id: "cycle_ppg", title: "周期 PPG 筛查", icon: "spo2", color: "var(--apple-teal)", bg: "rgba(48,176,199,0.12)" },
      ],
    },
    heart_rate: {
      storage: "hwh_heart_rate_custom",
      blocks: [
        { id: "ecg", title: "心电图", icon: "ecg", color: "var(--apple-red)", bg: "rgba(255,45,85,0.12)" },
        { id: "ppg", title: "脉搏波心律失常分析", icon: "heart_rate", color: "var(--apple-teal)", bg: "rgba(48,176,199,0.12)" },
      ],
    },
  };
  const LAYOUT_CUSTOM_RESEARCH = [
    { id: "research_heart", title: "心脏健康研究", color: "var(--apple-red)", icon: "heart_rate" },
    { id: "research_vascular", title: "血管健康研究", color: "var(--apple-blue)", icon: "vascular" },
    { id: "research_breath", title: "呼吸健康研究", color: "var(--apple-teal)", icon: "spo2" },
    { id: "research_sleep", title: "睡眠呼吸暂停研究", color: "var(--apple-indigo)", icon: "sleep" },
    { id: "research_plateau", title: "高原血氧研究", color: "var(--apple-indigo)", icon: "spo2" },
    { id: "research_pressure", title: "血压相关研究", color: "var(--apple-indigo)", icon: "vascular" },
  ];
  const LAYOUT_AI_ICON = '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M12 3l1.9 5.4L19.5 10l-5.6 1.6L12 17l-1.9-5.4L4.5 10l5.6-1.6z"/><path d="M19 15.5l.8 2.2 2.2.8-2.2.8-.8 2.2-.8-2.2-2.2-.8 2.2-.8z"/></svg>';
  const LAYOUT_PIN_ICON = '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M9 4h6l-1 6 3 3H7l3-3z"/><path d="M12 13v7"/></svg>';
  const LAYOUT_HIGHLIGHTS_ICON = '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M4 6h16"/><path d="M4 12h9"/><path d="M4 18h12"/><path d="M16.5 13.5l2 2 3.5-4"/></svg>';

  function layoutBlockIcon(name) {
    if (name === "ai") return LAYOUT_AI_ICON;
    if (name === "pins") return LAYOUT_PIN_ICON;
    if (name === "highlights") return LAYOUT_HIGHLIGHTS_ICON;
    return appleCategoryIconSvg(name);
  }

  function defaultLayoutOrder(tab) {
    return LAYOUT_CUSTOM_DEFAULTS[tab].blocks.map((block) => block.id);
  }

  function normalizeLayoutOrder(tab, order) {
    const ids = defaultLayoutOrder(tab);
    const seen = new Set();
    const out = [];
    if (Array.isArray(order)) {
      for (const id of order) {
        if (ids.includes(id) && !seen.has(id)) {
          seen.add(id);
          out.push(id);
        }
      }
    }
    for (const id of ids) if (!seen.has(id)) out.push(id);
    return out;
  }

  function readLayoutCustom(tab) {
    const def = LAYOUT_CUSTOM_DEFAULTS[tab];
    const fallback = { enabled: tab === "heart_rate", hidden: [], order: defaultLayoutOrder(tab) };
    try {
      const raw = JSON.parse(localStorage.getItem(def.storage) || "null");
      if (!raw || typeof raw !== "object") return fallback;
      const hidden = Array.isArray(raw.hidden) ? raw.hidden.filter((id) => typeof id === "string") : [];
      if (tab === "browse" && hidden.includes("readiness")) {
        // v1.2.0 stored the 准备度与洞察 entry as "readiness"; the block id is now "pro".
        hidden.splice(hidden.indexOf("readiness"), 1);
        if (!hidden.includes("pro")) hidden.push("pro");
      }
      return { enabled: Boolean(raw.enabled), hidden, order: normalizeLayoutOrder(tab, raw.order) };
    } catch (_) {
      return fallback;
    }
  }

  const layoutCustomState = {
    summary: readLayoutCustom("summary"),
    browse: readLayoutCustom("browse"),
    heart: readLayoutCustom("heart"),
    heart_rate: readLayoutCustom("heart_rate"),
  };

  function saveLayoutCustom(tab) {
    const state = layoutCustomState[tab];
    try {
      localStorage.setItem(
        LAYOUT_CUSTOM_DEFAULTS[tab].storage,
        JSON.stringify({ enabled: state.enabled, hidden: state.hidden, order: state.order })
      );
    } catch (_) {}
  }

  function layoutCustomCategoryItems() {
    if (!overviewCache) return [];
    return getBrowseMetricItems(overviewCache).filter((item) => item.metric !== "body_composition");
  }

  function applyHeartLayoutCustom() {
    const body = $("metric-detail-body");
    if (!body || body.dataset.mountedMetric !== "research_heart") return;
    const state = layoutCustomState.heart;
    const on = state.enabled;
    const hidden = new Set(on ? state.hidden : []);
    const blocks = new Map();
    body.querySelectorAll(":scope > [data-heart-block]").forEach(el => blocks.set(el.dataset.heartBlock, el));
    if (!blocks.size) return;
    const order = on ? state.order : defaultLayoutOrder("heart");
    let anchor = null;
    for (const id of order) {
      const el = blocks.get(id);
      if (!el) continue;
      if (anchor) anchor.after(el); else body.prepend(el);
      anchor = el;
    }
    for (const [id, el] of blocks) el.classList.toggle("hidden", hidden.has(id));
  }

  function applyHeartRateLayoutCustom() {
    const body = $("metric-detail-body");
    const wrap = $("detail-heart-rate-optional");
    if (!body || body.dataset.mountedMetric !== "heart_rate" || !wrap) return;
    const state = layoutCustomState.heart_rate;
    const on = state.enabled;
    const hidden = new Set(on ? state.hidden : []);
    const blocks = new Map();
    wrap.querySelectorAll(":scope > [data-heart-rate-block]").forEach(el => blocks.set(el.dataset.heartRateBlock, el));
    if (!blocks.size) return;
    const order = on ? state.order : defaultLayoutOrder("heart_rate");
    let anchor = null;
    for (const id of order) {
      const el = blocks.get(id);
      if (!el) continue;
      if (anchor) anchor.after(el); else wrap.prepend(el);
      anchor = el;
    }
    for (const [id, el] of blocks) el.classList.toggle("hidden", hidden.has(id));
  }

  function applyLayoutCustom(tab) {
    if (tab === "heart") {
      applyHeartLayoutCustom();
      return;
    }
    if (tab === "heart_rate") {
      applyHeartRateLayoutCustom();
      return;
    }
    const container = $(tab === "summary" ? "tab-summary" : "tab-browse");
    if (!container) return;
    const state = layoutCustomState[tab];
    const on = state.enabled;
    const hidden = new Set(on ? state.hidden : []);
    const blocks = new Map();
    container.querySelectorAll(`.${tab}-block[data-block]`).forEach((el) => blocks.set(el.dataset.block, el));
    // Reorder DOM blocks: saved order in custom mode, default order otherwise.
    const order = on ? state.order : defaultLayoutOrder(tab);
    let anchor = container.querySelector(":scope > .page-head");
    if (tab === "summary") {
      const failureBanner = container.querySelector(":scope > .summary-sync-failure");
      if (failureBanner) {
        if (anchor) anchor.after(failureBanner);
        else container.prepend(failureBanner);
        anchor = failureBanner;
      }
    }
    if (anchor) {
      for (const id of order) {
        const el = blocks.get(id);
        if (!el) continue;
        anchor.after(el);
        anchor = el;
      }
    }
    for (const el of blocks.values()) el.classList.toggle("hidden", hidden.has(el.dataset.block));
    if (tab !== "browse") return;

    const catBox = $("browse-categories");
    let visibleCategories = 0;
    catBox?.querySelectorAll(".grouped-row").forEach((row) => {
      const hide = hidden.has(row.dataset.metric);
      row.classList.toggle("hidden", hide);
      if (!hide) visibleCategories += 1;
    });
    let visibleResearch = 0;
    container.querySelectorAll("button[data-metric^='research_']").forEach((row) => {
      const hide = hidden.has(row.dataset.metric);
      row.classList.toggle("hidden", hide);
      if (!hide) visibleResearch += 1;
    });
    const categoriesBlock = blocks.get("categories");
    if (categoriesBlock && catBox && catBox.children.length) {
      categoriesBlock.classList.toggle("hidden", hidden.has("categories") || visibleCategories === 0);
    }
    const researchBlock = blocks.get("research");
    if (researchBlock) researchBlock.classList.toggle("hidden", hidden.has("research") || visibleResearch === 0);
    const bodyBlock = blocks.get("body");
    if (bodyBlock) {
      const bodySection = $("browse-body-measurements");
      const hasBodyRow = Boolean(bodySection?.querySelector(".grouped-row"));
      bodyBlock.classList.toggle("hidden", hidden.has("body") || !hasBodyRow);
    }
  }

  function syncLayoutCustomHeader(tab) {
    const supported = tab === "summary" || tab === "browse";
    const btn = $("layout-custom-btn");
    if (btn) {
      btn.classList.toggle("hidden", !supported);
      btn.dataset.customTab = supported ? tab : "";
      btn.setAttribute("aria-pressed", supported && layoutCustomState[tab].enabled ? "true" : "false");
      btn.setAttribute("aria-label", tab === "browse" ? "自定义浏览页显示与排序" : "自定义摘要页显示与排序");
    }
    $("summary-custom-btn-desktop")?.setAttribute("aria-pressed", layoutCustomState.summary.enabled ? "true" : "false");
    $("browse-custom-btn-desktop")?.setAttribute("aria-pressed", layoutCustomState.browse.enabled ? "true" : "false");
  }

  const layoutCustomDialog = $("layout-custom-dialog");
  let layoutCustomTab = "summary";

  function bindLayoutBlockDrag(box) {
    const list = box.querySelector(".layout-block-list");
    if (!list) return;
    const rows = () => [...list.querySelectorAll(":scope > [data-layout-block]")];
    let drag = null;

    const clearTimer = () => {
      if (drag?.timer) {
        clearTimeout(drag.timer);
        drag.timer = null;
      }
    };
    const stopScroll = () => {
      if (drag?.scrollTimer) {
        clearInterval(drag.scrollTimer);
        drag.scrollTimer = null;
      }
    };
    const positionDragged = clientY => {
      if (!drag?.active) return;
      drag.lastY = clientY;
      const row = drag.row;
      const targetTop = clientY - drag.grabOffset;
      row.style.transform = "none";
      const baseTop = row.getBoundingClientRect().top;
      const delta = targetTop - baseTop;
      row.style.transform = `translate3d(0, ${delta.toFixed(1)}px, 0) scale(1.015)`;
    };
    const animateSiblings = (items, previousTops) => {
      for (const item of items) {
        if (item === drag?.row) continue;
        const oldTop = previousTops.get(item);
        if (oldTop == null) continue;
        const newTop = item.getBoundingClientRect().top;
        const delta = oldTop - newTop;
        if (Math.abs(delta) < 0.5) continue;
        if (item._layoutShift) item._layoutShift.cancel();
        item._layoutShift = item.animate(
          [{ transform: `translateY(${delta.toFixed(1)}px)` }, { transform: "translateY(0)" }],
          { duration: 190, easing: "cubic-bezier(0.22, 1, 0.36, 1)" }
        );
      }
    };
    const activate = row => {
      if (!drag || drag.row !== row) return;
      drag.active = true;
      drag.startOrder = rows().map(item => item.dataset.layoutBlock);
      const rect = row.getBoundingClientRect();
      drag.grabOffset = drag.startY - rect.top;
      row.classList.remove("is-pressing");
      row.classList.add("is-dragging");
      list.classList.add("is-sorting");
      triggerNativeHaptic("tick");
      positionDragged(drag.lastY);
      drag.scrollTimer = setInterval(() => {
        if (!drag?.active) return;
        const rectBox = box.getBoundingClientRect();
        const margin = 56;
        let delta = 0;
        if (drag.lastY < rectBox.top + margin) delta = -10;
        else if (drag.lastY > rectBox.bottom - margin) delta = 10;
        if (!delta) return;
        const previousScroll = box.scrollTop;
        box.scrollTop += delta;
        if (box.scrollTop !== previousScroll) positionDragged(drag.lastY);
      }, 40);
    };
    const moveRow = clientY => {
      if (!drag?.active) return;
      drag.lastY = clientY;
      const items = rows();
      for (const item of items) {
        if (item === drag.row) continue;
        if (item._layoutShift) {
          item._layoutShift.cancel();
          item._layoutShift = null;
        }
      }
      const previousTops = new Map(items.map(item => [item, item.getBoundingClientRect().top]));
      const siblings = items.filter(item => item !== drag.row);
      let before = null;
      for (const item of siblings) {
        const rect = item.getBoundingClientRect();
        if (clientY < rect.top + rect.height / 2) {
          before = item;
          break;
        }
      }
      let changed = false;
      if (before) {
        if (drag.row.nextElementSibling !== before) {
          list.insertBefore(drag.row, before);
          changed = true;
        }
      } else if (list.lastElementChild !== drag.row) {
        list.appendChild(drag.row);
        changed = true;
      }
      if (changed) animateSiblings(items, previousTops);
      positionDragged(clientY);
    };
    const finish = commit => {
      if (!drag) return;
      const current = drag;
      clearTimer();
      stopScroll();
      current.row.classList.remove("is-pressing");
      list.classList.remove("is-sorting");
      if (current.active) {
        const row = current.row;
        const releaseTransform = row.style.transform || "translate3d(0, 0, 0) scale(1.015)";
        row.style.transform = "";
        row.classList.remove("is-dragging");
        if (row.animate) {
          row.animate(
            [{ transform: releaseTransform }, { transform: "translate3d(0, 0, 0) scale(1)" }],
            { duration: 190, easing: "cubic-bezier(0.22, 1, 0.36, 1)" }
          );
        }
        if (commit) {
          const state = layoutCustomState[layoutCustomTab];
          state.order = rows().map(item => item.dataset.layoutBlock);
          saveLayoutCustom(layoutCustomTab);
          applyLayoutCustom(layoutCustomTab);
          syncLayoutCustomHeader(currentTab);
        } else if (current.startOrder) {
          const map = new Map(rows().map(item => [item.dataset.layoutBlock, item]));
          for (const id of current.startOrder) {
            const item = map.get(id);
            if (item) list.appendChild(item);
          }
        }
      } else {
        current.row.classList.remove("is-dragging");
      }
      drag = null;
    };

    for (const row of rows()) {
      row.addEventListener("contextmenu", event => event.preventDefault());
      row.addEventListener("touchstart", event => {
        if (event.touches.length !== 1) return;
        if (event.target.closest(".ios-switch-btn")) return;
        const touch = event.touches[0];
        if (drag) finish(false);
        drag = {
          row, active: false, touch: true, timer: null,
          startX: touch.clientX, startY: touch.clientY, lastY: touch.clientY, grabOffset: 0,
        };
        row.classList.add("is-pressing");
        drag.timer = setTimeout(() => {
          if (drag && drag.row === row && !drag.active) activate(row);
        }, 340);
      }, { passive: true });
      row.addEventListener("touchmove", event => {
        if (!drag || drag.row !== row || !drag.touch) return;
        const touch = event.touches[0];
        drag.lastY = touch.clientY;
        if (!drag.active) {
          if (Math.hypot(touch.clientX - drag.startX, touch.clientY - drag.startY) > 8) {
            clearTimer();
            row.classList.remove("is-pressing");
            drag = null;
          }
          return;
        }
        event.preventDefault();
        moveRow(touch.clientY);
      }, { passive: false });
      row.addEventListener("touchend", event => {
        if (!drag || drag.row !== row || !drag.touch) return;
        if (drag.active) event.preventDefault();
        finish(true);
      }, { passive: false });
      row.addEventListener("touchcancel", () => {
        if (drag && drag.row === row && drag.touch) finish(false);
      }, { passive: true });
      row.addEventListener("mousedown", event => {
        if (event.button !== 0 || event.target.closest(".ios-switch-btn")) return;
        event.preventDefault();
        if (drag) finish(false);
        drag = {
          row, active: false, touch: false, timer: null,
          startX: event.clientX, startY: event.clientY, lastY: event.clientY, grabOffset: 0,
        };
        const onMove = moveEvent => {
          if (!drag || drag.row !== row) return;
          if (!drag.active) {
            if (Math.hypot(moveEvent.clientX - drag.startX, moveEvent.clientY - drag.startY) < 4) return;
            activate(row);
          }
          moveEvent.preventDefault();
          moveRow(moveEvent.clientY);
        };
        const onUp = () => {
          document.removeEventListener("mousemove", onMove);
          document.removeEventListener("mouseup", onUp);
          if (drag && drag.row === row) finish(true);
        };
        document.addEventListener("mousemove", onMove);
        document.addEventListener("mouseup", onUp);
      });
    }
  }

  function renderLayoutCustomEditor() {
    const box = $("layout-custom-content");
    if (!box) return;
    const tab = layoutCustomTab;
    const def = LAYOUT_CUSTOM_DEFAULTS[tab];
    const state = layoutCustomState[tab];
    const hidden = new Set(state.hidden);
    const title = $("layout-custom-title");
    if (title) {
      title.textContent = tab === "summary" ? "自定义摘要页"
        : tab === "browse" ? "自定义浏览页"
        : tab === "heart_rate" ? "自定义心率"
        : "自定义心脏健康研究";
    }
    const blockRow = block => `
      <div class="layout-row layout-block-row" data-layout-block="${block.id}" aria-label="长按拖动调整${escapeHtml(block.title)}顺序">
        <div class="layout-row-left">
          <div class="cat-icon-box" style="background:${block.bg};color:${block.color}">${layoutBlockIcon(block.icon)}</div>
          <div class="layout-row-title">${escapeHtml(block.title)}</div>
        </div>
        <div class="layout-row-actions">
          <span class="layout-drag-handle" aria-hidden="true"><svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" aria-hidden="true"><path d="M8 7h8M8 12h8M8 17h8"/></svg></span>
          <button type="button" class="ios-switch-btn" role="switch" aria-checked="${hidden.has(block.id) ? "false" : "true"}" aria-label="显示${escapeHtml(block.title)}" data-layout-toggle="${block.id}"><span class="ios-switch" aria-hidden="true"><span class="ios-switch-knob"></span></span></button>
        </div>
      </div>`;
    const itemRow = (id, name, color, bg, icon) => `
      <div class="layout-row layout-item-row">
        <div class="layout-row-left">
          <div class="cat-icon-box" style="background:${bg};color:${color}">${appleCategoryIconSvg(icon)}</div>
          <div class="layout-row-title">${escapeHtml(name)}</div>
        </div>
        <button type="button" class="ios-switch-btn" role="switch" aria-checked="${hidden.has(id) ? "false" : "true"}" aria-label="显示${escapeHtml(name)}" data-layout-toggle="${id}"><span class="ios-switch" aria-hidden="true"><span class="ios-switch-knob"></span></span></button>
      </div>`;
    let itemsHtml = "";
    if (tab === "heart") {
      const currentSource = readHeartSource();
      const sourceOptions = [
        { id: "research", title: "华为健康研究", desc: "华为健康研究 App 的周期自动筛查数据" },
        { id: "health", title: "华为运动健康", desc: "华为运动健康 App 的脉搏波心律失常分析数据" },
        { id: "local", title: "本软件算法", desc: "按 RR 间期与静息心率医学参考独立计算" },
      ];
      itemsHtml = `
        <div class="ai-settings-section-title">数据显示来源</div>
        <div class="layout-card">
          ${sourceOptions.map(option => `
            <div class="layout-row heart-source-option" data-heart-source-option="${option.id}" role="button" tabindex="0" aria-pressed="${currentSource === option.id}">
              <div class="layout-row-left">
                <div class="cat-icon-box" style="background:rgba(0,122,255,0.14);color:var(--apple-blue)">${appleCategoryIconSvg("heart_rate")}</div>
                <div>
                  <div class="layout-row-title">${escapeHtml(option.title)}</div>
                  <div class="row-sub">${escapeHtml(option.desc)}</div>
                </div>
              </div>
              <span style="color:var(--apple-blue);font-weight:700;font-size:16px">${currentSource === option.id ? "✓" : ""}</span>
            </div>`).join("")}
        </div>`;
    }
    if (tab === "browse") {
      const categories = layoutCustomCategoryItems();
      itemsHtml = `
        <div class="ai-settings-section-title">健康类别内项目</div>
        <div class="layout-card">
          ${categories.length ? categories.map((item) => itemRow(item.metric, item.title, item.color, item.bg, item.metric)).join("") : '<div class="layout-empty-note">同步健康数据后可在此调整具体健康类别</div>'}
        </div>
        <div class="ai-settings-section-title">华为创新研究项目</div>
        <div class="layout-card">
          ${LAYOUT_CUSTOM_RESEARCH.map((item) => itemRow(item.id, item.title, item.color, `color-mix(in srgb, ${item.color} 14%, transparent)`, item.icon)).join("")}
        </div>`;
    }
    box.innerHTML = `
      <div class="ai-settings-card">
        <div class="ai-settings-row">
          <div>
            <div>启用自定义</div>
            <div class="row-sub">开启后按下方开关与顺序显示；关闭则恢复默认的全部显示与顺序</div>
          </div>
          <button type="button" class="ios-switch-btn" role="switch" aria-checked="${state.enabled ? "true" : "false"}" aria-label="启用自定义" data-layout-enabled><span class="ios-switch" aria-hidden="true"><span class="ios-switch-knob"></span></span></button>
        </div>
      </div>
      ${tab === "heart" ? itemsHtml : ""}
      <div class="ai-settings-section-title">板块顺序与显示</div>
      <div class="layout-card layout-block-list">
        ${state.order.map((id) => {
          const block = def.blocks.find((b) => b.id === id);
          return block ? blockRow(block) : "";
        }).join("")}
      </div>
      ${tab === "browse" ? itemsHtml : ""}
      <div class="ai-settings-actions">
        <button type="button" class="text-link-btn" data-layout-reset>恢复默认顺序</button>
      </div>
      <div class="ai-settings-note">长按板块并上下拖动调整顺序，右侧开关控制是否显示。设置只保存在本机。</div>
    `;
    bindLayoutBlockDrag(box);
  }

  function openLayoutCustomEditor(tab) {
    if (!layoutCustomDialog) return;
    layoutCustomTab = (tab === "browse" || tab === "heart" || tab === "heart_rate") ? tab : "summary";
    renderLayoutCustomEditor();
    if (!layoutCustomDialog.open) {
      layoutCustomDialog.showModal();
      syncNativeBackState();
    }
  }

  async function closeLayoutCustomEditor() {
    const dialog = layoutCustomDialog;
    if (!dialog || !dialog.open || dialog.classList.contains("is-closing")) return;
    dialog.classList.add("is-closing");
    const surface = dialog.querySelector(".glass-modal-surface");
    await animateDialogDismiss(
      dialog,
      surface,
      ".glass-modal-backdrop",
      { opacity: 0, transform: "translateY(12px) scale(.96)" },
      200,
      false
    );
    dialog.classList.remove("is-closing");
    syncNativeBackState();
  }

  const layoutCustomBtn = $("layout-custom-btn");
  layoutCustomBtn?.addEventListener("click", () => {
    const tab = layoutCustomBtn.dataset.customTab;
    if (tab !== "summary" && tab !== "browse") return;
    triggerNativeHaptic("tick");
    openLayoutCustomEditor(tab);
  });
  for (const id of ["summary-custom-btn-desktop", "browse-custom-btn-desktop"]) {
    $(id)?.addEventListener("click", (event) => {
      const tab = event.currentTarget.dataset.customTab;
      if (tab !== "summary" && tab !== "browse") return;
      triggerNativeHaptic("tick");
      openLayoutCustomEditor(tab);
    });
  }
  $("layout-custom-done")?.addEventListener("click", closeLayoutCustomEditor);
  $("layout-custom-content")?.addEventListener("click", (event) => {
    const target = event.target instanceof Element ? event.target : null;
    if (!target) return;
    const tab = layoutCustomTab;
    const state = layoutCustomState[tab];
    const box = $("layout-custom-content");
    const scrollTop = box ? box.scrollTop : 0;
    const refresh = () => {
      saveLayoutCustom(tab);
      applyLayoutCustom(tab);
      syncLayoutCustomHeader(currentTab);
      renderLayoutCustomEditor();
      if (box) box.scrollTop = scrollTop;
    };
    const sourceOption = target.closest("[data-heart-source-option]");
    if (sourceOption) {
      writeHeartSource(sourceOption.dataset.heartSourceOption);
      window.__heartDetailRefresh?.();
      triggerNativeHaptic("tick");
      renderLayoutCustomEditor();
      if (box) box.scrollTop = scrollTop;
      return;
    }
    if (target.closest("[data-layout-enabled]")) {
      state.enabled = !state.enabled;
      triggerNativeHaptic("tick");
      refresh();
      return;
    }
    const toggle = target.closest("[data-layout-toggle]");
    if (toggle) {
      const id = toggle.dataset.layoutToggle;
      const index = state.hidden.indexOf(id);
      if (index >= 0) state.hidden.splice(index, 1);
      else state.hidden.push(id);
      triggerNativeHaptic("tick");
      refresh();
      return;
    }
    if (target.closest("[data-layout-reset]")) {
      state.order = defaultLayoutOrder(tab);
      triggerNativeHaptic("tick");
      refresh();
    }
  });
  if (layoutCustomDialog) {
    layoutCustomDialog.addEventListener("cancel", (event) => {
      event.preventDefault();
      closeLayoutCustomEditor();
    });
    layoutCustomDialog.addEventListener("click", (event) => {
      if (event.target === layoutCustomDialog) closeLayoutCustomEditor();
    });
    layoutCustomDialog.nextElementSibling?.addEventListener("click", closeLayoutCustomEditor);
  }
  applyLayoutCustom("summary");
  applyLayoutCustom("browse");
  syncLayoutCustomHeader(currentTab);


  $("day-picker").addEventListener("change", (e) => {
    if (e.target.value) loadDaySnapshot(e.target.value);
  });
  $("day-prev-btn").addEventListener("click", (e) => {
    if (e.currentTarget.dataset.date) loadDaySnapshot(e.currentTarget.dataset.date);
  });
  $("day-next-btn").addEventListener("click", (e) => {
    if (e.currentTarget.dataset.date) loadDaySnapshot(e.currentTarget.dataset.date);
  });

  // -----------------------------------------------------------------------
  // Tab 2: Apple Fitness Workouts List & Pixel-Exact Detail View
  // -----------------------------------------------------------------------

  const WORKOUT_ICON_TYPES = {
    140: "strength", 210: "climb", 257: "walk", 258: "run", 259: "bike",
    260: "stationary-bike", 262: "swim", 264: "treadmill", 265: "elliptical",
    266: "swim", 273: "hike", 274: "hike", 280: "run", 281: "row",
    282: "training", 283: "jump-rope", 10001: "training",
  };
  const WORKOUT_ICON_NAMES = [
    [/划船|划艇/, "row"], [/椭圆/, "elliptical"], [/攀岩|攀爬/, "climb"],
    [/泳|开放水域/, "swim"], [/室内骑行|室内单车|动感单车|健身车/, "stationary-bike"],
    [/骑|单车|自行车/, "bike"], [/室内跑|跑步机/, "treadmill"], [/跑/, "run"],
    [/徒步|登山|爬山/, "hike"], [/步行|散步|健走|竞走/, "walk"],
    [/力量|器械|举重/, "strength"], [/跳绳/, "jump-rope"], [/羽毛球/, "badminton"],
    [/网球/, "tennis"], [/瑜伽|普拉提/, "yoga"],
  ];
  const WORKOUT_ICON_PATHS = {
    run: '<circle cx="14" cy="4" r="2"/><path d="m7 9 4-2 4 3 4 1m-7-3-3 7 5 2 2 4m-7-6-3 4H3"/>',
    treadmill: '<circle cx="14" cy="4" r="2"/><path d="m8 10 4-3 4 3 3-1m-6-1-3 7 5 1 2 3m-7-4-4 4m-4 2h18l2-12"/>',
    walk: '<circle cx="13" cy="4" r="2"/><path d="m6 12 4-3 3-1 3 4h3m-6-4-2 7-4 6m4-6 5 3 1 3"/>',
    hike: '<path d="m2 20 6-9 4 5 3-4 7 8H2Z"/><path d="M15 12V4m0 1h6l-2 2 2 2h-6"/>',
    climb: '<circle cx="12" cy="5" r="2"/><path d="m8 10 2-2 3 2 3-4 4 1m-7 3-3 5 4 2-2 4m-2-6-5 1-1 4m17-16v16"/>',
    bike: '<circle cx="5" cy="17" r="3.5"/><circle cx="19" cy="17" r="3.5"/><path d="m5 17 5-7 4 7H5m9 0 4-9h3M8 10h4"/>',
    "stationary-bike": '<circle cx="15" cy="15" r="3.5"/><path d="m5 20 5-10 5 5 4-8 2 1M7 10h5m-9 10h18"/>',
    swim: '<circle cx="16" cy="8" r="2"/><path d="m8 12 4-4-4-4H5m7 4 6 5M2 16q2.5-3 5 0t5 0 5 0 5 0M2 21q2.5-3 5 0t5 0 5 0 5 0"/>',
    elliptical: '<circle cx="15" cy="4" r="2"/><path d="m14 8-2 5 3 3m-3-3-5 3m7-8 4 3 2-3M5 19l2-3h11l2-5m-15 8h14a2 2 0 0 1 0 4H5a2 2 0 0 1 0-4Z"/>',
    row: '<circle cx="10" cy="5" r="2"/><path d="m9 9 2 4h4l3 4m-7-4-3 3H4m6-6 5 1 2-3m0-2 4 12M2 20h19"/>',
    strength: '<path d="M5 7v10m3-12v14m8-14v14m3-12v10M2 10v4m20-4v4M8 12h8"/>',
    "jump-rope": '<circle cx="12" cy="5" r="2"/><path d="m6 11 6-2 6 2m-6-2v6m0 0-3 5m3-5 3 5M6 11c-6-8-6 12 6 12s12-20 6-12"/>',
    badminton: '<path d="m9 16 6-6 6-2 1 3-2 8-6 2-5-5Z M9 16l-3 3a2.1 2.1 0 0 0 3 3l5-4m1-8 1 7m5-9-5 9 4 2"/>',
    tennis: '<ellipse cx="15" cy="9" rx="5" ry="7" transform="rotate(38 15 9)"/><path d="m11 15-3 4m0-2-4 5m7-12 7-4m-4 10 5-6"/>',
    yoga: '<circle cx="12" cy="5" r="2"/><path d="m12 9-5 5-4 1m9-6 5 5 4 1m-9-6v7l-5 3c-2 1-2 3 0 3h10c2 0 2-2 0-3l-5-3"/>',
    training: '<path d="m3 13 3-4 4 6 4-9 3 7h4" /><circle cx="12" cy="12" r="10"/>',
  };

  function workoutIconType(workout) {
    const name = workout?.sport_name || "";
    return WORKOUT_ICON_TYPES[Number(workout?.sport_type_id)]
      || WORKOUT_ICON_NAMES.find(([pattern]) => pattern.test(name))?.[1] || "training";
  }

  function workoutIconSvg(workout) {
    const icon = workoutIconType(workout);
    return `<svg data-sport-icon="${icon}" viewBox="0 0 24 24" fill="none" stroke="currentColor"
      stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">${WORKOUT_ICON_PATHS[icon]}</svg>`;
  }

  function workoutGpsIcon(workout) {
    return workout.has_gps ? `<svg class="workout-gps-icon" viewBox="0 0 16 16" fill="none"
      stroke="currentColor" stroke-width="1.35" role="img" aria-label="含 GPS 轨迹">
      <path d="M12.5 6.5c0 3-4.5 7-4.5 7s-4.5-4-4.5-7a4.5 4.5 0 1 1 9 0Z"/>
      <circle cx="8" cy="6.5" r="1.45"/>
    </svg>` : "";
  }

  function groupedWorkoutRow(workout, value) {
    return `<button class="grouped-row" data-wid="${workout.workout_id}" type="button">
      <div class="grouped-row-left">
        <div class="wo-sport-badge">${workoutIconSvg(workout)}</div>
        <div>
          <div class="grouped-title"><span>${escapeHtml(workout.sport_name)}</span>${workoutGpsIcon(workout)}</div>
          <div class="grouped-sub">${escapeHtml(workout.date)}</div>
        </div>
      </div>
      <div class="grouped-row-right"><div class="grouped-val">${escapeHtml(value)}</div></div>
    </button>`;
  }

  function fmtPaceNoUnit(sPerKm) {
    if (!sPerKm || sPerKm <= 0) return "-";
    const total = Math.round(Number(sPerKm));
    const m = Math.floor(total / 60);
    const s = total % 60;
    return `${m}'${String(s).padStart(2, "0")}"`;
  }

  function isCyclingWorkout(d) {
    const sport = workoutIconType(d);
    return sport === "bike" || sport === "stationary-bike";
  }

  function isSwimmingWorkout(d) {
    return workoutIconType(d) === "swim";
  }

  function isJumpRopeWorkout(d) {
    return workoutIconType(d) === "jump-rope";
  }

  function paceToSpeedKmh(sPerKm) {
    const v = Number(sPerKm);
    return Number.isFinite(v) && v > 0 ? 3600 / v : null;
  }

  function fmtSpeedKmh(sPerKm) {
    const kmh = paceToSpeedKmh(sPerKm);
    return kmh == null ? "-" : `${kmh.toFixed(1)} km/h`;
  }

  function fmtSpeedKmhVal(sPerKm) {
    const kmh = paceToSpeedKmh(sPerKm);
    return kmh == null ? "-" : kmh.toFixed(1);
  }

  function paceToPer100m(sPerKm) {
    const v = Number(sPerKm);
    return Number.isFinite(v) && v > 0 ? v / 10 : null;
  }

  function fmtSwimPaceNoUnit(sPerKm) {
    const v = paceToPer100m(sPerKm);
    return v == null ? "-" : fmtPaceNoUnit(v);
  }

  function fmtSwimPace(sPerKm) {
    const v = paceToPer100m(sPerKm);
    return v == null ? "-" : `${fmtPaceNoUnit(v)}/百米`;
  }

  function fmtWorkoutPace(w, sPerKm) {
    if (isCyclingWorkout(w)) return fmtSpeedKmh(sPerKm);
    if (isSwimmingWorkout(w)) return fmtSwimPace(sPerKm);
    return fmtPace(sPerKm);
  }

  function renderWorkoutPace(d, palette) {
    const card = $("wo-pace-card");
    const isCycling = isCyclingWorkout(d);
    if (isCycling) {
      let series = (d.gps_track || [])
        .filter((pt) => Number.isFinite(pt.elapsed_s) && (pt.speed_kmh > 0 || pt.pace_s_per_km > 0))
        .map((pt) => ({
          ...pt,
          speed_kmh: pt.speed_kmh > 0 ? Number(pt.speed_kmh) : paceToSpeedKmh(pt.pace_s_per_km),
        }))
        .filter((pt) => Number.isFinite(pt.speed_kmh) && pt.speed_kmh > 0);
      let source = "轨迹速度";
      if (series.length < 2) {
        let elapsed = 0;
        series = (d.splits || []).filter((s) => s.sp > 0 && s.sd > 0).map((s) => {
          elapsed += Number(s.sd) / 100000 * Number(s.sp);
          return { elapsed_s: elapsed, speed_kmh: paceToSpeedKmh(s.sp), time: fmtDurationSec(elapsed) };
        }).filter((pt) => Number.isFinite(pt.speed_kmh) && pt.speed_kmh > 0);
        source = "分段均值 · 估算用时";
      }
      card.classList.toggle("hidden", series.length < 2);
      if (series.length < 2) return;
      const avgSpeed = paceToSpeedKmh(d.pace_avg_s_per_km)
        ?? (d.distance_m > 0 && d.duration_s > 0 ? (d.distance_m / d.duration_s) * 3.6 : null);
      const label = avgSpeed != null ? `平均 ${avgSpeed.toFixed(1)} km/h · ${source}` : source;
      const best = `${Math.max(...series.map((pt) => pt.speed_kmh)).toFixed(1)} km/h`;
      card.innerHTML = `<div class="card-header" style="margin-bottom:8px"><div>
        <h3 class="card-title"><span class="dot-badge" style="background:var(--fit-cyan)"></span>速度曲线（km/h）</h3>
        <p id="wo-pace-readout" class="card-note" data-default="${escapeHtml(label)}">${escapeHtml(label)}</p></div>
        <span class="status-pill workout-readout-pill"><span>最高速度</span>${escapeHtml(best)}</span></div>
        <div class="svg-chart-wrap"></div>`;
      drawWorkoutLineChartSvg(card.querySelector(".svg-chart-wrap"), {
        series, getX: (pt) => pt.elapsed_s, getY: (pt) => pt.speed_kmh,
        color: "var(--fit-cyan)", cursorPrefix: "wo-speed", readoutElId: "wo-pace-readout",
        estimated: source.startsWith("分段"), invertY: false, fallbackMin: 0, fallbackMax: 40,
        formatTick: (v) => Number(v).toFixed(v >= 100 ? 0 : 1),
        formatScrub: (pt, value) => `${pt.time} · ${Number(value).toFixed(1)} km/h`,
      }, palette);
      return;
    }

    if (isSwimmingWorkout(d)) {
      let series = (d.gps_track || [])
        .filter((pt) => Number.isFinite(pt.elapsed_s) && (pt.pace_s_per_100m > 0 || pt.pace_s_per_km > 0))
        .map((pt) => ({
          ...pt,
          pace_s_per_100m: pt.pace_s_per_100m > 0 ? Number(pt.pace_s_per_100m) : paceToPer100m(pt.pace_s_per_km),
        }))
        .filter((pt) => Number.isFinite(pt.pace_s_per_100m) && pt.pace_s_per_100m > 0);
      let source = "轨迹配速";
      if (series.length < 2) {
        let elapsed = 0;
        series = (d.splits || []).filter((s) => s.sp > 0 && s.sd > 0).map((s) => {
          elapsed += Number(s.st) > 0 ? Number(s.st) : (Number(s.sd) / 100000 * Number(s.sp));
          return { elapsed_s: elapsed, pace_s_per_100m: paceToPer100m(s.sp), time: fmtDurationSec(elapsed) };
        }).filter((pt) => Number.isFinite(pt.pace_s_per_100m) && pt.pace_s_per_100m > 0);
        source = "分段均值 · 估算用时";
      }
      card.classList.toggle("hidden", series.length < 2);
      if (series.length < 2) return;
      const label = d.pace_avg_s_per_km > 0 ? "平均 " + fmtSwimPace(d.pace_avg_s_per_km) + " · " + source : source;
      const best = fmtPaceNoUnit(Math.min(...series.map((pt) => pt.pace_s_per_100m))) + "/百米";
      card.innerHTML = `<div class="card-header" style="margin-bottom:8px"><div>
        <h3 class="card-title"><span class="dot-badge" style="background:var(--fit-cyan)"></span>配速曲线（/百米）</h3>
        <p id="wo-pace-readout" class="card-note" data-default="${escapeHtml(label)}">${escapeHtml(label)}</p></div>
        <span class="status-pill workout-readout-pill"><span>最高配速</span>${escapeHtml(best)}</span></div>
        <div class="svg-chart-wrap"></div>`;
      drawWorkoutLineChartSvg(card.querySelector(".svg-chart-wrap"), {
        series, getX: (pt) => pt.elapsed_s, getY: (pt) => pt.pace_s_per_100m,
        color: "var(--fit-cyan)", cursorPrefix: "wo-swim-pace", readoutElId: "wo-pace-readout",
        estimated: source.startsWith("分段"), invertY: true, formatTick: (v) => (v === 0 ? "0:00" : fmtPaceNoUnit(v)),
        formatScrub: (pt, value) => `${pt.time} · ${fmtPaceNoUnit(value)}/百米`,
      }, palette);
      return;
    }

    let series = (d.gps_track || []).filter(pt => Number.isFinite(pt.elapsed_s) && pt.pace_s_per_km > 0);
    let source = "轨迹配速";
    if (series.length < 2) {
      let elapsed = 0;
      series = (d.splits || []).filter(s => s.sp > 0 && s.sd > 0).map(s => {
        elapsed += Number(s.sd) / 100000 * Number(s.sp);
        return { elapsed_s: elapsed, pace_s_per_km: Number(s.sp), time: fmtDurationSec(elapsed) };
      });
      source = "分段均值 · 估算用时";
    }
    card.classList.toggle("hidden", series.length < 2);
    if (series.length < 2) return;
    const label = d.pace_avg_s_per_km > 0 ? "平均 " + fmtPace(d.pace_avg_s_per_km) + " · " + source : source;
    const best = fmtPaceNoUnit(Math.min(...series.map(pt=>pt.pace_s_per_km)));
    card.innerHTML = `<div class="card-header" style="margin-bottom:8px"><div>
      <h3 class="card-title"><span class="dot-badge" style="background:var(--fit-cyan)"></span>配速曲线</h3>
      <p id="wo-pace-readout" class="card-note" data-default="${escapeHtml(label)}">${escapeHtml(label)}</p></div>
      <span class="status-pill workout-readout-pill"><span>最高配速</span>${escapeHtml(best)}</span></div>
      <div class="svg-chart-wrap"></div>`;
    drawWorkoutLineChartSvg(card.querySelector(".svg-chart-wrap"), {
      series, getX: pt => pt.elapsed_s, getY: pt => pt.pace_s_per_km,
      color: "var(--fit-cyan)", cursorPrefix: "wo-pace", readoutElId: "wo-pace-readout",
      estimated:source.startsWith("分段"), invertY: true, formatTick: v => v === 0 ? "0:00" : fmtPaceNoUnit(v),
      formatScrub: (pt, value) => pt.time + " · " + fmtPace(value),
    }, palette);
  }

  function smoothTrackPaces(pts, fallbackPace) {
    const raw = pts.map((pt) => (pt.pace_s_per_km != null && pt.pace_s_per_km > 0 ? Number(pt.pace_s_per_km) : null));
    const valid = raw.filter((v) => v != null).sort((a, b) => a - b);
    const med = valid.length ? valid[Math.floor(valid.length / 2)] : (fallbackPace || 330);
    const clamped = raw.map((v) => {
      if (v == null) return med;
      return Math.max(med * 0.72, Math.min(med * 1.28, v));
    });

    // 9-point moving median filter to reject transient GPS dropout spikes
    const medFiltered = clamped.map((_, idx) => {
      const win = clamped.slice(Math.max(0, idx - 4), Math.min(clamped.length, idx + 5)).sort((a, b) => a - b);
      return win[Math.floor(win.length / 2)];
    });

    // 5 passes of 15-point Gaussian filter for buttery pace transitions
    const kernel = [1, 2, 4, 7, 11, 16, 20, 22, 20, 16, 11, 7, 4, 2, 1];
    const half = 7;
    let cur = medFiltered;
    for (let pass = 0; pass < 5; pass += 1) {
      cur = cur.map((_, idx) => {
        let sumW = 0;
        let sumV = 0;
        for (let k = -half; k <= half; k += 1) {
          const j = idx + k;
          if (j >= 0 && j < cur.length) {
            const w = kernel[k + half];
            sumW += w;
            sumV += cur[j] * w;
          }
        }
        return sumV / Math.max(sumW, 1);
      });
    }
    return cur;
  }

  function paceToSmoothColor(pace, fastPace, slowPace) {
    if (!pace || slowPace <= fastPace) return "#FFD60A";
    const t = Math.max(0, Math.min(1, (pace - fastPace) / (slowPace - fastPace)));
    const stops = [
      { t: 0.0, c: "#28CD41" },
      { t: 0.17, c: "#56D832" },
      { t: 0.33, c: "#A8E01E" },
      { t: 0.50, c: "#FFD60A" },
      { t: 0.66, c: "#FF9F0A" },
      { t: 0.83, c: "#FF6B1A" },
      { t: 1.0, c: "#FF3B30" },
    ];
    for (let i = 0; i < stops.length - 1; i += 1) {
      if (t <= stops[i + 1].t) {
        let localT = (t - stops[i].t) / (stops[i + 1].t - stops[i].t);
        localT = localT * localT * (3 - 2 * localT);
        return blendHex(stops[i].c, stops[i + 1].c, localT);
      }
    }
    return stops[stops.length - 1].c;
  }

  function smoothGpsCoords(pts) {
    const n = pts.length;
    if (n < 7) return pts;
    const kernel = [1, 3, 6, 7, 6, 3, 1];
    const half = 3;
    let cur = pts;
    for (let pass = 0; pass < 5; pass += 1) {
      cur = cur.map((pt, idx) => {
        if (idx === 0 || idx === n - 1) return pt;
        let sw = 0;
        let slat = 0;
        let slon = 0;
        for (let k = -half; k <= half; k += 1) {
          const j = idx + k;
          if (j >= 0 && j < n) {
            const wt = kernel[k + half];
            sw += wt;
            slat += cur[j].lat * wt;
            slon += cur[j].lon * wt;
          }
        }
        return { ...pt, lat: slat / sw, lon: slon / sw };
      });
    }
    return cur;
  }

  function catmullRomSubdivide(pts, paces, subSteps = 2) {
    if (pts.length < 3 || subSteps <= 1) {
      return pts.map((pt, idx) => ({ lat: pt.lat, lon: pt.lon, pace: paces[idx] }));
    }
    const out = [];
    const n = pts.length;
    for (let i = 0; i < n - 1; i += 1) {
      const p0 = pts[Math.max(0, i - 1)];
      const p1 = pts[i];
      const p2 = pts[i + 1];
      const p3 = pts[Math.min(n - 1, i + 2)];
      const pa = paces[i];
      const pb = paces[i + 1];
      for (let s = 0; s < subSteps; s += 1) {
        const t = s / subSteps;
        const t2 = t * t;
        const t3 = t2 * t;
        const lat = 0.5 * ((2 * p1.lat) + (-p0.lat + p2.lat) * t + (2 * p0.lat - 5 * p1.lat + 4 * p2.lat - p3.lat) * t2 + (-p0.lat + 3 * p1.lat - 3 * p2.lat + p3.lat) * t3);
        const lon = 0.5 * ((2 * p1.lon) + (-p0.lon + p2.lon) * t + (2 * p0.lon - 5 * p1.lon + 4 * p2.lon - p3.lon) * t2 + (-p0.lon + 3 * p1.lon - 3 * p2.lon + p3.lon) * t3);
        out.push({ lat, lon, pace: pa + (pb - pa) * t });
      }
    }
    out.push({ lat: pts[n - 1].lat, lon: pts[n - 1].lon, pace: paces[n - 1] });
    return out;
  }

  async function fetchWorkoutsData(sport = "") {
    const key = sport || "";
    if (workoutsListCache.has(key)) return workoutsListCache.get(key);
    if (workoutsListInflight.has(key)) return workoutsListInflight.get(key);
    const epoch = preloadEpoch;
    const url = key ? `/api/v1/dashboard/workouts?sport=${encodeURIComponent(key)}` : "/api/v1/dashboard/workouts";
    const req = apiJson(url)
      .then((data) => {
        if (epoch === preloadEpoch) cacheMapSet(workoutsListCache, key, data, 8);
        return data;
      })
      .finally(() => {
        if (workoutsListInflight.get(key) === req) workoutsListInflight.delete(key);
      });
    workoutsListInflight.set(key, req);
    return req;
  }

  async function loadWorkouts(sport, opts = {}) {
    const data = await fetchWorkoutsData(sport || "");
    workoutsCache = data;

    const pills = [{ sport_name: "", label: "全部" }].concat(
      (data.sport_breakdown || []).map((s) => ({ sport_name: s.sport_name, label: `${s.sport_name} (${s.count})` }))
    );
    const buttons = pills.map((p) => `<button class="chip-pill ${currentSportFilter === p.sport_name ? "active" : ""}"
      data-sport="${escapeHtml(p.sport_name)}" aria-pressed="${currentSportFilter === p.sport_name}" type="button">${escapeHtml(p.label)}</button>`).join("");
    const filters = $("sport-filter-pills");
    renderWithGlassSegments(filters, `<div class="chip-seg" role="group" aria-label="运动类型">${buttons}</div>`, ".chip-seg");

    filters.querySelectorAll(".chip-pill").forEach((b) => {
      b.onclick = () => {
        selectGlassSegment(b.parentElement, b);
        currentSportFilter = b.dataset.sport;
        selectedWorkoutId = null;
        $("workouts-layout").classList.remove("mobile-detail-open");
        $("app-shell").classList.remove("wo-detail-active");
        loadWorkouts(currentSportFilter);
      };
    });

    const list = data.workouts || [];
    const totDist = list.reduce((a, w) => a + (w.distance_m || 0), 0);
    const totDur = list.reduce((a, w) => a + (w.duration_s || 0), 0);
    const allJumpRope = list.length > 0 && list.every((w) => isJumpRopeWorkout(w));
    const totSkips = allJumpRope ? list.reduce((a, w) => a + (w.steps || 0), 0) : 0;
    const totalsText = allJumpRope && totSkips > 0
      ? `${list.length} 次训练 · ${fmtNum(totSkips, 0)} 次 · ${totDur >= 3600 ? `${(totDur / 3600).toFixed(1)} 小时` : fmtDurationSec(totDur)}`
      : `${list.length} 次训练 · ${(totDist / 1000).toFixed(1)} 公里 · ${(totDur / 3600).toFixed(1)} 小时`;
    $("workouts-totals").textContent = totalsText;

    const listEl = $("workout-list");
    workoutsRenderedKey = `${sport || ""}|1`;
    if (!list.length) {
      listEl.innerHTML = '<div class="card"><div class="card-note">该分类暂无运动记录</div></div>';
      return;
    }

    if (opts.openDetailId) {
      selectedWorkoutId = opts.openDetailId;
    } else if (!selectedWorkoutId || !list.some((w) => w.workout_id === selectedWorkoutId)) {
      selectedWorkoutId = list[0].workout_id;
    }

    listEl.innerHTML = list
      .map((w) => {
        const heroMetric = isJumpRopeWorkout(w) && w.steps > 0
          ? `${fmtNum(w.steps, 0)} 次`
          : w.distance_m && w.distance_m > 0
            ? `${(w.distance_m / 1000).toFixed(2)} 公里`
            : fmtDurationSec(w.duration_s);
        return `
          <button class="wo-list-item ${w.workout_id === selectedWorkoutId ? "active" : ""}" data-wid="${w.workout_id}" type="button">
            <div class="wo-list-left">
              <div class="wo-list-circle">${workoutIconSvg(w)}</div>
              <div>
                <div class="wo-list-sport">
                  <span>${escapeHtml(w.sport_name)}</span>
                  ${workoutGpsIcon(w)}
                </div>
                <div class="wo-list-big">${escapeHtml(heroMetric)}</div>
              </div>
            </div>
            <div class="wo-list-right">${escapeHtml(w.date.slice(5))} <span aria-hidden="true">›</span></div>
          </button>
        `;
      })
      .join("");

    listEl.querySelectorAll(".wo-list-item").forEach((b) => {
      b.addEventListener("click", () => {
        selectedWorkoutId = Number(b.dataset.wid);
        listEl.querySelectorAll(".wo-list-item").forEach((x) => x.classList.toggle("active", Number(x.dataset.wid) === selectedWorkoutId));
        loadWorkoutDetail(selectedWorkoutId, isMobileViewport(), b);
      });
    });

    if (!opts.skipDetail && (opts.openDetailId || !isMobileViewport())) {
      await loadWorkoutDetail(selectedWorkoutId, isMobileViewport() && Boolean(opts.openDetailId));
    }
    if (currentTab === "workouts") {
      list.slice(0, 5).forEach((w) => queueWorkoutPreload(w.workout_id));
    }
  }

  let workoutListScrollY = 0;
  $("wo-back-btn").addEventListener("click", () => requestHealthBack(() => {
    const panel = $("workout-detail-card");
    const listEl = $("workout-list");
    triggerViewTransition(panel, "ios-view-exit-right");
    const finishWoBack = async () => {
      woExitTimer = null;
      if (panel) panel.classList.remove("ios-view-exit-right");
      $("workouts-layout").classList.remove("mobile-detail-open");
      $("app-shell").classList.remove("wo-detail-active");
      const origin=workoutOrigin;
      if(origin){
        currentSportFilter=origin.filter;
        await switchTab(origin.tab);
        if(origin.detail) await openMetricDetail(origin.detail.metric,origin.detail);
        if(origin.pro) await openProInsightsView(origin.pro,origin.tab);
        window.scrollTo({top:origin.y,behavior:"instant"});
        return;
      }
      freezePanelAnimations(listEl);
      window.scrollTo({ top: workoutListScrollY, behavior: "instant" });
    };
    const reducedMotion = window.matchMedia && window.matchMedia("(prefers-reduced-motion: reduce)").matches;
    if (reducedMotion) {
      finishWoBack();
    } else {
      if (woExitTimer) clearTimeout(woExitTimer);
      woExitTimer = setTimeout(finishWoBack, 175);
    }
  }));

  function applyMapTiles() {
    if (!leafletMap || !window.L) return;
    if (activeTileLayer) {
      leafletMap.removeLayer(activeTileLayer);
    }
    const modeKey = manualMapOverride || (getTheme() === "dark" ? "gaode_dark" : "gaode_vec");
    const cfg = MAP_PROVIDERS[modeKey] || MAP_PROVIDERS.gaode_vec;
    const mapEl = $("workout-map");
    if (mapEl) {
      mapEl.classList.toggle("gaode-dark-tiles", Boolean(cfg.darkFilter));
    }
    const layerOpts = { maxZoom: 18, attribution: cfg.attr };
    if (cfg.subdomains) layerOpts.subdomains = cfg.subdomains;
    activeTileLayer = window.L.tileLayer(cfg.url, layerOpts).addTo(leafletMap);
    const btn = $("toggle-map-layer");
    if (btn) {
      btn.disabled = false;
      btn.textContent = `底图：${cfg.label}`;
    }
    return cfg;
  }

  $("toggle-map-layer")?.addEventListener("click", () => {
    const currentKey = manualMapOverride || (getTheme() === "dark" ? "gaode_dark" : "gaode_vec");
    const curIdx = MAP_ORDER.indexOf(currentKey);
    const nextKey = MAP_ORDER[(curIdx + 1) % MAP_ORDER.length];
    manualMapOverride = nextKey;
    const cfg = applyMapTiles();
    if (cfg) showToast(`已切换至：${cfg.label}`);
  });

  function openTrainingOverlay() {
    pushHealthView("overlay", { workoutId: workoutDetailCache.workout_id });
    const dialog=document.createElement("dialog");
    dialog.className="training-overlay";
    dialog.setAttribute("aria-label","横屏训练图表");
    const curves=[...overlaySeries.values()];
    const selected=new Set(curves.slice(0,2));
    dialog.innerHTML=`<div class="overlay-stage"><header><strong>训练曲线</strong><span>各自量程 · 实心最高，空心最低</span><button type="button">关闭</button></header><div class="overlay-legend"></div><svg role="img" aria-label="训练曲线叠加图"></svg><output tabindex="0">拖动查看同一时刻的读数</output></div>`;
    document.body.append(dialog);
    const svg=dialog.querySelector("svg"),legend=dialog.querySelector(".overlay-legend"),out=dialog.querySelector("output");
    let inspect=null;
    const curveEntryTimes = new Map();
    const curveExits = new Map();
    const curveExitDuration = 240;
    const reducedMotion = window.matchMedia("(prefers-reduced-motion: reduce)");
    const draw=()=>{
      const w=svg.clientWidth,h=svg.clientHeight;
      if(!w || !h)return;
      const left=14,right=w-14,top=12,bottom=h-25;
      const duration=curves[0].duration;
      const x=t=>left+(right-left)*t/duration;
      const ticks=[0,.25,.5,.75,1];
      let shapes=ticks.map(f=>`<path d="M${x(duration*f)} ${top}V${bottom}" stroke="currentColor" opacity=".12"/><text x="${x(duration*f)}" y="${h-6}" text-anchor="${f===0?"start":f===1?"end":"middle"}">${fmtDurationSec(duration*f)}</text>`).join("");
      const values=[];
      for(const [index, curve] of curves.entries()){
        const {groups,low,high,color,invertY,format,gap}=curve;
        const exit = curveExits.get(curve);
        if (!selected.has(curve) && !exit) continue;
        const gradientId = "overlay-curve-" + index;
        const y=v=>{const n=high.rawY===low.rawY ? 0.5 : (v-low.rawY)/(high.rawY-low.rawY);return top+(invertY?n:1-n)*(bottom-top);};
        const paths = groups.map(group => group.map((pt, i) =>
          (i ? "L" : "M") + x(pt.s.elapsed_s).toFixed(1) + " " + y(pt.rawY).toFixed(1)
        ).join(" "));
        const area = paths.map((path, i) => {
          const group = groups[i];
          return path + " L" + x(group.at(-1).s.elapsed_s) + " " + bottom
            + " L" + x(group[0].s.elapsed_s) + " " + bottom + " Z";
        }).join(" ");
        const elapsed = performance.now() - (curveEntryTimes.get(curve) ?? -Infinity);
        const entry = exit
          ? ` class="overlay-curve-exit" style="animation-delay:-${performance.now() - exit.start}ms"`
          : elapsed < 360
            ? ` class="overlay-curve-enter" style="animation-delay:-${elapsed}ms"`
            : "";
        if (!entry) curveEntryTimes.delete(curve);
        shapes += `
          <g${entry}><defs><linearGradient id="${gradientId}" x1="0" y1="0" x2="0" y2="1">
            <stop offset="0%" stop-color="${color}" stop-opacity="0.30"/>
            <stop offset="100%" stop-color="${color}" stop-opacity="0.02"/>
          </linearGradient></defs>
          <path d="${area}" fill="url(#${gradientId})"/>
          <path d="${paths.join(" ")}" fill="none" stroke="${color}" stroke-width="2.2"
            stroke-linecap="round" stroke-linejoin="round"/>
        `;
        shapes+=extremeDots(low,high,color,pt=>x(pt.s.elapsed_s),pt=>y(pt.rawY),invertY)+"</g>";
        if(inspect!=null && selected.has(curve)){
          const pt=curve.points.reduce((a,b)=>Math.abs(a.s.elapsed_s-inspect)<=Math.abs(b.s.elapsed_s-inspect)?a:b);
          const close=Math.abs(pt.s.elapsed_s-inspect)<=Math.min(gap/2,60);
          values.push(curve.name+" "+(close?format(pt.rawY):"—"));
        }
      }
      if(inspect!=null)shapes+=`<path d="M${x(inspect)} ${top}V${bottom}" stroke="currentColor" stroke-dasharray="3 3"/>`;
      svg.setAttribute("viewBox",`0 0 ${w} ${h}`);svg.innerHTML=shapes;
      out.textContent=inspect==null?"拖动查看同一时刻的读数":fmtDurationSec(inspect)+"　"+values.join("　");
    };
    for(const curve of curves){
      const label=document.createElement("label");
      label.style.setProperty("--series-color",curve.color);
      const input=document.createElement("input");input.type="checkbox";input.checked=selected.has(curve);
      input.onchange = () => {
        if (input.checked) {
          const exit = curveExits.get(curve);
          if (exit) {
            clearTimeout(exit.timer);
            curveExits.delete(curve);
          }
          selected.add(curve);
          if (!reducedMotion.matches) curveEntryTimes.set(curve, performance.now());
        } else {
          selected.delete(curve);
          curveEntryTimes.delete(curve);
          if (!reducedMotion.matches) {
            const start = performance.now();
            const timer = setTimeout(() => {
              curveExits.delete(curve);
              draw();
            }, curveExitDuration);
            curveExits.set(curve, { start, timer });
          }
        }
        draw();
      };
      label.append(input,document.createTextNode(curve.name));legend.append(label);
    }
    let lastOverlaySample = null;
    const pick=e=>{
      const pos=new DOMPoint(e.clientX,e.clientY).matrixTransform(svg.getScreenCTM().inverse());
      inspect=Math.max(0,Math.min(1,(pos.x-14)/(svg.clientWidth-28)))*curves[0].duration;
      const reference = selected.values().next().value;
      if (reference && e.pointerType !== "mouse" && svg.hasPointerCapture(e.pointerId)) {
        const t = inspect;
        const nearest = reference.points.reduce((a, b) => Math.abs(a.s.elapsed_s - t) <= Math.abs(b.s.elapsed_s - t) ? a : b);
        if (Math.abs(nearest.s.elapsed_s - t) <= Math.min(60, reference.gap / 2)) {
          if (lastOverlaySample && lastOverlaySample !== nearest) triggerHapticTick(8);
          lastOverlaySample = nearest;
        }
      }
      draw();
    };
    svg.onpointerdown = e => {
      lastOverlaySample = null;
      svg.setPointerCapture(e.pointerId);
      pick(e);
    };
    svg.onpointermove=e=>{if(svg.hasPointerCapture(e.pointerId)||e.pointerType==="mouse")pick(e);};
    const stage = dialog.querySelector(".overlay-stage");
    const dismiss = async () => {
      if (!dialog.open || dialog.classList.contains("is-closing")) return;
      dialog.classList.add("is-closing");
      await animateDialogDismiss(dialog, stage, null, { opacity: 0, scale: 0.96 }, 220, true);
    };
    dialog.addEventListener("health-overlay-dismiss", dismiss);
    let closeRequested = false;
    const requestClose = () => {
      if (closeRequested || dialog.classList.contains("is-closing")) return;
      closeRequested = true;
      requestHealthBack(dismiss);
    };
    dialog.querySelector("button").onclick = requestClose;
    dialog.oncancel = event => {
      event.preventDefault();
      requestClose();
    };
    const observer=new ResizeObserver(draw);
    dialog.onclose = () => {
      observer.disconnect();
      for (const exit of curveExits.values()) clearTimeout(exit.timer);
      curveExits.clear();
      dialog.remove();
      syncNativeBackState();
      $("overlay-toggle")?.focus();
    };
    dialog.showModal();observer.observe(svg);draw();syncNativeBackState();
  }

  function extremeDots(low,high,color,x,y,invert) {
    const top=invert?low:high,bottom=invert?high:low;
    const dot=(pt,filled)=>`<circle cx="${x(pt)}" cy="${y(pt)}" r="3.7" fill="${filled?color:"var(--surface-solid,#fff)"}" stroke="${filled?"var(--surface-solid,#fff)":color}" stroke-width="1.8"><title>${filled?"最高点":"最低点"}</title></circle>`;
    return dot(top,true)+(bottom.rawY===top.rawY?"":dot(bottom,false));
  }

  function drawWorkoutLineChartSvg(wrapEl, opts, p) {
    const duration = Math.max(1,(Date.parse(workoutDetailCache.end_iso)-Number(workoutDetailCache.workout_id))/1000 || workoutDetailCache.duration_s);
    const raw = opts.series.filter(s => Number.isFinite(opts.getY(s)) && s.elapsed_s >= 0 && s.elapsed_s <= duration);
    if (!wrapEl || raw.length < 2) return;
    const W = Math.max(300, Math.round(wrapEl.clientWidth || 340));
    const H = opts.height || 166;
    const pLeft = 6;
    const pRight = W - (opts.rightPad || 38);
    const pTop = 16;
    const pBot = H - 25;
    const ys = raw.map((s) => Number(opts.getY(s)));
    const extraVals = [...ys];
    if (opts.refLine != null) extraVals.push(opts.refLine);
    if (opts.band) extraVals.push(opts.band.lo, opts.band.hi);
    const [yLo, yHi, yTicks] = niceBounds(extraVals, opts.fallbackMin ?? 0, opts.fallbackMax ?? 100);
    const mapX = t => pLeft + t / duration * (pRight-pLeft);
    const mapY = (v) => pTop + ((opts.invertY ? Number(v) - yLo : yHi - Number(v)) / Math.max(yHi - yLo, 1e-6)) * (pBot - pTop);

    const gridSvg = yTicks
      .filter((t) => t >= yLo - 1e-6 && t <= yHi + 1e-6)
      .map((t) => {
        const y = mapY(t).toFixed(1);
        const lbl = opts.formatTick ? opts.formatTick(t) : String(Math.round(t));
        return `
          <line x1="${pLeft}" y1="${y}" x2="${pRight}" y2="${y}" stroke="${p.grid}" stroke-width="1"/>
          <text x="${W - 2}" y="${(Number(y) + 3.5).toFixed(1)}" text-anchor="end" font-size="10" font-weight="600" fill="${p.text2}">${lbl}</text>
        `;
      })
      .join("");

    let bandSvg = "";
    if (opts.band) {
      const bTop = mapY(Math.min(yHi, opts.band.hi));
      const bBot = mapY(Math.max(yLo, opts.band.lo));
      if (bBot > bTop) {
        bandSvg += `<rect x="${pLeft}" y="${bTop.toFixed(1)}" width="${(pRight - pLeft).toFixed(1)}" height="${(bBot - bTop).toFixed(1)}" rx="4" fill="${opts.band.color}" fill-opacity="0.14"/>`;
      }
    }
    let refLabelSvg = "";
    if (opts.refLine != null && opts.refLine >= yLo && opts.refLine <= yHi) {
      const ryNum = mapY(opts.refLine);
      const ry = ryNum.toFixed(1);
      bandSvg += `<line x1="${pLeft}" y1="${ry}" x2="${pRight}" y2="${ry}" stroke="${opts.refColor || opts.color}" stroke-width="1.2" stroke-dasharray="4 3" opacity="0.72"/>`;
      if (opts.refLabel) {
        const lblY = (ryNum - pTop < 14 ? ryNum + 11 : ryNum - 4).toFixed(1);
        refLabelSvg = `<text x="${pLeft + 4}" y="${lblY}" font-size="9.5" font-weight="700" fill="${opts.refColor || opts.color}" paint-order="stroke" stroke="${p.surfaceSolid}" stroke-width="3.5" stroke-linejoin="round">${escapeHtml(opts.refLabel)}</text>`;
      }
    }

    const pts = raw.map(s=>({x:mapX(s.elapsed_s),y:mapY(opts.getY(s)),rawY:opts.getY(s),s}));
    const intervals = raw.slice(1).map((s,i)=>s.elapsed_s-raw[i].elapsed_s).filter(n=>n>0).sort((a,b)=>a-b);
    const gap = opts.estimated ? Infinity : Math.min(120,Math.max(15,3*(intervals[Math.floor(intervals.length/2)] || 5)));
    const groups=[];
    for(const pt of pts){
      const last=groups.at(-1);
      if(!last || pt.s.elapsed_s-last.at(-1).s.elapsed_s>gap) groups.push([pt]);
      else last.push(pt);
    }
    const paths=groups.map(g=>g.map((pt,i)=>(i?"L":"M")+pt.x.toFixed(1)+" "+pt.y.toFixed(1)).join(" "));
    const linePath=paths.join(" ");
    const areaPath=paths.map((path,i)=>path+" L"+groups[i].at(-1).x+" "+pBot+" L"+groups[i][0].x+" "+pBot+" Z").join(" ");
    const uid=++svgUid;
    const [firstTick,midTick,lastTick]=[0,duration/2,duration].map(t=>fmtDurationSec(Math.round(t)));
    const cp = opts.cursorPrefix || `wo-c-${uid}`;

    const low=pts.reduce((a,b)=>a.rawY<=b.rawY?a:b),high=pts.reduce((a,b)=>a.rawY>=b.rawY?a:b);
    const labels={"wo-pace":["配速","/km"],"wo-swim-pace":["配速","/百米"],"wo-speed":["速度"," km/h"],"wo-hr":["心率"," bpm"],"wo-cad":["步频"," spm"],"wo-skip-cad":["跳频"," 次/分"],"wo-elevation":["海拔"," m"],"wo-bal":["左侧触地","%"]};
    const [name,unit]=labels[cp] || (opts.color===p.purple?["垂直振幅"," cm"]:["触地时间"," ms"]);
    const format=v=>(cp==="wo-pace"||cp==="wo-swim-pace")?fmtPaceNoUnit(v)+unit:Number(v.toFixed(1))+unit;
    overlaySeries.set(name,{name,format,points:pts,groups,low,high,gap,duration,invertY:opts.invertY,color:opts.color});
    if(opts.overlayOnly)return;
    wrapEl.innerHTML = `
      <svg class="apple-svg-chart" viewBox="0 0 ${W} ${H}">
        <defs>
          <linearGradient id="${cp}-grad-${uid}" x1="0" y1="0" x2="0" y2="1">
            <stop offset="0%" stop-color="${opts.color}" stop-opacity="0.30"/>
            <stop offset="100%" stop-color="${opts.color}" stop-opacity="0.02"/>
          </linearGradient>
        </defs>
        ${gridSvg}
        ${bandSvg}
        <path class="svg-line-draw" d="${areaPath}" fill="url(#${cp}-grad-${uid})"/>
        <path class="svg-line-draw" d="${linePath}" fill="none" stroke="${opts.color}" stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round"/>
        ${extremeDots(low,high,opts.color,pt=>pt.x,pt=>pt.y,opts.invertY)}
        ${refLabelSvg}
        <text x="${pLeft}" y="${H - 6}" text-anchor="start" font-size="10" font-weight="600" fill="${p.text2}">${escapeHtml(firstTick)}</text>
        <text x="${((pLeft + pRight) / 2).toFixed(1)}" y="${H - 6}" text-anchor="middle" font-size="10" font-weight="600" fill="${p.text2}">${escapeHtml(midTick)}</text>
        <text x="${pRight}" y="${H - 6}" text-anchor="end" font-size="10" font-weight="600" fill="${p.text2}">${escapeHtml(lastTick)}</text>
        <line id="${cp}-cursor" x1="0" y1="${pTop}" x2="0" y2="${pBot}" stroke="${p.text2}" stroke-width="1.3" opacity="0"/>
        <circle id="${cp}-dot" cx="0" cy="0" r="4" fill="${opts.color}" stroke="${p.surfaceSolid}" stroke-width="1.5" opacity="0"/>
      </svg>
    `;

    const svgEl = wrapEl.querySelector("svg");
    const cursor = $(`${cp}-cursor`);
    const dot = $(`${cp}-dot`);
    const readoutEl = opts.readoutElId ? $(opts.readoutElId) : null;
    const defaultLabel = readoutEl?.dataset.default || "";

    chartReaders.push(seconds => {
      const show = seconds != null;
      cursor.setAttribute("opacity",show?"1":"0");
      const cx = mapX(seconds || 0);
      cursor.setAttribute("x1",cx); cursor.setAttribute("x2",cx);
      const nearest = show && pts.reduce((a,b)=>Math.abs(a.s.elapsed_s-seconds)<=Math.abs(b.s.elapsed_s-seconds)?a:b);
      const hit = nearest && Math.abs(nearest.s.elapsed_s-seconds)<=Math.min(60,gap/2);
      dot.setAttribute("opacity",hit?"1":"0");
      if(hit){dot.setAttribute("cx",nearest.x);dot.setAttribute("cy",nearest.y);}
      if(readoutEl) readoutEl.textContent = !show ? defaultLabel : hit ? opts.formatScrub(nearest.s,nearest.rawY) : fmtDurationSec(seconds)+" · 暂无邻近采样";
    });
    let lastScrubSample = null;
    bindChartScrubGesture(svgEl, (clientX, pointerType) => {
      const rect = svgEl.getBoundingClientRect();
      const t = Math.max(0, Math.min(duration, ((clientX - rect.left) * W / rect.width - pLeft) / (pRight - pLeft) * duration));
      if (pointerType !== "mouse") {
        const nearest = pts.reduce((a, b) => Math.abs(a.s.elapsed_s - t) <= Math.abs(b.s.elapsed_s - t) ? a : b);
        if (Math.abs(nearest.s.elapsed_s - t) <= Math.min(60, gap / 2)) {
          if (lastScrubSample && lastScrubSample !== nearest) triggerHapticTick(8);
          lastScrubSample = nearest;
        }
      }
      chartReaders.forEach(read => read(t));
    }, () => {
      lastScrubSample = null;
      chartReaders.forEach(read => read(null));
    });

  }

  function drawWorkoutHrLineSvg(wrapEl, series, p) {
    drawWorkoutLineChartSvg(wrapEl, {
      series,
      getX: (s) => s.t_ms,
      getY: (s) => s.hr,
      color: p.red,
      fallbackMin: 60,
      fallbackMax: 180,
      cursorPrefix: "wo-hr",
      readoutElId: "wo-hr-scrub-label",
      formatScrub: (s, val) => `${s.time} · ${Math.round(val)} 次/分`,
    }, p);
  }

  function drawWorkoutElevationSvg(wrap, pts, palette) {
    drawWorkoutLineChartSvg(wrap, {series:pts, getY:p=>p.ele_m, color:palette.teal,
      cursorPrefix:"wo-elevation", readoutElId:"wo-ele-readout", formatTick:v=>Math.round(v)+"m",
      formatScrub:(p,v)=>p.time+" · 海拔 "+Math.round(v)+" 米"},palette);
  }

  function drawWorkoutRecoveryHrSvg(wrapEl, series, endHr, p) {
    const raw = (series || []).filter((s) => Number.isFinite(Number(s.offset_s)) && Number.isFinite(Number(s.hr)) && Number(s.hr) > 0);
    if (!wrapEl || raw.length < 2) return;
    const W = Math.max(300, Math.round(wrapEl.clientWidth || 340));
    const H = 158;
    const pLeft = 6;
    const pRight = W - 38;
    const pTop = 16;
    const pBot = H - 25;
    const maxOff = Math.max(60, ...raw.map((s) => Number(s.offset_s)));
    const ys = raw.map((s) => Number(s.hr));
    const extraVals = endHr != null ? [...ys, endHr] : ys;
    const [yLo, yHi, yTicks] = niceBounds(extraVals, 60, 180);
    const mapX = (t) => pLeft + (Math.max(0, Math.min(maxOff, Number(t))) / Math.max(maxOff, 1)) * (pRight - pLeft);
    const mapY = (v) => pTop + ((yHi - Number(v)) / Math.max(yHi - yLo, 1e-6)) * (pBot - pTop);

    const gridSvg = yTicks
      .filter((t) => t >= yLo - 1e-6 && t <= yHi + 1e-6)
      .map((t) => {
        const y = mapY(t).toFixed(1);
        return `
          <line x1="${pLeft}" y1="${y}" x2="${pRight}" y2="${y}" stroke="${p.grid}" stroke-width="1"/>
          <text x="${W - 2}" y="${(Number(y) + 3.5).toFixed(1)}" text-anchor="end" font-size="10" font-weight="600" fill="${p.text2}">${Math.round(t)}</text>
        `;
      })
      .join("");

    let refLineSvg = "";
    let refLabelSvg = "";
    if (endHr != null && endHr >= yLo && endHr <= yHi) {
      const ryNum = mapY(endHr);
      const ry = ryNum.toFixed(1);
      refLineSvg = `<line x1="${pLeft}" y1="${ry}" x2="${pRight}" y2="${ry}" stroke="${p.text2}" stroke-width="1.2" stroke-dasharray="4 3" opacity="0.65"/>`;
      const lblY = (ryNum - pTop < 14 ? ryNum + 11 : ryNum - 4).toFixed(1);
      refLabelSvg = `<text x="${pRight - 4}" y="${lblY}" text-anchor="end" font-size="9.5" font-weight="700" fill="${p.text2}" paint-order="stroke" stroke="${p.surfaceSolid}" stroke-width="3.5" stroke-linejoin="round">结束 ${Math.round(endHr)} bpm</text>`;
    }

    const pts = raw.map((s) => ({ x: mapX(s.offset_s), y: mapY(s.hr), rawY: Number(s.hr), s }));
    const linePath = pts.map((pt, i) => `${i ? "L" : "M"}${pt.x.toFixed(1)} ${pt.y.toFixed(1)}`).join(" ");
    const areaPath = `${linePath} L${pts[pts.length - 1].x.toFixed(1)} ${pBot} L${pts[0].x.toFixed(1)} ${pBot} Z`;
    const uid = ++svgUid;
    const cp = `wo-rec-${uid}`;
    const low = pts.reduce((a, b) => (a.rawY <= b.rawY ? a : b));
    const high = pts.reduce((a, b) => (a.rawY >= b.rawY ? a : b));
    const fmtOffTick = (sec) => (sec <= 0 ? "结束时" : sec >= 60 && sec % 60 === 0 ? `${sec / 60} 分钟` : fmtDurationSec(Math.round(sec)));

    wrapEl.innerHTML = `
      <svg class="apple-svg-chart" viewBox="0 0 ${W} ${H}">
        <defs>
          <linearGradient id="${cp}-grad" x1="0" y1="0" x2="0" y2="1">
            <stop offset="0%" stop-color="${p.red}" stop-opacity="0.28"/>
            <stop offset="100%" stop-color="${p.red}" stop-opacity="0.02"/>
          </linearGradient>
        </defs>
        ${gridSvg}
        ${refLineSvg}
        <path class="svg-line-draw" d="${areaPath}" fill="url(#${cp}-grad)"/>
        <path class="svg-line-draw" d="${linePath}" fill="none" stroke="${p.red}" stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round"/>
        ${extremeDots(low, high, p.red, (pt) => pt.x, (pt) => pt.y, false)}
        ${refLabelSvg}
        <text x="${pLeft}" y="${H - 6}" text-anchor="start" font-size="10" font-weight="600" fill="${p.text2}">${escapeHtml(fmtOffTick(0))}</text>
        <text x="${((pLeft + pRight) / 2).toFixed(1)}" y="${H - 6}" text-anchor="middle" font-size="10" font-weight="600" fill="${p.text2}">${escapeHtml(fmtOffTick(Math.round(maxOff / 2)))}</text>
        <text x="${pRight}" y="${H - 6}" text-anchor="end" font-size="10" font-weight="600" fill="${p.text2}">${escapeHtml(fmtOffTick(Math.round(maxOff)))}</text>
        <line id="${cp}-cursor" x1="0" y1="${pTop}" x2="0" y2="${pBot}" stroke="${p.text2}" stroke-width="1.3" opacity="0"/>
        <circle id="${cp}-dot" cx="0" cy="0" r="4" fill="${p.red}" stroke="${p.surfaceSolid}" stroke-width="1.5" opacity="0"/>
      </svg>
    `;

    const svgEl = wrapEl.querySelector("svg");
    const cursor = $(`${cp}-cursor`);
    const dot = $(`${cp}-dot`);
    const readoutEl = $("wo-rec-scrub-label");
    const defaultLabel = readoutEl?.dataset.default || "";
    let lastSample = null;
    bindChartScrubGesture(svgEl, (clientX, pointerType) => {
      const rect = svgEl.getBoundingClientRect();
      const t = Math.max(0, Math.min(maxOff, (((clientX - rect.left) * W) / rect.width - pLeft) / (pRight - pLeft) * maxOff));
      const nearest = pts.reduce((a, b) => (Math.abs(a.s.offset_s - t) <= Math.abs(b.s.offset_s - t) ? a : b));
      if (pointerType !== "mouse" && lastSample && lastSample !== nearest) triggerHapticTick(8);
      lastSample = nearest;
      cursor.setAttribute("opacity", "1");
      cursor.setAttribute("x1", nearest.x);
      cursor.setAttribute("x2", nearest.x);
      dot.setAttribute("opacity", "1");
      dot.setAttribute("cx", nearest.x);
      dot.setAttribute("cy", nearest.y);
      if (readoutEl) {
        const offSec = Math.round(nearest.s.offset_s);
        const offTxt = offSec <= 0 ? "结束时" : `+${fmtDurationSec(offSec)}`;
        const diff = endHr != null && offSec > 0
          ? (endHr >= nearest.rawY ? ` (-${Math.round(endHr - nearest.rawY)})` : ` (+${Math.round(nearest.rawY - endHr)})`)
          : "";
        readoutEl.textContent = `${offTxt} · ${Math.round(nearest.rawY)} bpm${diff}`;
      }
    }, () => {
      lastSample = null;
      cursor.setAttribute("opacity", "0");
      dot.setAttribute("opacity", "0");
      if (readoutEl) readoutEl.textContent = defaultLabel;
    });
  }

  function renderWorkoutDetailCards(d, noAnim = false) {
    chartReaders = [];
    overlaySeries.clear();
    routeCursor?.remove(); routeCursor=null;
    $("workout-detail-card")?.classList.toggle("no-anim-replay", Boolean(noAnim));
    const p = getThemePalette();
    const isCycling = isCyclingWorkout(d);
    const isSwimming = isSwimmingWorkout(d);
    const isJumpRope = isJumpRopeWorkout(d);
    const hidePosture = isCycling || isSwimming || isJumpRope;
    const jr = d.jump_rope || {};
    const jrSkipNum = isJumpRope ? (jr.skip_num ?? (d.steps > 0 ? d.steps : null)) : null;
    const jrAvgSpeed = isJumpRope
      ? (jr.avg_speed ?? (d.cadence_avg_spm > 0 ? d.cadence_avg_spm : (jrSkipNum > 0 && d.duration_s > 0 ? Math.round((jrSkipNum * 60) / d.duration_s) : null)))
      : null;
    const jrMaxSpeed = isJumpRope
      ? (jr.max_speed ?? (d.cadence_best_spm > 0 && (!jrAvgSpeed || d.cadence_best_spm >= jrAvgSpeed) ? d.cadence_best_spm : null))
      : null;
    const jrMaxContinuous = isJumpRope && jr.max_skipping_times > 0 ? jr.max_skipping_times : null;
    const jrStumble = isJumpRope && jr.stumbling_rope != null ? jr.stumbling_rope : null;

    // 1. Apple Fitness Header + Color-Coded 2-Column Details Card
    const stats = [
      { lbl: "锻炼时长", val: fmtDurationSec(d.duration_s), unit: "", color: "var(--fit-yellow)" },
    ];
    if (isJumpRope) {
      if (jrSkipNum && jrSkipNum > 0) {
        stats.push({ lbl: "跳绳次数", val: fmtNum(jrSkipNum, 0), unit: "次", color: METRIC_META.distance.colorVar });
      }
      if (jrAvgSpeed && jrAvgSpeed > 0) {
        stats.push({ lbl: "平均跳频", val: fmtNum(jrAvgSpeed, 0), unit: "次/分", color: "var(--fit-cyan)" });
      }
      if (d.calories_kcal && d.calories_kcal > 0) {
        stats.push({ lbl: "动态千卡", val: fmtNum(d.calories_kcal, 0), unit: "千卡", color: METRIC_META.active_energy.colorVar });
      }
      if (d.hr_avg && d.hr_avg > 0) {
        stats.push({ lbl: "平均心率", val: fmtNum(d.hr_avg, 0), unit: "次/分", color: METRIC_META.heart_rate.colorVar });
      }
      if (jrMaxSpeed && jrMaxSpeed > 0) {
        stats.push({ lbl: "最高跳频", val: fmtNum(jrMaxSpeed, 0), unit: "次/分", color: "var(--fit-green)" });
      }
      if (jrMaxContinuous) {
        stats.push({ lbl: "最多连跳", val: fmtNum(jrMaxContinuous, 0), unit: "次", color: "var(--apple-teal)" });
      }
      if (jrStumble != null) {
        stats.push({ lbl: "绊绳次数", val: fmtNum(jrStumble, 0), unit: "次", color: "var(--apple-orange)" });
      }
    } else {
      if (d.distance_m && d.distance_m > 0) {
        stats.push({ lbl: "总距离", val: (d.distance_m / 1000).toFixed(2), unit: "公里", color: METRIC_META.distance.colorVar });
      }
      if (isCycling) {
        const avgKmh = paceToSpeedKmh(d.pace_avg_s_per_km)
          ?? (d.distance_m > 0 && d.duration_s > 0 ? (d.distance_m / d.duration_s) * 3.6 : null);
        if (avgKmh && avgKmh > 0) {
          stats.push({ lbl: "平均速度", val: avgKmh.toFixed(1), unit: "km/h", color: "var(--fit-cyan)" });
        }
      } else if (d.pace_avg_s_per_km && d.pace_avg_s_per_km > 0) {
        stats.push({
          lbl: "平均配速",
          val: isSwimming ? fmtSwimPaceNoUnit(d.pace_avg_s_per_km) : fmtPaceNoUnit(d.pace_avg_s_per_km),
          unit: isSwimming ? "/百米" : "/公里",
          color: "var(--fit-cyan)",
        });
      }
      if (d.calories_kcal && d.calories_kcal > 0) {
        stats.push({ lbl: "动态千卡", val: fmtNum(d.calories_kcal, 0), unit: "千卡", color: METRIC_META.active_energy.colorVar });
      }
      if (d.hr_avg && d.hr_avg > 0) {
        stats.push({ lbl: "平均心率", val: fmtNum(d.hr_avg, 0), unit: "次/分", color: METRIC_META.heart_rate.colorVar });
      }
      if (d.elevation_gain_m && d.elevation_gain_m > 0) {
        stats.push({ lbl: "累计爬升", val: fmtNum(d.elevation_gain_m, 1), unit: "米", color: "var(--apple-teal)" });
      }
      if (d.cadence_avg_spm && d.cadence_avg_spm > 0) {
        stats.push({ lbl: "平均步频", val: fmtNum(d.cadence_avg_spm, 0), unit: "步/分", color: "var(--fit-green)" });
      }
      if (d.pace_best_s_per_km && d.pace_best_s_per_km > 0) {
        if (isCycling) {
          stats.push({ lbl: "最佳速度", val: fmtSpeedKmhVal(d.pace_best_s_per_km), unit: "km/h", color: "var(--fit-cyan)" });
        } else {
          stats.push({
            lbl: "最佳配速",
            val: isSwimming ? fmtSwimPaceNoUnit(d.pace_best_s_per_km) : fmtPaceNoUnit(d.pace_best_s_per_km),
            unit: isSwimming ? "/百米" : "/公里",
            color: "var(--fit-cyan)",
          });
        }
      }
    }

    const tm = d.training_metrics || {};
    const tBadges = [];
    const addBadge = (label, value) => {
      tBadges.push(`<span class="wo-tbadge"><span>${label}</span><span class="wo-tbadge-val">${escapeHtml(value)}</span></span>`);
    };
    if (tm.training_load) addBadge("训练负荷", fmtNum(tm.training_load, 0));
    if (tm.aerobic_te) addBadge("有氧效果", fmtNum(tm.aerobic_te, 1));
    if (tm.anaerobic_te) addBadge("无氧效果", fmtNum(tm.anaerobic_te, 1));
    if (tm.recovery_time_min) {
      const recHrs = Math.round(Number(tm.recovery_time_min) / 60);
      if (recHrs > 0) addBadge("恢复", `${recHrs} 小时`);
    }
    if (tm.vo2max) addBadge("最大摄氧量", fmtNum(tm.vo2max, 1));

    const priority = isJumpRope
      ? ["锻炼时长", "跳绳次数", "平均跳频", "平均心率"]
      : ["锻炼时长", "总距离", isCycling ? "平均速度" : "平均配速", "平均心率"];
    stats.sort((a,b)=>(priority.includes(a.lbl)?priority.indexOf(a.lbl):10)-(priority.includes(b.lbl)?priority.indexOf(b.lbl):10));
    const lastRowThreshold = stats.length - (stats.length % 2 === 0 ? 2 : 1);
    $("wo-apple-header-card").innerHTML = `
      <div class="fit-top-row">
        <div class="fit-title-left">
          <div class="fit-circle-badge">${workoutIconSvg(d)}</div>
          <div>
            <h2 class="fit-sport-name">${escapeHtml(d.sport_name)}</h2>
            <p class="fit-sub-time">${escapeHtml(d.date)} · ${escapeHtml((d.start_iso || "").slice(11, 16))} – ${escapeHtml((d.end_iso || "").slice(11, 16))}</p>
          </div>
        </div>
      </div>
      <div class="fit-details-grid">
        ${stats
          .map(
            (st, idx) => `
          <div class="fit-stat-cell ${idx >= lastRowThreshold ? "no-border" : ""}">
            <div class="fit-stat-lbl" style="color:${st.color}">${escapeHtml(st.lbl)}</div>
            <div class="fit-stat-val">${escapeHtml(st.val)}${st.unit ? `<span class="fit-stat-unit">${escapeHtml(st.unit)}</span>` : ""}</div>
          </div>
        `
          )
          .join("")}
      </div>
      ${tBadges.length ? `<div class="wo-training-strip">${tBadges.join("")}</div>` : ""}
    `;

    const mobileNavTitle = $("wo-mobile-nav-title");
    if (mobileNavTitle) mobileNavTitle.textContent = d.sport_name || "训练详情";

    // 2. Pace-Gradient GPS Route Map (Smoothed Pace + Catmull-Rom + Casing)
    const pts = d.gps_track || [];
    const gpxHref = `/api/v1/dashboard/workout.gpx?id=${d.workout_id}`;
    if (d.has_gps && pts.length > 1 && window.L) {
      $("wo-map-card").classList.remove("hidden");
      $("wo-gpx-btn").href = gpxHref;
      $("wo-gpx-btn-mobile").classList.remove("hidden");
      $("wo-gpx-btn-mobile").href = gpxHref;

      if (!leafletMap) {
        if (window.L.DomUtil && !window.L.DomUtil.__patched2d) {
          window.L.DomUtil.__patched2d = true;
          window.L.DomUtil.setTransform = function (el, offset, scale) {
            const pos = offset || new window.L.Point(0, 0);
            el.style.transform = `translate(${pos.x}px, ${pos.y}px)${scale ? ` scale(${scale})` : ""}`;
          };
        }
        leafletMap = window.L.map("workout-map", {
          zoomControl: true,
          scrollWheelZoom: false,
          zoomSnap: 0.25,
          zoomDelta: 0.5,
        });
        // Preserve sub-pixel floating-point vertices instead of Leaflet's default ._round() pixel snapping
        leafletMap.latLngToLayerPoint = function (latlng) {
          const projected = this.project(window.L.latLng(latlng));
          const pt = projected._subtract(this.getPixelOrigin());
          pt.x = Math.round(pt.x * 100) / 100;
          pt.y = Math.round(pt.y * 100) / 100;
          return pt;
        };
        applyMapTiles();
        leafletLayerGroup = window.L.layerGroup().addTo(leafletMap);
      } else {
        leafletLayerGroup.clearLayers();
      }

      const smoothedPaces = smoothTrackPaces(pts, d.pace_avg_s_per_km || 330);
      const sorted = [...smoothedPaces].sort((a, b) => a - b);
      let fastPace = sorted[Math.floor(sorted.length * 0.05)] ?? 240;
      let slowPace = sorted[Math.floor(sorted.length * 0.95)] ?? 420;
      if (slowPace - fastPace < 52) {
        const mid = (fastPace + slowPace) / 2;
        fastPace = mid - 26;
        slowPace = mid + 26;
      }

      const geoPts = smoothGpsCoords(pts);
      const dense = catmullRomSubdivide(geoPts, smoothedPaces, 3);

      // Subtle anti-aliased surface halo casing underneath the continuous gradient ribbon
      window.L.polyline(
        dense.map((pt) => [pt.lat, pt.lon]),
        {
          color: p.dark ? "#1C1C1E" : "#FFFFFF",
          weight: 6.4,
          opacity: 1,
          noClip: true,
          smoothFactor: 0,
          lineCap: "round",
          lineJoin: "round",
        }
      ).addTo(leafletLayerGroup);

      for (let i = 0; i < dense.length - 1; i += 1) {
        const segPts = dense.slice(i, Math.min(dense.length, i + 3));
        const pMid = segPts.length > 2 ? segPts[1].pace : (dense[i].pace + dense[i + 1].pace) / 2;
        window.L.polyline(
          segPts.map((pt) => [pt.lat, pt.lon]),
          {
            color: paceToSmoothColor(pMid, fastPace, slowPace),
            weight: 4.6,
            opacity: 1,
            noClip: true,
            smoothFactor: 0,
            lineCap: "round",
            lineJoin: "round",
          }
        ).addTo(leafletLayerGroup);
      }

      chartReaders.push(t=>{
        const hit=t==null?null:pts.reduce((a,b)=>Math.abs(a.elapsed_s-t)<=Math.abs(b.elapsed_s-t)?a:b);
        if(!hit || Math.abs(hit.elapsed_s-t)>15){routeCursor?.remove();routeCursor=null;return;}
        const pos=[hit.lat,hit.lon];
        if(routeCursor) routeCursor.setLatLng(pos);
        else routeCursor=window.L.circleMarker(pos,{radius:6,color:"white",weight:2,fillColor:"#087aff",fillOpacity:1}).addTo(leafletLayerGroup);
      });
      const fullBounds = window.L.latLngBounds(pts.map((pt) => [pt.lat, pt.lon]));
      lastWorkoutBounds = fullBounds;
      window.L.circleMarker([pts[0].lat, pts[0].lon], {
        radius: 6, color: "#FFFFFF", weight: 2, fillColor: "#30D158", fillOpacity: 1,
      }).bindTooltip("起点").addTo(leafletLayerGroup);
      window.L.circleMarker([pts[pts.length - 1].lat, pts[pts.length - 1].lon], {
        radius: 6, color: "#FFFFFF", weight: 2, fillColor: "#FF453A", fillOpacity: 1,
      }).bindTooltip("终点").addTo(leafletLayerGroup);

      const fitRoute = () => {
        if (!leafletMap) return;
        leafletMap.invalidateSize();
        leafletMap.fitBounds(fullBounds, { padding: [18, 18] });
      };
      setTimeout(fitRoute, 70);
      setTimeout(fitRoute, 230);
    } else {
      lastWorkoutBounds = null;
      $("wo-map-card").classList.add("hidden");
      $("wo-gpx-btn-mobile").classList.add("hidden");
    }

    // 3. Heart Rate Curve SVG + 5 HRR Zones Ring (matching Sleep Ring aesthetic)
    const hrSeries = d.hr_series || [];
    const hrZones = d.hr_zones || [];
    const hrCard = $("wo-hr-card");
    if (hrSeries.length > 1 || hrZones.length > 0) {
      hrCard.classList.remove("hidden");
      const defaultHrLbl = `均 ${fmtNum(d.hr_avg, 0)} · 最高 ${fmtNum(d.hr_max, 0)} bpm`;
      const totZoneSec = hrZones.reduce((sum, z) => sum + Math.max(0, Number(z.duration_s || 0)), 0);
      const activeZoneCount = hrZones.filter((z) => Number(z.duration_s || 0) > 0).length;
      let zOffset = 0;
      const zoneRingSegments = totZoneSec > 0
        ? hrZones.map((z) => {
            const dur = Math.max(0, Number(z.duration_s || 0));
            const pct = (dur / totZoneSec) * 100;
            if (pct <= 0) return "";
            const gap = activeZoneCount <= 1 ? 0 : Math.min(3.3, pct * 0.8);
            const seg = `<circle cx="64" cy="64" r="50" pathLength="100" stroke="${z.color}"
              stroke-dasharray="${(pct - gap).toFixed(3)} 100" stroke-dashoffset="${(-zOffset - gap / 2).toFixed(3)}"/>`;
            zOffset += pct;
            return seg;
          }).join("")
        : "";
      const ringCenterCaption = d.hr_avg > 0 ? "平均心率" : "区间时长";
      const ringCenterVal = d.hr_avg > 0 ? `${fmtNum(d.hr_avg, 0)} bpm` : fmtDurationSec(totZoneSec);
      const zoneLegendHtml = hrZones.map((z) => {
        const dur = Math.max(0, Number(z.duration_s || 0));
        const pct = totZoneSec > 0 ? Math.round((dur / totZoneSec) * 100) : 0;
        return `<div class="${dur <= 0 ? "is-zero" : ""}" title="${escapeHtml(`${z.name} ${z.range_bpm} bpm`)}">
          <dt><span class="sleep-ring-dot" style="background:${z.color}"></span>${escapeHtml(z.name)}</dt>
          <dd><span class="sleep-ring-dur">${fmtDurationSec(dur)}</span><span class="sleep-ring-pct">${pct}%</span></dd>
        </div>`;
      }).join("");

      hrCard.innerHTML = `
        <div class="card-header" style="margin-bottom:8px;">
          <div>
            <h3 class="card-title"><span class="dot-badge" style="background:var(--fit-red)"></span>心率与区间</h3>
            <p id="wo-hr-scrub-label" class="card-note" data-default="${escapeHtml(defaultHrLbl)}">${escapeHtml(defaultHrLbl)}</p>
          </div>
          <span class="status-pill workout-readout-pill"><span>最低</span>${fmtNum(d.hr_min, 0)} bpm</span>
        </div>
        ${hrSeries.length > 1 ? '<div id="wo-hr-svg-wrap" class="svg-chart-wrap"></div>' : '<div class="card-note">暂无高密度心率采样序列</div>'}
        ${
          hrZones.length
            ? `
          <div class="hr-zones-ring-wrap">
            <div class="sleep-ring-section">
              <svg class="bc-donut sleep-ring-svg" viewBox="0 0 128 128" role="img" aria-label="心率区间时长占比环形图">
                <g transform="rotate(-90 64 64)" fill="none" stroke-width="9" stroke-linecap="round">
                  <circle cx="64" cy="64" r="50" stroke="var(--border)"/>
                  ${zoneRingSegments}
                </g>
                <text x="64" y="57" class="bc-donut-caption">${escapeHtml(ringCenterCaption)}</text>
                <text x="64" y="76" class="bc-donut-total sleep-ring-total-sm">${escapeHtml(ringCenterVal)}</text>
              </svg>
              <dl class="bc-comp-legend sleep-ring-legend hr-zone-ring-legend">${zoneLegendHtml}</dl>
            </div>
          </div>
        `
            : ""
        }
      `;
      if (hrSeries.length > 1) {
        drawWorkoutHrLineSvg($("wo-hr-svg-wrap"), hrSeries, p);
      }
    } else {
      hrCard.classList.add("hidden");
    }

    renderWorkoutPace(d, p);
    // 4. Apple Fitness Visual Splits Card
    const splits = d.splits || [];
    const splitsCard = $("wo-splits-card");
    if (splits.length > 0) {
      splitsCard.classList.remove("hidden");
      const parsedSplits = splits.map((s) => ({
        sn: s.sn, duration: Number(s.st),
        dist_m: s.sd ? Number(s.sd) / 100.0 : 0,
        pace: s.sp ? Number(s.sp) : 0,
        hr: s.shr || "-",
        cad: s.sc || "-",
      }));
      let swimStdDist = 100;
      if (isSwimming) {
        const distCounts = new Map();
        parsedSplits.forEach((s) => {
          if (s.dist_m >= 20) {
            const k = Math.round(s.dist_m);
            distCounts.set(k, (distCounts.get(k) || 0) + 1);
          }
        });
        let bestC = 0;
        distCounts.forEach((c, k) => {
          if (c > bestC) { bestC = c; swimStdDist = k; }
        });
      }
      const isFullSplit = (s) => isSwimming ? (swimStdDist > 0 && Math.abs(s.dist_m - swimStdDist) <= 2) : (Math.abs(s.dist_m - 1000) <= 5);
      const paceCandidates = parsedSplits.filter((s) => s.pace > 0 && isFullSplit(s));
      const minPace = paceCandidates.length ? Math.min(...paceCandidates.map((s) => s.pace)) : 0;
      const maxPace = paceCandidates.length ? Math.max(...paceCandidates.map((s) => s.pace)) : 0;
      const allValidPaces = parsedSplits.filter((s) => s.pace > 0).map((s) => s.pace);
      const fastestRef = minPace || (allValidPaces.length ? Math.min(...allValidPaces) : 0);
      const fastestLbl = isSwimming ? `最快分段 ${fmtSwimPace(minPace)}` : `最快完整公里 ${isCycling ? fmtSpeedKmh(minPace) : fmtPace(minPace)}`;

      splitsCard.innerHTML = `
        <div class="card-header" style="margin-bottom:6px;">
          <div>
            <h3 class="card-title"><span class="dot-badge" style="background:var(--fit-cyan)"></span>${isCycling ? "分段速度" : "分段配速"}</h3>
            <p class="card-note">共 ${parsedSplits.length} 段 · 设备分段${minPace ? " · " + fastestLbl : ""}</p>
          </div>
        </div>
        <div class="splits-list">
          ${parsedSplits
            .map((s) => {
              const isFastest = minPace > 0 && s.pace === minPace && parsedSplits.length > 1 && isFullSplit(s);
              const barPct = s.pace > 0
                ? (maxPace > minPace && isFullSplit(s)
                    ? Math.round(52 + ((maxPace - s.pace) / (maxPace - minPace)) * 46)
                    : Math.max(18, Math.min(96, Math.round((fastestRef / s.pace) * 96))))
                : 20;
              const segLabel = isSwimming
                ? (Math.abs(s.dist_m - 100) <= 2 ? `第${escapeHtml(s.sn)}百米` : `#${escapeHtml(s.sn)} · ${fmtNum(s.dist_m, 0)}米`)
                : (Math.abs(s.dist_m - 1000) <= 5 ? `第${escapeHtml(s.sn)}公里` : `${fmtNum(s.dist_m, 0)}米`);
              return `
                <div class="split-row">
                  <div class="split-idx">${segLabel}${s.duration>0?`<small class="seg-time">${fmtDurationSec(s.duration)}</small>`:""}</div>
                  <div class="split-bar-wrap">
                    <div class="split-bar-top">
                      <span class="split-pace-num">${s.pace > 0 ? (isCycling ? fmtSpeedKmh(s.pace) : (isSwimming ? fmtSwimPace(s.pace) : fmtPace(s.pace))) : "-"}</span>
                      ${isFastest ? '<span class="split-fast-pill">最快</span>' : ""}
                    </div>
                    <div class="split-bar-track">
                      <div class="split-bar-fill" style="width:${barPct}%;${isFastest ? "background:var(--fit-green)" : ""}"></div>
                    </div>
                  </div>
                  <div class="split-right">
                    <div class="split-hr">${escapeHtml(s.hr)} bpm</div>
                    <div>${escapeHtml(s.cad)} spm</div>
                  </div>
                </div>
              `;
            })
            .join("")}
        </div>
      `;
    } else {
      splitsCard.classList.add("hidden");
    }

    // 4a. Pro Aerobic Efficiency & Fatigue Drift Card
    const bioCard = $("wo-biomech-card");
    if (bioCard) {
      const bm = d.biomechanics;
      if (bm && bm.ef != null) {
        bioCard.classList.remove("hidden");
        const decVal = bm.decoupling_pct != null ? `${bm.decoupling_pct > 0 ? "+" : ""}${bm.decoupling_pct}%` : "-";
        const pacePair = bm.first_half_pace && bm.second_half_pace
          ? (isSwimming
              ? `${bm.first_half_pace.replace(/\s*\/百米$/i, "")} → ${bm.second_half_pace}`
              : `${bm.first_half_pace.replace(/\s*\/km$/i, "")} → ${bm.second_half_pace.replace(/\s*\/km$/i, "")}`)
          : (isCycling ? "全程匀速" : "全程均速");
        const shortStrategy = String(bm.pace_strategy || "-").split(" · ")[0];
        const drifts = bm.drift_rows || [];
        const driftDetailHtml = `
          ${
            drifts.length
              ? `<div class="drift-list" style="border-top:none;">
                  ${drifts
                    .map(
                      (dr) => `
                    <div class="drift-row">
                      <span class="drift-lbl">${escapeHtml(dr.label)}</span>
                      <span class="drift-right">
                        <span>${escapeHtml(dr.early)} → ${escapeHtml(dr.late)}</span>
                        <span class="drift-delta-txt ${escapeHtml(dr.sentiment || "neutral")}">${escapeHtml(dr.delta_text)}</span>
                      </span>
                    </div>
                  `
                    )
                    .join("")}
                </div>`
              : ""
          }
          ${bm.verdict ? `<p class="pro-note-text">${escapeHtml(bm.verdict)}</p>` : ""}
        `;

        bioCard.innerHTML = `
          <div class="card-header" style="margin-bottom:6px;">
            <h3 class="card-title"><span class="dot-badge" style="background:var(--apple-indigo)"></span>${hidePosture ? "有氧效率" : "有氧效率与跑姿"}</h3>
          </div>
          <div class="apple-stat-strip">
            <div>
              <div class="apple-stat-lbl">效率系数 EF</div>
              <div class="apple-stat-val">${escapeHtml(bm.ef)}</div>
            </div>
            <div>
              <div class="apple-stat-lbl">有氧解耦</div>
              <div class="apple-stat-val">${escapeHtml(decVal)}</div>
            </div>
            <div>
              <div class="apple-stat-lbl">${isCycling ? "速度策略" : "配速策略"}</div>
              <div class="apple-stat-val apple-stat-val-sm">${escapeHtml(shortStrategy)}</div>
              <div class="apple-stat-sub">${escapeHtml(pacePair)}</div>
            </div>
          </div>
          ${renderInlineDisclosureHtml(hidePosture ? "效率衰减与分析明细" : "跑姿衰减与分析明细", drifts.length ? `${drifts.length} 项对比` : "", driftDetailHtml)}
        `;
        bindAppleDisclosures(bioCard);
      } else {
        bioCard.classList.add("hidden");
      }
    }

    const recovery = $("wo-recovery");
    const measured = d.recovery || [];
    const recSeries = d.recovery_series || [];
    const showRecovery = measured.some((pt) => pt.target > 0) || recSeries.length > 1;
    recovery.classList.toggle("hidden", !showRecovery);
    if (showRecovery) {
      const endPt = measured.find((pt) => pt.target === 0);
      const endHr = endPt ? Number(endPt.hr) : (recSeries.length ? Number(recSeries[0].hr) : null);
      const pt1m = measured.find((pt) => pt.target === 60);
      const pt2m = measured.find((pt) => pt.target === 120);
      const pillRef = pt1m || pt2m;
      let pillHtml = "";
      if (pillRef && endHr != null) {
        const diff = Math.round(pillRef.hr - endHr);
        const sign = diff > 0 ? "+" : "";
        const lbl = pillRef.target === 60 ? "1分恢复" : "2分恢复";
        pillHtml = `<span class="status-pill workout-readout-pill"><span>${lbl}</span>${sign}${diff} bpm</span>`;
      } else if (recSeries.length) {
        const minRec = Math.min(...recSeries.map((s) => Number(s.hr)));
        pillHtml = `<span class="status-pill workout-readout-pill"><span>最低</span>${Math.round(minRec)} bpm</span>`;
      }
      const minRecHr = recSeries.length ? Math.min(...recSeries.map((s) => Number(s.hr))) : null;
      const defaultRecLbl = endHr != null && minRecHr != null
        ? `结束 ${Math.round(endHr)} · 最低 ${Math.round(minRecHr)} bpm`
        : "运动后心率回落曲线";
      const stripCols = measured.map((pt) => {
        const lbl = pt.target === 0 ? "结束时" : `${pt.target / 60} 分钟`;
        const diff = endHr != null ? Math.round(pt.hr - endHr) : 0;
        const sub = pt.target === 0
          ? "基准心率"
          : diff < 0
            ? `降 ${Math.abs(diff)} bpm`
            : diff > 0
              ? `升 ${diff} bpm`
              : "持平";
        return `
          <div>
            <div class="apple-stat-lbl">${escapeHtml(lbl)}</div>
            <div class="apple-stat-val">${pt.hr}<span class="fit-stat-unit">bpm</span></div>
            <div class="apple-stat-sub">${escapeHtml(sub)}</div>
          </div>
        `;
      }).join("");
      recovery.innerHTML = `
        <div class="card-header" style="margin-bottom:8px;">
          <div>
            <h3 class="card-title"><span class="dot-badge" style="background:var(--fit-red)"></span>运动后心率恢复</h3>
            <p id="wo-rec-scrub-label" class="card-note" data-default="${escapeHtml(defaultRecLbl)}">${escapeHtml(defaultRecLbl)}</p>
          </div>
          ${pillHtml}
        </div>
        ${recSeries.length > 1 ? '<div id="wo-rec-svg-wrap" class="svg-chart-wrap" style="margin-bottom:10px;"></div>' : ""}
        ${measured.length ? `<div class="apple-stat-strip wo-recovery-strip ${measured.length === 2 ? "cols-2" : ""}">${stripCols}</div>` : ""}
      `;
      if (recSeries.length > 1) {
        drawWorkoutRecoveryHrSvg($("wo-rec-svg-wrap"), recSeries, endHr, p);
      }
    }
    if(splits.length>5){
      const extra=[...splitsCard.querySelectorAll(".split-row")].slice(5);
      const drawer = document.createElement("div");
      drawer.className = "accordion-drawer split-drawer";
      const content = document.createElement("div");
      content.className = "accordion-inner";
      extra[0].before(drawer);
      content.append(...extra);
      drawer.append(content);
      const toggle = document.createElement("button");
      toggle.type = "button";
      toggle.className = "text-link-btn";
      const set = open => {
        drawer.classList.toggle("open", open);
        drawer.inert = !open;
        toggle.textContent = open ? "收起分段" : "显示全部 " + splits.length + " 段";
        toggle.setAttribute("aria-expanded", String(open));
      };
      set(false);
      toggle.onclick = () => set(!drawer.classList.contains("open"));
      splitsCard.append(toggle);
    }
    // 4b. Running Cadence / Jump Rope Frequency Curve Card (步频/跳频走势图)
    const cadSeries = d.cadence_series || [];
    const cadCard = $("wo-cadence-card");
    if (cadCard) {
      if (cadSeries.length > 1) {
        cadCard.classList.remove("hidden");
        const cadVals = cadSeries.map((s) => Number(s.spm));
        const seriesMaxCad = Math.max(...cadVals);
        const avgCad = (isJumpRope ? jrAvgSpeed : d.cadence_avg_spm) || Math.round(cadVals.reduce((a, b) => a + b, 0) / cadVals.length);
        const maxCad = isJumpRope ? Math.max(seriesMaxCad, jrMaxSpeed || 0) : (d.cadence_best_spm || seriesMaxCad);
        const cadTitle = isJumpRope ? "跳频走势" : "步频走势";
        const cadUnit = isJumpRope ? "次/分" : "步/分";
        const cadPillUnit = isJumpRope ? "次/分" : "spm";
        const defaultCadLbl = `均 ${fmtNum(avgCad, 0)} · 最高 ${fmtNum(maxCad, 0)} ${cadUnit}`;
        cadCard.innerHTML = `
          <div class="card-header" style="margin-bottom:8px;">
            <div>
              <h3 class="card-title"><span class="dot-badge" style="background:var(--fit-green)"></span>${cadTitle}</h3>
              <p id="wo-cad-scrub-label" class="card-note" data-default="${escapeHtml(defaultCadLbl)}">${escapeHtml(defaultCadLbl)}</p>
            </div>
            <span class="status-pill workout-readout-pill"><span>最高</span>${fmtNum(maxCad, 0)} ${cadPillUnit}</span>
          </div>
          <div id="wo-cad-svg-wrap" class="svg-chart-wrap"></div>
        `;
        drawWorkoutLineChartSvg($("wo-cad-svg-wrap"), {
          series: cadSeries,
          getX: (s) => s.elapsed_s,
          getY: (s) => s.spm,
          color: p.green,
          fallbackMin: isJumpRope ? 60 : 130,
          fallbackMax: 200,
          refLine: avgCad,
          refColor: p.text2,
          refLabel: `均值 ${fmtNum(avgCad, 0)} ${cadUnit}`,
          cursorPrefix: isJumpRope ? "wo-skip-cad" : "wo-cad",
          readoutElId: "wo-cad-scrub-label",
          formatScrub: (s, val) => `${s.time} · ${Math.round(val)} ${cadUnit}`,
        }, p);
      } else {
        cadCard.classList.add("hidden");
      }
    }

    // 4c. Running Form: Left-Right Ground Contact Balance & GCT / Vertical Oscillation
    const postSeries = d.posture_series || [];
    const balCard = $("wo-balance-card");
    const dyn = d.running_dynamics || {};
    if (balCard) {
      const balSamples = postSeries.filter((s) => s.gtb_left != null);
      const gctSamples = postSeries.filter((s) => s.gct_ms != null);
      const voSamples = postSeries.filter((s) => s.vo_cm != null);
      if (balSamples.length > 1 || gctSamples.length > 1) {
        balCard.classList.remove("hidden");
        const avgBalL = dyn.avg_gc_tb != null
          ? Number(dyn.avg_gc_tb)
          : balSamples.length
            ? Number((balSamples.reduce((a, s) => a + s.gtb_left, 0) / balSamples.length).toFixed(2))
            : 50.0;
        const avgBalR = Number((100 - avgBalL).toFixed(2));
        const balSym = Math.abs(avgBalL - 50) <= 1.0 ? "高度对称" : Math.abs(avgBalL - 50) <= 2.0 ? "均衡良好" : "略偏一侧";
        const markerLeft = Math.max(8, Math.min(92, 50 + (avgBalL - 50) * 10)).toFixed(1);
        const defaultBalLbl = `均值 左 ${avgBalL.toFixed(1)}% / 右 ${avgBalR.toFixed(1)}% · 理想区间 49%–51%`;

        const avgGct = dyn.avg_gct_ms || (gctSamples.length ? Math.round(gctSamples.reduce((a, s) => a + s.gct_ms, 0) / gctSamples.length) : null);
        const avgVo = dyn.avg_v_osc_cm || (voSamples.length ? Number((voSamples.reduce((a, s) => a + s.vo_cm, 0) / voSamples.length).toFixed(1)) : null);
        const hasSecondary = gctSamples.length > 1 || voSamples.length > 1;
        let activePostureMode = gctSamples.length > 1 ? "gct" : "vo";

        balCard.innerHTML = `
          <div class="card-header" style="margin-bottom:8px;">
            <div>
              <h3 class="card-title"><span class="dot-badge" style="background:var(--fit-cyan)"></span>左右触地平衡</h3>
            </div>
            <span class="status-pill balance-status" style="color:${Math.abs(avgBalL - 50) <= 1.0 ? p.green : p.blue}">${balSym}</span>
          </div>
          <p id="wo-bal-scrub-label" class="card-note" data-default="${escapeHtml(defaultBalLbl)}">${escapeHtml(defaultBalLbl)}</p>
          <div class="balance-gauge-wrap">
            <div class="balance-lr-labels">
              <span><span class="balance-left-label">左脚</span> ${avgBalL.toFixed(1)}%</span>
              <span class="card-note">50.0% 平衡轴</span>
              <span><span class="balance-right-label">右脚</span> ${avgBalR.toFixed(1)}%</span>
            </div>
            <div class="balance-bar-track">
              <div class="balance-ideal-zone"></div>
              <div class="balance-center-tick"></div>
              <div class="balance-marker" style="left:${markerLeft}%"></div>
            </div>
          </div>
          ${balSamples.length > 1 ? '<div id="wo-bal-svg-wrap" class="svg-chart-wrap"></div>' : ""}
          ${
            hasSecondary
              ? `
                <div class="posture-sub-head">
                  <div>
                    <div style="font-size:13px;font-weight:700;" id="wo-post-title">触地时间与垂直振幅</div>
                    <div class="card-note" id="wo-post-scrub-label" tabindex="0" data-default="均触地 ${avgGct ?? "-"} ms · 均振幅 ${avgVo ?? "-"} cm">均触地 ${avgGct ?? "-"} ms · 均振幅 ${avgVo ?? "-"} cm</div>
                  </div>
                  <div id="wo-post-seg" class="posture-seg" role="group" aria-label="跑姿图表指标">
                    ${gctSamples.length > 1 ? `<button class="seg-btn ${activePostureMode === "gct" ? "active" : ""}" data-pmode="gct" aria-pressed="${activePostureMode === "gct"}" type="button">触地时间</button>` : ""}
                    ${voSamples.length > 1 ? `<button class="seg-btn ${activePostureMode === "vo" ? "active" : ""}" data-pmode="vo" aria-pressed="${activePostureMode === "vo"}" type="button">垂直振幅</button>` : ""}
                  </div>
                </div>
                <div id="wo-post-svg-wrap" class="svg-chart-wrap"></div>
              `
              : ""
          }
        `;

        if (balSamples.length > 1) {
          drawWorkoutLineChartSvg($("wo-bal-svg-wrap"), {
            series: balSamples,
            getX: (s) => s.elapsed_s,
            getY: (s) => s.gtb_left,
            color: p.teal,
            fallbackMin: 47,
            fallbackMax: 53,
            refLine: 50,
            refColor: p.text2,
            band: { lo: 49, hi: 51, color: p.green },
            cursorPrefix: "wo-bal",
            readoutElId: "wo-bal-scrub-label",
            formatTick: (v) => `${Number(v).toFixed(1)}%`,
            formatScrub: (s, val) => `${s.time} · 左 ${val.toFixed(1)}% / 右 ${(100 - val).toFixed(1)}%`,
          }, p);
        }

        const drawSecondaryPosture = (mode,overlayOnly=false) => {
          const wrap = $("wo-post-svg-wrap");
          const lblEl = $("wo-post-scrub-label");
          if (!wrap) return;
          if (mode === "vo" && voSamples.length > 1) {
            const defTxt = `平均垂直振幅 ${avgVo ?? "-"} cm`;
            if (lblEl && !overlayOnly) {
              lblEl.dataset.default = defTxt;
              lblEl.textContent = defTxt;
            }
            drawWorkoutLineChartSvg(wrap, {
              overlayOnly, series: voSamples,
              getX: (s) => s.elapsed_s,
              getY: (s) => s.vo_cm,
              color: p.purple,
              fallbackMin: 6,
              fallbackMax: 12,
              cursorPrefix: "wo-post",
              readoutElId: "wo-post-scrub-label",
              formatTick: (v) => `${Number(v).toFixed(1)}cm`,
              formatScrub: (s, val) => `${s.time} · 垂直振幅 ${val.toFixed(1)} cm`,
            }, p);
          } else if (gctSamples.length > 1) {
            const defTxt = `平均触地时间 ${avgGct ?? "-"} ms`;
            if (lblEl && !overlayOnly) {
              lblEl.dataset.default = defTxt;
              lblEl.textContent = defTxt;
            }
            drawWorkoutLineChartSvg(wrap, {
              overlayOnly, series: gctSamples,
              getX: (s) => s.elapsed_s,
              getY: (s) => s.gct_ms,
              color: p.orange,
              fallbackMin: 200,
              fallbackMax: 320,
              cursorPrefix: "wo-post",
              readoutElId: "wo-post-scrub-label",
              formatTick: (v) => `${Math.round(v)}ms`,
              formatScrub: (s, val) => `${s.time} · 触地 ${Math.round(val)} ms`,
            }, p);
          }
        };

        if (hasSecondary) {
          if(voSamples.length>1 && gctSamples.length>1)drawSecondaryPosture(activePostureMode==="vo"?"gct":"vo",true);
          drawSecondaryPosture(activePostureMode);
          balCard.querySelectorAll("#wo-post-seg .seg-btn").forEach((b) => {
            b.addEventListener("click", () => {
              activePostureMode = b.dataset.pmode;
              selectGlassSegment(b.parentElement, b);
              drawSecondaryPosture(activePostureMode);
            });
          });
        }
      } else {
        balCard.classList.add("hidden");
      }
    }

    // 5. Elevation Profile SVG + Running Dynamics Card (hidden for jump rope to avoid duplicating header stats)
    const hasEle = !isJumpRope && pts.some((pt) => pt.ele_m !== null && pt.ele_m !== undefined);
    const dynRows = [];
    if (!isJumpRope) {
      const avgGctNum = dyn.avg_gct_ms || dyn.mAvgGroundContactTime || d.avg_gct_ms;
      const avgVoNum = dyn.avg_v_osc_cm ?? (dyn.mAvgVerticalOscillation ? Number(dyn.mAvgVerticalOscillation) / 10 : null);
      if (avgGctNum) dynRows.push({ label: "平均触地时间", value: `${Math.round(avgGctNum)} 毫秒` });
      if (avgVoNum) dynRows.push({ label: "平均垂直振幅", value: `${fmtNum(avgVoNum, 1)} 厘米` });
      if (dyn.avg_gc_tb != null) {
        const lPct = Number(dyn.avg_gc_tb);
        dynRows.push({ label: "左右触地平衡", value: `左 ${lPct.toFixed(1)}% / 右 ${(100 - lPct).toFixed(1)}%` });
      }
      if (d.steps) dynRows.push({ label: "总步数", value: `${fmtNum(d.steps)} 步` });
      if (d.cadence_best_spm) dynRows.push({ label: "最高步频", value: `${fmtNum(d.cadence_best_spm, 0)} 步/分` });
    }

    const eleCard = $("wo-ele-card");
    if (!isJumpRope && (hasEle || dynRows.length > 0)) {
      eleCard.classList.remove("hidden");
      const ep = d.elevation_profile || {};
      const eleSub = ep.min_ele_m != null ? `海拔 ${ep.min_ele_m} ~ ${ep.max_ele_m} m · 爬升 ${fmtNum(d.elevation_gain_m, 1)} m` : "运行动态细节";
      eleCard.innerHTML = `
        <div class="card-header" style="margin-bottom:8px;">
          <div>
            <h3 class="card-title"><span class="dot-badge" style="background:var(--apple-teal)"></span>海拔与跑步动态</h3>
            <p class="card-note" id="wo-ele-readout" data-default="${escapeHtml(eleSub)}">${escapeHtml(eleSub)}</p>
          </div>
        </div>
        ${hasEle ? '<div id="wo-ele-svg-wrap" class="svg-chart-wrap" style="margin-bottom:10px;"></div>' : ""}
        ${
          dynRows.length
            ? `<div class="kv-list">${dynRows.map((r) => `<div class="kv-row"><span class="kv-k">${escapeHtml(r.label)}</span><span class="kv-v">${escapeHtml(r.value)}</span></div>`).join("")}</div>`
            : ""
        }
      `;
      if (hasEle) drawWorkoutElevationSvg($("wo-ele-svg-wrap"), pts, p);
    } else {
      eleCard.classList.add("hidden");
    }
    $("wo-view-switch").classList.toggle("hidden",overlaySeries.size===0);
    $("overlay-toggle").onclick=openTrainingOverlay;

  }

  async function fetchWorkoutData(wid) {
    const key = String(wid);
    if (workoutQueryCache.has(key)) return workoutQueryCache.get(key);
    if (workoutInflight.has(key)) return workoutInflight.get(key);
    const epoch = preloadEpoch;
    const req = apiJson(`/api/v1/dashboard/workout?id=${wid}&max_points=1000`)
      .then((data) => {
        if (epoch === preloadEpoch) cacheMapSet(workoutQueryCache, key, data, 24);
        return data;
      })
      .finally(() => {
        if (workoutInflight.get(key) === req) workoutInflight.delete(key);
      });
    workoutInflight.set(key, req);
    return req;
  }

  async function loadWorkoutDetail(wid, openMobileDetail = false, originOrMeta = null, extraOpts = {}) {
    if (woExitTimer) {
      clearTimeout(woExitTimer);
      woExitTimer = null;
    }
    const deferFinalize = typeof extraOpts.deferFinalize === "function" ? extraOpts.deferFinalize : null;
    let originMeta = null;
    if (openMobileDetail && !restoringNavigation && canUseContainerTransform()) {
      originMeta = originOrMeta instanceof Element ? captureOriginCard(originOrMeta) : originOrMeta;
    }
    if (openMobileDetail) {
      if (navigationRoute.view !== "workout" || navigationRoute.workoutId !== wid) pushHealthView("workout", { workoutId: wid });
      if (originMeta) originByDepth.set(navigationRoute.depth, originMeta);
      workoutListScrollY = window.scrollY || 0;
      if (!originMeta) {
        $("workouts-layout").classList.add("mobile-detail-open");
        $("app-shell").classList.add("wo-detail-active");
        if (!restoringNavigation) triggerViewTransition($("workout-detail-card"), "ios-view-enter");
        window.scrollTo({ top: 0, behavior: "instant" });
      }
    }
    const request = ++workoutRequest;
    const routeRef = navigationRoute;
    let afterOpening = null;
    if (openMobileDetail && originMeta) {
      const prewarmedData = workoutQueryCache.get(String(wid)) || null;
      const fetchPromise = prewarmedData ? null : fetchWorkoutData(wid);
      if (restoringNavigation || request !== workoutRequest || navigationRoute !== routeRef) return;

      const finishMobileOpen = () => {
        if (request !== workoutRequest) return;
        if (deferFinalize) {
          deferFinalize();
        } else {
          $("workouts-layout").classList.add("mobile-detail-open");
          $("app-shell").classList.add("wo-detail-active");

        }
      };

      if (prewarmedData) {
        await runContainerOpenTransition({
          targetEl: $("workout-detail-card"),
          originMeta,
          prepare: () => {
            if (request !== workoutRequest) return;
            workoutDetailCache = prewarmedData;
            renderWorkoutDetailCards(prewarmedData, true);
            sealOneShotAnimations($("workout-detail-card"));
          },
          onFinish: () => {
            finishMobileOpen();
            if (request === workoutRequest) refitWorkoutMap();
          },
        });
        return;
      }

      afterOpening = runContainerOpenTransition({
        targetEl: $("workout-detail-card"),
        originMeta,
        prepare: () => {
          workoutDetailCache = null;
          [
            "wo-map-card",
            "wo-view-switch",
            "wo-pace-card",
            "wo-hr-card",
            "wo-ele-card",
            "wo-cadence-card",
            "wo-recovery",
            "wo-splits-card",
            "wo-biomech-card",
            "wo-balance-card",
            "wo-gpx-btn-mobile",
          ].forEach((cid) => $(cid)?.classList.add("hidden"));
          const hdr = $("wo-apple-header-card");
          if (hdr) hdr.innerHTML = '<div class="fit-empty-msg">正在载入训练记录…</div>';
          const navT = $("wo-mobile-nav-title");
          if (navT) navT.textContent = "训练详情";
        },
        onFinish: finishMobileOpen,
      });
      let data;
      try {
        data = await (fetchPromise || fetchWorkoutData(wid));
      } catch (error) {
        if (!(await afterOpening)) return;
        if (request === workoutRequest) {
          $("wo-apple-header-card").innerHTML = `<div class="fit-empty-msg">加载训练记录失败：${escapeHtml(error.message)}</div>`;
        }
        return;
      }
      if (!canPopulateOpening($("workout-detail-card")) && !(await afterOpening)) return;
      if (request !== workoutRequest || routeRef !== navigationRoute) return;
      workoutDetailCache = data;
      renderWorkoutDetailCards(data, true);
      sealOneShotAnimations($("workout-detail-card"));
      if (await afterOpening && request === workoutRequest && routeRef === navigationRoute) refitWorkoutMap();
      return;
    }
    const data = await fetchWorkoutData(wid);
    if (request !== workoutRequest) return;
    workoutDetailCache = data;
    renderWorkoutDetailCards(data, Boolean(afterOpening));
    if (afterOpening) refitWorkoutMap();
  }

  // -----------------------------------------------------------------------
  // Tab 4: More & System Status
  // -----------------------------------------------------------------------

  const dataExportOptions = [
    { value: "DECRYPTED", label: "导出已解密全量数据库", meta: "ZIP 包含华为运动健康主库及华为创新研究数据库" },
    { value: "ENCRYPTED", label: "导出原始数据库快照", meta: "保存华为运动健康数据库原文件" },
    { value: "PANEL", label: "导出面板数据库", meta: "保存面板使用的整理后数据" },
    { value: "KEY", label: "导出 SQLCipher 密钥文件" },
    { value: "COPY_KEY", label: "复制 SQLCipher 密钥" },
  ];

  function confirmSettingsAction(title, subtitle, label, onConfirm) {
    openGlassSelectSheet({
      title, subtitle,
      options: [{ value: "confirm", label }],
      onSelect: onConfirm,
    });
  }

  function openDataExportSettings() {
    openGlassSelectSheet({
      title: "数据与密钥导出",
      options: dataExportOptions,
      onSelect: (kind, option) => {
        const exportData = () => window.__panelNative?.exportData?.(kind);
        if (kind === "KEY" || kind === "COPY_KEY") {
          confirmSettingsAction("确认导出解密密钥",
            "持有密钥和原始数据库的人可以解密全部健康记录。请仅保存到受信任的位置。",
            option.label, exportData);
        } else exportData();
      },
    });
  }

  function openMcpSettings() {
    const state = JSON.parse(window.__panelNative?.mcpState?.() || "null");
    if (!state) return;
    openGlassSelectSheet({
      title: "本地 MCP 服务",
      subtitle: [state.status, state.url].filter(Boolean).join(" · "),
      options: [
        { value: state.active ? "stop" : "start", label: state.active ? "停止服务" : "启动服务" },
        ...(!state.active ? [{ value: "configure", label: "设置端口和访问范围" }] : []),
        { value: "copy-token", label: "复制 Bearer Token" },
        { value: "copy-config", label: "复制客户端 JSON 配置" },
        { value: "reset", label: "重置 Token" },
      ],
      onSelect: (action) => {
        if (action === "configure") {
          openGlassSelectSheet({
            title: "设置端口和访问范围",
            port: state.port,
            value: state.lan ? "lan" : "local",
            options: [
              { value: "local", label: "仅本机", meta: "绑定 127.0.0.1" },
              { value: "lan", label: "允许局域网访问" },
            ],
            onSelect: (scope, _, port) => {
              const save = () => window.__panelNative?.saveMcpConfig?.(port, scope === "lan");
              if (scope === "lan") {
                confirmSettingsAction("允许局域网访问？",
                  "局域网使用明文 HTTP。仅在受信任的网络中启用。",
                  "允许局域网访问", save);
              } else save();
            },
          });
        } else if (action === "reset") {
          confirmSettingsAction("重置 Token", "服务将停止，现有客户端需要重新配置。",
            "重置 Token", () => window.__panelNative?.mcpAction?.("reset"));
        } else window.__panelNative?.mcpAction?.(action);
      },
    });
  }

  $("data-export-settings")?.addEventListener("click", openDataExportSettings);
  $("mcp-service-settings")?.addEventListener("click", openMcpSettings);

  function renderMoreTab() {
    if (!overviewCache || !overviewCache.sync_status) return;
    const st = overviewCache.sync_status;
    const c = st.counts || {};
    const meta = st.sync_meta || {};

    $("sys-status-box").innerHTML = `
      <div class="kv-row"><span class="kv-k">健康数据库大小</span><span class="kv-v">${fmtNum(st.db_size_mb, 2)} MB</span></div>
      <div class="kv-row"><span class="kv-k">日汇总覆盖范围</span><span class="kv-v">${fmtNum(c.daily_summary)} 天 (${escapeHtml(st.daily_date_range?.min || "-")} ~ ${escapeHtml(st.daily_date_range?.max || "-")})</span></div>
      <div class="kv-row"><span class="kv-k">科学睡眠 / 小睡记录</span><span class="kv-v">${fmtNum(c.sleep_sessions)} 次</span></div>
      <div class="kv-row"><span class="kv-k">连续与分时体征点</span><span class="kv-v">${fmtNum(c.vitals_points)} 条</span></div>
      <div class="kv-row"><span class="kv-k">单次训练记录</span><span class="kv-v">${fmtNum(c.workouts)} 次</span></div>
      <div class="kv-row"><span class="kv-k">最近导入时间</span><span class="kv-v">${escapeHtml(meta.last_synced_iso || "-")}</span></div>
    `;
  }

  startOfflinePanel();
})();

/* Automatically pan workout readouts that overflow their available width. */
(() => {
  const selector = ".workout-detail-panel :is(.apple-stat-sub, .workout-scroll-text, #wo-post-scrub-label), .training-overlay[open] output";
  const motion = matchMedia("(prefers-reduced-motion: reduce)");
  const positions = new Map();
  const pause = 1200;
  const speed = .028;
  let frame = 0;

  function pan(now) {
    frame = 0;
    if (window.__isPanelTransitionBusy?.()) return;
    for (const [el, state] of positions) {
      const travel = state.distance / speed;
      const phase = (now - state.start) % (2 * (pause + travel));
      const offset = Math.min(phase - pause, 2 * (travel + pause) - phase);
      el.scrollLeft = Math.max(0, Math.min(state.distance, offset * speed));
    }
    if (positions.size) frame = requestAnimationFrame(pan);
  }

  function scan() {
    if (window.__isPanelTransitionBusy?.()) return;
    if (document.hidden || motion.matches || (!positions.size && !document.querySelector(".wo-detail-active, .training-overlay[open]"))) {
      for (const el of positions.keys()) el.scrollLeft = 0;
      positions.clear();
      return;
    }
    const visible = new Set();
    const now = performance.now();
    for (const el of document.querySelectorAll(selector)) {
      const distance = el.scrollWidth - el.clientWidth;
      if (!el.clientWidth || distance < 1) continue;
      visible.add(el);
      const text = el.textContent;
      const previous = positions.get(el);
      if (previous?.distance !== distance || previous.text !== text) {
        positions.set(el, { distance, text, start: now });
      }
    }
    for (const el of positions.keys()) {
      if (visible.has(el)) continue;
      el.scrollLeft = 0;
      positions.delete(el);
    }
    if (positions.size && !frame) frame = requestAnimationFrame(pan);
  }

  setInterval(scan, 500);
  document.addEventListener("visibilitychange", scan);
  motion.addEventListener("change", scan);
})();


/* Keep the touch light clipped to the glass surface that received the gesture. */
(() => {
  const selector = ".main-content :is(.card, .ah-card, .highlight-card, .hl-insight-card, .metric-card, .trend-card, .wo-list-item, .apple-chart-card, .nap-card, .all-data-btn, .fitness-week-card, .fitness-big-rings-card, .hourly-mini-card, .heatmap-card, .race-pred-tile, .day-tile, .wo-card-btn, .grouped-card):not(details), .has-library-glass, .main-content details.card, .pin-editor-surface";
  const layer = document.createElement("span");
  layer.className = "glass-touch-layer";
  layer.setAttribute("aria-hidden", "true");
  const glow = document.createElement("span");
  glow.className = "glass-touch-glow";
  layer.append(glow);
  const rim = document.createElement("span");
  rim.className = "glass-touch-outline";
  const edgeGlow = glow.cloneNode();
  rim.append(edgeGlow);
  layer.append(rim);
  const horizontal = { value: 0, velocity: 0 };
  const vertical = { value: 0, velocity: 0 };
  let lastPaint = null;
  let scrollMoved = false;

  function advance(axis, target, elapsed, rate) {
    const distance = axis.value - target;
    const slope = axis.velocity + rate * distance;
    const decay = Math.exp(-rate * elapsed);
    axis.value = target + (distance + slope * elapsed) * decay;
    axis.velocity = (axis.velocity - rate * slope * elapsed) * decay;
    if (Math.abs(axis.value - target) < .25 && Math.abs(axis.velocity) < 8) {
      axis.value = target;
      axis.velocity = 0;
      return false;
    }
    return true;
  }
  let previousTransform = "";
  let isLit = false;
  let pull = null;
  let draggedCard = null;
  let draggedAt = -Infinity;

  function roundedRectPath(x, y, width, height, radius) {
    const r = Math.max(0, Math.min(radius, width / 2, height / 2));
    if (r <= 0.01) {
      return `M${x} ${y}H${x + width}V${y + height}H${x}Z`;
    }
    const right = x + width;
    const bottom = y + height;
    return `M${x + r} ${y}H${right - r}A${r} ${r} 0 0 1 ${right} ${y + r}V${bottom - r}A${r} ${r} 0 0 1 ${right - r} ${bottom}H${x + r}A${r} ${r} 0 0 1 ${x} ${bottom - r}V${y + r}A${r} ${r} 0 0 1 ${x + r} ${y}Z`;
  }

  let surface = null;
  let bounds = null;
  let pointer = null;
  let frame = 0;
  let x = 0;
  let y = 0;

  function paint(now) {
    frame = 0;
    if (!surface?.isConnected) return;
    bounds ||= surface.getBoundingClientRect();
    const targetX = x - bounds.left;
    const targetY = y - bounds.top;
    const tolerance = isLit ? 4 : 0;
    const inside = targetX >= -tolerance && targetX <= bounds.width + tolerance
      && targetY >= -tolerance && targetY <= bounds.height + tolerance;
    if (isLit !== inside) {
      isLit = inside;
      layer.classList.toggle("is-releasing", !inside);
      layer.classList.toggle("visible", inside);
    }
    if (!inside) {
      lastPaint = null;
      return;
    }
    if (lastPaint === null || scrollMoved) {
      scrollMoved = false;
      horizontal.value = targetX;
      horizontal.velocity = 0;
      vertical.value = targetY;
      vertical.velocity = 0;
    }
    const elapsed = Math.min(.032, Math.max(.001, (now - (lastPaint ?? now)) / 1000));
    lastPaint = now;
    const movingX = advance(horizontal, targetX, elapsed, 52);
    const movingY = advance(vertical, targetY, elapsed, 36);
    const localX = horizontal.value;
    const localY = vertical.value;
    const nearEdge = Math.min(localX, localY, bounds.width - localX, bounds.height - localY) < 120;
    const edgeWasVisible = rim.classList.contains("visible");
    rim.classList.toggle("visible", nearEdge);
    const transform = `translate3d(${localX + 1}px, ${localY + 1}px, 0) translate(-50%, -50%)`;
    if (transform !== previousTransform) {
      glow.style.transform = transform;
    }
    if (nearEdge && (!edgeWasVisible || transform !== previousTransform)) edgeGlow.style.transform = transform;
    previousTransform = transform;
    if (movingX || movingY) frame = requestAnimationFrame(paint);
  }

  function move(point) {
    x = point.clientX;
    y = point.clientY;
    if (!frame) frame = requestAnimationFrame(paint);
  }

  function show(target, id, point) {
    if (!(target instanceof Element) || pointer !== null) return;
    const next = target.closest(selector);
    if (!next) return;
    if (surface !== next || !layer.isConnected) {
      surface?.classList.remove("glass-touch-host");
      surface = next;
      surface.classList.add("glass-touch-host");
      const mount = surface.matches("details") ? surface.querySelector(":scope > summary") : surface;
      layer.style.borderRadius = getComputedStyle(surface).borderRadius;
      layer.classList.toggle("is-compact", surface.matches("#mobile-header, #bottom-dock, #dock-indicator, .detail-nav-bar, .day-nav-bar, .wo-mobile-back-bar"));
      (mount || surface).append(layer);
    }
    pointer = id;
    bounds = null;
    previousTransform = "";
    lastPaint = null;
    scrollMoved = false;
    bounds = surface.getBoundingClientRect();
    const width = layer.clientWidth;
    const height = layer.clientHeight;
    const rawRadStr = layer.style.borderRadius || "0px";
    const radius = rawRadStr.endsWith("%")
      ? (Math.min(width, height) * (Number.parseFloat(rawRadStr) || 0)) / 100
      : (Number.parseFloat(rawRadStr) || 0);
    const thickness = 1.5;
    if (width > thickness * 2 && height > thickness * 2) {
      const outer = roundedRectPath(0, 0, width, height, radius);
      const inner = roundedRectPath(thickness, thickness, width - thickness * 2, height - thickness * 2, Math.max(0, radius - thickness));
      rim.style.clipPath = `path(evenodd, "${outer} ${inner}")`;
    } else {
      rim.style.clipPath = "inset(50%)";
    }
    move(point);
  }

  function clear(immediate = false) {
    if (pull?.active) window.__panelPtr?.onCancelDrag();
    pull = null;
    pointer = null;
    bounds = null;
    cancelAnimationFrame(frame);
    frame = 0;
    if (immediate) layer.classList.remove("visible", "is-releasing");
    else if (isLit) layer.classList.add("is-releasing");
    isLit = false;
    layer.classList.remove("visible");
  }
  window.__clearGlassTouchLight = (immediate = false) => {
    clear(Boolean(immediate));
  };

  let hasNativeSample = false;
  window.__panelLightSample = (nx, ny) => {
    if (typeof pointer !== "string" || pull?.active) return;
    hasNativeSample = true;
    x = nx * window.innerWidth;
    y = ny * window.innerHeight;
    bounds = null;
    scrollMoved = true;
    if (!frame) frame = requestAnimationFrame(paint);
  };

  const options = { passive: true, capture: true };
  window.addEventListener("touchstart", event => {
    hasNativeSample = false;
    draggedCard = null;
    if (event.touches.length > 1) {
      clear();
      return;
    }
    const point = event.changedTouches[0];
    if (!point || !(event.target instanceof Element)) return;
    const id = "touch-" + point.identifier;
    const target = event.target;
    const shell = target.closest("#app-shell");
    if (window.__isPanelTransitionBusy?.()) return;
    if (shell && window.scrollY <= 2 && target.closest(".main-content") &&
        !shell.matches(".detail-active, .wo-detail-active") &&
        !target.closest("dialog, .leaflet-container, .training-overlay, input, .svg-chart-wrap, .apple-svg-chart, .h-scroll-pills, .workout-list, .table-wrap, .heatmap-scroll")) {
      pull = { id, x: point.clientX, y: point.clientY, active: false, target };
    }
    show(target, id, point);
  }, options);
  window.addEventListener("touchmove", event => {
    for (const point of event.changedTouches) {
      const id = "touch-" + point.identifier;
      if (pull?.id === id) {
        const dy = point.clientY - pull.y;
        if (!pull.active && (dy < -6 || Math.abs(point.clientX - pull.x) > Math.max(8, dy) || window.scrollY > 2)) {
          pull = null;
        } else if (dy > 16 || pull.active) {
          pull.active = true;
          window.__panelPtr?.onMove(Math.max(0, dy));
        }
      }
      if (id === pointer && !pull?.active && !hasNativeSample) move(point);
    }
  }, options);
  for (const type of ["touchend", "touchcancel"]) {
    window.addEventListener(type, event => {
      for (const point of event.changedTouches) {
        const id = "touch-" + point.identifier;
        if (pull?.id === id) {
          if (pull.active) {
            draggedCard = pull.target.closest("button, a, summary, [role='button'], .dashboard-card-glass") || pull.target;
            draggedAt = performance.now();
            window.__panelPtr?.onEnd(type === "touchend");
          }
          pull = null;
        }
        if (id === pointer) clear();
      }
    }, options);
  }
  window.addEventListener("pointerdown", event => {
    if (event.isPrimary && event.pointerType === "pen") show(event.target, event.pointerId, event);
  }, options);
  window.addEventListener("pointermove", event => {
    if (event.pointerId === pointer) move(event);
  }, options);
  for (const type of ["pointerup", "pointercancel", "lostpointercapture"]) {
    window.addEventListener(type, event => {
      if (event.pointerId === pointer) clear();
    }, options);
  }
  window.addEventListener("scroll", () => {
    if (pointer === null) return;
    bounds = null;
    scrollMoved = true;
    if (!frame) frame = requestAnimationFrame(paint);
  }, options);
  window.addEventListener("click", event => {
    if (!event.detail || !draggedCard?.contains(event.target) || performance.now() - draggedAt > 350) return;
    event.preventDefault();
    event.stopPropagation();
    draggedCard = null;
  }, true);
  window.addEventListener("resize", clear, options);
  window.addEventListener("blur", clear);
})();
