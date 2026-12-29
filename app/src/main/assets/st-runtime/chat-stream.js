(() => {
  'use strict';

  const chatEl = document.getElementById('chat');
  const sentinelEl = document.getElementById('chat-bottom-sentinel');
  const nodeMap = new Map(); // nodeId -> { hash, el, frameIds }
  const frameMap = new Map(); // frameId -> iframe
  let state = {
    nodes: [],
    errors: [],
    suggestions: [],
    loading: false,
    processingStatus: '',
    autoScroll: true,
    showAssistantBubble: true,
    dark: false,
  };
  let userNearBottom = true;
  let katexPromise = null;
  let scrollRaf = 0;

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

  function normalizePanelHtml(raw) {
    let html = stripCodeFence(raw);
    html = html
      .replace(/<link[^>]*fonts\.googleapis\.com[^>]*>/gi, '')
      .replace(/@import\s+url\([^)]*fonts\.googleapis\.com[^)]*\)\s*;?/gi, '')
      .replace(/(src|href)=["']embeded:\/\/([^"']+)["']/gi, '$1="https://appassets.androidplatform.net/charx_assets/lookup/$2"')
      .replace(/(src|href)=["']ccdefault:([^"']+)["']/gi, '$1="https://appassets.androidplatform.net/charx_assets/lookup/$2"');
    return html;
  }

  function applyTheme(theme) {
    if (!theme) return;
    state.dark = !!theme.dark;
    state.showAssistantBubble = theme.showAssistantBubble !== false;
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
    for (const iframe of frameMap.values()) {
      try {
        iframe.contentWindow && iframe.contentWindow.postMessage({
          type: 'rikka-theme',
          fg: theme.fg || '',
          dark: state.dark,
        }, '*');
      } catch (_) {}
    }
  }

  function buildIframeSrcDoc(frameId, msgIndex, rawHtml) {
    const bodyHtml = normalizePanelHtml(rawHtml);
    const fg = getComputedStyle(document.documentElement).getPropertyValue('--rikka-fg').trim() || (state.dark ? '#e6e1e5' : '#1d1b20');
    const isFullDoc = /<!doctype\s+html|<html[\s>]/i.test(bodyHtml);
    const bridgeScript = `<script>
(function(){
  var fid = ${JSON.stringify(frameId)};
  var mid = ${JSON.stringify(msgIndex)};
  window.__RIKKA_FRAME_ID__ = fid;
  window.__RIKKA_MESSAGE_ID__ = mid;
  try { if (!window.RikkaBridge && window.parent && window.parent.RikkaBridge) window.RikkaBridge = window.parent.RikkaBridge; } catch(_) {}
  function reportH(){
    try {
      var h = Math.ceil(Math.max(
        document.body ? document.body.scrollHeight : 0,
        document.documentElement ? document.documentElement.offsetHeight : 0
      ));
      if (h > 0 && window.parent) window.parent.postMessage({ type: 'rikka-frame-height', id: fid, h: h }, '*');
    } catch(_) {}
  }
  function triggerSend(text, auto){
    try {
      if (window.RikkaBridge && typeof window.RikkaBridge.panelCommand === 'function') {
        window.RikkaBridge.panelCommand(JSON.stringify({ id: 'f-' + Date.now(), kind: 'send_message', message: String(text || ''), autoSend: auto !== false }));
      }
    } catch(_) {}
  }
  window.triggerSlash = window.triggerSlash || function(cmd){
    try {
      if (window.RikkaBridge && typeof window.RikkaBridge.triggerSlash === 'function') return window.RikkaBridge.triggerSlash(String(cmd || ''));
    } catch(_) {}
    return '';
  };
  window.SillyTavern = window.SillyTavern || {
    getContext: function(){
      return {
        messageId: mid,
        executeSlashCommandsWithOptions: function(c){ return Promise.resolve(window.triggerSlash(c)); },
        eventSource: { on: function(){}, once: function(){}, emit: function(){} }
      };
    }
  };
  window.addEventListener('message', function(ev){
    if (ev && ev.data && ev.data.type === 'rikka-theme' && ev.data.fg) {
      document.documentElement.style.setProperty('--rikka-fg', ev.data.fg);
    }
  });
  var lastH = 0;
  function safeReport(){
    var h = Math.ceil(Math.max(document.body ? document.body.scrollHeight : 0, document.documentElement ? document.documentElement.offsetHeight : 0));
    if (h > 0 && Math.abs(h - lastH) > 2) { lastH = h; reportH(); }
  }
  function init(){
    if (window.ResizeObserver) {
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
  // Relay ST-style textarea/button clicks if card manipulates parent DOM selector
  window.__rikkaSendQuick = triggerSend;
})();
<\/script>`;
    const baseStyle = `<style>
:root { --rikka-fg: ${fg}; }
html, body { margin: 0; padding: 0; background: transparent; color: var(--rikka-fg); overflow-x: hidden; overflow-y: hidden; }
img { max-width: 100%; height: auto; }
*, *::before, *::after { transition-property: opacity, color, background-color, border-color, transform !important; }
</style>`;
    if (isFullDoc) {
      if (/<head[^>]*>/i.test(bodyHtml)) {
        return bodyHtml.replace(/<head[^>]*>/i, (m) => m + baseStyle + bridgeScript);
      }
      return baseStyle + bridgeScript + bodyHtml;
    }
    return `<!DOCTYPE html><html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1.0">${baseStyle}${bridgeScript}</head><body>${bodyHtml}</body></html>`;
  }

  window.addEventListener('message', (ev) => {
    const d = ev && ev.data;
    if (!d || d.type !== 'rikka-frame-height' || !d.id) return;
    const iframe = frameMap.get(d.id);
    if (!iframe) return;
    const h = Math.max(24, Math.min(Number(d.h) || 0, 24000));
    if (h > 0) iframe.style.height = h + 'px';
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

  function renderMarkdownBlock(text) {
    const wrap = document.createElement('div');
    wrap.className = 'mes_md';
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
      ensureKatex().then((k) => {
        if (!k) return;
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
    return wrap;
  }

  function buildMessageEl(node, isLast) {
    const el = document.createElement('div');
    el.className = 'mes auto_hide';
    if (isLast) el.classList.add('last_mes');
    if (node.role === 'assistant' && !state.showAssistantBubble) el.classList.add('no-assistant-bubble');
    el.setAttribute('mesid', String(node.index));
    el.setAttribute('data-node-id', node.nodeId);
    el.setAttribute('ch_name', node.name || '');
    el.setAttribute('is_user', node.role === 'user' ? 'true' : 'false');
    el.setAttribute('is_assistant', node.role === 'assistant' ? 'true' : 'false');
    el.setAttribute('is_system', node.isHidden ? 'true' : 'false');
    el.setAttribute('role', 'listitem');

    // Header
    const header = document.createElement('div');
    header.className = 'mes_header';
    const avWrap = document.createElement('div');
    avWrap.className = 'mesAvatarWrapper';
    if (node.avatarUrl) {
      const img = document.createElement('img');
      img.src = node.avatarUrl;
      img.alt = node.name || '';
      img.loading = 'lazy';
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
    el.appendChild(header);

    // Body
    const block = document.createElement('div');
    block.className = 'mes_block';
    const frameIds = [];
    const mediaImages = [];
    const mediaFiles = [];

    (node.blocks || []).forEach((blk, bIdx) => {
      if (blk.type === 'reasoning') {
        const d = document.createElement('details');
        d.className = 'mes_reasoning_details';
        if (blk.open) d.open = true;
        const sum = document.createElement('summary');
        sum.className = 'mes_reasoning_summary';
        sum.textContent = blk.title || '思考过程';
        const body = document.createElement('div');
        body.className = 'mes_reasoning';
        body.textContent = blk.text || '';
        d.appendChild(sum);
        d.appendChild(body);
        block.appendChild(d);
      } else if (blk.type === 'text') {
        const textWrap = document.createElement('div');
        textWrap.className = 'mes_text';
        if (blk.isHtmlPanel) {
          if (blk.hasScript) {
            const frameId = `${node.nodeId}_${bIdx}`;
            frameIds.push(frameId);
            const iframe = document.createElement('iframe');
            iframe.className = 'rikka-panel-frame';
            iframe.setAttribute('data-frame-id', frameId);
            iframe.setAttribute('sandbox', 'allow-scripts allow-same-origin allow-forms allow-modals allow-popups');
            iframe.srcdoc = buildIframeSrcDoc(frameId, node.index, blk.html || blk.raw || '');
            frameMap.set(frameId, iframe);
            textWrap.appendChild(iframe);
          } else {
            const host = document.createElement('div');
            host.className = 'rikka-shadow-host';
            const shadow = host.attachShadow({ mode: 'open' });
            const st = document.createElement('style');
            st.textContent = ':host{display:block;color:var(--rikka-fg);overflow-wrap:anywhere;}img{max-width:100%;height:auto;}';
            shadow.appendChild(st);
            const inner = document.createElement('div');
            inner.innerHTML = normalizePanelHtml(blk.html || blk.raw || '');
            shadow.appendChild(inner);
            textWrap.appendChild(host);
          }
        } else {
          textWrap.appendChild(renderMarkdownBlock(blk.raw || ''));
        }
        block.appendChild(textWrap);
      } else if (blk.type === 'tool' || blk.type === 'server_tool') {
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
        block.appendChild(card);
      } else if (blk.type === 'image') {
        mediaImages.push(blk);
      } else if (blk.type === 'video' || blk.type === 'audio' || blk.type === 'document') {
        mediaFiles.push(blk);
      }
    });

    if (mediaImages.length > 0) {
      const mw = document.createElement('div');
      mw.className = 'mes_media_wrapper';
      mediaImages.forEach((im) => {
        const img = document.createElement('img');
        img.className = 'mes_media_img';
        img.src = im.url;
        img.loading = 'lazy';
        img.onclick = () => emitAction({ type: 'open_image', url: im.url });
        mw.appendChild(img);
      });
      block.appendChild(mw);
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
      block.appendChild(fw);
    }

    if (node.translation) {
      const tr = document.createElement('div');
      tr.className = 'mes_translation';
      tr.textContent = node.translation;
      block.appendChild(tr);
    }

    el.appendChild(block);

    // Footer actions + swipes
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
    el.appendChild(footer);

    return { el, frameIds };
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
      chatEl.appendChild(empty);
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
    nextNodes.forEach((node, idx) => {
      const isLast = idx === nextNodes.length - 1;
      const existing = nodeMap.get(node.nodeId);
      if (existing && existing.hash === node.hash) {
        existing.el.classList.toggle('last_mes', isLast);
        existing.el.classList.toggle('no-assistant-bubble', node.role === 'assistant' && !state.showAssistantBubble);
        existing.el.setAttribute('mesid', String(node.index));
      } else {
        const built = buildMessageEl(node, isLast);
        if (existing) {
          existing.frameIds.forEach((fid) => frameMap.delete(fid));
          if (existing.el.parentNode) existing.el.parentNode.replaceChild(built.el, existing.el);
          else chatEl.appendChild(built.el);
        } else {
          chatEl.appendChild(built.el);
        }
        nodeMap.set(node.nodeId, { hash: node.hash, el: built.el, frameIds: built.frameIds });
      }
    });
    // Ensure DOM order matches nextNodes without moving already-ordered nodes (moving reloads iframes!).
    let cursor = chatEl.firstChild;
    nextNodes.forEach((node) => {
      const entry = nodeMap.get(node.nodeId);
      if (!entry) return;
      if (entry.el !== cursor) {
        chatEl.insertBefore(entry.el, cursor || null);
      }
      cursor = entry.el.nextSibling;
    });
    renderExtras();
  }

  window.__rikkaChatStreamSync = function(payload) {
    if (!payload || typeof payload !== 'object') return;
    if (payload.theme) applyTheme(payload.theme);
    state.errors = Array.isArray(payload.errors) ? payload.errors : [];
    state.suggestions = Array.isArray(payload.suggestions) ? payload.suggestions : [];
    state.loading = !!payload.loading;
    state.processingStatus = payload.processingStatus || '';
    state.autoScroll = payload.autoScroll !== false;
    const prevCount = state.nodes.length;
    const nextNodes = Array.isArray(payload.nodes) ? payload.nodes : [];
    state.nodes = nextNodes;
    const shouldStick = state.autoScroll && (userNearBottom || prevCount === 0);
    reconcileNodes(nextNodes);
    if (shouldStick) {
      requestAnimationFrame(() => {
        chatEl.scrollTop = chatEl.scrollHeight;
      });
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

  function reportScrollState() {
    scrollRaf = 0;
    const maxScroll = Math.max(0, chatEl.scrollHeight - chatEl.clientHeight);
    const atBottom = (maxScroll - chatEl.scrollTop) <= 64;
    userNearBottom = atBottom;
    const canBack = chatEl.scrollTop > 8;
    const canFwd = (maxScroll - chatEl.scrollTop) > 8;
    try {
      if (window.RikkaChatStream && typeof window.RikkaChatStream.onScrollState === 'function') {
        window.RikkaChatStream.onScrollState(atBottom, canBack, canFwd);
      }
    } catch (_) {}
  }

  chatEl.addEventListener('scroll', () => {
    if (!scrollRaf) scrollRaf = requestAnimationFrame(reportScrollState);
  }, { passive: true });

  log('info', '[route3] chat-stream.js ready');
})();
