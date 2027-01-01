(() => {
  "use strict";
  const MENU = ".ytp-panel-menu, .ytp-panel, .ytp-settings-menu, .ytp-popup-container, ytm-menu-popup-renderer, yt-sheet-view-model, .ytp-contextmenu";
  let drag = null;
  let suppressClickUntil = 0;

  function addStyle() {
    const root = document.head || document.documentElement;
    if (!root || document.getElementById("jmbrowser-youtube-scroll")) return;
    const style = document.createElement("style");
    style.id = "jmbrowser-youtube-scroll";
    style.textContent = ".ytp-panel-menu { touch-action: pan-y !important; overscroll-behavior-y: contain; -webkit-overflow-scrolling: touch; }";
    root.appendChild(style);
  }
  if (document.documentElement) addStyle();
  else document.addEventListener("DOMContentLoaded", addStyle, { once: true });

  function candidates(event) {
    const path = event.composedPath ? event.composedPath() : [];
    const elements = path.filter(n => n instanceof Element);
    if (!elements.length && event.target instanceof Element) {
      for (let n = event.target; n; n = n.parentElement) elements.push(n);
    }
    return elements;
  }

  function findScroller(event, horizontal = false) {
    const elements = candidates(event);
    if (!elements.some(el => el.matches(MENU))) return null;
    for (const el of elements) {
      if (el === document.body || el === document.documentElement) break;
      const overflow = getComputedStyle(el);
      if (!horizontal && el.scrollHeight > el.clientHeight + 1 &&
          (/(auto|scroll|overlay)/.test(overflow.overflowY) || el.matches(".ytp-panel-menu"))) return el;
      if (horizontal && el.scrollWidth > el.clientWidth + 1 &&
          /(auto|scroll|overlay)/.test(overflow.overflowX)) return el;
      if (el.matches(".ytp-settings-menu, .ytp-popup-container")) break;
    }
    return null;
  }

  window.addEventListener("touchstart", event => {
    drag = null;
    if (event.touches.length !== 1) return;
    const t = event.touches[0];
    const y = findScroller(event, false);
    const x = findScroller(event, true);
    if (!y && !x) return;
    drag = {
      y, x, axis: null,
      startX: t.clientX, startY: t.clientY,
      top: y ? y.scrollTop : 0,
      left: x ? x.scrollLeft : 0,
      moved: false
    };
  }, { capture: true, passive: true });

  window.addEventListener("touchmove", event => {
    if (!drag) return;
    if (event.touches.length !== 1) { drag = null; return; }
    const t = event.touches[0];
    const dx = drag.startX - t.clientX;
    const dy = drag.startY - t.clientY;
    if (!drag.moved) {
      if (Math.abs(dx) < 6 && Math.abs(dy) < 6) return;
      drag.axis = Math.abs(dy) >= Math.abs(dx) ? "y" : "x";
      drag.moved = true;
    }
    if (drag.axis === "y" && drag.y) {
      drag.y.scrollTop = drag.top + dy;
    } else if (drag.axis === "x" && drag.x) {
      drag.x.scrollLeft = drag.left + dx;
    } else {
      return;
    }
    if (event.cancelable) event.preventDefault();
    event.stopPropagation();
  }, { capture: true, passive: false });

  function end() {
    if (drag && drag.moved) suppressClickUntil = Date.now() + 500;
    drag = null;
  }
  window.addEventListener("touchend", end, { capture: true, passive: true });
  window.addEventListener("touchcancel", end, { capture: true, passive: true });
  window.addEventListener("click", event => {
    if (Date.now() < suppressClickUntil) {
      const el = event.target;
      if (el instanceof Element && el.closest(MENU)) {
        suppressClickUntil = 0;
        event.preventDefault();
        event.stopImmediatePropagation();
      }
    }
  }, true);
})();
