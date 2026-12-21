/* 应用版本更新检测（启动静默检测 + 更多页手动检测更新）。
   原生层：window.__panelNative 的 appUpdate* 方法；异步结果通过 window.__onUpdateEvent 推送。 */
(() => {
  "use strict";

  const $ = (id) => document.getElementById(id);

  let state = {
    currentVersion: "1.6.15",
    currentVersionCode: 89,
    autoCheck: true,
    ignoredTag: "",
    busy: false,
    busySilent: false,
    lastCheckedAt: 0,
    lastError: null,
    hasUpdate: false,
    shouldPrompt: false,
    latestTag: "",
    latestVersion: "",
    releaseName: "",
    publishedAt: "",
    notes: "",
    htmlUrl: "https://github.com/CCCche/huawei-health-panel/releases",
    apkName: "",
    apkUrl: "",
    apkSize: 0,
  };

  function escapeHtml(value) {
    return String(value == null ? "" : value).replace(
      /[&<>"']/g,
      (c) => ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;" }[c])
    );
  }

  function formatInlineMarkdown(escapedText) {
    return escapedText
      .replace(/`([^`\n]+)`/g, '<code class="web-inline-code">$1</code>')
      .replace(/\*\*([^*\n]+)\*\*/g, "<strong>$1</strong>");
  }

  function formatReleaseNotes(rawNotes) {
    const text = String(rawNotes || "").trim();
    if (!text) {
      return '<p class="app-update-p">暂无详细更新日志，可前往 GitHub 发布页查看完整说明。</p>';
    }
    const lines = text.split(/\r?\n/);
    const chunks = [];
    let listItems = [];

    const flushList = () => {
      if (!listItems.length) return;
      chunks.push(`<ul class="app-update-list">${listItems.join("")}</ul>`);
      listItems = [];
    };

    for (const rawLine of lines) {
      const line = rawLine.trim();
      if (!line) {
        flushList();
        continue;
      }
      const bullet = line.match(/^(?:[•\-*])\s+(.*)$/);
      if (bullet) {
        listItems.push(`<li>${formatInlineMarkdown(escapeHtml(bullet[1]))}</li>`);
        continue;
      }
      flushList();
      if (line.startsWith(">")) {
        const quote = line.replace(/^>\s*/, "");
        chunks.push(`<div class="app-update-quote">${formatInlineMarkdown(escapeHtml(quote))}</div>`);
        continue;
      }
      const heading = line.match(/^#{1,4}\s+(.*)$/);
      if (heading) {
        chunks.push(`<div class="app-update-heading">${formatInlineMarkdown(escapeHtml(heading[1]))}</div>`);
        continue;
      }
      chunks.push(`<p class="app-update-p">${formatInlineMarkdown(escapeHtml(line))}</p>`);
    }
    flushList();
    return chunks.join("");
  }

  function fmtTime(ts) {
    const n = Number(ts);
    if (!n) return "";
    const d = new Date(n);
    const now = new Date();
    const pad = (v) => String(v).padStart(2, "0");
    const hm = `${pad(d.getHours())}:${pad(d.getMinutes())}`;
    return d.toDateString() === now.toDateString()
      ? hm
      : `${pad(d.getMonth() + 1)}-${pad(d.getDate())} ${hm}`;
  }

  function fmtReleaseDate(iso) {
    if (!iso) return "";
    const d = new Date(iso);
    if (Number.isNaN(d.getTime())) return "";
    const pad = (v) => String(v).padStart(2, "0");
    return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())}`;
  }

  function fmtBytes(bytes) {
    const n = Number(bytes) || 0;
    if (n <= 0) return "";
    if (n >= 1024 * 1024) return `${(n / (1024 * 1024)).toFixed(1)} MB`;
    if (n >= 1024) return `${Math.round(n / 1024)} KB`;
    return `${n} B`;
  }

  function showToast(msg) {
    const el = $("toast");
    if (!el || !msg) return;
    el.textContent = msg;
    el.classList.remove("hidden");
    clearTimeout(showToast.timer);
    showToast.timer = setTimeout(() => el.classList.add("hidden"), 2400);
  }

  function haptic(kind = "tick") {
    fetch(`/api/v1/local/haptic?kind=${encodeURIComponent(kind)}`, { method: "POST" }).catch(() => {});
  }

  function syncBack() {
    window.__syncNativeBackState?.();
  }

  function nativeApi() {
    const api = window.__panelNative;
    return api && typeof api.appUpdateState === "function" ? api : null;
  }

  function call(method, ...args) {
    const api = nativeApi();
    if (!api || typeof api[method] !== "function") return null;
    try {
      const raw = api[method](...args);
      return raw ? JSON.parse(raw) : null;
    } catch (_) {
      return null;
    }
  }

  function mergeState(next) {
    if (!next || typeof next !== "object") return;
    state = {
      ...state,
      ...next,
      autoCheck: next.autoCheck !== false,
      busy: Boolean(next.busy),
      busySilent: Boolean(next.busySilent),
      hasUpdate: Boolean(next.hasUpdate),
      shouldPrompt: Boolean(next.shouldPrompt),
      lastCheckedAt: Number(next.lastCheckedAt) || 0,
      apkSize: Number(next.apkSize) || 0,
      lastError: next.lastError || null,
    };
  }

  function loadState() {
    const next = call("appUpdateState");
    if (!next) return false;
    mergeState(next);
    return true;
  }

  function renderMoreCard() {
    const badge = $("app-update-badge");
    const summary = $("app-update-summary");
    const checkBtn = $("app-update-check-btn");
    const autoBtn = $("app-update-auto-switch");

    if (autoBtn) {
      const on = Boolean(state.autoCheck);
      autoBtn.setAttribute("aria-checked", on ? "true" : "false");
      autoBtn.disabled = !nativeApi();
      const sw = autoBtn.querySelector(".ios-switch");
      if (sw) sw.classList.toggle("is-on", on);
    }

    const curVer = state.currentVersion ? `v${state.currentVersion}` : "当前版本";
    const manualBusy = state.busy && !state.busySilent;

    if (badge) {
      badge.classList.remove("is-ok", "is-pending", "is-error", "is-clickable");
      if (state.hasUpdate) {
        const tag = state.latestTag || `v${state.latestVersion}`;
        badge.textContent = `有新版本 ${tag}`;
        badge.classList.add("is-pending", "is-clickable");
      } else if (state.lastCheckedAt > 0 && !state.lastError) {
        badge.textContent = `${curVer} · 最新`;
        badge.classList.add("is-ok");
      } else {
        badge.textContent = curVer;
      }
    }

    if (summary) {
      if (!nativeApi()) {
        summary.textContent = "请在手机上的 Health Panel 应用内检查版本更新";
      } else if (manualBusy) {
        summary.textContent = "正在连接 GitHub 检查最新正式版本…";
      } else if (state.hasUpdate) {
        const tag = state.latestTag || `v${state.latestVersion}`;
        const sizeText = state.apkSize > 0 ? `（${fmtBytes(state.apkSize)}）` : "";
        summary.textContent = `发现新版本 ${tag}${sizeText}，点击「检查更新」或标签查看详情`;
      } else if (state.lastError) {
        summary.textContent = `检查失败：${state.lastError}`;
      } else if (state.lastCheckedAt > 0) {
        summary.textContent = `当前已是最新版本（${curVer}） · 上次检查 ${fmtTime(state.lastCheckedAt)}`;
      } else {
        summary.textContent = `当前版本 ${curVer} · 点击右侧检查是否有新版本发布`;
      }
    }

    if (checkBtn) {
      checkBtn.disabled = manualBusy;
      checkBtn.textContent = manualBusy ? "检测中…" : "检查更新";
    }
  }

  function renderDialog() {
    const box = $("app-update-content");
    if (!box) return;
    const tag = state.latestTag || (state.latestVersion ? `v${state.latestVersion}` : "新版本");
    const curVer = state.currentVersion ? `v${state.currentVersion}` : "当前版本";
    const pubDate = fmtReleaseDate(state.publishedAt);
    const sizeText = fmtBytes(state.apkSize);
    const metaParts = [`当前 ${curVer} → ${tag}`];
    if (pubDate) metaParts.push(`发布于 ${pubDate}`);
    if (sizeText) metaParts.push(`安装包 ${sizeText}`);
    const hasApk = Boolean(state.apkUrl);

    box.innerHTML = `
      <div class="ai-settings-card">
        <div class="ai-settings-row">
          <div>
            <div class="row-title" style="display:flex;align-items:center;gap:6px;flex-wrap:wrap">
              <span>${escapeHtml(state.releaseName || `Health Panel ${tag}`)}</span>
              <span class="ai-active-tag" style="color:var(--apple-blue);background:color-mix(in srgb, var(--apple-blue) 15%, transparent)">可更新</span>
            </div>
            <div class="row-sub">${escapeHtml(metaParts.join(" · "))}</div>
          </div>
        </div>
        <div class="ai-insight-actions">
          <button type="button" class="ai-btn ai-btn-primary" data-update-action="apk">${hasApk ? "下载新版安装包" : "前往下载新版本"}</button>
          <button type="button" class="ai-btn ai-btn-secondary" data-update-action="release">查看 GitHub 发布页</button>
        </div>
      </div>

      <div class="ai-settings-section-title">更新内容</div>
      <div class="ai-settings-card app-update-notes">
        ${formatReleaseNotes(state.notes)}
      </div>

      <div class="app-update-foot">
        <div class="ai-settings-note">下载新版 APK 后直接覆盖安装即可，本机已同步的健康数据、解密密钥与各项设置都会完整保留。</div>
        ${state.latestTag ? `<button type="button" class="text-link-btn" data-update-action="ignore">忽略此版本</button>` : ""}
      </div>
    `;
  }

  function openUpdateDialog() {
    const dialog = $("app-update-dialog");
    if (!dialog || !state.hasUpdate) return;
    const surface = dialog.querySelector(".glass-modal-surface");
    if (surface) window.__mountGlassSurface?.(surface, { size: "large", radius: 28 });
    renderDialog();
    if (!dialog.open) {
      dialog.showModal();
      syncBack();
    }
  }

  async function closeUpdateDialog() {
    const dialog = $("app-update-dialog");
    if (!dialog || !dialog.open || dialog.classList.contains("is-closing")) return;
    const reduced = matchMedia("(prefers-reduced-motion: reduce)").matches;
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
    syncBack();
  }

  function triggerManualCheck() {
    if (!nativeApi()) {
      showToast("请在手机上的 Health Panel 应用内检查更新");
      return;
    }
    if (state.busy && !state.busySilent) return;
    haptic("tick");
    const res = call("appUpdateCheck", false);
    if (res && res.state) mergeState(res.state);
    else state = { ...state, busy: true, busySilent: false, lastError: null };
    renderMoreCard();
  }

  function triggerSilentStartupCheck() {
    if (!nativeApi()) return;
    loadState();
    renderMoreCard();
    if (!state.autoCheck) return;
    setTimeout(() => {
      const res = call("appUpdateCheck", true);
      if (res && res.state) {
        mergeState(res.state);
        renderMoreCard();
      }
    }, 1200);
  }

  function handleUpdateEvent(ev) {
    if (!ev || typeof ev !== "object") return;
    if (ev.state) mergeState(ev.state);
    renderMoreCard();

    if (ev.type !== "done") return;

    const silent = Boolean(ev.silent);
    if (silent) {
      // 启动自动检测：失败或无更新时完全静默，绝不弹框或弹 Toast；仅在发现未忽略的新版本时展示更新弹窗
      if (ev.ok && ev.hasUpdate && ev.prompt && !$("onboarding-dialog")?.open) {
        openUpdateDialog();
      }
      return;
    }

    // 更多页手动检测更新
    if (ev.ok) {
      if (ev.hasUpdate) {
        haptic("confirm");
        openUpdateDialog();
      } else {
        showToast(`当前已是最新版本（v${state.currentVersion}）`);
      }
    } else {
      showToast(ev.error || state.lastError || "检查更新失败，请检查网络连接");
    }
  }

  function onDialogContentClick(event) {
    const target = event.target instanceof Element ? event.target : null;
    const btn = target?.closest("[data-update-action]");
    if (!btn) return;
    const action = btn.getAttribute("data-update-action");
    haptic("tick");
    if (action === "apk" || action === "release") {
      const res = call("appUpdateOpenUrl", action);
      if (res && !res.ok) {
        showToast(res.error || "无法打开下载链接");
      }
      return;
    }
    if (action === "ignore" && state.latestTag) {
      const res = call("appUpdateIgnore", state.latestTag);
      if (res && res.state) mergeState(res.state);
      renderMoreCard();
      closeUpdateDialog();
    }
  }

  function init() {
    window.__onUpdateEvent = handleUpdateEvent;

    $("app-update-check-btn")?.addEventListener("click", triggerManualCheck);
    $("app-update-badge")?.addEventListener("click", () => {
      if (state.hasUpdate) {
        haptic("tick");
        openUpdateDialog();
      }
    });
    $("app-update-auto-switch")?.addEventListener("click", () => {
      if (!nativeApi()) {
        showToast("请在手机上的 Health Panel 应用内修改设置");
        return;
      }
      haptic("tick");
      const next = !state.autoCheck;
      const res = call("appUpdateSetAuto", next);
      if (res && res.state) mergeState(res.state);
      else state = { ...state, autoCheck: next };
      renderMoreCard();
    });

    const dialog = $("app-update-dialog");
    if (dialog) {
      $("app-update-close")?.addEventListener("click", closeUpdateDialog);
      dialog.addEventListener("cancel", (event) => {
        event.preventDefault();
        closeUpdateDialog();
      });
      dialog.addEventListener("click", (event) => {
        if (event.target === dialog) closeUpdateDialog();
      });
      dialog.addEventListener("close", syncBack);
      dialog.nextElementSibling?.addEventListener("click", closeUpdateDialog);
      $("app-update-content")?.addEventListener("click", onDialogContentClick);
    }

    triggerSilentStartupCheck();
  }

  if (document.readyState === "loading") document.addEventListener("DOMContentLoaded", init);
  else init();
})();
