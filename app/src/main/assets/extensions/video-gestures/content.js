(() => {
  if (window.__jmanVideoGesturesInstalled) return;
  window.__jmanVideoGesturesInstalled = true;

  const APP_NAME = "jmanVideoGestures";
  const CONTROL_BAR_EXCLUDE_PX = 62;
  const POPUP_MENU_SELECTOR =
    ".ytp-settings-menu, .ytp-panel-menu, .bpx-player-ctrl-setting, .bpx-player-ctrl-subtitle-menu";

  let port = null;
  let lastPayloadJson = "";
  let reconnectTimer = null;

  const PREVIEW_SELECTOR = [
    "ytd-video-preview",
    "#video-preview",
    ".ytp-inline-preview-ui",
    "ytm-video-preview",
    "ytd-thumbnail",
    "yt-thumbnail-view-model",
    "#inline-preview-player",
    ".ytp-inline-preview-scrim",
    ".bili-video-card",
    ".feed-card",
    ".bpx-player-preview"
  ].join(", ");
  const MAIN_PLAYER_SELECTORS =
    "#movie_player, ytd-player, ytm-player, .bpx-player-video-wrap, .bpx-player-primary-area";

  function isWatchPage() {
    const host = location.hostname;
    const path = location.pathname;
    if (host === "youtube.com" || host.endsWith(".youtube.com")) {
      return path === "/watch" || path.startsWith("/shorts/") || path.startsWith("/embed/") || path.startsWith("/live/");
    }
    if (host === "bilibili.com" || host.endsWith(".bilibili.com")) {
      return path.startsWith("/video/") || path.startsWith("/bangumi/") || path.startsWith("/list/");
    }
    return false;
  }

  function describeVideo(v) {
    const isPreview = Boolean(v.closest(PREVIEW_SELECTOR));
    return { isPreview, isMain: !isPreview && Boolean(v.closest(MAIN_PLAYER_SELECTORS)) };
  }

  let lockedVideo = null;
  let lockedPath = location.pathname + location.search;

  function getViewportMetrics() {
    const vv = window.visualViewport;
    if (vv && vv.width > 0 && vv.height > 0) {
      return {
        offsetLeft: vv.offsetLeft || 0,
        offsetTop: vv.offsetTop || 0,
        width: vv.width,
        height: vv.height,
        scale: vv.scale || 1,
      };
    }
    return {
      offsetLeft: 0,
      offsetTop: 0,
      width: window.innerWidth || 1,
      height: window.innerHeight || 1,
      scale: 1,
    };
  }

  const knownShadowRoots = new Set();

  // ===== Frame coordinates and shadow-root video discovery (v1.2.3) =====
  const IS_SUBFRAME = (() => { try { return window !== window.top; } catch (_) { return true; } })();
  let framePlacement = IS_SUBFRAME ? null : { left: 0, top: 0, width: 1, height: 1 };

  function composedContains(parent, child) {
    let n = child;
    for (let i = 0; n && i < 100; i++) {
      if (n === parent) return true;
      n = n.parentNode || n.host || null;
    }
    return false;
  }

  let videoCache = [];
  let videoCacheAt = -1;
  function allVideos() {
    const now = Date.now();
    if (videoCacheAt === now && videoCache.every(v => v.isConnected)) return videoCache;
    const found = Array.from(document.querySelectorAll("video"));
    // Discover videos rendered inside open shadow roots without scanning large pages on every event.
    const roots = Array.from(knownShadowRoots);
    for (const root of roots) {
      for (const v of root.querySelectorAll("video")) if (!found.includes(v)) found.push(v);
    }
    videoCache = found;
    videoCacheAt = now;
    return found;
  }

  let lastShadowScan = 0;
  function discoverShadowRoots(force = false) {
    const now = Date.now();
    if (!force && now - lastShadowScan < 1500) return;
    lastShadowScan = now;
    for (const r of Array.from(knownShadowRoots)) if (!r.host || !r.host.isConnected) knownShadowRoots.delete(r);
    const queue = [document];
    let visited = 0;
    while (queue.length && visited < 12000) {
      const root = queue.shift();
      const elements = root.querySelectorAll("*");
      for (const el of elements) {
        if (++visited > 12000) break;
        if (el.shadowRoot) {
          knownShadowRoots.add(el.shadowRoot);
          queue.push(el.shadowRoot);
        }
      }
    }
  }

  function captureShadowRoots(ev) {
    try {
      if (typeof ev.composedPath !== "function") return;
      for (const n of ev.composedPath()) {
        if (n && n.nodeType === 11 && n.host) knownShadowRoots.add(n);
      }
    } catch (_) {}
  }
  window.addEventListener("pointerdown", captureShadowRoots, { capture: true, passive: true });
  window.addEventListener("contextmenu", captureShadowRoots, true);

  // Firefox content-script objects are wrapped; JSON strings cross frame boundaries reliably.
  function sendFrameMessage(target, payload) {
    try {
      target.postMessage("__jmanVideoFrame:" + JSON.stringify(payload), "*");
    } catch (_) {}
  }

  function sameWindow(a, b) {
    if (!a || !b) return false;
    if (a === b) return true;
    try {
      const wa = a.wrappedJSObject || a;
      const wb = b.wrappedJSObject || b;
      return wa === wb || wa === b || a === wb;
    } catch (_) {
      return false;
    }
  }

  function requestFramePlacement() {
    if (!IS_SUBFRAME) return;
    sendFrameMessage(window.parent, { kind: "query" });
  }

  window.addEventListener("message", ev => {
    const raw = ev.data;
    if (typeof raw !== "string" || !raw.startsWith("__jmanVideoFrame:") || raw.length > 2000) return;
    let data;
    try { data = JSON.parse(raw.slice("__jmanVideoFrame:".length)); } catch (_) { return; }
    if (!data || typeof data !== "object") return;
    if (data.kind === "query") {
      if (!framePlacement) return;
      let frame = null;
      const roots = [document, ...Array.from(knownShadowRoots)];
      outer: for (const root of roots) {
        for (const f of root.querySelectorAll("iframe, frame")) {
          if (sameWindow(f.contentWindow, ev.source)) { frame = f; break outer; }
        }
      }
      if (!frame) return;
      const r = frame.getBoundingClientRect();
      const vp = getViewportMetrics();
      const local = {
        left: (r.left - vp.offsetLeft) / vp.width,
        top: (r.top - vp.offsetTop) / vp.height,
        width: r.width / vp.width,
        height: r.height / vp.height
      };
      const placement = {
        left: framePlacement.left + local.left * framePlacement.width,
        top: framePlacement.top + local.top * framePlacement.height,
        width: local.width * framePlacement.width,
        height: local.height * framePlacement.height
      };
      sendFrameMessage(ev.source, { kind: "placement", placement });
    } else if (data.kind === "placement" && IS_SUBFRAME && sameWindow(ev.source, window.parent)) {
      const p = data.placement;
      if (!p || ![p.left, p.top, p.width, p.height].every(Number.isFinite)) return;
      framePlacement = { left: p.left, top: p.top, width: p.width, height: p.height };
      if (port) postState(false);
    }
  });
  requestFramePlacement();
  if (IS_SUBFRAME) setInterval(requestFramePlacement, 400);

  function pickPrimaryVideo() {
    const videos = allVideos();
    if (!videos.length) return null;
    const vp = getViewportMetrics();
    const vw = vp.width;
    const vh = vp.height;
    const path = location.pathname + location.search;
    if (path !== lockedPath) {
      lockedPath = path;
      lockedVideo = null;
    }

    const candidates = [];
    for (const v of videos) {
      const r = v.getBoundingClientRect();
      const vl = r.left - vp.offsetLeft;
      const vt = r.top - vp.offsetTop;
      const vr = r.right - vp.offsetLeft;
      const vb = r.bottom - vp.offsetTop;
      if (r.width < 160 || r.height < 90) continue;
      if (vb <= 0 || vt >= vh || vr <= 0 || vl >= vw) continue;
      const visW = Math.min(vr, vw) - Math.max(vl, 0);
      const visH = Math.min(vb, vh) - Math.max(vt, 0);
      const area = Math.max(0, visW) * Math.max(0, visH);
      if (area < 12000) continue;
      const d = describeVideo(v);
      candidates.push({ v, area, isPreview: d.isPreview, isMain: d.isMain });
    }
    if (!candidates.length) return null;

    const fs = document.fullscreenElement || document.webkitFullscreenElement;
    if (fs) {
      const inFs = candidates.filter(c => c.v === fs || fs.contains(c.v));
      if (inFs.length) {
        inFs.sort((x, y) => y.area - x.area);
        return inFs[0].v;
      }
    }

    const nonPreview = candidates.filter(c => !c.isPreview);
    // Hover previews are never the target when any normal video is visible.
    let pool = nonPreview.length ? nonPreview : candidates;
    if (nonPreview.length === 0 && isWatchPage()) return null;

    const watch = isWatchPage();
    let best = null;
    let bestScore = -Infinity;
    for (const c of pool) {
      const v = c.v;
      let score = c.area / (vw * vh) * 1000;
      if (c.isMain) score += watch ? 2000 : 300;
      if (v.duration > 30) score += 80;
      if (!v.muted) score += 120;
      if (!v.paused && !v.ended) score += 20;
      if (v.readyState >= 1) score += 10;
      if (v === lockedVideo) score += 60;

      // A small muted preview loses to any substantially larger video.
      const coveredByLarger = pool.some(o => o !== c && o.area >= c.area * 1.8);
      if (v.muted && coveredByLarger && !c.isMain) score -= 400;
      if (c.isPreview) score -= 5000;

      if (score > bestScore) {
        bestScore = score;
        best = v;
      }
    }
    lockedVideo = best;
    return best;
  }

  function isActuallyVisible(el) {
    // Walk ancestors: a menu hidden by a parent (display:none / visibility / opacity 0) is not open.
    let node = el;
    while (node && node.nodeType === 1) {
      const s = getComputedStyle(node);
      if (s.display === "none" || s.visibility === "hidden" || parseFloat(s.opacity) <= 0.05) return false;
      node = node.parentElement;
    }
    return true;
  }

  function hasBlockingPopupMenu() {
    // NOTE: never test .ytp-popup-container here. On YouTube it is an always-present wrapper that can
    // have non-zero size while no menu is open, which would permanently disable video gestures.
    const menus = document.querySelectorAll(POPUP_MENU_SELECTOR);
    for (const m of menus) {
      if (m.getAttribute("aria-hidden") === "true") continue;
      if (!isActuallyVisible(m)) continue;
      const r = m.getBoundingClientRect();
      if (r.width > 40 && r.height > 40 && m.querySelector("*")) return true;
    }
    return false;
  }

  function buildState() {
    const v = pickPrimaryVideo();
    const vp = getViewportMetrics();
    const vw = vp.width;
    const vh = vp.height;
    const isFs = Boolean(document.fullscreenElement || document.webkitFullscreenElement);

    if (!v || hasBlockingPopupMenu()) {
      return {
        type: "videoState",
        hasActiveVideo: false,
        left: 0,
        top: 0,
        right: 0,
        bottom: 0,
        currentTimeSec: 0,
        durationSec: 0,
        isFullscreen: isFs,
        paused: true,
        muted: false
      };
    }

    const r = v.getBoundingClientRect();
    const vl = r.left - vp.offsetLeft;
    const vt = r.top - vp.offsetTop;
    const vr = r.right - vp.offsetLeft;
    const vb = r.bottom - vp.offsetTop;
    const left = Math.max(0, vl) / vw;
    const top = Math.max(0, vt) / vh;
    const right = Math.min(vw, vr) / vw;
    const safeBottomPx = Math.max(vt + 40, Math.min(vh, vb) - CONTROL_BAR_EXCLUDE_PX);
    const bottom = Math.max(0, Math.min(vh, safeBottomPx)) / vh;
    const duration = Number.isFinite(v.duration) && v.duration > 0 ? v.duration : 0;

    return {
      type: "videoState",
      hasActiveVideo: right > left && bottom > top,
      left,
      top,
      right,
      bottom,
      currentTimeSec: Number.isFinite(v.currentTime) ? v.currentTime : 0,
      durationSec: duration,
      isFullscreen: isFs,
      paused: Boolean(v.paused),
      muted: Boolean(v.muted)
    };
  }

  function postState(force = false) {
    discoverShadowRoots();
    if (!port) return;
    const state = buildState();
    if (IS_SUBFRAME) {
      if (!framePlacement) {
        state.hasActiveVideo = false;
      } else if (state.hasActiveVideo) {
        const f = framePlacement;
        const mapX = x => Math.max(0, Math.min(1, f.left + x * f.width));
        const mapY = y => Math.max(0, Math.min(1, f.top + y * f.height));
        state.left = mapX(state.left);
        state.right = mapX(state.right);
        state.top = mapY(state.top);
        state.bottom = mapY(state.bottom);
        state.hasActiveVideo = state.right > state.left && state.bottom > state.top;
      }
    }
    const json = JSON.stringify(state);
    if (!force && json === lastPayloadJson) return;
    lastPayloadJson = json;
    try {
      port.postMessage(state);
    } catch (_) {
      port = null;
      scheduleReconnect();
    }
  }

  const FS_BUTTON_SELECTOR =
    ".ytp-fullscreen-button, .bpx-player-ctrl-full, .btnFullscreen, [data-testid='fullscreen-button']";

  function inFullscreen() {
    return Boolean(document.fullscreenElement || document.webkitFullscreenElement);
  }

  function reportFullscreen(stage, method, error) {
    const msg = {
      type: "fullscreenResult",
      stage,
      method: method || "",
      isFullscreen: inFullscreen(),
      userActive: navigator.userActivation ? Boolean(navigator.userActivation.isActive) : null,
      error: error ? String(error && (error.name ? error.name + ": " + error.message : error)) : ""
    };
    if (error) console.error("[JmanVideoGestures] fullscreen", msg);
    try {
      if (port) port.postMessage(msg);
    } catch (err) {
      console.error("[JmanVideoGestures] fullscreen report failed", err);
    }
  }

  function findFullscreenButton(v) {
    const scope = v && v.closest("#movie_player, ytm-player, .html5-video-player, .bpx-player-container, .video-js");
    const local = scope ? Array.from(scope.querySelectorAll(FS_BUTTON_SELECTOR)) : [];
    const all = Array.from(document.querySelectorAll(FS_BUTTON_SELECTOR))
      .filter(btn => !btn.closest(PREVIEW_SELECTOR));
    const buttons = local.concat(all.filter(btn => !local.includes(btn)));
    return buttons.find(btn => btn.offsetWidth > 0 || btn.offsetHeight > 0 || btn.getClientRects().length > 0)
      || local[0] || null;
  }

  function exitFullscreen() {
    if (!inFullscreen()) {
      reportFullscreen("already-exited", "none");
      postState(true);
      return;
    }
    const btn = findFullscreenButton(pickPrimaryVideo());
    const fallback = () => {
      if (inFullscreen() && btn) btn.click();
    };
    try {
      const exit = document.exitFullscreen || document.webkitExitFullscreen;
      if (exit) {
        const result = exit.call(document);
        if (result && result.catch) result.catch(fallback);
      } else {
        fallback();
      }
    } catch (err) {
      reportFullscreen("exit-error", "exitFullscreen", err);
      fallback();
    }
    setTimeout(() => {
      reportFullscreen("exit-result", "exitFullscreen");
      postState(true);
    }, 350);
  }

  async function requestElementFullscreen(el) {
    const req = el.requestFullscreen || el.webkitRequestFullscreen;
    if (!req) throw new Error("requestFullscreen unavailable");
    await req.call(el);
  }

  const delay = ms => new Promise(resolve => setTimeout(resolve, ms));

  async function enterFullscreen() {
    if (inFullscreen()) {
      postState(true);
      return;
    }
    const v = pickPrimaryVideo();
    if (!v) {
      reportFullscreen("failed", "none", "no primary video");
      return;
    }
    // On YouTube, a synthetic click on .ytp-fullscreen-button did not enter fullscreen
    // when triggered by a native message. Fullscreen the whole YouTube player container
    // immediately instead, which keeps YouTube's controls and uses the first pinch's activation.
    const youtubePlayer = v.closest("#movie_player, .html5-video-player");
    const host = location.hostname;
    const isYoutube = host === "youtube.com" || host.endsWith(".youtube.com");
    const btn = isYoutube && youtubePlayer ? null : findFullscreenButton(v);
    let method = "none";
    let lastError = null;
    reportFullscreen("enter-start", btn ? "player-button" : "container.requestFullscreen");

    // Click synchronously, reusing transient activation from the first pinch passed to the page.
    if (btn) {
      try {
        method = "player-button";
        btn.click();
      } catch (err) {
        lastError = err;
      }
      // YouTube can take about 500 ms to enter fullscreen; give its own button time
      // before issuing a second request for the container.
      for (let waited = 0; waited < 1200 && !inFullscreen(); waited += 100) {
        await delay(100);
      }
      if (inFullscreen()) {
        reportFullscreen("enter-result", method);
        postState(true);
        return;
      }
    }

    const container = v.closest(".html5-video-player, .bpx-player-container, .video-js");
    const targets = container && container !== v ? [container, v] : [v];
    for (const target of targets) {
      if (inFullscreen()) break;
      method = target === v ? "video.requestFullscreen" : "container.requestFullscreen";
      try {
        await requestElementFullscreen(target);
      } catch (err) {
        lastError = err;
        reportFullscreen("enter-error", method, err);
      }
      await delay(150);
    }
    reportFullscreen(inFullscreen() ? "enter-result" : "failed", method, inFullscreen() ? null : lastError);
    postState(true);
  }

  let fullscreenTransition = null;
  function toggleFullscreen(desired) {
    const want = typeof desired === "boolean" ? desired : !inFullscreen();
    if (!want) {
      exitFullscreen();
      return;
    }
    if (fullscreenTransition) return;
    fullscreenTransition = enterFullscreen()
      .catch(err => reportFullscreen("failed", "enter", err))
      .finally(() => { fullscreenTransition = null; });
  }

  function handleCommand(msg) {
    if (!msg || typeof msg !== "object") return;
    if (typeof msg.cmd === "string" && msg.cmd.startsWith("seekHud")) {
      handlePageHudCommand(msg);
      return;
    }
    if (msg.cmd === "videoGuard") {
      handleGuardCommand(msg);
      return;
    }
    const v = pickPrimaryVideo();
    switch (msg.cmd) {
      case "queryState":
        postState(true);
        break;
      case "seekTo":
        if (v && typeof msg.targetSec === "number" && Number.isFinite(msg.targetSec)) {
          const dur = Number.isFinite(v.duration) && v.duration > 0 ? v.duration : Number.MAX_SAFE_INTEGER;
          v.currentTime = Math.max(0, Math.min(dur, msg.targetSec));
          postState(true);
        }
        break;
      case "unmute":
        if (v) {
          if (v.muted) v.muted = false;
          if (v.volume < 0.5) v.volume = 1.0;
          postState(true);
        }
        break;
      case "toggleFullscreen":
        toggleFullscreen(typeof msg.fullscreen === "boolean" ? msg.fullscreen : undefined);
        break;
    }
  }

  function connect() {
    if (port) return;
    if (IS_SUBFRAME) {
      discoverShadowRoots();
      if (!allVideos().length) {
        const wait = setInterval(() => {
          if (port) { clearInterval(wait); return; }
          discoverShadowRoots();
          if (allVideos().length) {
            clearInterval(wait);
            requestFramePlacement();
            connect();
          }
        }, 1000);
        return;
      }
    }
    try {
      port = browser.runtime.connectNative(APP_NAME);
      port.onMessage.addListener(handleCommand);
      port.onDisconnect.addListener(() => {
        port = null;
        scheduleReconnect();
      });
      postState(true);
    } catch (err) {
      console.error("[JmanVideoGestures] connectNative failed", err);
      port = null;
      scheduleReconnect();
    }
  }

  function scheduleReconnect() {
    if (reconnectTimer) return;
    reconnectTimer = setTimeout(() => {
      reconnectTimer = null;
      connect();
    }, 1500);
  }

  connect();
  setInterval(() => postState(false), 400);
  window.addEventListener("resize", () => postState(true), { passive: true });
  window.addEventListener("scroll", () => postState(false), { passive: true });
  if (window.visualViewport) {
    window.visualViewport.addEventListener("resize", () => postState(true), { passive: true });
    window.visualViewport.addEventListener("scroll", () => postState(false), { passive: true });
  }
  document.addEventListener("fullscreenchange", () => postState(true), { passive: true });
  document.addEventListener("play", () => postState(true), true);
  document.addEventListener("pause", () => postState(true), true);
  document.addEventListener("loadedmetadata", () => postState(true), true);
  document.addEventListener("DOMContentLoaded", () => postState(true), { passive: true });
  // SPA navigations (YouTube / Bilibili) swap the <video> without a full reload.
  window.addEventListener("yt-navigate-finish", () => {
    postState(true);
    setTimeout(() => postState(true), 600);
  }, { passive: true });
  window.addEventListener("popstate", () => setTimeout(() => postState(true), 300), { passive: true });
  let lastTimeUpdatePost = 0;
  document.addEventListener("timeupdate", () => {
    const now = Date.now();
    if (now - lastTimeUpdatePost < 500) return;
    lastTimeUpdatePost = now;
    postState(false);
  }, true);

  // ===== In-page seek HUD (v1.2.3) =====
  // Rendered by Gecko itself, inside the same surface as the webpage and video.
  let pageHud = null;
  let pageHudHideTimer = null;
  let pageHudRemoveTimer = null;
  let nativeGestureHud = false;

  function hudSet(el, props) {
    for (const [k, val] of Object.entries(props)) el.style.setProperty(k, val, "important");
  }

  function hudTime(sec) {
    const n = Math.max(0, Math.round(Number.isFinite(Number(sec)) ? Number(sec) : 0));
    const h = Math.floor(n / 3600);
    const m = Math.floor((n % 3600) / 60);
    const s = n % 60;
    const pad = x => String(x).padStart(2, "0");
    return h > 0 ? h + ":" + pad(m) + ":" + pad(s) : pad(m) + ":" + pad(s);
  }

  function removePageHud() {
    clearTimeout(pageHudHideTimer);
    clearTimeout(pageHudRemoveTimer);
    pageHudHideTimer = null;
    pageHudRemoveTimer = null;
    if (pageHud) {
      try { if (pageHud.host.hidePopover && pageHud.host.matches(":popover-open")) pageHud.host.hidePopover(); } catch (_) {}
      pageHud.host.remove();
      pageHud = null;
    }
  }

  function mountPageHud(host) {
    const fs = document.fullscreenElement || document.webkitFullscreenElement || document.mozFullScreenElement || null;
    let parent = fs || document.documentElement || document.body;
    const bareMedia = fs && (fs.tagName === "VIDEO" || fs.tagName === "IFRAME" || fs.tagName === "CANVAS");
    if (bareMedia) parent = fs.parentElement || document.documentElement;
    if (!parent) return false;
    if (fs && fs.shadowRoot && !bareMedia) {
      // A custom player may render only its shadow tree; mount where its content is rendered.
      parent = fs;
    }
    if (host.parentNode !== parent) {
      try { parent.appendChild(host); } catch (_) { return false; }
    }
    if (typeof host.showPopover === "function") {
      try {
        if (!host.hasAttribute("popover")) host.setAttribute("popover", "manual");
        if (!host.matches(":popover-open")) host.showPopover();
      } catch (_) {
        if (bareMedia) return false;
      }
    } else if (bareMedia) {
      return false;
    }
    return true;
  }

  function showPageHud(video, targetSec, durationSec, startSec) {
    if (!Number.isFinite(targetSec)) return false;
    const duration = Number.isFinite(durationSec) && durationSec > 0 ? durationSec : 0;
    const target = duration > 0 ? Math.max(0, Math.min(duration, targetSec)) : Math.max(0, targetSec);
    const delta = target - (Number.isFinite(startSec) ? startSec : target);
    clearTimeout(pageHudHideTimer);
    clearTimeout(pageHudRemoveTimer);
    const first = !pageHud;
    if (!pageHud) {
      const host = document.createElement("div");
      host.setAttribute("data-jman-seek-hud", "");
      host.setAttribute("aria-hidden", "true");
      const root = host.attachShadow ? host.attachShadow({ mode: "closed" }) : host;
      const panel = document.createElement("div");
      const dir = document.createElement("div");
      const time = document.createElement("div");
      const track = document.createElement("div");
      const fill = document.createElement("div");
      hudSet(panel, {
        "box-sizing": "border-box", "display": "block", "width": "100%",
        "padding": "14px 20px 18px", "border-radius": "18px",
        "background": "rgba(12, 18, 30, 0.90)", "border": "1px solid rgba(255,255,255,0.28)",
        "box-shadow": "0 8px 32px rgba(0,0,0,0.45)", "color": "#ffffff",
        "font-family": "-apple-system, BlinkMacSystemFont, 'Noto Sans CJK SC', sans-serif",
        "text-align": "center", "pointer-events": "none", "direction": "ltr",
        "-webkit-backdrop-filter": "blur(12px)", "backdrop-filter": "blur(12px)"
      });
      hudSet(dir, { "font-size": "18px", "line-height": "24px", "font-weight": "600", "color": "#a9dcff", "white-space": "nowrap" });
      hudSet(time, { "font-size": "30px", "line-height": "40px", "font-weight": "700", "color": "#ffffff", "white-space": "nowrap", "font-variant-numeric": "tabular-nums", "margin": "2px 0 10px" });
      hudSet(track, { "display": "block", "height": "7px", "width": "100%", "border-radius": "4px", "background": "rgba(255,255,255,0.25)", "overflow": "hidden" });
      hudSet(fill, { "display": "block", "height": "100%", "width": "0%", "border-radius": "4px", "background": "#63c5ff" });
      track.appendChild(fill);
      panel.appendChild(dir);
      panel.appendChild(time);
      panel.appendChild(track);
      root.appendChild(panel);
      pageHud = { host, panel, dir, time, track, fill };
    }
    const h = pageHud;
    h.video = video;
    const rounded = Math.round(delta);
    h.dir.textContent = (rounded >= 0 ? "⏩ 快进 +" : "⏪ 后退 -") + hudTime(Math.abs(rounded));
    h.time.textContent = hudTime(target) + (duration > 0 ? " / " + hudTime(duration) : "");
    h.track.style.setProperty("display", duration > 0 ? "block" : "none", "important");
    h.fill.style.setProperty("width", (duration > 0 ? (target / duration * 100).toFixed(2) : "0") + "%", "important");

    const vp = getViewportMetrics();
    const fs = document.fullscreenElement || document.webkitFullscreenElement;
    let r = fs && (fs === video || (video && fs.contains(video)) || fs.tagName === "VIDEO")
      ? fs.getBoundingClientRect()
      : (video ? video.getBoundingClientRect() : null);
    if (!r || r.width <= 0 || r.height <= 0) {
      r = { left: vp.offsetLeft, top: vp.offsetTop, right: vp.offsetLeft + vp.width, bottom: vp.offsetTop + vp.height };
    }
    const l = Math.max(vp.offsetLeft, r.left);
    const t = Math.max(vp.offsetTop, r.top);
    const rr = Math.min(vp.offsetLeft + vp.width, r.right);
    const b = Math.min(vp.offsetTop + vp.height, r.bottom);
    const availW = Math.max(120, rr - l);
    const availH = Math.max(80, b - t);
    const hudW = Math.min(360, Math.max(160, availW - 24), Math.max(120, vp.width - 16));
    const small = availH < 220 || hudW < 270;
    h.time.style.setProperty("font-size", small ? "21px" : "30px", "important");
    h.time.style.setProperty("line-height", small ? "28px" : "40px", "important");
    h.dir.style.setProperty("font-size", small ? "14px" : "18px", "important");

    // Use fixed viewport coordinates. Popover puts the HUD in the top layer, above fullscreen content.
    hudSet(h.host, {
      "all": "initial"
    });
    hudSet(h.host, {
      "position": "fixed", "display": "block", "visibility": "visible", "opacity": "1",
      "z-index": "2147483647", "pointer-events": "none", "user-select": "none",
      "box-sizing": "border-box", "width": hudW + "px", "height": "auto",
      "min-width": "0", "min-height": "0", "max-width": "none", "max-height": "none",
      "margin": "0", "padding": "0", "border": "0", "background": "transparent",
      "overflow": "visible", "inset": "auto", "top": "0px", "left": "0px", "right": "auto", "bottom": "auto",
      "transform": "translate(" + Math.round((l + rr) / 2) + "px, " +
        Math.round(t + Math.max(Math.min(availH * 0.30, availH - 80), Math.min(70, availH / 2))) + "px) translate(-50%, -50%)",
      "transition": "none"
    });
    if (!mountPageHud(h.host)) {
      removePageHud();
      return false;
    }
    // Correct for transformed ancestors that become the containing block of fixed elements.
    const actual = h.host.getBoundingClientRect();
    const desiredX = (l + rr) / 2 - hudW / 2;
    const desiredCenterY = t + Math.max(Math.min(availH * 0.30, availH - 80), Math.min(70, availH / 2));
    if (actual.width > 0) {
      const dx = desiredX - actual.left;
      const dy = desiredCenterY - (actual.top + actual.height / 2);
      if (Math.abs(dx) > 2 || Math.abs(dy) > 2) {
        const baseX = Math.round((l + rr) / 2);
        const baseY = Math.round(desiredCenterY);
        h.host.style.setProperty("transform",
          "translate(" + Math.round(baseX + dx) + "px, " + Math.round(baseY + dy) + "px) translate(-50%, -50%)", "important");
      }
    }
    h.last = { targetSec: target, durationSec: duration, startSec };
    if (first) scrubPost({ type: "pageHud", visible: true });
    // Safety timeout in case a release is lost.
    pageHudHideTimer = setTimeout(() => hidePageHud(0), 15000);
    return true;
  }

  function hidePageHud(delayMs = 520) {
    if (!pageHud) return;
    clearTimeout(pageHudHideTimer);
    clearTimeout(pageHudRemoveTimer);
    const current = pageHud;
    pageHudHideTimer = setTimeout(() => {
      if (pageHud !== current) return;
      current.host.style.setProperty("transition", "opacity 150ms ease", "important");
      current.host.style.setProperty("opacity", "0", "important");
      pageHudRemoveTimer = setTimeout(() => {
        if (pageHud === current) removePageHud();
      }, 160);
    }, Math.max(0, delayMs - 160));
  }

  function handlePageHudCommand(msg) {
    switch (msg.cmd) {
      case "seekHud": {
        if (!nativeGestureHud && scrub) {
          scrub = null;
        }
        nativeGestureHud = true;
        const v = lockedVideo && lockedVideo.isConnected ? lockedVideo : pickPrimaryVideo();
        const target = Number(msg.targetSec);
        const delta = Number(msg.deltaSec);
        const ok = showPageHud(v, target, Number(msg.durationSec), target - delta);
        if (!ok) scrubPost({ type: "seekHudFallback", targetSec: target, durationSec: Number(msg.durationSec), deltaSec: delta });
        return true;
      }
      case "seekHudEnd":
        hidePageHud(msg.cancelled ? 220 : 520);
        return true;
      case "seekHudHide":
        nativeGestureHud = false;
        removePageHud();
        return true;
      default:
        return false;
    }
  }

  function onHudFullscreenChange() {
    if (pageHud && pageHud.last) {
      const h = pageHud;
      try { if (h.host.hidePopover && h.host.matches(":popover-open")) h.host.hidePopover(); } catch (_) {}
      if (!showPageHud(h.video, h.last.targetSec, h.last.durationSec, h.last.startSec)) removePageHud();
    }
  }
  document.addEventListener("fullscreenchange", onHudFullscreenChange);
  window.addEventListener("pagehide", () => removePageHud());


  // ===== Video gesture context-menu guard (v1.2.3) =====
  const GUARD_PLAYER_SELECTOR = [
    "#movie_player", "#player-container-id", ".html5-video-player", "ytm-player",
    ".player-container", ".bpx-player-container", ".bpx-player-video-wrap",
    ".bilibili-player", ".video-js", ".dplayer", ".art-video-player", ".xgplayer",
    ".plyr", ".jwplayer", ".mejs__container", ".flowplayer", "media-controller",
    ".html5-video-container", ".ytm-player-controls-container"
  ].join(", ");

  let guardPress = null;
  let guardEndedAt = -1;
  let guardNativeActive = false;
  let guardLastVideo = null;

  function guardNow() { return Date.now(); }

  function containsPoint(r, x, y, pad = 0) {
    return r && r.width > 0 && r.height > 0 &&
      x >= r.left - pad && x <= r.right + pad && y >= r.top - pad && y <= r.bottom + pad;
  }

  // Find the video controlled by the element under the pointer, including unknown custom players.
  function videoForInteraction(ev, pt) {
    const path = eventPath(ev);
    for (const el of path) {
      if (el.tagName === "IFRAME") return null;
      if (el.tagName === "VIDEO") return el;
    }
    const editable = path.some(el => el.tagName === "TEXTAREA" || el.tagName === "SELECT" ||
      el.isContentEditable || (el.tagName === "INPUT" && el.type !== "range"));
    if (editable) return null;

    for (const el of path) {
      if (el === document.body || el === document.documentElement) break;
      const known = matchesSafe(el, GUARD_PLAYER_SELECTOR) || matchesSafe(el, SCRUB_BAR_SELECTOR);
      if (known) {
        const v = findVideoNear(el);
        if (v && (!pt || containsPoint(el.getBoundingClientRect(), pt.x, pt.y, 30) || containsPoint(v.getBoundingClientRect(), pt.x, pt.y, 30))) {
          // Generic sliders must be near their video to count as video controls.
          if (matchesSafe(el, "input[type='range'], [role='slider']") && !matchesSafe(el, GUARD_PLAYER_SELECTOR)) {
            const vr = v.getBoundingClientRect();
            const er = el.getBoundingClientRect();
            const inPlayer = path.some(p => matchesSafe(p, GUARD_PLAYER_SELECTOR));
            if (!inPlayer && !(er.bottom >= vr.top && er.top <= vr.bottom + 80 && er.right > vr.left && er.left < vr.right)) continue;
          }
          return v;
        }
      }
    }

    const videos = allVideos();
    // Unknown player wrappers: descendants overlap the video and the wrapper closely bounds it.
    for (const el of path) {
      if (el === document.body || el === document.documentElement) break;
      for (const v of videos) {
        if (!composedContains(el, v)) continue;
        const er = el.getBoundingClientRect();
        const vr = v.getBoundingClientRect();
        if (vr.width < 160 || vr.height < 90) continue;
        if (er.width <= vr.width + 100 && er.height <= vr.height + 160 &&
            (!pt || containsPoint(er, pt.x, pt.y, 2))) return v;
      }
      if (videos.some(v => composedContains(el, v))) {
        // Reached a larger container; further ancestors are page layout.
        break;
      }
    }

    if (pt) {
      // Overlay elements can sit above a video without being inside the same wrapper.
      const outsideControl = path.some(el => ["A", "BUTTON"].includes(el.tagName));
      for (const v of videos) {
        const vr = v.getBoundingClientRect();
        if (vr.width < 160 || vr.height < 90 || !containsPoint(vr, pt.x, pt.y)) continue;
        if (outsideControl) {
          const link = path.find(el => el.tagName === "A");
          if (link) continue;
        }
        return v;
      }
    }
    return null;
  }

  function explicitSecondary(ev) {
    return (ev.type === "contextmenu" || ev.type === "pointerdown" || ev.type === "mousedown") &&
      ((ev.button === 2 && ev.pointerType !== "touch") || ev.button === 2 || (ev.buttons === 2));
  }

  function markGuardEnd() {
    if ((guardPress && guardPress.video && !guardPress.secondary &&
         (guardPress.dragged || guardPress.longPressed || guardNow() - guardPress.at >= 300)) || guardNativeActive) {
      guardEndedAt = guardNow();
    }
  }

  function guardDown(ev) {
    const secondary = ev.button === 2 || (typeof ev.type === "string" && ev.type === "mousedown" && ev.ctrlKey && /Mac/.test(navigator.platform || ""));
    const pt = eventPoint(ev);
    if (secondary) {
      guardPress = { secondary: true, video: null, x: pt ? pt.x : 0, y: pt ? pt.y : 0, at: guardNow() };
      guardEndedAt = -1;
      guardNativeActive = false;
      return;
    }
    if (ev.isPrimary === false) return;
    const video = videoForInteraction(ev, pt);
    // Merge compatibility events belonging to the same physical press.
    if (guardPress && !guardPress.ended && guardPress.video === video && pt &&
        guardNow() - guardPress.at < 1000 && Math.abs(guardPress.x - pt.x) < 8 && Math.abs(guardPress.y - pt.y) < 8 &&
        guardPress.kind !== ev.type) {
      return;
    }
    guardNativeActive = false;
    nativeGestureHud = false;
    guardEndedAt = -1;
    guardPress = {
      secondary: false, video, x: pt ? pt.x : 0, y: pt ? pt.y : 0,
      at: guardNow(), kind: ev.type, dragged: false, ended: false, longPressed: false
    };
    if (video) guardLastVideo = video;
  }

  function guardMove(ev) {
    if (!guardPress || guardPress.ended || guardPress.secondary || !guardPress.video) return;
    const pt = eventPoint(ev);
    if (pt && Math.hypot(pt.x - guardPress.x, pt.y - guardPress.y) > 4) guardPress.dragged = true;
  }

  function guardUp(ev) {
    if (!guardPress || guardPress.ended) return;
    markGuardEnd();
    guardPress.ended = true;
  }

  function handleGuardCommand(msg) {
    if (msg.cmd === "videoGuard") {
      if (msg.phase === "start") {
        guardNativeActive = true;
        if (guardPress && guardPress.secondary) return true;
        if (!guardPress || guardPress.ended) {
          guardPress = { secondary: false, video: pickPrimaryVideo(), x: 0, y: 0, at: guardNow(), kind: "native", dragged: false, ended: false, longPressed: false };
        } else if (!guardPress.video) {
          guardPress.video = pickPrimaryVideo();
        }
      } else if (msg.phase === "drag") {
        guardNativeActive = true;
        if (guardPress) guardPress.dragged = true;
      } else if (msg.phase === "end") {
        const dragged = guardNativeActive && (msg.dragged || (guardPress && guardPress.dragged));
        if (dragged) guardEndedAt = guardNow();
        guardNativeActive = false;
        nativeGestureHud = false;
        if (guardPress) guardPress.ended = true;
      }
      return true;
    }
    return false;
  }

  function guardContextMenu(ev) {
    const now = guardNow();
    if (guardPress && guardPress.secondary && now - guardPress.at < 3000) return;
    const pt = eventPoint(ev);
    const targetVideo = videoForInteraction(ev, pt);
    let suppress = false;

    if (guardNativeActive) suppress = true;
    else if (guardPress && guardPress.video && !guardPress.ended && now - guardPress.at < 30000) {
      // Primary pinch/touch hold on a video: Gecko may fire long-press before the hand starts moving.
      suppress = true;
      guardPress.longPressed = true;
    } else if (guardEndedAt >= 0 && now - guardEndedAt <= 800 && (targetVideo || (guardPress && guardPress.video))) {
      // A delayed contextmenu after release. Allow an unrelated target outside the player.
      if (targetVideo) suppress = true;
    }

    if (!suppress) return;
    ev.preventDefault();
    ev.stopImmediatePropagation();
    scrubPost({ type: "contextSuppressed" });
  }

  const guardOpts = { capture: true, passive: true };
  window.addEventListener("pointerdown", guardDown, guardOpts);
  window.addEventListener("mousedown", guardDown, guardOpts);
  window.addEventListener("touchstart", guardDown, guardOpts);
  window.addEventListener("pointermove", guardMove, guardOpts);
  window.addEventListener("mousemove", ev => {
    if (guardPress && !guardPress.ended && guardPress.kind === "mousedown") guardMove(ev);
  }, guardOpts);
  window.addEventListener("touchmove", guardMove, guardOpts);
  for (const type of ["pointerup", "mouseup", "touchend", "pointercancel", "touchcancel"]) {
    window.addEventListener(type, guardUp, guardOpts);
  }
  window.addEventListener("contextmenu", guardContextMenu, true);
  // Prevent the browser from turning a held pinch on a video into text/image selection or dragging.
  window.addEventListener("dragstart", ev => {
    if (guardNativeActive || (guardPress && guardPress.video && !guardPress.ended && !guardPress.secondary)) {
      ev.preventDefault();
      ev.stopImmediatePropagation();
    }
  }, true);


  // ---------------------------------------------------------------------------
  // v1.2.2: live drag-seek HUD for webpage progress bars / sliders.
  // The bottom control strip of a <video> is excluded from the native pinch-seek gesture so
  // page controls keep working. Dragging a progress bar there is handled by the page, which
  // often seeks only on release and shows no hint readable in the headset. This observer never
  // calls preventDefault / stopPropagation: it only watches (capture phase, passive) and reports
  // the live target time to the native overlay HUD drawn above GeckoView.
  // ---------------------------------------------------------------------------
  const SCRUB_BAR_SELECTOR = [
    ".ytp-progress-bar-container", ".ytp-progress-bar", ".ytp-scrubber-container", ".ytp-scrubber-button",
    ".ytp-progress-list", ".ytp-chapter-hover-container",
    ".bpx-player-progress", ".bpx-player-progress-wrap", ".bpx-player-progress-area",
    ".bpx-player-progress-schedule", ".bpx-player-progress-thumb", ".bilibili-player-video-progress",
    ".bilibili-player-video-progress-bar",
    ".vjs-progress-control", ".vjs-progress-holder", ".vjs-play-progress",
    ".dplayer-bar-wrap", ".dplayer-bar", ".dplayer-thumb",
    ".art-progress", ".art-control-progress", ".art-control-progress-inner",
    "xg-progress", ".xgplayer-progress", ".xgplayer-progress-outer", ".xgplayer-progress-inner",
    ".plyr__progress", ".plyr__progress__container",
    ".jw-slider-time", ".jw-progress", ".mejs-time-rail", ".mejs-time-total",
    ".fp-timeline", ".html5-progress-bar",
    ".player-controls-progress-bar", ".player-controls-play-progress", ".player-control-progress",
    ".ytm-progress-bar", "ytm-progress-bar", ".progress-bar-container",
    "media-time-range", "media-time-slider", "[data-media-time-range]",
    "[class*='seek-bar']", "[class*='seekbar']", "[class*='seek-slider']",
    "input[type='range']", "[role='slider']"
  ].join(", ");

  const SCRUB_VOLUME_SELECTOR = [
    ".ytp-volume-panel", ".ytp-volume-slider", ".ytp-volume-area",
    ".bpx-player-ctrl-volume", ".bilibili-player-video-btn-volume",
    ".vjs-volume-control", ".vjs-volume-panel", ".vjs-volume-bar",
    ".dplayer-volume", ".art-volume", ".xgplayer-volume", ".xgplayer-slider",
    ".plyr__volume", ".jw-slider-volume", ".mejs-volume-slider", ".mejs-horizontal-volume-slider"
  ].join(", ");

  const SCRUB_DRAG_THRESHOLD_PX = 4;
  const SCRUB_MIN_BAR_WIDTH_PX = 60;

  let scrub = null;

  function scrubPost(msg) {
    if (msg.type === "scrubPreview") {
      if (nativeGestureHud) return;
      if (scrub && showPageHud(scrub.target.video, msg.targetSec, msg.durationSec, msg.startSec)) return;
    } else if (msg.type === "scrubEnd") {
      if (!nativeGestureHud) hidePageHud(msg.cancelled ? 220 : 520);
    }
    if (!port) return;
    try {
      port.postMessage(msg);
    } catch (_) {
      port = null;
      scheduleReconnect();
    }
  }

  function eventPoint(ev) {
    if (ev.touches && ev.touches.length) return { x: ev.touches[0].clientX, y: ev.touches[0].clientY };
    if (ev.changedTouches && ev.changedTouches.length) {
      return { x: ev.changedTouches[0].clientX, y: ev.changedTouches[0].clientY };
    }
    if (typeof ev.clientX === "number") return { x: ev.clientX, y: ev.clientY };
    return null;
  }

  function eventPath(ev) {
    let path = [];
    try {
      if (typeof ev.composedPath === "function") path = ev.composedPath() || [];
    } catch (_) {}
    if (!path.length && ev.target) path = [ev.target];
    return path.filter(n => n && n.nodeType === 1);
  }

  function closestSafe(el, selector) {
    try {
      return el.closest ? el.closest(selector) : null;
    } catch (_) {
      return null;
    }
  }

  function matchesSafe(el, selector) {
    try {
      return Boolean(el.matches && el.matches(selector));
    } catch (_) {
      return false;
    }
  }

  function isVolumeLike(el) {
    if (closestSafe(el, SCRUB_VOLUME_SELECTOR)) return true;
    const label = (
      (el.getAttribute && (el.getAttribute("aria-label") || "")) + " " +
      (typeof el.className === "string" ? el.className : "") + " " +
      ((el.getAttribute && el.getAttribute("title")) || "")
    ).toLowerCase();
    if (/volume|音量|音量调节/.test(label)) return true;
    const orient = el.getAttribute && el.getAttribute("aria-orientation");
    if (orient === "vertical") return true;
    return false;
  }

  function findVideoNear(el) {
    // Walk up from the control, including across shadow roots, to the owning player.
    let node = el;
    for (let depth = 0; node && depth < 40; depth++) {
      if (node.nodeType === 1) {
        if (node.tagName === "VIDEO") return node;
        if (node.querySelector) {
          const vids = Array.from(node.querySelectorAll("video")).filter(v => !v.closest(PREVIEW_SELECTOR));
          if (vids.length) {
            vids.sort((a, b) => {
              const ra = a.getBoundingClientRect(), rb = b.getBoundingClientRect();
              return rb.width * rb.height - ra.width * ra.height;
            });
            return vids[0];
          }
        }
      }
      node = node.parentNode || node.host || null;
    }
    return pickPrimaryVideo();
  }

  function usableDuration(v) {
    if (!v) return 0;
    const d = Number(v.duration);
    return Number.isFinite(d) && d > 0 ? d : 0;
  }

  function detectScrubTarget(ev, pt) {
    const path = eventPath(ev);
    for (const el of path) {
      if (!matchesSafe(el, SCRUB_BAR_SELECTOR)) continue;
      if (isVolumeLike(el)) return null;
      // Prefer the widest progress track ancestor so the thumb/handle maps onto the full bar.
      if (matchesSafe(el, "input[type='range'], [role='slider']")) {
        const near = findVideoNear(el);
        if (!near) continue;
        if (!path.some(n => matchesSafe(n, GUARD_PLAYER_SELECTOR))) {
          const vr = near.getBoundingClientRect();
          const er = el.getBoundingClientRect();
          if (er.bottom < vr.top - 10 || er.top > vr.bottom + 100 || er.right <= vr.left || er.left >= vr.right) continue;
        }
      }
      let bar = el;
      const track = closestSafe(el,
        ".ytp-progress-bar, .bpx-player-progress, .bilibili-player-video-progress, .vjs-progress-holder, " +
        ".dplayer-bar-wrap, .art-control-progress-inner, .xgplayer-progress-outer, .plyr__progress__container, " +
        ".jw-slider-time, .mejs-time-total");
      if (track) bar = track;
      let rect = bar.getBoundingClientRect();
      if (rect.height > rect.width * 1.2) return null; // vertical slider
      if (rect.width < SCRUB_MIN_BAR_WIDTH_PX) {
        const parent = bar.parentElement;
        if (parent && parent.getBoundingClientRect().width >= SCRUB_MIN_BAR_WIDTH_PX) {
          bar = parent;
          rect = bar.getBoundingClientRect();
        } else {
          return null;
        }
      }
      const video = findVideoNear(bar);
      if (!video) return null;
      return { kind: "bar", bar, rect, video };
    }

    if (path.some(el => el !== document.body && el !== document.documentElement &&
        (matchesSafe(el, SCRUB_VOLUME_SELECTOR) ||
         /volume|音量/i.test((typeof el.className === "string" ? el.className : "") + " " +
                            ((el.getAttribute && el.getAttribute("aria-label")) || ""))))) return null;

    // Native <video controls> (closed shadow DOM): the event target is the <video> itself.
    // Treat a press in the bottom control strip as a potential scrub of the native timeline.
    const videoEl = path.find(el => el.tagName === "VIDEO");
    if (videoEl && videoEl.controls && pt) {
      const r = videoEl.getBoundingClientRect();
      const strip = Math.min(64, Math.max(36, r.height * 0.16));
      if (pt.y >= r.bottom - strip && pt.y <= r.bottom + 2 && pt.x >= r.left && pt.x <= r.right && r.width >= 200) {
        // Native controls lay out: play | timeline | time | mute | fullscreen. Approximate the timeline span.
        const insetLeft = Math.min(56, r.width * 0.08);
        const insetRight = Math.min(150, r.width * 0.2);
        const rect = { left: r.left + insetLeft, width: Math.max(40, r.width - insetLeft - insetRight) };
        return { kind: "native", bar: videoEl, rect, video: videoEl };
      }
    }

    // Unknown custom players: horizontal drags in the bottom control area act on the timeline.
    if (pt) {
      if (path.some(el => el.tagName === "A" || el.tagName === "TEXTAREA" ||
          (el.tagName === "INPUT" && el.type !== "range") || el.isContentEditable)) return null;
      for (const v of allVideos()) {
        const r = v.getBoundingClientRect();
        if (r.width < 160 || r.height < 90) continue;
        if (v.closest && v.closest(PREVIEW_SELECTOR)) continue;
        let bottom = r.bottom;
        for (const el of path) {
          if (el === document.body || el === document.documentElement) break;
          if (matchesSafe(el, GUARD_PLAYER_SELECTOR) || composedContains(el, v)) {
            const er = el.getBoundingClientRect();
            if (er.width >= r.width - 4 && er.width <= r.width + 100 &&
                er.bottom >= r.bottom && er.bottom <= r.bottom + 100) {
              bottom = er.bottom;
              break;
            }
          }
        }
        const strip = Math.min(100, Math.max(30, r.height * 0.28));
        if (pt.x >= r.left && pt.x <= r.right && pt.y >= bottom - strip && pt.y <= bottom + 2) {
          let track = null;
          for (const el of path) {
            if (el === document.body || el === document.documentElement || el === v) break;
            const er = el.getBoundingClientRect();
            if (er.width >= r.width * 0.5 && er.width <= r.width + 8 && er.height > 0 && er.height <= 40) {
              track = el;
              break;
            }
          }
          const rect = track ? track.getBoundingClientRect() : { left: r.left, width: r.width };
          return { kind: "generic", bar: track || v, rect, video: v };
        }
      }
    }
    return null;
  }

  function fractionForX(rect, x) {
    if (!rect || !(rect.width > 0)) return 0;
    return Math.max(0, Math.min(1, (x - rect.left) / rect.width));
  }

  function onScrubDown(ev) {
    if (ev.type === "mousedown" && ev.button !== 0) return;
    if (ev.isPrimary === false) return;
    const pt = eventPoint(ev);
    if (!pt) return;
    if (scrub && !scrub.active && !scrub.events.has(ev.type) &&
        Date.now() - scrub.at < 1500 &&
        Math.abs(scrub.startX - pt.x) < 10 && Math.abs(scrub.startY - pt.y) < 10) {
      scrub.events.add(ev.type);
      return;
    }
    if (scrub) {
      // A new press while a stale session exists: close the stale one quietly.
      endScrub(true);
    }
    const target = detectScrubTarget(ev, pt);
    if (!target) return;
    const v = target.video;
    scrub = {
      target,
      startX: pt.x,
      startY: pt.y,
      lastX: pt.x,
      startSec: Number.isFinite(v.currentTime) ? v.currentTime : 0,
      active: false,
      kind: ev.type,
      events: new Set([ev.type]),
      at: Date.now(),
    };
  }

  function refreshRect() {
    if (!scrub) return;
    const t = scrub.target;
    if (t.kind === "bar" && t.bar.isConnected) {
      const r = t.bar.getBoundingClientRect();
      if (r.width >= SCRUB_MIN_BAR_WIDTH_PX) t.rect = r;
    }
  }

  function onScrubMove(ev) {
    if (!scrub) return;
    const pt = eventPoint(ev);
    if (!pt) return;
    if (nativeGestureHud) return;
    scrub.lastX = pt.x;
    if (!scrub.active) {
      const dx = Math.abs(pt.x - scrub.startX);
      const dy = Math.abs(pt.y - scrub.startY);
      if (scrub.target.kind === "generic" && dy > 8 && dy > dx * 1.25) {
        endScrub(true);
        return;
      }
      if (dx < SCRUB_DRAG_THRESHOLD_PX) return;
      if (scrub.target.kind === "generic" && dx < dy) return;
      scrub.active = true;
    }
    refreshRect();
    const v = scrub.target.video;
    const duration = usableDuration(v);
    const frac = fractionForX(scrub.target.rect, pt.x);
    let target;
    if (duration > 0) {
      target = frac * duration;
    } else if (v && Number.isFinite(v.currentTime) && Math.abs(v.currentTime - scrub.startSec) > 0.01) {
      target = v.currentTime;
    } else {
      return;
    }
    scrubPost({
      type: "scrubPreview",
      targetSec: target,
      durationSec: duration,
      startSec: scrub.startSec,
      deltaSec: target - scrub.startSec,
    });
  }

  function endScrub(cancelled) {
    if (!scrub) return;
    const wasActive = scrub.active;
    scrub = null;
    if (wasActive) scrubPost({ type: "scrubEnd", cancelled: Boolean(cancelled) });
  }

  const scrubOpts = { capture: true, passive: true };
  window.addEventListener("pointerdown", onScrubDown, scrubOpts);
  window.addEventListener("mousedown", onScrubDown, scrubOpts);
  window.addEventListener("touchstart", onScrubDown, scrubOpts);
  window.addEventListener("pointermove", onScrubMove, scrubOpts);
  window.addEventListener("mousemove", onScrubMove, scrubOpts);
  window.addEventListener("touchmove", onScrubMove, scrubOpts);
  window.addEventListener("pointerup", () => endScrub(false), scrubOpts);
  window.addEventListener("mouseup", () => endScrub(false), scrubOpts);
  window.addEventListener("touchend", () => endScrub(false), scrubOpts);
  window.addEventListener("pointercancel", () => endScrub(true), scrubOpts);
  window.addEventListener("touchcancel", () => endScrub(true), scrubOpts);
  window.addEventListener("blur", () => endScrub(true), scrubOpts);
  // Range inputs that update live while dragged.
  window.addEventListener("input", ev => {
    if (!scrub || !scrub.active) return;
    const el = ev.target;
    if (el && el.tagName === "INPUT" && el.type === "range") onScrubMoveFromRange();
  }, scrubOpts);

  for (const type of ["seeking", "timeupdate"]) {
    document.addEventListener(type, ev => {
      if (!scrub || !scrub.active || nativeGestureHud) return;
      const path = typeof ev.composedPath === "function" ? ev.composedPath() : [];
      if (ev.target !== scrub.target.video && !path.includes(scrub.target.video)) return;
      const v = scrub.target.video;
      const duration = usableDuration(v);
      if (!(duration > 0)) return;
      let target = fractionForX(scrub.target.rect, scrub.lastX) * duration;
      if (scrub.target.kind === "native" && type === "seeking" && Number.isFinite(v.currentTime)) {
        target = v.currentTime;
        scrub.nativeActual = true;
      } else if (scrub.target.kind === "native" && scrub.nativeActual) {
        return;
      }
      scrubPost({ type: "scrubPreview", targetSec: target, durationSec: duration,
        startSec: scrub.startSec, deltaSec: target - scrub.startSec });
    }, true);
  }

  function onScrubMoveFromRange() {
    if (!scrub) return;
    refreshRect();
    const v = scrub.target.video;
    const duration = usableDuration(v);
    if (!(duration > 0)) return;
    const frac = fractionForX(scrub.target.rect, scrub.lastX);
    const target = frac * duration;
    scrubPost({
      type: "scrubPreview",
      targetSec: target,
      durationSec: duration,
      startSec: scrub.startSec,
      deltaSec: target - scrub.startSec,
    });
  }

})();
