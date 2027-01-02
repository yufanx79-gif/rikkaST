/*
 * rikkaST Route 3 Single-WebView Chat Stream Runtime
 * Architectural patterns adapted from TauriTavern (9e19cdf, AGPL-3.0) and Luker (a2261b1, AGPL-3.0):
 * - Per-block incremental reconciliation (sibling iframes and <details> never reload/reset on updates).
 * - Persistent reasoning <details> collapse state surviving streaming chunks.
 * - Rate-limited iframe admission (1 mount per rAF after initial frame, prioritized tail-first).
 * - Shared same-origin TavernHelper / SillyTavern context / event bus / jQuery / lodash shim inside iframes.
 * - Gesture-scroll guard suppressing programmatic auto-scroll while user drags.
 */
(() => {
  'use strict';

  const chatEl = document.getElementById('chat');
  const sentinelEl = document.getElementById('chat-bottom-sentinel');
  const nodeMap = new Map(); // nodeId -> { metaHash, el, headerEl, bodyEl, footerEl, transEl, mediaEl, blockEntries: [{key, hash, el, type, frameId}], frameIds: [] }
  const frameMap = new Map(); // frameId -> iframe
  const reasoningOpenState = new Map(); // `${nodeId}:${bIdx}` -> boolean (explicit user toggle wins)
  const iframeQueue = []; // [{ iframe, srcdoc, frameId, msgIndex }]
  let iframeDrainRaf = 0;

  // Shared event bus across parent and all Route 3 iframes
  const busListeners = (window.__rikkaRoute3Bus = window.__rikkaRoute3Bus || new Map());
  function busOn(name, fn) {
    if (!name || typeof fn !== 'function') return { stop() {} };
    let list = busListeners.get(name);
    if (!list) {
      list = [];
      busListeners.set(name, list);
    }
    list.push(fn);
    return { stop: () => busOff(name, fn) };
  }
  function busOnce(name, fn) {
    if (!name || typeof fn !== 'function') return { stop() {} };
    const wrap = (...args) => {
      busOff(name, wrap);
      return fn(...args);
    };
    return busOn(name, wrap);
  }
  function busOff(name, fn) {
    const list = busListeners.get(name);
    if (!list) return;
    const idx = list.indexOf(fn);
    if (idx >= 0) list.splice(idx, 1);
  }
  function busEmit(name, ...args) {
    const list = busListeners.get(name);
    if (!list || !list.length) return;
    list.slice().forEach((fn) => {
      try { fn(...args); } catch (e) { log('warn', '[route3] event listener error (' + name + '): ' + (e && e.message ? e.message : e)); }
    });
  }
  window.__rikkaEmitHostEvent = function(name, payloadJson) {
    let args = [];
    try {
      const parsed = typeof payloadJson === 'string' ? JSON.parse(payloadJson || '{}') : payloadJson;
      if (Array.isArray(parsed)) args = parsed;
      else if (parsed && Array.isArray(parsed.args)) args = parsed.args;
      else if (parsed !== undefined) args = [parsed];
    } catch (_) {
      args = payloadJson !== undefined ? [payloadJson] : [];
    }
    busEmit(name, ...args);
  };

  let state = {
    nodes: [],
    errors: [],
    suggestions: [],
    loading: false,
    processingStatus: '',
    autoScroll: true,
    showAssistantBubble: true,
    dark: false,
    userName: 'User',
    assistantName: 'Assistant',
    viewportHeightPx: window.innerHeight || 720,
    bootstrapped: false,
  };
  let userNearBottom = true;
  let userTouching = false;
  let katexPromise = null;
  let scrollRaf = 0;

  const TAVERN_EVENTS = {
    APP_READY: 'app_ready',
    CHAT_CHANGED: 'chat_id_changed',
    CHAT_LOADED: 'chatLoaded',
    MESSAGE_RECEIVED: 'message_received',
    MESSAGE_SENT: 'message_sent',
    MESSAGE_EDITED: 'message_edited',
    MESSAGE_DELETED: 'message_deleted',
    MESSAGE_SWIPED: 'message_swiped',
    MESSAGE_UPDATED: 'message_updated',
    CHARACTER_MESSAGE_RENDERED: 'character_message_rendered',
    USER_MESSAGE_RENDERED: 'user_message_rendered',
    GENERATION_STARTED: 'generation_started',
    GENERATION_ENDED: 'generation_ended',
    GENERATION_STOPPED: 'generation_stopped',
    STREAM_TOKEN_RECEIVED: 'stream_token_received',
  };

  const BULB_SVG = '<svg class="mes_reasoning_icon" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M9 18h6"/><path d="M10 22h4"/><path d="M12 2a7 7 0 0 0-4 12.7c.7.5 1 1.2 1 2h6c0-.8.3-1.5 1-2A7 7 0 0 0 12 2z"/></svg>';
  const CHEVRON_SVG = '<svg class="mes_reasoning_chevron" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="m6 9 6 6 6-6"/></svg>';

  const log = (level, msg) => {
    try {
      if (window.RikkaChatStream && typeof window.RikkaChatStream.log === 'function') {
        window.RikkaChatStream.log(String(level || 'info'), String(msg || ''));
      }
    } catch (_) {}
  };

  const emitAction = (payload) => {
    try {
      if (window.RikkaChatStream && typeof window.RikkaChatStream.onAction === 'function') {
        window.RikkaChatStream.onAction(JSON.stringify(payload));
      }
    } catch (e) {
      log('error', '[route3] emitAction failed: ' + (e && e.message ? e.message : e));
    }
  };

  const converter = (typeof showdown !== 'undefined' && showdown.Converter)
    ? new showdown.Converter({
        tables: true,
        strikethrough: true,
        tasklists: true,
        simpleLineBreaks: true,
        simplifiedAutoLink: true,
        openLinksInNewWindow: true,
        ghCodeBlocks: true,
        literalMidWordUnderscores: true,
      })
    : null;

  function ensureKatex() {
    if (window.katex) return Promise.resolve(window.katex);
    if (katexPromise) return katexPromise;
    katexPromise = new Promise((resolve) => {
      try {
        const css = document.createElement('link');
        css.rel = 'stylesheet';
        css.href = './vendor/katex/katex.min.css';
        document.head.appendChild(css);
        const s = document.createElement('script');
        s.src = './vendor/katex/katex.min.js';
        s.onload = () => {
          if (!window.katex) {
            resolve(null);
            return;
          }
          const chem = document.createElement('script');
          chem.src = './vendor/katex/mhchem.min.js';
          chem.onload = () => resolve(window.katex || null);
          chem.onerror = () => resolve(window.katex || null);
          document.head.appendChild(chem);
        };
        s.onerror = () => resolve(null);
        document.head.appendChild(s);
      } catch (_) {
        resolve(null);
      }
    });
    return katexPromise;
  }

  function escapeHtml(s) {
    return String(s || '')
      .replace(/&/g, '&amp;')
      .replace(/</g, '&lt;')
      .replace(/>/g, '&gt;')
      .replace(/"/g, '&quot;')
      .replace(/'/g, '&#39;');
  }

  function stripCodeFence(raw) {
    let s = String(raw || '').trim();
    const m = s.match(/^```(?:html|htm|xml)?\s*\r?\n([\s\S]*?)\r?\n?```$/i);
    if (m) return m[1];
    return s;
  }

  function rewriteEmbeddedAssetUrls(s) {
    return String(s == null ? '' : s)
      .replace(
        /(\b(?:src|href|poster)\s*=\s*["'])(?:embeded:\/\/|embedded:\/\/|ccdefault:)([^"']+)(["'])/gi,
        (_m, p1, rel, p3) => p1 + 'https://appassets.androidplatform.net/charx_assets/lookup/' + encodeURIComponent(rel.replace(/^\/+/, '')) + p3
      )
      .replace(
        /(["'(])(?:embeded:\/\/|embedded:\/\/|ccdefault:)([^"')\r\n]+)(["')])/gi,
        (_m, p1, rel, p3) => p1 + 'https://appassets.androidplatform.net/charx_assets/lookup/' + encodeURIComponent(rel.replace(/^\/+/, '')) + p3
      );
  }

  function stripBlockingExternalFonts(s) {
    return String(s == null ? '' : s)
      .replace(/@import\s+url\(\s*['"]?https?:\/\/(?:fonts\.googleapis\.com|fonts\.gstatic\.com|use\.fontawesome\.com|kit\.fontawesome\.com)[^)'"]*['"]?\s*\)\s*;?/gi, '/* offline-font-stripped */')
      .replace(/<link\b[^>]*href\s*=\s*["']https?:\/\/(?:fonts\.googleapis\.com|fonts\.gstatic\.com|use\.fontawesome\.com|kit\.fontawesome\.com)[^"']*["'][^>]*>/gi, '');
  }

  function injectImgNoReferrer(s) {
    return String(s == null ? '' : s).replace(/<img\b([^>]*?)>/gi, (_full, attrs) => {
      if (/\breferrerpolicy\s*=/i.test(attrs)) return '<img' + attrs + '>';
      return '<img' + attrs + ' referrerpolicy="no-referrer">';
    });
  }

  function jsDelivrToGitHubRawFallback(url) {
    const s = String(url || '').trim();
    const m = s.match(/^https?:\/\/(?:cdn|gcore|fastly|testingcf|originfastly)\.jsdelivr\.net\/gh\/([^/]+)\/([^/@]+)@([^/]+)\/([^?#]+)(?:[?#].*)?$/i);
    if (!m) return null;
    return 'https://raw.githubusercontent.com/' + m[1] + '/' + m[2] + '/' + m[3] + '/' + m[4].replace(/^\/+/, '');
  }

  function installJsDelivrImgFallback(win) {
    if (!win || win.__rikkaGhImgFallbackInstalled) return;
    win.__rikkaGhImgFallbackInstalled = true;
    win.addEventListener('error', (ev) => {
      try {
        const img = ev && ev.target;
        if (!img || img === win || img.tagName !== 'IMG') return;
        const curSrc = String(img.getAttribute('src') || img.src || '');
        const rawUrl = jsDelivrToGitHubRawFallback(curSrc);
        if (!rawUrl || img.dataset.rikkaGhTriedUrl === rawUrl) return;
        img.dataset.rikkaGhTriedUrl = rawUrl;
        if (!img.referrerPolicy || img.referrerPolicy !== 'no-referrer') {
          try { img.referrerPolicy = 'no-referrer'; } catch (_) {}
        }
        try { ev.stopImmediatePropagation(); } catch (_) {}
        img.src = rawUrl;
      } catch (_) {}
    }, true);
  }
  installJsDelivrImgFallback(window);

  function convertPanelVh(content) {
    if (typeof content !== 'string' || content.indexOf('vh') < 0) return content;
    const toVar = (value) => String(value).replace(/(\d+(?:\.\d+)?)d?vh\b/gi, (match, num) => {
      const parsed = parseFloat(num);
      if (!isFinite(parsed)) return match;
      const expr = 'var(--rikka-panel-vh)';
      if (parsed === 100) return expr;
      return 'calc(' + expr + ' * ' + (parsed / 100) + ')';
    });
    content = content.replace(
      /((?<![a-zA-Z-])(?:min-|max-)?height\s*:\s*)([^;{}]*?\d+(?:\.\d+)?d?vh[^;{}]*)(?=\s*[;}])/gi,
      (_m, prefix, value) => prefix + toVar(value)
    );
    content = content.replace(/(style\s*=\s*(["']))([^"']*?)(\2)/gi, (match, prefix, _q, styleContent, suffix) => {
      if (!/(?:min-|max-)?height\s*:\s*[^;]*d?vh/i.test(styleContent)) return match;
      const replaced = styleContent.replace(
        /((?<![a-zA-Z-])(?:min-|max-)?height\s*:\s*)([^;]*?\d+(?:\.\d+)?d?vh[^;]*)/gi,
        (_m, p1, p2) => p1 + toVar(p2)
      );
      return prefix + replaced + suffix;
    });
    return content;
  }

  function normalizePanelHtml(raw) {
    let html = stripCodeFence(raw);
    html = rewriteEmbeddedAssetUrls(html);
    html = stripBlockingExternalFonts(html);
    html = injectImgNoReferrer(html);
    html = convertPanelVh(html);
    return html;
  }

  function captureScrollAnchor() {
    const maxScroll = Math.max(0, chatEl.scrollHeight - chatEl.clientHeight);
    const atBottomNow = (maxScroll - chatEl.scrollTop) <= 64;
    const items = chatEl.querySelectorAll('.mes');
    const chatRect = chatEl.getBoundingClientRect();
    for (let i = 0; i < items.length; i++) {
      const el = items[i];
      const r = el.getBoundingClientRect();
      if (r.bottom > chatRect.top + 4) {
        return {
          nodeId: el.getAttribute('data-node-id'),
          offset: r.top - chatRect.top,
          atBottom: atBottomNow,
        };
      }
    }
    return { nodeId: null, offset: 0, atBottom: atBottomNow };
  }

  function restoreScrollAnchor(anchor) {
    if (!anchor) return;
    if (anchor.atBottom && !userTouching) {
      chatEl.scrollTop = chatEl.scrollHeight;
      return;
    }
    if (!anchor.nodeId) return;
    const selId = (window.CSS && typeof CSS.escape === 'function')
      ? CSS.escape(anchor.nodeId)
      : String(anchor.nodeId).replace(/["\\]/g, '\\$&');
    const el = chatEl.querySelector(`.mes[data-node-id="${selId}"]`);
    if (!el) return;
    const chatRect = chatEl.getBoundingClientRect();
    const curOffset = el.getBoundingClientRect().top - chatRect.top;
    const delta = curOffset - anchor.offset;
    if (Math.abs(delta) > 1) {
      chatEl.scrollTop += delta;
    }
  }

  function applyTheme(theme) {
    if (!theme) return;
    const prevFont = document.documentElement.style.getPropertyValue('--rikka-font-scale');
    const anchor = state.bootstrapped && prevFont && String(theme.fontScale) !== prevFont
      ? captureScrollAnchor()
      : null;
    state.dark = !!theme.dark;
    state.showAssistantBubble = theme.showAssistantBubble !== false;
    if (theme.userName) state.userName = String(theme.userName);
    if (theme.assistantName) state.assistantName = String(theme.assistantName);
    const vhPx = Number(theme.viewportHeightPx) > 100 ? Number(theme.viewportHeightPx) : (window.innerHeight || 720);
    state.viewportHeightPx = vhPx;
    document.body.classList.toggle('dark', state.dark);
    document.body.classList.toggle('light', !state.dark);
    const root = document.documentElement.style;
    if (theme.fg) root.setProperty('--rikka-fg', theme.fg);
    if (theme.muted) root.setProperty('--rikka-muted', theme.muted);
    if (theme.primary) root.setProperty('--rikka-primary', theme.primary);
    if (theme.onPrimary) root.setProperty('--rikka-on-primary', theme.onPrimary);
    if (theme.surface) root.setProperty('--rikka-surface', theme.surface);
    if (theme.surfaceUser) root.setProperty('--rikka-surface-user', theme.surfaceUser);
    if (theme.surfaceElevated) root.setProperty('--rikka-surface-elevated', theme.surfaceElevated);
    if (theme.border) root.setProperty('--rikka-border', theme.border);
    if (typeof theme.padTopPx === 'number') root.setProperty('--rikka-pad-top', theme.padTopPx + 'px');
    if (typeof theme.padBottomPx === 'number') root.setProperty('--rikka-pad-bottom', theme.padBottomPx + 'px');
    if (typeof theme.fontScale === 'number') root.setProperty('--rikka-font-scale', String(theme.fontScale));
    root.setProperty('--rikka-panel-vh', vhPx + 'px');
    for (const iframe of frameMap.values()) {
      try {
        iframe.contentWindow && iframe.contentWindow.postMessage({
          type: 'rikka-theme',
          fg: theme.fg || '',
          dark: state.dark,
          panelVhPx: vhPx,
        }, '*');
      } catch (_) {}
    }
    if (anchor) restoreScrollAnchor(anchor);
  }

  function safeParseJson(raw, fallback) {
    try { return raw ? JSON.parse(raw) : fallback; } catch (_) { return fallback; }
  }

  function getBridgeChatSnapshot() {
    try {
      if (window.RikkaBridge && typeof window.RikkaBridge.getChatJson === 'function') {
        const arr = safeParseJson(window.RikkaBridge.getChatJson(), null);
        if (Array.isArray(arr) && arr.length > 0) return arr;
      }
    } catch (_) {}
    return (state.nodes || []).map((n) => {
      const txt = (n.blocks || []).map((b) => b.type === 'text' ? (b.html || b.raw || '') : '').join('\n');
      return {
        message_id: n.index,
        name: n.name || '',
        role: n.role || 'assistant',
        is_user: n.role === 'user',
        is_system: !!n.isHidden,
        mes: txt,
        message: txt,
        swipe_id: n.selectIndex || 0,
        swipes: [txt],
        data: {},
      };
    });
  }

  // Expose read helper for iframes so every frame reads live state through parent
  window.__rikkaRoute3HostApi = {
    events: TAVERN_EVENTS,
    getChatSnapshot: getBridgeChatSnapshot,
    getUserName: () => state.userName || 'User',
    getAssistantName: () => state.assistantName || 'Assistant',
    busOn,
    busOnce,
    busOff,
    busEmit,
    emitAction,
    getPanelVh: () => state.viewportHeightPx || window.innerHeight || 720,
    updateChatMessages: (updates) => {
      try {
        const arr = Array.isArray(updates) ? updates : [updates];
        const json = JSON.stringify(arr);
        if (window.RikkaBridge && typeof window.RikkaBridge.updateChatMessages === 'function') {
          const ok = window.RikkaBridge.updateChatMessages(json);
          busEmit(TAVERN_EVENTS.MESSAGE_UPDATED, arr[0] && arr[0].message_id);
          return !!ok;
        }
        // Fallback action for swipe_id switch in standalone/test hosts
        arr.forEach((u) => {
          if (u && typeof u.message_id === 'number' && typeof u.swipe_id === 'number') {
            emitAction({ type: 'set_swipe', index: u.message_id, swipeId: u.swipe_id });
          }
        });
        return true;
      } catch (e) {
        log('warn', '[route3] updateChatMessages error: ' + (e && e.message ? e.message : e));
        return false;
      }
    },
    insertChatMessages: (msgs) => {
      try {
        const arr = Array.isArray(msgs) ? msgs : [msgs];
        if (window.RikkaBridge && typeof window.RikkaBridge.insertChatMessages === 'function') {
          return !!window.RikkaBridge.insertChatMessages(JSON.stringify(arr));
        }
      } catch (_) {}
      return false;
    },
    deleteChatMessages: (ids) => {
      try {
        const arr = Array.isArray(ids) ? ids : [ids];
        if (window.RikkaBridge && typeof window.RikkaBridge.deleteChatMessages === 'function') {
          return !!window.RikkaBridge.deleteChatMessages(JSON.stringify(arr));
        }
      } catch (_) {}
      return false;
    },
    getVariables: (opts) => {
      const t = (opts && opts.type) || 'chat';
      try {
        if (!window.RikkaBridge) return {};
        if (t === 'global' && typeof window.RikkaBridge.getGlobalVariableJson === 'function') {
          return safeParseJson(window.RikkaBridge.getGlobalVariableJson(), {});
        }
        if (t === 'message' && typeof window.RikkaBridge.getMessageVariablesJson === 'function') {
          return safeParseJson(window.RikkaBridge.getMessageVariablesJson(), {});
        }
        if (typeof window.RikkaBridge.getLocalVariableJson === 'function') {
          return safeParseJson(window.RikkaBridge.getLocalVariableJson(), {});
        }
      } catch (_) {}
      return {};
    },
    replaceVariables: (data, opts) => {
      const t = (opts && opts.type) || 'chat';
      try {
        const json = JSON.stringify(data || {});
        if (!window.RikkaBridge) return false;
        if (t === 'global' && typeof window.RikkaBridge.replaceGlobalVariables === 'function') {
          return !!window.RikkaBridge.replaceGlobalVariables(json);
        }
        if (t === 'message' && typeof window.RikkaBridge.replaceMessageVariables === 'function') {
          return !!window.RikkaBridge.replaceMessageVariables(json);
        }
        if (typeof window.RikkaBridge.replaceChatVariables === 'function') {
          return !!window.RikkaBridge.replaceChatVariables(json);
        }
      } catch (_) {}
      return false;
    },
    getCharacter: () => {
      try {
        if (window.RikkaBridge && typeof window.RikkaBridge.getCharacterJson === 'function') {
          return safeParseJson(window.RikkaBridge.getCharacterJson(), {});
        }
      } catch (_) {}
      return { name: state.assistantName || 'Assistant' };
    },
    getWorldNames: () => {
      try {
        if (window.RikkaBridge && typeof window.RikkaBridge.getWorldNamesJson === 'function') {
          return safeParseJson(window.RikkaBridge.getWorldNamesJson(), []);
        }
      } catch (_) {}
      return [];
    },
    getVersion: () => {
      try {
        if (window.RikkaBridge && typeof window.RikkaBridge.getVersion === 'function') {
          return String(window.RikkaBridge.getVersion() || '1.19.0');
        }
      } catch (_) {}
      return '1.19.0';
    },
    triggerSlash: (cmd) => {
      try {
        if (window.RikkaBridge && typeof window.RikkaBridge.triggerSlash === 'function') {
          return window.RikkaBridge.triggerSlash(String(cmd || ''));
        }
      } catch (_) {}
      return '';
    },
  };

  // Expose host-level SillyTavern / TavernHelper / tavern_events so cards calling window.parent.SillyTavern work in Route 3.
  (function exposeParentCompatGlobals(host) {
    function parseHostRange(range, total) {
      if (range === undefined || range === null || range === '') return [0, Math.max(-1, total - 1)];
      if (typeof range === 'number') {
        const idx = range < 0 ? total + range : range;
        return [idx, idx];
      }
      const m = String(range).trim().match(/^(-?\d+)(?:\s*-\s*(-?\d+))?$/);
      if (!m) return [0, Math.max(-1, total - 1)];
      let a = parseInt(m[1], 10);
      let b = m[2] !== undefined ? parseInt(m[2], 10) : a;
      if (a < 0) a = total + a;
      if (b < 0) b = total + b;
      return [a, b];
    }
    const getLastMessageId = () => Math.max(0, host.getChatSnapshot().length - 1);
    const getChatMessages = (range) => {
      const chat = host.getChatSnapshot();
      const [lo, hi] = parseHostRange(range, chat.length);
      const out = [];
      for (let i = Math.max(0, lo); i <= Math.min(chat.length - 1, hi); i++) {
        const m = chat[i];
        if (!m) continue;
        out.push(Object.assign({ message_id: i, role: m.is_user ? 'user' : 'assistant', message: m.mes || m.message || '' }, m));
      }
      return out;
    };
    const setChatMessages = (updates) => Promise.resolve(host.updateChatMessages(updates));
    const setChatMessage = (update, msgId) => setChatMessages([Object.assign({ message_id: msgId !== undefined ? msgId : getLastMessageId() }, update || {})]);
    const createChatMessages = (msgs) => Promise.resolve(host.insertChatMessages(msgs));
    const deleteChatMessages = (ids) => Promise.resolve(host.deleteChatMessages(ids));
    const substitudeMacros = (text) => String(text == null ? '' : text)
      .replace(/\{\{user\}\}/gi, host.getUserName())
      .replace(/\{\{char\}\}/gi, host.getAssistantName());
    const eventEmit = (name, ...args) => host.busEmit(name, ...args);
    window.tavern_events = window.tavern_events || host.events;
    window.TavernHelper = Object.assign(window.TavernHelper || {}, {
      getTavernHelperVersion: () => '4.11.3-rikka-r3',
      getTavernVersion: () => host.getVersion(),
      getCurrentMessageId: getLastMessageId,
      getLastMessageId,
      getChatMessages,
      setChatMessages,
      setChatMessage,
      createChatMessages,
      deleteChatMessages,
      getVariables: (opts) => host.getVariables(opts),
      replaceVariables: (data, opts) => Promise.resolve(host.replaceVariables(data, opts)),
      updateVariablesWith: (updater, opts) => {
        const cur = host.getVariables(opts);
        const next = typeof updater === 'function' ? (updater(cur) || cur) : cur;
        return Promise.resolve(host.replaceVariables(next, opts));
      },
      getCurrentCharacterName: () => host.getAssistantName(),
      getWorldNames: () => host.getWorldNames(),
      getWorldbookNames: () => host.getWorldNames(),
      triggerSlash: (cmd) => host.triggerSlash(cmd),
      substitudeMacros,
      eventOn: host.busOn,
      eventOnce: host.busOnce,
      eventRemoveListener: host.busOff,
      eventEmit,
      tavern_events: host.events,
    });
    window.SillyTavern = window.SillyTavern || {
      getContext: () => {
        const ch = host.getCharacter();
        return {
          messageId: getLastMessageId(),
          chat: host.getChatSnapshot(),
          name1: host.getUserName(),
          name2: host.getAssistantName(),
          characters: ch && ch.name ? [ch] : [],
          characterId: 0,
          executeSlashCommandsWithOptions: (c) => Promise.resolve({ pipe: host.triggerSlash(c) }),
          executeSlashCommands: (c) => Promise.resolve({ pipe: host.triggerSlash(c) }),
          substituteParams: substitudeMacros,
          eventTypes: host.events,
          eventSource: {
            on: host.busOn,
            once: host.busOnce,
            removeListener: host.busOff,
            emit: eventEmit,
          },
          saveChat: () => Promise.resolve(),
        };
      },
    };
  })(window.__rikkaRoute3HostApi);

  function buildIframeSrcDoc(frameId, msgIndex, rawHtml) {
    const bodyHtml = normalizePanelHtml(rawHtml);
    const fg = getComputedStyle(document.documentElement).getPropertyValue('--rikka-fg').trim() || (state.dark ? '#e6e1e5' : '#1d1b20');
    const panelVhPx = state.viewportHeightPx || window.innerHeight || 720;
    const isFullDoc = /<!doctype\s+html|<html[\s>]/i.test(bodyHtml);
    const bridgeScript = `<script>
(function(){
  var fid = ${JSON.stringify(frameId)};
  var mid = ${JSON.stringify(msgIndex)};
  window.__RIKKA_FRAME_ID__ = fid;
  window.__RIKKA_MESSAGE_ID__ = mid;
  var parentWin = null;
  try { if (window.parent && window.parent !== window) parentWin = window.parent; } catch(_) {}
  var host = parentWin && parentWin.__rikkaRoute3HostApi ? parentWin.__rikkaRoute3HostApi : null;
  try {
    if (parentWin) {
      if (!window.RikkaBridge && parentWin.RikkaBridge) window.RikkaBridge = parentWin.RikkaBridge;
      if (!window.jQuery && parentWin.jQuery) window.jQuery = parentWin.jQuery;
      if (!window.$ && parentWin.$) window.$ = parentWin.$;
      if (!window._ && parentWin._) window._ = parentWin._;
    }
  } catch(_) {}
  if (!window.toastr) {
    window.toastr = { info: function(){}, success: function(){}, warning: function(){}, error: function(){}, clear: function(){}, remove: function(){} };
  }
  window.addEventListener('error', function(ev) {
    try {
      var img = ev && ev.target;
      if (!img || img === window || img.tagName !== 'IMG') return;
      var curSrc = String(img.getAttribute('src') || img.src || '');
      var m = curSrc.trim().match(/^https?:\\/\\/(?:cdn|gcore|fastly|testingcf|originfastly)\\.jsdelivr\\.net\\/gh\\/([^/]+)\\/([^/@]+)@([^/]+)\\/([^?#]+)(?:[?#].*)?$/i);
      if (!m) return;
      var rawUrl = 'https://raw.githubusercontent.com/' + m[1] + '/' + m[2] + '/' + m[3] + '/' + m[4].replace(/^\\/+/, '');
      if (img.dataset && img.dataset.rikkaGhTriedUrl === rawUrl) return;
      if (img.dataset) img.dataset.rikkaGhTriedUrl = rawUrl;
      if (!img.referrerPolicy || img.referrerPolicy !== 'no-referrer') {
        try { img.referrerPolicy = 'no-referrer'; } catch(_) {}
      }
      try { ev.stopImmediatePropagation(); } catch(_) {}
      img.src = rawUrl;
    } catch(_) {}
  }, true);
  var EVENTS = (host && host.events) || {
    APP_READY: 'app_ready',
    CHAT_CHANGED: 'chat_id_changed',
    CHAT_LOADED: 'chatLoaded',
    MESSAGE_RECEIVED: 'message_received',
    MESSAGE_SENT: 'message_sent',
    MESSAGE_EDITED: 'message_edited',
    MESSAGE_DELETED: 'message_deleted',
    MESSAGE_SWIPED: 'message_swiped',
    MESSAGE_UPDATED: 'message_updated',
    CHARACTER_MESSAGE_RENDERED: 'character_message_rendered',
    USER_MESSAGE_RENDERED: 'user_message_rendered',
    GENERATION_STARTED: 'generation_started',
    GENERATION_ENDED: 'generation_ended',
    GENERATION_STOPPED: 'generation_stopped',
    STREAM_TOKEN_RECEIVED: 'stream_token_received',
  };
  function parseRange(range, total) {
    if (range === undefined || range === null || range === '') return [0, Math.max(-1, total - 1)];
    if (typeof range === 'number') {
      var idx = range < 0 ? total + range : range;
      return [idx, idx];
    }
    var m = String(range).trim().match(/^(-?\\d+)(?:\\s*-\\s*(-?\\d+))?$/);
    if (!m) return [0, Math.max(-1, total - 1)];
    var a = parseInt(m[1], 10);
    var b = m[2] !== undefined ? parseInt(m[2], 10) : a;
    if (a < 0) a = total + a;
    if (b < 0) b = total + b;
    return [a, b];
  }
  function getCurrentMessageId(){ return mid; }
  function getLastMessageId(){
    var chat = host ? host.getChatSnapshot() : [];
    return Math.max(0, chat.length - 1);
  }
  function getChatMessages(range, opts){
    var chat = host ? host.getChatSnapshot() : [];
    var bounds = parseRange(range, chat.length);
    var out = [];
    for (var i = Math.max(0, bounds[0]); i <= Math.min(chat.length - 1, bounds[1]); i++) {
      var m = chat[i];
      if (!m) continue;
      out.push(Object.assign({ message_id: i, role: m.is_user ? 'user' : 'assistant', message: m.mes || m.message || '' }, m));
    }
    return out;
  }
  function setChatMessages(updates, opts){
    var ok = host ? host.updateChatMessages(updates) : false;
    return Promise.resolve(ok);
  }
  function setChatMessage(update, msgId, opts){
    var payload = Object.assign({ message_id: msgId !== undefined ? msgId : mid }, update || {});
    return setChatMessages([payload], opts);
  }
  function createChatMessages(msgs, opts){
    return Promise.resolve(host ? host.insertChatMessages(msgs) : false);
  }
  function deleteChatMessages(ids, opts){
    return Promise.resolve(host ? host.deleteChatMessages(ids) : false);
  }
  function getVariables(opts){
    return host ? host.getVariables(opts) : {};
  }
  function replaceVariables(data, opts){
    return Promise.resolve(host ? host.replaceVariables(data, opts) : false);
  }
  function updateVariablesWith(updater, opts){
    var cur = getVariables(opts);
    var next = typeof updater === 'function' ? (updater(cur) || cur) : cur;
    return replaceVariables(next, opts);
  }
  function eventOn(name, fn){ return host ? host.busOn(name, fn) : { stop: function(){} }; }
  function eventOnce(name, fn){ return host ? host.busOnce(name, fn) : { stop: function(){} }; }
  function eventRemoveListener(name, fn){ if (host) host.busOff(name, fn); }
  function eventEmit(name){
    if (!host) return;
    var args = Array.prototype.slice.call(arguments, 1);
    host.busEmit.apply(host, [name].concat(args));
  }
  function triggerSlash(cmd){
    return host ? host.triggerSlash(cmd) : '';
  }
  function substitudeMacros(text){
    var s = String(text == null ? '' : text);
    var u = host ? host.getUserName() : 'User';
    var c = host ? host.getAssistantName() : 'Assistant';
    return s.replace(/\\{\\{user\\}\\}/gi, u).replace(/\\{\\{char\\}\\}/gi, c);
  }
  function triggerSend(text, auto){
    try {
      if (window.RikkaBridge && typeof window.RikkaBridge.panelCommand === 'function') {
        window.RikkaBridge.panelCommand(JSON.stringify({ id: 'f-' + Date.now(), kind: 'send_message', message: String(text || ''), autoSend: auto !== false }));
      }
    } catch(_) {}
  }
  var helper = {
    getTavernHelperVersion: function(){ return '4.11.3-rikka-r3'; },
    getTavernVersion: function(){ return host ? host.getVersion() : '1.19.0'; },
    getCurrentMessageId: getCurrentMessageId,
    getLastMessageId: getLastMessageId,
    getChatMessages: getChatMessages,
    setChatMessages: setChatMessages,
    setChatMessage: setChatMessage,
    createChatMessages: createChatMessages,
    deleteChatMessages: deleteChatMessages,
    getVariables: getVariables,
    replaceVariables: replaceVariables,
    updateVariablesWith: updateVariablesWith,
    getCurrentCharacterName: function(){ return host ? host.getAssistantName() : 'Assistant'; },
    getWorldNames: function(){ return host ? host.getWorldNames() : []; },
    getWorldbookNames: function(){ return host ? host.getWorldNames() : []; },
    triggerSlash: triggerSlash,
    substitudeMacros: substitudeMacros,
    eventOn: eventOn,
    eventOnce: eventOnce,
    eventRemoveListener: eventRemoveListener,
    eventEmit: eventEmit,
    tavern_events: EVENTS,
  };
  window.TavernHelper = Object.assign(window.TavernHelper || {}, helper);
  window.tavern_events = window.tavern_events || EVENTS;
  window.getCurrentMessageId = window.getCurrentMessageId || getCurrentMessageId;
  window.getLastMessageId = window.getLastMessageId || getLastMessageId;
  window.getChatMessages = window.getChatMessages || getChatMessages;
  window.setChatMessages = window.setChatMessages || setChatMessages;
  window.setChatMessage = window.setChatMessage || setChatMessage;
  window.createChatMessages = window.createChatMessages || createChatMessages;
  window.deleteChatMessages = window.deleteChatMessages || deleteChatMessages;
  window.getVariables = window.getVariables || getVariables;
  window.replaceVariables = window.replaceVariables || replaceVariables;
  window.updateVariablesWith = window.updateVariablesWith || updateVariablesWith;
  window.eventOn = window.eventOn || eventOn;
  window.eventOnce = window.eventOnce || eventOnce;
  window.eventRemoveListener = window.eventRemoveListener || eventRemoveListener;
  window.eventEmit = window.eventEmit || eventEmit;
  window.triggerSlash = window.triggerSlash || triggerSlash;
  window.substitudeMacros = window.substitudeMacros || substitudeMacros;
  window.SillyTavern = window.SillyTavern || {
    getContext: function(){
      var ch = host ? host.getCharacter() : {};
      var chat = host ? host.getChatSnapshot() : [];
      return {
        messageId: mid,
        chat: chat,
        name1: host ? host.getUserName() : 'User',
        name2: host ? host.getAssistantName() : 'Assistant',
        characters: ch && ch.name ? [ch] : [],
        characterId: 0,
        executeSlashCommandsWithOptions: function(c){ return Promise.resolve({ pipe: triggerSlash(c) }); },
        executeSlashCommands: function(c){ return Promise.resolve({ pipe: triggerSlash(c) }); },
        substituteParams: substitudeMacros,
        eventTypes: EVENTS,
        eventSource: {
          on: eventOn,
          once: eventOnce,
          removeListener: eventRemoveListener,
          emit: eventEmit,
        },
        saveChat: function(){ return Promise.resolve(); },
      };
    }
  };
  function reportH(){
    try {
      var h = Math.ceil(Math.max(
        document.body ? document.body.scrollHeight : 0,
        document.documentElement ? document.documentElement.offsetHeight : 0
      ));
      if (h > 0 && window.parent) window.parent.postMessage({ type: 'rikka-frame-height', id: fid, h: h }, '*');
    } catch(_) {}
  }
  window.addEventListener('message', function(ev){
    if (!ev || !ev.data) return;
    if (ev.data.type === 'rikka-theme') {
      if (ev.data.fg) document.documentElement.style.setProperty('--rikka-fg', ev.data.fg);
      if (ev.data.panelVhPx) document.documentElement.style.setProperty('--rikka-panel-vh', ev.data.panelVhPx + 'px');
    }
  });
  var lastH = 0;
  function safeReport(){
    var h = Math.ceil(Math.max(document.body ? document.body.scrollHeight : 0, document.documentElement ? document.documentElement.offsetHeight : 0));
    if (h > 0 && Math.abs(h - lastH) > 2) { lastH = h; reportH(); }
  }
  function init(){
    if (window.ResizeObserver && document.body) {
      try { new ResizeObserver(safeReport).observe(document.body); } catch(_) {}
    }
    safeReport();
    setTimeout(safeReport, 120);
    setTimeout(safeReport, 500);
    setTimeout(safeReport, 1200);
  }
  if (document.readyState === 'loading') document.addEventListener('DOMContentLoaded', init);
  else init();
  window.addEventListener('load', safeReport);
  document.addEventListener('click', function(){ setTimeout(safeReport, 80); setTimeout(safeReport, 350); }, true);
  document.addEventListener('toggle', function(){ setTimeout(safeReport, 30); }, true);
  window.__rikkaSendQuick = triggerSend;
})();
<\/script>`;
    const metaRef = '<meta name="referrer" content="no-referrer">';
    const baseStyle = `<style>
:root { --rikka-fg: ${fg}; --rikka-panel-vh: ${panelVhPx}px; }
html, body { margin: 0; padding: 0; background: transparent; color: var(--rikka-fg); overflow-x: hidden; overflow-y: hidden; }
img { max-width: 100%; height: auto; }
*, *::before, *::after { transition-property: opacity, color, background-color, border-color, transform !important; }
</style>`;
    if (isFullDoc) {
      if (/<head[^>]*>/i.test(bodyHtml)) {
        return bodyHtml.replace(/<head[^>]*>/i, (m) => m + metaRef + baseStyle + bridgeScript);
      }
      return metaRef + baseStyle + bridgeScript + bodyHtml;
    }
    return `<!DOCTYPE html><html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1.0">${metaRef}${baseStyle}${bridgeScript}</head><body>${bodyHtml}</body></html>`;
  }

  function scheduleIframeDrain() {
    if (iframeDrainRaf || iframeQueue.length === 0) return;
    iframeDrainRaf = requestAnimationFrame(() => {
      iframeDrainRaf = 0;
      if (iframeQueue.length === 0) return;
      // Prioritize newest/tail frames first (TauriTavern demand ordering)
      const item = iframeQueue.pop();
      if (item && item.iframe && item.iframe.isConnected && frameMap.get(item.frameId) === item.iframe) {
        item.iframe.removeAttribute('data-rikka-pending-frame');
        item.iframe.srcdoc = item.srcdoc;
      }
      if (iframeQueue.length > 0) scheduleIframeDrain();
    });
  }

  function enqueueIframeMount(iframe, srcdoc, frameId, msgIndex, immediate) {
    if (immediate) {
      iframe.srcdoc = srcdoc;
      return;
    }
    iframe.setAttribute('data-rikka-pending-frame', '1');
    iframeQueue.push({ iframe, srcdoc, frameId, msgIndex });
    scheduleIframeDrain();
  }

  window.addEventListener('message', (ev) => {
    const d = ev && ev.data;
    if (!d || d.type !== 'rikka-frame-height' || !d.id) return;
    const iframe = frameMap.get(d.id);
    if (!iframe) return;
    const h = Math.max(24, Math.min(Number(d.h) || 0, 24000));
    if (h > 0 && iframe.style.height !== h + 'px') {
      const maxScroll = Math.max(0, chatEl.scrollHeight - chatEl.clientHeight);
      const nearBottomNow = (maxScroll - chatEl.scrollTop) <= 64;
      const stickBottom = state.autoScroll && !userTouching && nearBottomNow;
      const anchor = (!stickBottom && state.bootstrapped) ? captureScrollAnchor() : null;
      iframe.style.height = h + 'px';
      if (stickBottom) {
        chatEl.scrollTop = chatEl.scrollHeight;
      } else if (anchor) {
        restoreScrollAnchor(anchor);
      }
    }
  });

  // Forward panelCommand ACKs from TavernRuntimeManager.broadcast to active iframes
  window.__rikkaPanelCommandResult = function(id, json) {
    for (const iframe of frameMap.values()) {
      try {
        if (iframe.contentWindow && typeof iframe.contentWindow.__rikkaPanelCommandResult === 'function') {
          iframe.contentWindow.__rikkaPanelCommandResult(id, json);
        }
      } catch (_) {}
    }
  };

  function populateMarkdownContent(wrap, text) {
    wrap.innerHTML = '';
    const src = String(text || '');
    const mathTokens = [];
    const stashed = src
      .replace(/\$\$([\s\S]+?)\$\$/g, (_, expr) => {
        const idx = mathTokens.length;
        mathTokens.push({ expr, display: true });
        return `@@RIKKAMATH_${idx}@@`;
      })
      .replace(/\\\[([\s\S]+?)\\\]/g, (_, expr) => {
        const idx = mathTokens.length;
        mathTokens.push({ expr, display: true });
        return `@@RIKKAMATH_${idx}@@`;
      })
      .replace(/\\\(([\s\S]+?)\\\)/g, (_, expr) => {
        const idx = mathTokens.length;
        mathTokens.push({ expr, display: false });
        return `@@RIKKAMATH_${idx}@@`;
      });

    wrap.innerHTML = converter ? converter.makeHtml(stashed) : `<p>${escapeHtml(src).replace(/\n/g, '<br>')}</p>`;

    wrap.querySelectorAll('img').forEach((img) => {
      if (!img.getAttribute('referrerpolicy')) img.setAttribute('referrerpolicy', 'no-referrer');
      img.loading = 'lazy';
    });

    if (typeof hljs !== 'undefined' && hljs.highlightElement) {
      wrap.querySelectorAll('pre code').forEach((code) => {
        try { hljs.highlightElement(code); } catch (_) {}
      });
    }
    wrap.querySelectorAll('pre').forEach((pre) => {
      const btn = document.createElement('button');
      btn.type = 'button';
      btn.className = 'code-copy-btn';
      btn.textContent = '复制';
      btn.onclick = () => {
        const codeEl = pre.querySelector('code');
        emitAction({ type: 'copy_text', text: codeEl ? codeEl.textContent : pre.textContent });
        btn.textContent = '已复制';
        setTimeout(() => { btn.textContent = '复制'; }, 1200);
      };
      pre.appendChild(btn);
    });
    wrap.querySelectorAll('a[href]').forEach((a) => {
      a.addEventListener('click', (ev) => {
        const href = a.getAttribute('href') || '';
        if (/^https?:/i.test(href)) {
          ev.preventDefault();
          emitAction({ type: 'open_url', url: href });
        }
      });
    });

    if (mathTokens.length > 0) {
      const tokenSnapshot = wrap.getAttribute('data-rikka-render-seq') || '';
      ensureKatex().then((k) => {
        if (!k || (wrap.getAttribute('data-rikka-render-seq') || '') !== tokenSnapshot) return;
        let html = wrap.innerHTML;
        mathTokens.forEach((tok, idx) => {
          let rendered = escapeHtml(tok.expr);
          try {
            rendered = k.renderToString(tok.expr, { displayMode: tok.display, throwOnError: false });
          } catch (_) {}
          html = html.replace(`@@RIKKAMATH_${idx}@@`, rendered);
        });
        wrap.innerHTML = html;
      });
    }
  }

  function renderMarkdownBlock(text) {
    const wrap = document.createElement('div');
    wrap.className = 'mes_md';
    wrap.setAttribute('data-rikka-render-seq', String(Date.now()));
    populateMarkdownContent(wrap, text);
    return wrap;
  }

  function buildReasoningLabel(blk) {
    if (blk.title && blk.title !== '思考过程') return blk.title;
    if (blk.finished === false) return '正在思考…';
    if (typeof blk.durationSec === 'number' && blk.durationSec > 0) {
      return `已思考 (${blk.durationSec.toFixed(1)}s)`;
    }
    return blk.title || '思考过程';
  }

  function buildReasoningEl(node, bIdx, blk) {
    const rKey = blk.id || `${node.nodeId}:${bIdx}`;
    const d = document.createElement('details');
    d.className = 'mes_reasoning_details';
    d.setAttribute('data-reasoning-key', rKey);
    const isLoading = blk.finished === false;
    d.setAttribute('data-loading', isLoading ? 'true' : 'false');
    const desiredOpen = reasoningOpenState.has(rKey) ? reasoningOpenState.get(rKey) : !!blk.open;
    d._expectedOpen = desiredOpen;
    d.open = desiredOpen;

    const sum = document.createElement('summary');
    sum.className = 'mes_reasoning_summary';
    sum.setAttribute('aria-expanded', String(desiredOpen));
    sum.innerHTML = `${BULB_SVG}<span class="mes_reasoning_label">${escapeHtml(buildReasoningLabel(blk))}</span>${CHEVRON_SVG}`;

    const body = document.createElement('div');
    body.className = 'mes_reasoning';
    updateReasoningBody(body, blk, isLoading);

    d.addEventListener('toggle', () => {
      // Chromium dispatches `toggle` asynchronously after programmatic `d.open = ...`;
      // ignore matching programmatic updates so autoCloseThinking still collapses on finish.
      if (d.open === d._expectedOpen) return;
      d._expectedOpen = d.open;
      reasoningOpenState.set(rKey, d.open);
      sum.setAttribute('aria-expanded', String(d.open));
    });

    d.appendChild(sum);
    d.appendChild(body);
    return d;
  }

  function updateReasoningBody(body, blk, isLoading) {
    const raw = String(blk.text || '');
    if (isLoading) {
      body.className = 'mes_reasoning mes_reasoning_preview';
      body.textContent = raw.length <= 1200 ? raw : '…' + raw.slice(-1200);
      body.scrollTop = body.scrollHeight;
    } else {
      body.className = 'mes_reasoning mes_reasoning_md';
      body.innerHTML = converter ? converter.makeHtml(raw) : `<p>${escapeHtml(raw).replace(/\n/g, '<br>')}</p>`;
    }
  }

  function patchReasoningEl(d, blk) {
    const rKey = d.getAttribute('data-reasoning-key') || '';
    const isLoading = blk.finished === false;
    d.setAttribute('data-loading', isLoading ? 'true' : 'false');
    // Respect explicit user toggle choice; only apply default auto-close when user never toggled.
    if (!reasoningOpenState.has(rKey)) {
      const nextOpen = !!blk.open;
      d._expectedOpen = nextOpen;
      d.open = nextOpen;
    }
    const label = d.querySelector('.mes_reasoning_label');
    if (label) label.textContent = buildReasoningLabel(blk);
    const sum = d.querySelector('.mes_reasoning_summary');
    if (sum) sum.setAttribute('aria-expanded', String(d.open));
    const body = d.querySelector('.mes_reasoning');
    if (body) updateReasoningBody(body, blk, isLoading);
  }

  function buildSingleBlock(node, bIdx, blk, immediateFrame) {
    if (blk.type === 'reasoning') {
      return { el: buildReasoningEl(node, bIdx, blk), type: 'reasoning', frameId: null };
    }
    if (blk.type === 'text') {
      const textWrap = document.createElement('div');
      textWrap.className = blk.isHtmlPanel ? 'mes_text is-html-panel' : 'mes_text';
      if (blk.isHtmlPanel) {
        if (blk.hasScript) {
          const frameId = `${node.nodeId}_${bIdx}`;
          const iframe = document.createElement('iframe');
          iframe.className = 'rikka-panel-frame';
          iframe.setAttribute('data-frame-id', frameId);
          iframe.setAttribute('sandbox', 'allow-scripts allow-same-origin allow-forms allow-modals allow-popups');
          frameMap.set(frameId, iframe);
          const srcdoc = buildIframeSrcDoc(frameId, node.index, blk.html || blk.raw || '');
          enqueueIframeMount(iframe, srcdoc, frameId, node.index, immediateFrame);
          textWrap.appendChild(iframe);
          return { el: textWrap, type: 'iframe', frameId };
        }
        const host = document.createElement('div');
        host.className = 'rikka-shadow-host';
        const shadow = host.attachShadow({ mode: 'open' });
        installJsDelivrImgFallback(shadow);
        const st = document.createElement('style');
        st.textContent = ':host{display:block;color:var(--rikka-fg);overflow-wrap:anywhere;contain:layout style;}img{max-width:100%;height:auto;}';
        shadow.appendChild(st);
        const inner = document.createElement('div');
        inner.innerHTML = normalizePanelHtml(blk.html || blk.raw || '');
        shadow.appendChild(inner);
        textWrap.appendChild(host);
        return { el: textWrap, type: 'shadow', frameId: null };
      }
      textWrap.appendChild(renderMarkdownBlock(blk.raw || ''));
      return { el: textWrap, type: 'md', frameId: null };
    }
    if (blk.type === 'tool' || blk.type === 'server_tool') {
      const card = document.createElement('div');
      card.className = 'mes_tool_card';
      const head = document.createElement('div');
      head.className = 'mes_tool_head';
      head.textContent = `🔧 ${blk.toolName || 'Tool'}${blk.status ? ' · ' + blk.status : ''}`;
      card.appendChild(head);
      if (blk.input) {
        const inp = document.createElement('div');
        inp.className = 'mes_tool_body';
        inp.textContent = blk.input;
        card.appendChild(inp);
      }
      if (blk.output) {
        const out = document.createElement('div');
        out.className = 'mes_tool_body';
        out.textContent = blk.output;
        card.appendChild(out);
      }
      if (blk.needsApproval && blk.toolCallId) {
        const acts = document.createElement('div');
        acts.className = 'mes_tool_actions';
        const ok = document.createElement('button');
        ok.className = 'mes_tool_btn approve';
        ok.textContent = '允许';
        ok.onclick = () => emitAction({ type: 'tool_approve', toolCallId: blk.toolCallId });
        const deny = document.createElement('button');
        deny.className = 'mes_tool_btn';
        deny.textContent = '拒绝';
        deny.onclick = () => emitAction({ type: 'tool_deny', toolCallId: blk.toolCallId });
        acts.appendChild(ok);
        acts.appendChild(deny);
        card.appendChild(acts);
      }
      return { el: card, type: blk.type, frameId: null };
    }
    return null;
  }

  function blockHashOf(blk) {
    return `${blk.type}|${!!blk.isHtmlPanel}|${!!blk.hasScript}|${blk.title || ''}|${blk.finished !== false}|${blk.durationSec || 0}|${blk.open ? 1 : 0}|${blk.status || ''}|${blk.needsApproval ? 1 : 0}|${(blk.text || blk.raw || blk.html || '').length}|${hashStr(blk.text || blk.raw || blk.html || blk.input || '')}|${hashStr(blk.output || '')}`;
  }

  function hashStr(s) {
    let h = 2166136261;
    const str = String(s || '');
    for (let i = 0; i < str.length; i++) {
      h ^= str.charCodeAt(i);
      h = Math.imul(h, 16777619);
    }
    return (h >>> 0).toString(36);
  }

  function buildHeaderEl(node) {
    const header = document.createElement('div');
    header.className = 'mes_header';
    const avWrap = document.createElement('div');
    avWrap.className = 'mesAvatarWrapper';
    if (node.avatarUrl) {
      const img = document.createElement('img');
      img.src = node.avatarUrl;
      img.alt = node.name || '';
      img.loading = 'lazy';
      img.decoding = 'async';
      img.referrerPolicy = 'no-referrer';
      img.onerror = () => {
        avWrap.textContent = (node.name || (node.role === 'user' ? 'U' : 'A')).slice(0, 1).toUpperCase();
      };
      avWrap.appendChild(img);
    } else {
      avWrap.textContent = (node.name || (node.role === 'user' ? 'U' : 'A')).slice(0, 1).toUpperCase();
    }
    header.appendChild(avWrap);

    const chName = document.createElement('div');
    chName.className = 'ch_name';
    const nameSpan = document.createElement('span');
    nameSpan.className = 'name_text';
    nameSpan.textContent = node.name || (node.role === 'user' ? 'User' : 'Assistant');
    chName.appendChild(nameSpan);
    if (node.modelName) {
      const mSpan = document.createElement('span');
      mSpan.className = 'mes_model_tag';
      mSpan.textContent = node.modelName;
      chName.appendChild(mSpan);
    }
    if (node.isFavorite) {
      const b = document.createElement('span');
      b.className = 'mes_badge';
      b.textContent = '★';
      chName.appendChild(b);
    }
    if (node.isHidden) {
      const b = document.createElement('span');
      b.className = 'mes_badge';
      b.textContent = '已隐藏';
      chName.appendChild(b);
    }
    header.appendChild(chName);
    return header;
  }

  function buildFooterEl(node) {
    const footer = document.createElement('div');
    footer.className = 'mes_footer';
    const btns = document.createElement('div');
    btns.className = 'mes_buttons';
    const addBtn = (label, type, extra) => {
      const b = document.createElement('button');
      b.type = 'button';
      b.className = 'mes_btn';
      b.textContent = label;
      b.onclick = () => emitAction(Object.assign({ type, nodeId: node.nodeId, messageId: node.messageId }, extra || {}));
      btns.appendChild(b);
    };
    addBtn('复制', 'copy');
    if (node.role === 'assistant') {
      addBtn('重生成', 'regenerate');
      addBtn('翻译', 'translate');
      addBtn('朗读', 'tts_toggle');
    } else if (node.role === 'user') {
      addBtn('重答', 'regenerate');
    }
    if (!node.isEditLocked) addBtn('编辑', 'edit');
    addBtn('⋯', 'more');
    footer.appendChild(btns);

    const meta = document.createElement('div');
    meta.className = 'mes_meta';
    if (node.swipeCount > 1 || node.role === 'assistant') {
      const sw = document.createElement('div');
      sw.className = 'swipeRightBlock';
      const prev = document.createElement('button');
      prev.className = 'swipe_btn';
      prev.textContent = '‹';
      prev.disabled = node.selectIndex <= 0;
      prev.onclick = () => emitAction({ type: 'swipe_prev', nodeId: node.nodeId });
      const counter = document.createElement('span');
      counter.textContent = `${(node.selectIndex || 0) + 1}/${node.swipeCount || 1}`;
      const next = document.createElement('button');
      next.className = 'swipe_btn';
      next.textContent = '›';
      next.disabled = (node.selectIndex || 0) >= (node.swipeCount || 1) - 1;
      next.onclick = () => emitAction({ type: 'swipe_next', nodeId: node.nodeId });
      sw.appendChild(prev);
      sw.appendChild(counter);
      sw.appendChild(next);
      meta.appendChild(sw);
    }
    if (node.timestamp) {
      const t = document.createElement('span');
      t.textContent = node.timestamp;
      meta.appendChild(t);
    }
    if (node.usageSummary) {
      const u = document.createElement('span');
      u.textContent = node.usageSummary;
      meta.appendChild(u);
    }
    footer.appendChild(meta);
    return footer;
  }

  function splitBlocksAndMedia(node) {
    const contentBlocks = [];
    const mediaImages = [];
    const mediaFiles = [];
    (node.blocks || []).forEach((blk) => {
      if (blk.type === 'image') mediaImages.push(blk);
      else if (blk.type === 'video' || blk.type === 'audio' || blk.type === 'document') mediaFiles.push(blk);
      else contentBlocks.push(blk);
    });
    return { contentBlocks, mediaImages, mediaFiles };
  }

  function buildMediaFrag(mediaImages, mediaFiles) {
    const wrap = document.createElement('div');
    wrap.className = 'mes_media_bundle';
    if (mediaImages.length > 0) {
      const mw = document.createElement('div');
      mw.className = 'mes_media_wrapper';
      mediaImages.forEach((im) => {
        const img = document.createElement('img');
        img.className = 'mes_media_img';
        img.src = im.url;
        img.loading = 'lazy';
        img.decoding = 'async';
        img.referrerPolicy = 'no-referrer';
        img.onclick = () => emitAction({ type: 'open_image', url: im.url });
        mw.appendChild(img);
      });
      wrap.appendChild(mw);
    }
    if (mediaFiles.length > 0) {
      const fw = document.createElement('div');
      fw.className = 'mes_media_wrapper';
      mediaFiles.forEach((f) => {
        const btn = document.createElement('button');
        btn.type = 'button';
        btn.className = 'mes_attachment_chip';
        const icon = f.type === 'video' ? '🎬' : f.type === 'audio' ? '🎵' : '📄';
        btn.textContent = `${icon} ${f.fileName || f.type}`;
        btn.onclick = () => emitAction({ type: 'open_attachment', url: f.url, mime: f.mime || '' });
        fw.appendChild(btn);
      });
      wrap.appendChild(fw);
    }
    return wrap;
  }

  function buildOrPatchNode(node, isLast, existing, immediateFrames) {
    const { contentBlocks, mediaImages, mediaFiles } = splitBlocksAndMedia(node);
    const metaHash = `${node.role}|${node.name}|${node.avatarUrl}|${node.modelName}|${node.isHidden}|${node.isFavorite}|${node.selectIndex}|${node.swipeCount}|${node.timestamp}|${node.usageSummary}|${node.isEditLocked}|${hashStr(node.translation || '')}|${hashStr(JSON.stringify(mediaImages))}|${hashStr(JSON.stringify(mediaFiles))}`;

    let entry = existing;
    if (!entry) {
      const el = document.createElement('div');
      el.className = 'mes';
      el.setAttribute('role', 'listitem');
      const headerEl = buildHeaderEl(node);
      const bodyEl = document.createElement('div');
      bodyEl.className = 'mes_block';
      const footerEl = buildFooterEl(node);
      el.appendChild(headerEl);
      el.appendChild(bodyEl);
      el.appendChild(footerEl);
      entry = {
        el,
        headerEl,
        bodyEl,
        footerEl,
        mediaEl: null,
        transEl: null,
        metaHash: '',
        mediaHash: '',
        transHash: '',
        blockEntries: [],
        frameIds: [],
      };
    }

    // Update attributes & classes
    const hasHtmlPanel = contentBlocks.some((b) => b.type === 'text' && b.isHtmlPanel);
    entry.el.classList.toggle('last_mes', isLast);
    entry.el.classList.toggle('no-assistant-bubble', node.role === 'assistant' && !state.showAssistantBubble);
    entry.bodyEl.classList.toggle('has-html-panel', hasHtmlPanel);
    entry.el.setAttribute('mesid', String(node.index));
    entry.el.setAttribute('data-node-id', node.nodeId);
    entry.el.setAttribute('ch_name', node.name || '');
    entry.el.setAttribute('is_user', node.role === 'user' ? 'true' : 'false');
    entry.el.setAttribute('is_assistant', node.role === 'assistant' ? 'true' : 'false');
    entry.el.setAttribute('is_system', node.isHidden ? 'true' : 'false');

    // Patch header/footer only if metadata changed (zero iframe reload!)
    if (entry.metaHash !== metaHash) {
      const newHeader = buildHeaderEl(node);
      entry.el.replaceChild(newHeader, entry.headerEl);
      entry.headerEl = newHeader;
      const newFooter = buildFooterEl(node);
      entry.el.replaceChild(newFooter, entry.footerEl);
      entry.footerEl = newFooter;
      entry.metaHash = metaHash;
    }

    // Incremental per-block patching inside .mes_block (keeps sibling iframes and <details> intact!)
    const newEntries = [];
    const newFrameIds = [];
    let bodyCursor = entry.bodyEl.firstElementChild;
    contentBlocks.forEach((blk, bIdx) => {
      const bHash = blockHashOf(blk);
      const prev = entry.blockEntries[bIdx];
      const desiredType = blk.type === 'text'
        ? (blk.isHtmlPanel ? (blk.hasScript ? 'iframe' : 'shadow') : 'md')
        : blk.type;
      let curEntry = null;
      if (prev && prev.type === desiredType) {
        if (prev.hash === bHash) {
          curEntry = prev;
        } else if (desiredType === 'reasoning') {
          patchReasoningEl(prev.el, blk);
          curEntry = { type: prev.type, el: prev.el, hash: bHash, frameId: null };
        } else if (desiredType === 'md') {
          const md = prev.el.querySelector('.mes_md');
          if (md) {
            md.setAttribute('data-rikka-render-seq', String(Date.now()));
            populateMarkdownContent(md, blk.raw || '');
          }
          curEntry = { type: prev.type, el: prev.el, hash: bHash, frameId: null };
        } else if (desiredType === 'iframe' && prev.frameId) {
          // Only rebuild iframe if its HTML payload actually changed
          const built = buildSingleBlock(node, bIdx, blk, immediateFrames);
          if (built) {
            frameMap.delete(prev.frameId);
            entry.bodyEl.replaceChild(built.el, prev.el);
            curEntry = { type: built.type, el: built.el, hash: bHash, frameId: built.frameId };
          }
        }
      }
      if (!curEntry) {
        if (prev && prev.frameId) frameMap.delete(prev.frameId);
        const built = buildSingleBlock(node, bIdx, blk, immediateFrames);
        if (built) {
          if (prev && prev.el && prev.el.parentNode === entry.bodyEl) {
            entry.bodyEl.replaceChild(built.el, prev.el);
          } else {
            entry.bodyEl.insertBefore(built.el, bodyCursor || null);
          }
          curEntry = { type: built.type, el: built.el, hash: bHash, frameId: built.frameId };
        }
      }
      if (curEntry) {
        newEntries.push(curEntry);
        if (curEntry.frameId) newFrameIds.push(curEntry.frameId);
        if (curEntry.el !== bodyCursor) {
          entry.bodyEl.insertBefore(curEntry.el, bodyCursor || null);
        }
        bodyCursor = curEntry.el.nextElementSibling;
      }
    });
    // Remove excess old block entries
    for (let i = contentBlocks.length; i < entry.blockEntries.length; i++) {
      const old = entry.blockEntries[i];
      if (old.frameId) frameMap.delete(old.frameId);
      if (old.el && old.el.parentNode === entry.bodyEl) entry.bodyEl.removeChild(old.el);
    }
    entry.blockEntries = newEntries;
    entry.frameIds = newFrameIds;

    // Media attachments
    const mediaHash = `${mediaImages.length}|${mediaFiles.length}|${hashStr(JSON.stringify(mediaImages))}|${hashStr(JSON.stringify(mediaFiles))}`;
    if (entry.mediaHash !== mediaHash) {
      if (entry.mediaEl && entry.mediaEl.parentNode === entry.bodyEl) {
        entry.bodyEl.removeChild(entry.mediaEl);
      }
      entry.mediaEl = (mediaImages.length > 0 || mediaFiles.length > 0)
        ? buildMediaFrag(mediaImages, mediaFiles)
        : null;
      entry.mediaHash = mediaHash;
    }
    if (entry.mediaEl && entry.mediaEl.parentNode !== entry.bodyEl) {
      entry.bodyEl.appendChild(entry.mediaEl);
    }

    // Translation
    const transHash = hashStr(node.translation || '');
    if (entry.transHash !== transHash) {
      if (entry.transEl && entry.transEl.parentNode === entry.bodyEl) {
        entry.bodyEl.removeChild(entry.transEl);
      }
      if (node.translation) {
        const tr = document.createElement('div');
        tr.className = 'mes_translation';
        tr.textContent = node.translation;
        entry.transEl = tr;
      } else {
        entry.transEl = null;
      }
      entry.transHash = transHash;
    }
    if (entry.transEl && entry.transEl.parentNode !== entry.bodyEl) {
      entry.bodyEl.appendChild(entry.transEl);
    }

    return entry;
  }

  function clearExtras() {
    chatEl.querySelectorAll('.chat_error_card, .chat_loading_row, .chat_suggestions, .chat-empty').forEach((n) => n.remove());
  }

  function renderExtras() {
    clearExtras();
    if ((state.nodes || []).length === 0 && !state.loading && (state.errors || []).length === 0) {
      const empty = document.createElement('div');
      empty.className = 'chat-empty';
      empty.textContent = '单 WebView 模式已启用 · 发送消息开始对话';
      chatEl.insertBefore(empty, sentinelEl);
    }
    (state.errors || []).forEach((err) => {
      const c = document.createElement('div');
      c.className = 'chat_error_card';
      const txt = document.createElement('span');
      txt.textContent = err.message || '请求出错';
      const x = document.createElement('button');
      x.className = 'mes_btn';
      x.textContent = '✕';
      x.onclick = () => emitAction({ type: 'dismiss_error', errorId: err.id });
      c.appendChild(txt);
      c.appendChild(x);
      chatEl.appendChild(c);
    });
    if (state.loading) {
      const row = document.createElement('div');
      row.className = 'chat_loading_row';
      const sp = document.createElement('span');
      sp.className = 'chat_spinner';
      const tx = document.createElement('span');
      tx.textContent = state.processingStatus || '正在生成…';
      row.appendChild(sp);
      row.appendChild(tx);
      chatEl.appendChild(row);
    }
    if ((state.suggestions || []).length > 0 && !state.loading) {
      const wrap = document.createElement('div');
      wrap.className = 'chat_suggestions';
      state.suggestions.forEach((sg) => {
        const b = document.createElement('button');
        b.type = 'button';
        b.className = 'chat_suggestion_chip';
        b.textContent = sg;
        b.onclick = () => emitAction({ type: 'suggestion', text: sg });
        wrap.appendChild(b);
      });
      chatEl.appendChild(wrap);
    }
  }

  function reconcileNodes(nextNodes) {
    clearExtras();
    const nextIds = new Set(nextNodes.map((n) => n.nodeId));
    for (const [id, entry] of Array.from(nodeMap.entries())) {
      if (!nextIds.has(id)) {
        entry.frameIds.forEach((fid) => frameMap.delete(fid));
        if (entry.el.parentNode) entry.el.parentNode.removeChild(entry.el);
        nodeMap.delete(id);
      }
    }
    const total = nextNodes.length;
    const immediateFrames = total <= 3; // small chats mount instantly; large chats throttle 1/rAF
    nextNodes.forEach((node, idx) => {
      const isLast = idx === total - 1;
      const existing = nodeMap.get(node.nodeId);
      const entry = buildOrPatchNode(node, isLast, existing, immediateFrames || idx >= total - 2);
      if (!existing) {
        chatEl.insertBefore(entry.el, sentinelEl);
      }
      nodeMap.set(node.nodeId, entry);
    });
    // Ensure DOM order matches nextNodes before sentinel using element siblings (text nodes would trigger false insertBefore & iframe reload!)
    let cursor = chatEl.firstElementChild;
    nextNodes.forEach((node) => {
      const entry = nodeMap.get(node.nodeId);
      if (!entry) return;
      if (entry.el !== cursor) {
        chatEl.insertBefore(entry.el, cursor === sentinelEl ? sentinelEl : (cursor || sentinelEl));
      } else {
        cursor = entry.el.nextElementSibling;
      }
    });
    if (sentinelEl.parentNode !== chatEl) chatEl.appendChild(sentinelEl);
    renderExtras();
  }

  window.__rikkaChatStreamSync = function(payload) {
    if (!payload || typeof payload !== 'object') return;
    const wasBoot = state.bootstrapped;
    if (!wasBoot) chatEl.setAttribute('data-rikka-bootstrapping', 'true');
    if (payload.theme) applyTheme(payload.theme);
    state.errors = Array.isArray(payload.errors) ? payload.errors : [];
    state.suggestions = Array.isArray(payload.suggestions) ? payload.suggestions : [];
    state.loading = !!payload.loading;
    state.processingStatus = payload.processingStatus || '';
    state.autoScroll = payload.autoScroll !== false;
    const prevCount = state.nodes.length;
    const nextNodes = Array.isArray(payload.nodes) ? payload.nodes : [];
    state.nodes = nextNodes;
    const maxScrollNow = Math.max(0, chatEl.scrollHeight - chatEl.clientHeight);
    const nearBottomNow = (maxScrollNow - chatEl.scrollTop) <= 64;
    const shouldStick = state.autoScroll && !userTouching && (nearBottomNow || prevCount === 0);
    const anchor = (wasBoot && !shouldStick) ? captureScrollAnchor() : null;
    reconcileNodes(nextNodes);
    if (!wasBoot) {
      state.bootstrapped = true;
      chatEl.removeAttribute('data-rikka-bootstrapping');
    }
    if (shouldStick) {
      requestAnimationFrame(() => {
        if (!userTouching) chatEl.scrollTop = chatEl.scrollHeight;
      });
    } else if (anchor) {
      restoreScrollAnchor(anchor);
    }
    reportScrollState();
  };

  window.__rikkaChatStreamScroll = {
    toBottom() {
      userNearBottom = true;
      chatEl.scrollTop = chatEl.scrollHeight;
      reportScrollState();
    },
    toTop() {
      chatEl.scrollTop = 0;
      reportScrollState();
    },
    toIndex(idx) {
      const el = chatEl.querySelector(`.mes[mesid="${Number(idx)}"]`);
      if (el) el.scrollIntoView({ behavior: 'smooth', block: 'center' });
      reportScrollState();
    },
    by(deltaPx) {
      chatEl.scrollTop += Number(deltaPx) || 0;
      reportScrollState();
    },
  };

  // Layered back-navigation hook (TauriTavern pattern)
  window.__rikkaChatStreamBack = function() {
    for (const iframe of frameMap.values()) {
      try {
        const w = iframe.contentWindow;
        if (w && typeof w.__rikkaHandleBack === 'function' && w.__rikkaHandleBack()) return true;
        const doc = w && w.document;
        const openDialog = doc && doc.querySelector('dialog[open]');
        if (openDialog && typeof openDialog.close === 'function') {
          openDialog.close();
          return true;
        }
      } catch (_) {}
    }
    return false;
  };

  window.__rikkaChatStreamInsets = function(topPx, bottomPx) {
    const root = document.documentElement.style;
    if (typeof topPx === 'number' && isFinite(topPx)) root.setProperty('--rikka-pad-top', Math.max(0, Math.round(topPx)) + 'px');
    if (typeof bottomPx === 'number' && isFinite(bottomPx)) root.setProperty('--rikka-pad-bottom', Math.max(0, Math.round(bottomPx)) + 'px');
    if (state.autoScroll && !userTouching && userNearBottom) {
      requestAnimationFrame(() => {
        if (!userTouching && userNearBottom) chatEl.scrollTop = chatEl.scrollHeight;
      });
    }
  };

  let lastClientHeight = chatEl.clientHeight || 0;
  function reportScrollState() {
    scrollRaf = 0;
    const maxScroll = Math.max(0, chatEl.scrollHeight - chatEl.clientHeight);
    const atBottom = (maxScroll - chatEl.scrollTop) <= 64;
    // Do not clear userNearBottom mid-resize when keyboard shrinks clientHeight before ResizeObserver pins scrollTop.
    if (Math.abs((chatEl.clientHeight || 0) - lastClientHeight) <= 1) {
      userNearBottom = atBottom;
    }
    const canBack = chatEl.scrollTop > 8;
    const canFwd = (maxScroll - chatEl.scrollTop) > 8;
    try {
      if (window.RikkaChatStream && typeof window.RikkaChatStream.onScrollState === 'function') {
        window.RikkaChatStream.onScrollState(atBottom, canBack, canFwd);
      }
    } catch (_) {}
  }

  function handleViewportResize() {
    const nextH = chatEl.clientHeight || 0;
    const shrank = nextH < lastClientHeight - 1;
    lastClientHeight = nextH;
    if (shrank && state.autoScroll && !userTouching && userNearBottom) {
      chatEl.scrollTop = chatEl.scrollHeight;
    }
    reportScrollState();
  }
  if (typeof ResizeObserver === 'function') {
    try { new ResizeObserver(handleViewportResize).observe(chatEl); } catch (_) {}
  }
  window.addEventListener('resize', handleViewportResize, { passive: true });

  chatEl.addEventListener('scroll', () => {
    if (!scrollRaf) scrollRaf = requestAnimationFrame(reportScrollState);
  }, { passive: true });

  const markTouchStart = () => { userTouching = true; };
  const markTouchEnd = () => { userTouching = false; };
  chatEl.addEventListener('touchstart', markTouchStart, { passive: true });
  chatEl.addEventListener('touchend', markTouchEnd, { passive: true });
  chatEl.addEventListener('touchcancel', markTouchEnd, { passive: true });
  chatEl.addEventListener('pointerdown', markTouchStart, { passive: true });
  chatEl.addEventListener('pointerup', markTouchEnd, { passive: true });
  chatEl.addEventListener('pointercancel', markTouchEnd, { passive: true });

  log('info', '[route3] chat-stream.js v2 ready');
})();
