/** rikkaST Unit 6 + Dim 8 + Route 1 anti-flicker: panel-lite-bootstrap.js (<25KB) */
(() => {
  'use strict';
  const root = typeof window !== 'undefined' ? window : globalThis;
  root.__RIKKA_PANEL_MODE__ = true;
  root.__RIKKA_PANEL_LITE__ = true;

  let offscreenPaused = false;
  const pausedRafMap = new Map();
  let nextPausedRafId = -1;
  const quiescentPendingEvents = new Set();

  const origRaf = root.requestAnimationFrame ? root.requestAnimationFrame.bind(root) : null;
  const origCancelRaf = root.cancelAnimationFrame ? root.cancelAnimationFrame.bind(root) : null;
  if (origRaf && !root.__rikkaRafWrapped) {
    root.__rikkaRafWrapped = true;
    root.requestAnimationFrame = (cb) => {
      if (offscreenPaused) {
        const id = nextPausedRafId--;
        pausedRafMap.set(id, cb);
        return id;
      }
      return origRaf(cb);
    };
    if (origCancelRaf) {
      root.cancelAnimationFrame = (id) => {
        if (typeof id === 'number' && id < 0) { pausedRafMap.delete(id); return; }
        return origCancelRaf(id);
      };
    }
  }

  const origSetInterval = root.setInterval ? root.setInterval.bind(root) : null;
  if (origSetInterval && !root.__rikkaIntervalQuiescentWrapped) {
    root.__rikkaIntervalQuiescentWrapped = true;
    root.setInterval = (fn, delay, ...args) => {
      if (typeof fn === 'function') {
        return origSetInterval(() => { if (!offscreenPaused) return fn(...args); }, delay);
      }
      return origSetInterval(fn, delay, ...args);
    };
  }

  root.__rikkaQueueQuiescentEvent = (evName) => {
    if (offscreenPaused && evName) { quiescentPendingEvents.add(String(evName)); return true; }
    return false;
  };

  root.__rikkaPauseOffscreen = () => {
    try {
      offscreenPaused = true;
      root.__rikkaIsQuiescent = true;
      if (document.documentElement) document.documentElement.classList.add('rikka-quiescent');
    } catch (_) {}
  };

  root.__rikkaResumeOffscreen = () => {
    try {
      offscreenPaused = false;
      root.__rikkaIsQuiescent = false;
      if (document.documentElement) document.documentElement.classList.remove('rikka-quiescent');
      if (origRaf && pausedRafMap.size > 0) {
        const pending = Array.from(pausedRafMap.values());
        pausedRafMap.clear();
        pending.forEach((cb) => { try { origRaf(cb); } catch (_) {} });
      }
      if (quiescentPendingEvents.size > 0) {
        const list = Array.from(quiescentPendingEvents);
        quiescentPendingEvents.clear();
        for (const ev of list) { try { root.dispatchEvent(new Event(ev)); } catch (_) {} }
      }
      try { root.dispatchEvent(new Event('rikka-quiescent-resumed')); } catch (_) {}
    } catch (_) {}
  };

  root.__rikkaSetGpuReduction = (enabled) => {
    try {
      const existing = document.getElementById('rikka-gpu-reduction');
      if (enabled && !existing) {
        const st = document.createElement('style');
        st.id = 'rikka-gpu-reduction';
        st.textContent = '*,*::before,*::after{backdrop-filter:none !important;-webkit-backdrop-filter:none !important;box-shadow:none !important;text-shadow:none !important;filter:none !important;}';
        (document.head || document.documentElement).appendChild(st);
      } else if (!enabled && existing && existing.parentNode) {
        existing.parentNode.removeChild(existing);
      }
    } catch (_) {}
  };

  let heightTransitionDisabled = false;
  root.__rikkaSetHeightTransitionDisabled = (enabled) => {
    heightTransitionDisabled = !!enabled;
  };
  let lastReportedHeight = 0, lastMountedHtml = '', resizeObserver = null, mutationObserver = null;
  const activeHeightTransitions = new Set();
  let transitionFallbackTimer = null;
  const HEIGHT_TRANSITION_PROPS = /^(?:height|max-height|min-height|padding|padding-top|padding-bottom|margin|margin-top|margin-bottom|grid-template-rows|flex-basis|all)$/i;
  const getScope = () => document.getElementById('rikka-panel-root') || document.body;

  function parseMaxTransitionMs(el) {
    try {
      const cs = root.getComputedStyle ? root.getComputedStyle(el) : null;
      if (!cs) return 600;
      const durs = String(cs.transitionDuration || '0s').split(',').map((s) => parseFloat(s) * (s.trim().endsWith('ms') ? 1 : 1000) || 0);
      const dels = String(cs.transitionDelay || '0s').split(',').map((s) => parseFloat(s) * (s.trim().endsWith('ms') ? 1 : 1000) || 0);
      let maxMs = 0;
      for (let i = 0; i < Math.max(durs.length, dels.length); i++) {
        maxMs = Math.max(maxMs, (durs[i] || 0) + (dels[i] || 0));
      }
      return Math.min(Math.max(maxMs, 150), 1500);
    } catch (_) { return 600; }
  }

  function measureHeight() {
    try {
      const c = getScope();
      const bodyCs = document.body && root.getComputedStyle ? root.getComputedStyle(document.body) : null;
      const bodyPad = bodyCs ? ((parseFloat(bodyCs.paddingTop) || 0) + (parseFloat(bodyCs.paddingBottom) || 0)) : 0;
      const scopeH = c ? (c.scrollHeight || 0) + bodyPad : 0;
      const h = Math.ceil(Math.max(scopeH, document.body ? document.body.scrollHeight : 0, document.documentElement ? document.documentElement.scrollHeight : 0));
      return h > 0 ? h : 0;
    } catch (_) { return 0; }
  }

  function predictTransitionTargetHeight(el, prop) {
    const curPanelH = measureHeight();
    try {
      if (prop === 'max-height' || prop === 'height' || prop === 'all') {
        const curRect = el.getBoundingClientRect ? el.getBoundingClientRect() : null;
        const curElH = curRect ? curRect.height : 0;
        let targetElH = -1;
        if (el.getAnimations) {
          for (const anim of el.getAnimations()) {
            const p = anim && anim.transitionProperty ? String(anim.transitionProperty).toLowerCase() : '';
            if ((p === 'max-height' || p === 'height') && anim.effect && typeof anim.effect.getKeyframes === 'function') {
              const kfs = anim.effect.getKeyframes();
              if (kfs && kfs.length >= 2) {
                const rawEnd = kfs[kfs.length - 1][p === 'max-height' ? 'maxHeight' : 'height'];
                const parsed = parseFloat(rawEnd);
                if (isFinite(parsed) && String(rawEnd).endsWith('px')) {
                  targetElH = p === 'max-height' ? Math.min(parsed, el.scrollHeight || parsed) : parsed;
                }
              }
            }
          }
        }
        if (targetElH < 0 && el.style) {
          const rawMax = el.style.maxHeight;
          const parsedMax = parseFloat(rawMax);
          if (isFinite(parsedMax) && String(rawMax).trim().endsWith('px')) {
            targetElH = Math.min(parsedMax, el.scrollHeight || parsedMax);
          }
        }
        if (targetElH > curElH + 1) {
          return Math.ceil(curPanelH + (targetElH - curElH));
        }
      }
    } catch (_) {}
    return curPanelH;
  }

  function reportHeightIfChanged(force, overrideH) {
    if (offscreenPaused && !force) return;
    if (!force && activeHeightTransitions.size > 0) return;
    const h = typeof overrideH === 'number' && overrideH > 0 ? Math.ceil(overrideH) : measureHeight();
    if (h > 0 && (force || Math.abs(h - lastReportedHeight) > 4)) {
      lastReportedHeight = h;
      try { if (root.RikkaPanel && typeof root.RikkaPanel.panelResize === 'function') root.RikkaPanel.panelResize(h); } catch (_) {}
    }
  }

  function scheduleTransitionSettle(ms) {
    if (transitionFallbackTimer) clearTimeout(transitionFallbackTimer);
    transitionFallbackTimer = setTimeout(() => {
      transitionFallbackTimer = null;
      activeHeightTransitions.clear();
      reportHeightIfChanged(false);
    }, ms);
  }

  try {
    document.addEventListener('transitionrun', (ev) => {
      const target = ev && ev.target;
      const prop = ev && ev.propertyName ? String(ev.propertyName) : '';
      if (!target || !HEIGHT_TRANSITION_PROPS.test(prop)) return;
      const sc = getScope();
      if (sc && !sc.contains(target) && target !== sc) return;
      if (heightTransitionDisabled && typeof target.getAnimations === 'function') {
        let snapped = false;
        for (const anim of target.getAnimations()) {
          const tp = anim && anim.transitionProperty ? String(anim.transitionProperty).toLowerCase() : '';
          if (HEIGHT_TRANSITION_PROPS.test(tp) || tp === prop.toLowerCase()) {
            if (typeof anim.finish === 'function') { anim.finish(); snapped = true; }
          }
        }
        if (snapped) {
          activeHeightTransitions.delete(target);
          if (origRaf) origRaf(() => reportHeightIfChanged(false)); else setTimeout(() => reportHeightIfChanged(false), 16);
          return;
        }
      }
      activeHeightTransitions.add(target);
      const predicted = predictTransitionTargetHeight(target, prop);
      if (predicted > lastReportedHeight + 4) {
        reportHeightIfChanged(true, predicted);
      }
      scheduleTransitionSettle(parseMaxTransitionMs(target) + 160);
    }, true);
    const onTransDone = (ev) => {
      const target = ev && ev.target;
      if (!target || !activeHeightTransitions.has(target)) return;
      activeHeightTransitions.delete(target);
      if (activeHeightTransitions.size === 0) {
        if (transitionFallbackTimer) { clearTimeout(transitionFallbackTimer); transitionFallbackTimer = null; }
        reportHeightIfChanged(false);
      }
    };
    document.addEventListener('transitionend', onTransDone, true);
    document.addEventListener('transitioncancel', onTransDone, true);
  } catch (_) {}

  function executeInlineScripts(container) {
    for (const oldScript of Array.from(container.querySelectorAll('script'))) {
      const next = document.createElement('script');
      for (const attr of Array.from(oldScript.attributes || [])) next.setAttribute(attr.name, attr.value);
      next.textContent = oldScript.textContent || '';
      if (oldScript.parentNode) oldScript.parentNode.replaceChild(next, oldScript);
    }
  }

  root.__rikkaPanelMount = (html, reason) => {
    try {
      const nextHtml = String(html || '');
      if (nextHtml === lastMountedHtml && reason !== 'force') {
        reportHeightIfChanged(false);
        root.__rikkaPanelAwaitSettled();
        return;
      }
      const container = getScope();
      if (!container) return;
      lastMountedHtml = nextHtml;
      container.innerHTML = nextHtml;
      executeInlineScripts(container);

      if (typeof ResizeObserver === 'function' && !resizeObserver) {
        resizeObserver = new ResizeObserver(() => reportHeightIfChanged(false));
        resizeObserver.observe(container);
      }
      let mutRafScheduled = false;
      const scheduleMeasure = (mutations) => {
        if (offscreenPaused || mutRafScheduled || activeHeightTransitions.size > 0) return;
        if (Array.isArray(mutations) && mutations.length > 0) {
          const relevant = mutations.some((m) => {
            if (m.type !== 'attributes') return true;
            const attr = String(m.attributeName || '').toLowerCase();
            return attr === 'style' || attr === 'class' || attr === 'open' || attr === 'hidden';
          });
          if (!relevant) return;
        }
        mutRafScheduled = true;
        const run = () => { mutRafScheduled = false; reportHeightIfChanged(false); };
        if (origRaf) origRaf(run); else setTimeout(run, 16);
      };
      if (typeof MutationObserver === 'function' && !mutationObserver) {
        mutationObserver = new MutationObserver(scheduleMeasure);
        mutationObserver.observe(container, { childList: true, subtree: true, attributes: true, characterData: true });
      }

      const key = (root.RikkaPanel && typeof root.RikkaPanel.getPendingKey === 'function')
        ? String(root.RikkaPanel.getPendingKey() || 'panel-lite') : 'panel-lite';
      const emitReady = () => {
        const fire = () => {
          const h = measureHeight();
          lastReportedHeight = h;
          if (root.RikkaPanel && typeof root.RikkaPanel.onRenderReady === 'function') root.RikkaPanel.onRenderReady(key, h);
          if (typeof root.__rikkaReportZones === 'function') root.__rikkaReportZones();
          root.__rikkaPanelAwaitSettled();
        };
        const scheduleFire = () => {
          if (origRaf) origRaf(() => origRaf(fire)); else setTimeout(fire, 32);
        };
        if (document.fonts && document.fonts.ready && document.fonts.status !== 'loaded') {
          let settled = false;
          let fontTimer = null;
          const onFontsDone = () => {
            if (settled) return;
            settled = true;
            if (fontTimer != null) { clearTimeout(fontTimer); fontTimer = null; }
            scheduleFire();
          };
          fontTimer = setTimeout(onFontsDone, 800);
          document.fonts.ready.then(onFontsDone, onFontsDone);
        } else {
          scheduleFire();
        }
      };
      const pendingImgs = Array.from(container.querySelectorAll ? container.querySelectorAll('img') : []).filter((img) => !img.complete && img.loading !== 'lazy');
      if (pendingImgs.length === 0) {
        emitReady();
      } else {
        let done = false, remaining = pendingImgs.length;
        const finish = () => { if (!done) { done = true; emitReady(); } };
        const timer = setTimeout(finish, 2500);
        const onOne = () => { if (--remaining <= 0) { clearTimeout(timer); finish(); } };
        pendingImgs.forEach((img) => { img.addEventListener('load', onOne, { once: true }); img.addEventListener('error', onOne, { once: true }); });
      }
    } catch (err) {
      try { if (root.RikkaPanel && typeof root.RikkaPanel.onPanelError === 'function') root.RikkaPanel.onPanelError(String(err && err.message ? err.message : err)); } catch (_) {}
    }
  };

  root.__rikkaPanelReset = () => {
    try {
      const c = document.getElementById('rikka-panel-root');
      if (c) c.innerHTML = '';
      lastMountedHtml = '';
      lastReportedHeight = 0;
    } catch (_) {}
  };

  root.__rikkaPanelAwaitSettled = () => {
    try {
      const start = Date.now();
      let prevH = -1;
      const poll = () => {
        if (offscreenPaused) return;
        const pending = Array.from(getScope().querySelectorAll ? getScope().querySelectorAll('img') : [])
          .filter((img) => !img.complete && img.loading !== 'lazy');
        const h = measureHeight();
        const timedOut = (Date.now() - start) >= 2500;
        const stable = h === prevH && pending.length === 0 && activeHeightTransitions.size === 0;
        if (stable || timedOut) {
          reportHeightIfChanged(true);
          try { if (root.RikkaPanel && typeof root.RikkaPanel.onPanelResourcesSettled === 'function') root.RikkaPanel.onPanelResourcesSettled(timedOut && !stable); } catch (_) {}
          return;
        }
        prevH = h;
        setTimeout(poll, 80);
      };
      if (origRaf) origRaf(() => origRaf(poll)); else setTimeout(poll, 32);
    } catch (_) {}
  };

  // 内层纵向滚动区上报（与 runtime.js onInnerVScrollZones 同协议）
  (() => {
    let cands = [], zRaf = 0, zScan = 0, lastZ = '';
    const q = (v) => Math.round(v * 10) / 10;
    function reportZones() {
      zRaf = 0;
      if (offscreenPaused) return;
      const b = root.RikkaPanel;
      if (!b || typeof b.onInnerVScrollZones !== 'function') return;
      const z = [];
      for (const n of cands) {
        if (!n || !n.isConnected) continue;
        const h = n.clientHeight, sh = n.scrollHeight;
        if (sh <= h + 2) continue;
        const r = n.getBoundingClientRect ? n.getBoundingClientRect() : null;
        if (!r || r.width <= 0 || r.height <= 0) continue;
        z.push([q(r.left), q(r.top), q(r.right), q(r.bottom), n.scrollTop > 1 ? 1 : 0, (n.scrollTop + h < sh - 1) ? 1 : 0]);
      }
      const json = JSON.stringify({ vw: root.innerWidth || 0, z });
      if (json === lastZ) return;
      lastZ = json;
      try { b.onInnerVScrollZones(json); } catch (_) {}
    }
    function scanZones() {
      zScan = 0;
      const out = [];
      try {
        const sc = getScope();
        const nodes = sc && sc.querySelectorAll ? sc.querySelectorAll('*') : [];
        const getCS = typeof root.getComputedStyle === 'function' ? root.getComputedStyle : null;
        for (const n of nodes) {
          try {
            const oy = getCS ? getCS(n).overflowY : '';
            if ((oy === 'auto' || oy === 'scroll') && n.scrollHeight > n.clientHeight + 2) out.push(n);
          } catch (_) {}
        }
      } catch (_) {}
      cands = out;
      reportZones();
    }
    const schedR = () => { if (!zRaf) { if (origRaf) zRaf = origRaf(reportZones); else reportZones(); } };
    const schedS = () => { if (!zScan) zScan = setTimeout(scanZones, 250); };
    try {
      document.addEventListener('scroll', schedR, true);
      document.addEventListener('touchstart', () => { lastZ = ''; reportZones(); }, { capture: true, passive: true });
      if (typeof root.addEventListener === 'function') root.addEventListener('resize', schedS);
    } catch (_) {}
    root.__rikkaReportZones = scanZones;
  })();

  // 轻量脱水/复水与唤醒点击补发
  const DID = 'data-rikka-did';
  const didOf = (el) => (el && el.getAttribute && el.getAttribute(DID)) || '';
  root.__rikkaDehydratePanel = () => {
    try {
      const sc = getScope();
      if (!sc) return '';
      const all = sc.querySelectorAll ? sc.querySelectorAll('*') : [];
      const lim = Math.min(all.length, 300);
      for (let i = 0; i < lim; i++) {
        const el = all[i];
        if (el && el.getAttribute && !el.getAttribute(DID)) el.setAttribute(DID, 'l:' + (el.tagName || '').toLowerCase() + ':' + i);
      }
      const details = Array.from(sc.querySelectorAll('details') || []).map((d, idx) => ({ idx, id: didOf(d), open: !!d.open }));
      const inputs = Array.from(sc.querySelectorAll('input, textarea, select') || []).map((el, idx) => {
        const tag = (el.tagName || '').toLowerCase();
        if (tag === 'select') return { idx, id: didOf(el), tag, selectedIndex: el.selectedIndex, value: el.value };
        if (tag === 'input' && (el.type === 'checkbox' || el.type === 'radio')) return { idx, id: didOf(el), tag, type: el.type, checked: !!el.checked };
        return { idx, id: didOf(el), tag, value: el.value || '' };
      });
      const scrolls = [], actives = [];
      for (let i = 0; i < lim; i++) {
        const el = all[i];
        if (el.scrollTop > 0 || el.scrollLeft > 0) scrolls.push({ idx: i, id: didOf(el), top: el.scrollTop | 0, left: el.scrollLeft | 0 });
        if ((el.classList && el.classList.contains('active')) || (el.getAttribute && (el.getAttribute('aria-selected') === 'true' || el.getAttribute('data-active') === 'true'))) {
          actives.push({ idx: i, id: didOf(el) });
        }
      }
      return JSON.stringify({ state: { details, inputs, scrolls, actives }, html: sc.innerHTML || '' });
    } catch (_) { return ''; }
  };
  root.__rikkaHydrateState = (stateJson) => {
    try {
      if (!stateJson) return false;
      const st = typeof stateJson === 'string' ? JSON.parse(stateJson) : stateJson;
      if (!st || typeof st !== 'object') return false;
      const sc = getScope();
      if (!sc) return false;
      const byId = (id, idx, list) => {
        if (id && sc.querySelector) {
          try {
            const esc = (root.CSS && typeof root.CSS.escape === 'function')
              ? root.CSS.escape(String(id))
              : String(id).replace(/\\/g, '\\\\').replace(/"/g, '\\"');
            const hit = sc.querySelector('[' + DID + '="' + esc + '"]');
            if (hit) return hit;
          } catch (_) {}
        }
        return list && typeof idx === 'number' ? list[idx] : null;
      };
      const dEls = sc.querySelectorAll('details') || [];
      (st.details || []).forEach((it, i) => { const el = byId(it && it.id, it && it.idx != null ? it.idx : i, dEls); if (el) el.open = !!(it && it.open); });
      const iEls = sc.querySelectorAll('input, textarea, select') || [];
      (st.inputs || []).forEach((it, i) => {
        const el = byId(it && it.id, it && it.idx != null ? it.idx : i, iEls);
        if (!el) return;
        if (it.tag === 'select') { if (typeof it.selectedIndex === 'number') el.selectedIndex = it.selectedIndex; else if (it.value != null) el.value = it.value; }
        else if (it.type === 'checkbox' || it.type === 'radio') el.checked = !!it.checked;
        else if (it.value != null) el.value = it.value;
      });
      const all = sc.querySelectorAll('*') || [];
      (st.scrolls || []).forEach((it) => { const el = byId(it && it.id, it && it.idx, all); if (el) { el.scrollTop = it.top || 0; el.scrollLeft = it.left || 0; } });
      (st.actives || []).forEach((it) => { const el = byId(it && it.id, it && it.idx, all); if (el && el.classList) el.classList.add('active'); });
      return true;
    } catch (_) { return false; }
  };
  root.__rikkaReplayClick = (x, y) => {
    try {
      if (typeof document.elementFromPoint !== 'function') return false;
      const el = document.elementFromPoint(Number(x) || 0, Number(y) || 0);
      if (el && typeof el.click === 'function') { el.click(); return true; }
      return false;
    } catch (_) { return false; }
  };

  function boot() {
    try {
      if (root.RikkaPanel && typeof root.RikkaPanel.onPanelRuntimeReady === 'function') root.RikkaPanel.onPanelRuntimeReady();
      if (root.RikkaPanel && typeof root.RikkaPanel.getPendingHtml === 'function') {
        const pending = root.RikkaPanel.getPendingHtml();
        if (pending && String(pending).trim().length > 0) root.__rikkaPanelMount(pending, 'boot');
      }
    } catch (err) {
      try { if (root.RikkaPanel && typeof root.RikkaPanel.onPanelError === 'function') root.RikkaPanel.onPanelError(String(err && err.message ? err.message : err)); } catch (_) {}
    }
  }

  if (typeof document !== 'undefined') {
    if (document.readyState === 'loading') document.addEventListener('DOMContentLoaded', boot, { once: true });
    else boot();
  }
})();
