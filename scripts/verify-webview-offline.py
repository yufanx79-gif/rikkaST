#!/usr/bin/env python3
"""
Self-contained offline Playwright Chromium smoke tests for rikkaST WebView assets.
Blocks ALL external network traffic and maps local assets via page.route().

Covers:
  1. app/src/main/assets/html/mark.html (offline Markdown, table, hljs, $VAR code protection,
     KaTeX + mhchem chemical formulas, lazy Mermaid rendering & non-loading when absent).
  2. app/src/main/assets/st-runtime/chat-stream.html (Route 3 Shadow DOM static card,
     scripted iframe srcdoc with RikkaBridge mirroring, streaming update preserving iframe bootId,
     tool_approve & suggestion actions, lazy KaTeX + mhchem).
  3. app/src/main/assets/st-runtime/panel-lite.html + panel-lite-bootstrap.js
     (GPU reduction CSS, atomic height transition snap with single panelResize emission,
      onRenderReady & onPanelResourcesSettled callbacks, and runtime.js anti-flicker hooks).
"""
import base64
import json
import mimetypes
import sys
import time
from pathlib import Path
from playwright.sync_api import sync_playwright

REPO = Path(__file__).resolve().parent.parent
ASSETS = REPO / "app/src/main/assets"
OPTIONAL_MEOW = Path("/home/antigravity/upload/fac3b7ce-385d-4774-9ba9-e0ee501ed3e6/Meowssiah-2.1.9-3-anuj47.json")

EXTRA_MIME = {
    ".js": "application/javascript; charset=utf-8",
    ".mjs": "application/javascript; charset=utf-8",
    ".css": "text/css; charset=utf-8",
    ".html": "text/html; charset=utf-8",
    ".json": "application/json; charset=utf-8",
    ".svg": "image/svg+xml",
    ".woff2": "font/woff2",
    ".woff": "font/woff",
    ".ttf": "font/ttf",
}

SYNTHETIC_ACCORDION_HTML = """<!DOCTYPE html>
<html lang="zh-CN">
<head>
<meta charset="UTF-8">
<style>
  * { margin: 0; padding: 0; box-sizing: border-box; }
  body { background: transparent; color: #eee; font-family: sans-serif; }
  .cat-header { padding: 12px; background: #2a2438; border-radius: 8px; cursor: pointer; }
  .cat-body { max-height: 0; overflow: hidden; transition: max-height 0.5s cubic-bezier(0.4, 0, 0.2, 1); background: #1e1a28; }
  .cat-body.open { max-height: 400px; }
  .cat-inner { padding: 12px; line-height: 1.6; }
</style>
</head>
<body>
  <div class="cat-header" onclick="var b=document.getElementById('cb');b.classList.toggle('open');b.style.maxHeight=b.classList.contains('open')?(b.scrollHeight+'px'):'0px';">猫猫之神思考中</div>
  <div class="cat-body" id="cb"><div class="cat-inner">__CONTENT__</div></div>
</body>
</html>
"""


def mime_for(path: Path) -> str:
    ext = path.suffix.lower()
    if ext in EXTRA_MIME:
        return EXTRA_MIME[ext]
    guess, _ = mimetypes.guess_type(str(path))
    return guess or "application/octet-stream"


def make_asset_router(prefix_url: str, base_dir: Path, blocked_external: list, local_hits: list):
    def handler(route):
        url = route.request.url
        if url.startswith(prefix_url):
            rel = url[len(prefix_url):].split("?", 1)[0].split("#", 1)[0].lstrip("/")
            fp = base_dir / rel
            if fp.is_file():
                local_hits.append(rel)
                route.fulfill(status=200, content_type=mime_for(fp), body=fp.read_bytes())
                return
            route.fulfill(status=404, body=f"missing asset: {rel}")
            return
        if url.startswith("data:") or url.startswith("about:") or url.startswith("blob:"):
            route.continue_()
            return
        blocked_external.append(url)
        route.abort()
    return handler


def test_mark_html(browser):
    print("\n=== TEST 1: mark.html offline rendering ===")
    template = (ASSETS / "html/mark.html").read_text(encoding="utf-8")
    md_with_mermaid = """# Offline Preview Test

Hello **rikkaST**!

| Key | Value |
| --- | --- |
| Status | OK |

- [x] Done
- [ ] Todo

```bash
echo "$HOME" and "$PATH" and $USER
```
Inline code: `$FOO` and `$BAR`.

```python
def greet(name: str) -> str:
    return f"hi {name}"
```

Inline math: $E = mc^2$.

$$\\ce{2H2 + O2 -> 2H2O}$$

Mermaid diagram:
```mermaid
flowchart LR
    A[Start] --> B[End]
```
"""
    md_no_mermaid = md_with_mermaid.split("Mermaid diagram:")[0]

    def run_case(label: str, md: str, expect_mermaid: bool):
        b64 = base64.b64encode(md.encode("utf-8")).decode("ascii")
        html = (
            template
            .replace("{{MARKDOWN_BASE64}}", b64)
            .replace("{{BACKGROUND_COLOR}}", "#1e1e1e")
            .replace("{{TEXT_COLOR}}", "#e6e6e6")
            .replace("{{SURFACE_VARIANT_COLOR}}", "#2c2c2c")
            .replace("{{OUTLINE_VARIANT_COLOR}}", "#444444")
            .replace("{{ON_SURFACE_VARIANT_COLOR}}", "#aaaaaa")
            .replace("{{PRIMARY_COLOR}}", "#8ab4f8")
        )
        blocked_ext, local_hits, page_errors = [], [], []
        ctx = browser.new_context()
        page = ctx.new_page()
        page.on("pageerror", lambda e: page_errors.append(str(e)))
        page.route("**/*", make_asset_router("https://rikkahub.local/assets/", ASSETS, blocked_ext, local_hits))
        page.route("https://rikkahub.local/mark-preview.html", lambda r: r.fulfill(status=200, content_type="text/html; charset=utf-8", body=html))

        t0 = time.perf_counter()
        page.goto("https://rikkahub.local/mark-preview.html", wait_until="load")
        page.wait_for_function("() => document.getElementById('content').innerHTML.length > 50", timeout=5000)
        if expect_mermaid:
            page.wait_for_selector(".mermaid svg", timeout=5000)
        else:
            page.wait_for_timeout(150)
        elapsed_ms = (time.perf_counter() - t0) * 1000

        res = page.evaluate("""() => ({
            hasTable: !!document.querySelector('table'),
            hasHljsKeyword: !!document.querySelector('code .hljs-keyword'),
            bashText: Array.from(document.querySelectorAll('pre code'))[0]?.textContent || '',
            inlineCodeText: Array.from(document.querySelectorAll('p code')).map(c => c.textContent),
            katexCount: document.querySelectorAll('.katex').length,
            katexErrors: document.querySelectorAll('.katex-error, [style*="cc0000"]').length,
            katexText: Array.from(document.querySelectorAll('.katex')).map(e => e.textContent).join(' | '),
            mermaidSvgCount: document.querySelectorAll('.mermaid svg').length,
        })""")
        ctx.close()
        print(f"  [{label}] elapsed={elapsed_ms:.0f}ms local_hits={len(local_hits)} blocked_ext={len(blocked_ext)} errors={len(page_errors)}")
        assert not blocked_ext, f"External requests leaked: {blocked_ext}"
        assert not page_errors, f"Page errors: {page_errors}"
        assert res["hasTable"] and res["hasHljsKeyword"]
        assert "$HOME" in res["bashText"] and "$PATH" in res["bashText"] and "$USER" in res["bashText"]
        assert "$FOO" in res["inlineCodeText"] and "$BAR" in res["inlineCodeText"]
        assert res["katexCount"] >= 2 and res["katexErrors"] == 0
        assert "H" in res["katexText"] and "2" in res["katexText"] and "O" in res["katexText"]
        has_mermaid_hit = "mermaid.min.js" in " ".join(local_hits)
        assert has_mermaid_hit == expect_mermaid, f"Mermaid lazy-load mismatch: {local_hits}"
        if expect_mermaid:
            assert res["mermaidSvgCount"] == 1

    run_case("with-mermaid", md_with_mermaid, expect_mermaid=True)
    run_case("no-mermaid", md_no_mermaid, expect_mermaid=False)


def test_chat_stream(browser):
    print("\n=== TEST 2: Route 3 chat-stream.html ===")
    blocked_ext, local_hits, page_errors, console_errors = [], [], [], []
    ctx = browser.new_context(viewport={"width": 412, "height": 915})
    page = ctx.new_page()
    page.on("pageerror", lambda e: page_errors.append(str(e)))
    page.on("console", lambda m: console_errors.append(m.text) if m.type == "error" else None)
    page.add_init_script("""
        if (window === window.top) {
            window.__actions = [];
            window.__scrolls = [];
            window.__panelCmds = [];
            window.RikkaChatStream = {
                onAction: (json) => window.__actions.push(JSON.parse(json)),
                onScrollState: (b, back, fwd) => window.__scrolls.push({b, back, fwd}),
                log: () => {},
            };
            window.RikkaBridge = {
                panelCommand: (json) => { window.__panelCmds.push(JSON.parse(json)); return '{"ok":true}'; },
                triggerSlash: (cmd) => 'OK:' + cmd,
            };
        }
    """)
    page.route("**/*", make_asset_router("https://appassets.androidplatform.net/st-runtime/", ASSETS / "st-runtime", blocked_ext, local_hits))
    page.goto("https://appassets.androidplatform.net/st-runtime/chat-stream.html", wait_until="load")

    base_theme = {
        "dark": True, "fg": "#e6e1e5", "muted": "#9a959e", "primary": "#d0bcff",
        "onPrimary": "#381e72", "surface": "#26232a", "surfaceUser": "#38304c",
        "surfaceElevated": "#322e38", "border": "#4a4458", "padTopPx": 64, "padBottomPx": 96,
        "fontScale": 1.0, "showAssistantBubble": True,
    }
    node0 = {
        "nodeId": "n-0", "messageId": "m-0", "index": 0, "hash": "h0",
        "role": "user", "name": "User", "modelName": "", "timestamp": "12:00",
        "usageSummary": "", "isHidden": False, "isFavorite": False,
        "selectIndex": 0, "swipeCount": 1, "translation": "", "isEditLocked": False,
        "blocks": [{"type": "text", "isHtmlPanel": False, "hasScript": False, "raw": "你好"}],
    }
    scripted_html = (
        '<button id="fire" onclick="window.RikkaBridge.panelCommand(JSON.stringify({id:\'t1\',kind:\'send_message\',message:\'hi from iframe\',autoSend:true}))">Send</button>'
        '<script>window.__bootId = Math.random().toString(36).slice(2);</script>'
    )
    node1 = {
        "nodeId": "n-1", "messageId": "m-1", "index": 1, "hash": "h1",
        "role": "assistant", "name": "Cat", "modelName": "test-model", "timestamp": "12:01",
        "usageSummary": "42 tok", "isHidden": False, "isFavorite": False,
        "selectIndex": 0, "swipeCount": 2, "translation": "", "isEditLocked": False,
        "blocks": [
            {"type": "reasoning", "title": "思考过程", "text": "分析", "open": True},
            {"type": "text", "isHtmlPanel": False, "hasScript": False, "raw": "```python\ndef ok(): return 1\n```\n公式 $$\\ce{H2O}$$"},
            {"type": "text", "isHtmlPanel": True, "hasScript": False, "html": "<div style='color:#ff9'>静态卡片</div>"},
            {"type": "text", "isHtmlPanel": True, "hasScript": True, "html": scripted_html},
            {"type": "tool", "toolCallId": "tc_1", "toolName": "calc", "input": "{\"x\":1}", "output": "", "status": "待确认", "needsApproval": True},
        ],
    }
    payload1 = {"theme": base_theme, "nodes": [node0, node1], "errors": [], "suggestions": ["继续描写"], "loading": False, "processingStatus": "", "autoScroll": True}
    page.evaluate("(p) => window.__rikkaChatStreamSync(p)", payload1)
    page.wait_for_selector("iframe", timeout=5000)
    page.wait_for_timeout(400)

    info = page.evaluate("""() => ({
        shadowCount: document.querySelectorAll('.rikka-shadow-host').length,
        shadowOk: document.querySelector('.rikka-shadow-host')?.shadowRoot?.textContent?.includes('静态卡片') || false,
        bootId: document.querySelector('iframe')?.contentWindow?.__bootId || '',
        katexCount: document.querySelectorAll('.katex').length,
        katexErrs: document.querySelectorAll('.katex-error, [style*="cc0000"]').length,
        hljsOk: !!document.querySelector('.hljs-keyword'),
    })""")
    assert not blocked_ext and info["shadowCount"] == 1 and info["shadowOk"] and info["bootId"]
    assert info["katexCount"] >= 1 and info["katexErrs"] == 0 and info["hljsOk"]

    page.frame_locator("iframe").first.locator("#fire").click()
    page.locator("button:has-text('允许'), button:has-text('批准'), button:has-text('确认')").first.click()
    page.locator(".chat_suggestion_chip").first.click()
    page.wait_for_timeout(100)

    node2 = {**node0, "nodeId": "n-2", "messageId": "m-2", "index": 2, "hash": "h2a", "role": "assistant", "blocks": [
        {"type": "reasoning", "id": "n-2:r0", "title": "思考过程", "text": "流式思考中", "finished": False, "durationSec": 0.0, "open": True},
        {"type": "text", "isHtmlPanel": False, "hasScript": False, "raw": "流式输出中..."},
    ]}
    page.evaluate("(p) => window.__rikkaChatStreamSync(p)", {**payload1, "nodes": [node0, node1, node2], "loading": True, "suggestions": []})
    page.wait_for_timeout(120)
    node2b = {**node2, "hash": "h2b", "blocks": [
        {"type": "reasoning", "id": "n-2:r0", "title": "思考过程", "text": "思考完成", "finished": True, "durationSec": 1.2, "open": False},
        {"type": "text", "isHtmlPanel": False, "hasScript": False, "raw": "流式输出完成。"},
    ]}
    page.evaluate("(p) => window.__rikkaChatStreamSync(p)", {**payload1, "nodes": [node0, node1, node2b], "loading": False})
    page.wait_for_timeout(150)

    # Verify autoCloseThinking collapses reasoning when user never clicked (guards async <details> toggle race)
    r2_auto_closed = page.evaluate("""() => {
        const d = document.querySelector('details[data-reasoning-key="n-2:r0"]');
        return !!d && d.open === false;
    }""")
    assert r2_auto_closed, "Reasoning autoCloseThinking failed (async toggle race)"

    # Verify explicit user click persists across subsequent updates
    page.locator('details[data-reasoning-key="n-2:r0"] summary').click()
    page.wait_for_timeout(100)
    node2c = {**node2b, "hash": "h2c", "blocks": [
        {"type": "reasoning", "id": "n-2:r0", "title": "思考过程", "text": "思考完成(更新)", "finished": True, "durationSec": 1.3, "open": False},
        {"type": "text", "isHtmlPanel": False, "hasScript": False, "raw": "流式输出完成。"},
    ]}
    page.evaluate("(p) => window.__rikkaChatStreamSync(p)", {**payload1, "nodes": [node0, node1, node2c], "loading": False})
    page.wait_for_timeout(120)
    r2_user_kept_open = page.evaluate("""() => {
        const d = document.querySelector('details[data-reasoning-key="n-2:r0"]');
        return !!d && d.open === true;
    }""")
    assert r2_user_kept_open, "User reasoning toggle was overwritten by streaming update"

    # Verify parent SillyTavern/TavernHelper globals & JS scroll anchor compensation on iframe resize
    compat_and_anchor = page.evaluate("""() => {
        const hasParentGlobals = !!(window.SillyTavern && window.SillyTavern.getContext && window.TavernHelper && window.tavern_events);
        const chat = document.getElementById('chat');
        const iframe = document.querySelector('iframe');
        const mes0 = document.querySelector('.mes[data-node-id="n-0"]');
        const mes2 = document.querySelector('.mes[data-node-id="n-2"]');
        chat.style.overflowAnchor = 'none';
        if (mes0) mes0.style.minHeight = '600px';
        if (iframe) iframe.style.height = '200px';
        if (mes2) mes2.style.minHeight = '1400px';
        chat.scrollTop = (mes2 ? mes2.offsetTop + 100 : 1500);
        return new Promise((resolve) => {
            requestAnimationFrame(() => {
                const beforeTop = chat.scrollTop;
                const fid = iframe ? iframe.getAttribute('data-frame-id') : '';
                window.postMessage({ type: 'rikka-frame-height', id: fid, h: 650 }, '*');
                setTimeout(() => {
                    resolve({ hasParentGlobals, delta: Math.round(chat.scrollTop - beforeTop), beforeTop, maxScroll: chat.scrollHeight - chat.clientHeight });
                }, 80);
            });
        });
    }""")
    assert compat_and_anchor["hasParentGlobals"], "Missing host-level SillyTavern/TavernHelper/tavern_events"
    assert abs(compat_and_anchor["delta"] - 450) <= 2, f"Scroll anchor failed on iframe resize: {compat_and_anchor}"

    # Verify __rikkaChatStreamInsets updates CSS vars without reloading iframe, unboxed HTML panel, footer pill, and viewport shrink bottom-stick
    layout_checks = page.evaluate("""() => {
        const beforeBoot = document.querySelector('iframe')?.contentWindow?.__bootId || '';
        window.__rikkaChatStreamInsets(40, 80);
        const padTop = document.documentElement.style.getPropertyValue('--rikka-pad-top');
        const padBottom = document.documentElement.style.getPropertyValue('--rikka-pad-bottom');
        const afterBoot = document.querySelector('iframe')?.contentWindow?.__bootId || '';
        const panelBlock = document.querySelector('.mes[data-node-id="n-1"] .mes_block');
        const panelCs = panelBlock ? getComputedStyle(panelBlock) : null;
        const footerEl = document.querySelector('.mes[data-node-id="n-1"] .mes_footer');
        const footerCs = footerEl ? getComputedStyle(footerEl) : null;
        const chNameEl = document.querySelector('.mes[data-node-id="n-1"] .ch_name');
        const chNameCs = chNameEl ? getComputedStyle(chNameEl) : null;
        return {
            insetOk: padTop === '40px' && padBottom === '80px' && beforeBoot === afterBoot,
            hasHtmlPanelClass: !!(panelBlock && panelBlock.classList.contains('has-html-panel')),
            panelBg: panelCs ? panelCs.backgroundColor : '',
            panelPadding: panelCs ? panelCs.paddingTop : '',
            footerBg: footerCs ? footerCs.backgroundColor : '',
            chNameBg: chNameCs ? chNameCs.backgroundColor : '',
        };
    }""")
    assert layout_checks["insetOk"], f"__rikkaChatStreamInsets failed or reloaded iframe: {layout_checks}"
    assert layout_checks["hasHtmlPanelClass"], f"Missing .has-html-panel class: {layout_checks}"
    assert layout_checks["panelBg"] == "rgba(0, 0, 0, 0)" and layout_checks["panelPadding"] == "0px", f"Double-box outer bubble still present: {layout_checks}"
    assert layout_checks["footerBg"] not in ("", "rgba(0, 0, 0, 0)"), f"Footer missing pill backdrop: {layout_checks}"
    assert layout_checks["chNameBg"] not in ("", "rgba(0, 0, 0, 0)"), f"Header name missing pill backdrop: {layout_checks}"

    # Verify generic jsDelivr -> raw.githubusercontent.com fallback in host, Shadow DOM, iframe, onerror-remove, pass-through on raw fail, and reused img element
    import base64
    TINY_PNG = base64.b64decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNk+M9QDwADhgGAWjR9awAAAABJRU5ErkJggg==")
    gh_hits = []
    def gh_router(route):
        url = route.request.url
        if "jsdelivr.net/gh/" in url:
            route.fulfill(status=403, body="blocked")
        elif "raw.githubusercontent.com/demo/repo/main/ok" in url or "raw.githubusercontent.com/demo/repo/main/second" in url:
            gh_hits.append(url)
            route.fulfill(status=200, content_type="image/png", body=TINY_PNG)
        elif "raw.githubusercontent.com/demo/repo/main/dead" in url:
            gh_hits.append(url)
            route.fulfill(status=404, body="missing")
        else:
            route.fallback()
    page.route("https://testingcf.jsdelivr.net/**", gh_router)
    page.route("https://gcore.jsdelivr.net/**", gh_router)
    page.route("https://raw.githubusercontent.com/**", gh_router)

    node3_fb = {
        "nodeId": "n-3", "messageId": "m-3", "index": 3, "hash": "h3",
        "role": "assistant", "name": "ImgTest", "modelName": "", "timestamp": "12:02",
        "usageSummary": "", "isHidden": False, "isFavorite": False,
        "selectIndex": 0, "swipeCount": 1, "translation": "", "isEditLocked": False,
        "blocks": [
            {"type": "text", "isHtmlPanel": True, "hasScript": False, "html": '<img id="shadow-ok" src="https://testingcf.jsdelivr.net/gh/demo/repo@main/ok_shadow.png" onerror="this.remove()">'},
            {"type": "text", "isHtmlPanel": True, "hasScript": True, "html": (
                '<img id="frame-ok" src="https://gcore.jsdelivr.net/gh/demo/repo@main/ok_frame.png" onerror="this.remove()">'
                '<img id="frame-dead" src="https://gcore.jsdelivr.net/gh/demo/repo@main/dead.png" onerror="this.dataset.cardFallback=\'1\'">'
                '<script>window.__swapImg = () => { const im = document.getElementById("frame-ok"); im.src = "https://testingcf.jsdelivr.net/gh/demo/repo@main/second.png"; };</script>'
            )},
        ],
    }
    page.evaluate("(p) => window.__rikkaChatStreamSync(p)", {**payload1, "nodes": [node0, node1, node2c, node3_fb], "loading": False})
    page.wait_for_timeout(500)
    fb_check = page.evaluate("""() => {
        const sh = document.querySelector('.mes[data-node-id="n-3"] .rikka-shadow-host')?.shadowRoot;
        const shImg = sh ? sh.getElementById('shadow-ok') : null;
        const fr = document.querySelector('.mes[data-node-id="n-3"] iframe')?.contentWindow?.document;
        const fOk = fr ? fr.getElementById('frame-ok') : null;
        const fDead = fr ? fr.getElementById('frame-dead') : null;
        return {
            shadowSrc: shImg ? shImg.src : '',
            shadowLoaded: !!(shImg && shImg.complete && shImg.naturalWidth > 0),
            frameSrc: fOk ? fOk.src : '',
            frameLoaded: !!(fOk && fOk.complete && fOk.naturalWidth > 0),
            deadPassedToCard: !!(fDead && fDead.dataset && fDead.dataset.cardFallback === '1'),
        };
    }""")
    assert fb_check["shadowLoaded"] and "raw.githubusercontent.com/demo/repo/main/ok_shadow.png" in fb_check["shadowSrc"], f"Shadow DOM jsDelivr fallback failed: {fb_check}"
    assert fb_check["frameLoaded"] and "raw.githubusercontent.com/demo/repo/main/ok_frame.png" in fb_check["frameSrc"], f"Iframe jsDelivr fallback failed: {fb_check}"
    assert fb_check["deadPassedToCard"], f"Failed GitHub Raw did not fall through to card onerror: {fb_check}"

    # Verify reused <img> element retries raw.githubusercontent.com for a second portrait URL
    page.evaluate("() => document.querySelector('.mes[data-node-id=\"n-3\"] iframe').contentWindow.__swapImg()")
    page.wait_for_timeout(350)
    swap_check = page.evaluate("""() => {
        const fOk = document.querySelector('.mes[data-node-id="n-3"] iframe')?.contentWindow?.document?.getElementById('frame-ok');
        return { src: fOk ? fOk.src : '', loaded: !!(fOk && fOk.complete && fOk.naturalWidth > 0) };
    }""")
    assert swap_check["loaded"] and "raw.githubusercontent.com/demo/repo/main/second.png" in swap_check["src"], f"Reused img jsDelivr fallback failed: {swap_check}"

    # Verify IME viewport shrink keeps chat pinned at bottom when user was near bottom
    page.evaluate("() => { window.__rikkaChatStreamInsets(0, 0); window.__rikkaChatStreamScroll.toBottom(); }")
    page.wait_for_timeout(120)
    page.set_viewport_size({"width": 412, "height": 520})
    page.wait_for_timeout(200)
    ime_stick = page.evaluate("""() => {
        const c = document.getElementById('chat');
        return { scrollTop: c.scrollTop, maxScroll: Math.max(0, c.scrollHeight - c.clientHeight) };
    }""")
    assert ime_stick["maxScroll"] - ime_stick["scrollTop"] <= 8, f"Viewport shrink lost bottom pin: {ime_stick}"

    after = page.evaluate("""() => ({
        bootId: document.querySelector('iframe')?.contentWindow?.__bootId || '',
        panelCmds: window.__panelCmds,
        actions: window.__actions,
    })""")
    ctx.close()
    assert after["bootId"] == info["bootId"], "Streaming update reloaded existing iframe"
    assert any(c.get("kind") == "send_message" for c in after["panelCmds"])
    assert any(a.get("type") == "tool_approve" and a.get("toolCallId") == "tc_1" for a in after["actions"])
    assert any(a.get("type") == "suggestion" for a in after["actions"])
    # Ignore intentionally triggered 403/404 image fallback console errors from gh_router
    unexpected_console_errors = [e for e in console_errors if "403" not in e and "404" not in e and "Failed to load resource" not in e]
    assert not page_errors and not unexpected_console_errors, f"Unexpected errors: page={page_errors} console={unexpected_console_errors}"
    print(f"  OK: shadow=1 iframe_preserved=True autoClose=True userToggle=True anchor=+450 insets=True unboxed_panel=True footer_pill=True gh_fallback={len(gh_hits)} ime_stick=True katex=1 cmds={len(after['panelCmds'])} actions={len(after['actions'])}")


def test_panel_lite_anti_flicker(browser):
    print("\n=== TEST 3: panel-lite-bootstrap.js anti-flicker ===")
    if OPTIONAL_MEOW.is_file():
        meow_data = json.loads(OPTIONAL_MEOW.read_text(encoding="utf-8"))
        raw_rep = meow_data["extensions"]["regex_scripts"][2]["replaceString"].strip()
        if raw_rep.startswith("```"):
            raw_rep = raw_rep.split("\n", 1)[1]
        if raw_rep.endswith("```"):
            raw_rep = raw_rep.rsplit("```", 1)[0]
        sample_html = raw_rep.replace("$1", "猫猫之神思考中\n- 校验人设\n- 规划剧情\n" * 6)
        fixture_name = "Meowssiah regex[2]"
    else:
        sample_html = SYNTHETIC_ACCORDION_HTML.replace("__CONTENT__", "思考内容<br>" * 12)
        fixture_name = "synthetic accordion"

    blocked_ext, local_hits, page_errors = [], [], []
    ctx = browser.new_context(viewport={"width": 412, "height": 120})
    page = ctx.new_page()
    page.on("pageerror", lambda e: page_errors.append(str(e)))
    page.add_init_script("""
        window.__heightReports = [];
        window.__readyEvents = [];
        window.__settledEvents = [];
        window.RikkaPanel = {
            getPendingKey: () => 'anti-flicker-test',
            onRenderReady: (k, h) => window.__readyEvents.push({k, h}),
            panelResize: (h) => window.__heightReports.push(h),
            onPanelResourcesSettled: (timedOut) => window.__settledEvents.push({timedOut}),
        };
    """)
    page.route("**/*", make_asset_router("https://appassets.androidplatform.net/st-runtime/", ASSETS / "st-runtime", blocked_ext, local_hits))
    page.goto("https://appassets.androidplatform.net/st-runtime/panel-lite.html", wait_until="load")
    page.evaluate("""(html) => {
        window.__rikkaSetGpuReduction(true);
        window.__rikkaSetHeightTransitionDisabled(true);
        window.__rikkaPanelMount(html, 'initial');
    }""", sample_html)
    page.wait_for_timeout(450)

    before = page.evaluate("""() => ({
        hasGpuStyle: !!(document.getElementById('rikka-gpu-reduction')?.textContent || '').includes('::before'),
        hasFilterNone: !!(document.getElementById('rikka-gpu-reduction')?.textContent || '').includes('filter:none'),
        readyLen: window.__readyEvents.length,
        settledLen: window.__settledEvents.length,
        h0: document.getElementById('rikka-panel-root').scrollHeight,
    })""")
    assert before["hasGpuStyle"] and before["hasFilterNone"] and before["readyLen"] >= 1 and before["settledLen"] >= 1

    page.evaluate("window.__heightReports = [];")
    page.evaluate("() => { const t = document.querySelector('.cat-header, [onclick]'); if (t) t.click(); }")
    page.wait_for_timeout(120)
    expanded = page.evaluate("""() => ({
        reports: window.__heightReports.slice(),
        hOpen: document.getElementById('rikka-panel-root').scrollHeight,
        running: document.getAnimations({subtree:true}).filter(a => a.playState === 'running' && /height/i.test(a.transitionProperty || '')).length,
    })""")
    assert expanded["hOpen"] > before["h0"] and expanded["running"] == 0 and len(expanded["reports"]) == 1, expanded

    snap = page.evaluate("""() => new Promise((resolve) => {
        const div = document.createElement('div');
        div.style.cssText = 'height:40px;transition:height 400ms linear;overflow:hidden;';
        document.getElementById('rikka-panel-root').appendChild(div);
        div.getBoundingClientRect();
        window.__heightReports = [];
        div.style.height = '240px';
        setTimeout(() => resolve({
            h: Math.round(div.getBoundingClientRect().height),
            reports: window.__heightReports.slice(),
            running: div.getAnimations().filter(a => a.playState === 'running').length,
        }), 80);
    })""")
    ctx.close()
    assert snap["h"] == 240 and snap["running"] == 0 and len(snap["reports"]) == 1, snap
    assert not page_errors

    rt = (ASSETS / "st-runtime/runtime.js").read_text(encoding="utf-8")
    for tok in ("window.__rikkaSetHeightTransitionDisabled", "snapHeightTransition", "thMergePromise"):
        assert tok in rt, f"Missing runtime.js hook: {tok}"
    print(f"  OK ({fixture_name}): h0={before['h0']} -> hOpen={expanded['hOpen']} reports={expanded['reports']} snap={snap}")


def test_runtime_host_and_ext_settings(browser):
    print("\n=== TEST 4: runtime.js host + ext-settings offline boot ===")
    ext_root = Path("/home/antigravity/ext-plugins/ST-BaiBai-Image")

    def make_runtime_router(blocked_ext, local_hits, enable_baibai=False):
        def handler(route):
            url = route.request.url
            if url == "https://appassets.androidplatform.net/version" or url.startswith("https://appassets.androidplatform.net/version?"):
                local_hits.append("version")
                route.fulfill(status=200, content_type="application/json; charset=utf-8", body='{"pkgVersion":"1.19.0","gitBranch":"release"}')
                return
            if url.startswith("https://appassets.androidplatform.net/st-runtime/"):
                rel = url.split("/st-runtime/", 1)[1].split("?", 1)[0].split("#", 1)[0].lstrip("/")
                fp = ASSETS / "st-runtime" / rel
                if fp.is_file():
                    local_hits.append(rel)
                    route.fulfill(status=200, content_type=mime_for(fp), body=fp.read_bytes())
                    return
                route.fulfill(status=404, body=f"missing st-runtime asset: {rel}")
                return
            if url.startswith("https://appassets.androidplatform.net/scripts/"):
                rel = url.split("/scripts/", 1)[1].split("?", 1)[0].split("#", 1)[0].lstrip("/")
                for cand in (ASSETS / "st-runtime/st-compat" / rel, ASSETS / "st-runtime" / rel):
                    if cand.is_file():
                        local_hits.append(f"scripts/{rel}")
                        route.fulfill(status=200, content_type=mime_for(cand), body=cand.read_bytes())
                        return
                route.fulfill(status=200, content_type="application/javascript; charset=utf-8", body="export default {};\n")
                return
            if enable_baibai and url.startswith("https://appassets.androidplatform.net/st-extensions/ST-BaiBai-Image/"):
                rel = url.split("/st-extensions/ST-BaiBai-Image/", 1)[1].split("?", 1)[0].split("#", 1)[0].lstrip("/")
                fp = ext_root / rel
                if fp.is_file():
                    local_hits.append(f"ext/ST-BaiBai-Image/{rel}")
                    route.fulfill(status=200, content_type=mime_for(fp), body=fp.read_bytes())
                    return
                route.fulfill(status=404, body=f"missing ext asset: {rel}")
                return
            if url.startswith("data:") or url.startswith("about:") or url.startswith("blob:"):
                route.continue_()
                return
            blocked_ext.append(url)
            route.abort()
        return handler

    for page_name, expected_mode in (("index.html", "host"), ("extension-settings.html", "ext-settings"), ("panel.html", "panel")):
        blocked_ext, local_hits, page_errors = [], [], []
        ctx = browser.new_context()
        page = ctx.new_page()
        page.on("pageerror", lambda e: page_errors.append(str(e)))
        page.add_init_script("""
            window.__emittedEvents = [];
            window.RikkaPanel = {
                onPanelRuntimeReady: () => {},
                getPendingHtml: () => '',
                getPendingKey: () => 'rt-smoke',
                onRenderReady: () => {},
                panelResize: () => {},
                onPanelResourcesSettled: () => {},
                onPanelError: () => {},
            };
            window.RikkaBridge = {
                emitEvent: (name, payload) => {
                    let parsed = null;
                    try { parsed = payload ? JSON.parse(payload) : null; } catch (_) {}
                    window.__emittedEvents.push({ name, payload: parsed });
                },
                log: () => {},
                getSettingsJson: () => '{}',
                getChatJson: () => '[]',
                getCharacterJson: () => '{}',
                getPresetsJson: () => '{}',
                getActivePresetName: () => '',
                getLorebooksJson: () => '[]',
                getRegexScriptsJson: () => '[]',
                getQuickRepliesJson: () => '[]',
                getTavernScriptsJson: () => '[]',
                getAllThirdPartyExtensionsJson: () => '[{"folder":"ST-BaiBai-Image"}]',
                getThirdPartyDisabledJson: () => '[]',
                getVariablesJson: () => '{}',
                getGlobalVariablesJson: () => '{}',
                getWorldInfoSettingsJson: () => '{}',
                getPersonasJson: () => '[]',
                getGroupChatsJson: () => '[]',
                getApiConnectionsJson: () => '[]',
            };
        """)
        page.route("**/*", make_runtime_router(blocked_ext, local_hits))
        t0 = time.perf_counter()
        page.goto(f"https://appassets.androidplatform.net/st-runtime/{page_name}", wait_until="load")
        page.wait_for_function(
            "() => window.__emittedEvents.some(e => e.name === 'runtime_imported')",
            timeout=10000,
        )
        if expected_mode == "panel":
            page.wait_for_function(
                "() => typeof window.__rikkaSetHeightTransitionDisabled === 'function'",
                timeout=5000,
            )
        elapsed_ms = int((time.perf_counter() - t0) * 1000)
        info = page.evaluate("""async () => {
            const ev = window.__emittedEvents.find(e => e.name === 'runtime_imported');
            const ctx = window.SillyTavern && typeof window.SillyTavern.getContext === 'function'
                ? window.SillyTavern.getContext() : null;
            const discRes = await fetch('/api/extensions/discover');
            const discovered = discRes.ok ? await discRes.json() : null;
            return {
                mode: ev && ev.payload ? ev.payload.mode : '',
                hasCtx: !!ctx,
                hasPresetMgr: !!(ctx && typeof ctx.getPresetManager === 'function'),
                hasSlashParser: !!(ctx && ctx.SlashCommandParser && ctx.SlashCommandParser.commands),
                hasSnapHook: typeof window.__rikkaSetHeightTransitionDisabled === 'function',
                discovered,
            };
        }""")
        ctx.close()
        assert info["mode"] == expected_mode, f"{page_name}: expected mode={expected_mode}, got {info}"
        assert info["hasCtx"] and info["hasPresetMgr"] and info["hasSlashParser"], info
        assert info["discovered"] == [{"type": "local", "name": "third-party/ST-BaiBai-Image"}], f"{page_name} bad /api/extensions/discover: {info['discovered']}"
        if expected_mode == "panel":
            assert info["hasSnapHook"], f"{page_name} missing __rikkaSetHeightTransitionDisabled: {info}"
        assert not blocked_ext, f"{page_name} leaked external requests: {blocked_ext}"
        assert not page_errors, f"{page_name} pageerror: {page_errors}"
        print(f"  OK [{page_name}] mode={info['mode']} elapsed={elapsed_ms}ms snapHook={info['hasSnapHook']} discover=OK local_hits={len(local_hits)} blocked_ext=0 errors=0")

    if (ext_root / "manifest.json").is_file():
        manifest = json.loads((ext_root / "manifest.json").read_text(encoding="utf-8"))
        js_rel = manifest.get("js", "dist/index.js")
        blocked_ext, local_hits, page_errors = [], [], []
        ctx = browser.new_context()
        page = ctx.new_page()
        page.on("pageerror", lambda e: page_errors.append(str(e)))
        page.add_init_script("""
            window.__emittedEvents = [];
            window.RikkaBridge = {
                emitEvent: (name, payload) => window.__emittedEvents.push({ name, payload }),
                log: () => {},
                getSettingsJson: () => '{}',
                getChatJson: () => '[]',
                getCharacterJson: () => '{}',
                getPresetsJson: () => '{}',
                getActivePresetName: () => '',
                getLorebooksJson: () => '[]',
                getRegexScriptsJson: () => '[]',
                getQuickRepliesJson: () => '[]',
                getTavernScriptsJson: () => '[]',
                getAllThirdPartyExtensionsJson: () => '[]',
                getThirdPartyDisabledJson: () => '[]',
                getVariablesJson: () => '{}',
                getGlobalVariablesJson: () => '{}',
                getWorldInfoSettingsJson: () => '{}',
                getPersonasJson: () => '[]',
                getGroupChatsJson: () => '[]',
                getApiConnectionsJson: () => '[]',
            };
        """)
        page.route("**/*", make_runtime_router(blocked_ext, local_hits, enable_baibai=True))
        page.goto("https://appassets.androidplatform.net/st-runtime/index.html", wait_until="load")
        page.wait_for_function(
            "() => window.__emittedEvents.some(e => e.name === 'runtime_imported')",
            timeout=10000,
        )
        plugin_res = page.evaluate(
            """async (url) => {
                try {
                    await import(url);
                    return { ok: true, err: '' };
                } catch (e) {
                    return { ok: false, err: String(e && e.stack ? e.stack : e) };
                }
            }""",
            f"https://appassets.androidplatform.net/st-extensions/ST-BaiBai-Image/{js_rel}",
        )
        ctx.close()
        assert plugin_res["ok"], f"ST-BaiBai-Image import failed: {plugin_res['err']}"
        assert not blocked_ext, f"ST-BaiBai-Image external requests: {blocked_ext}"
        assert not page_errors, f"ST-BaiBai-Image pageerrors: {page_errors}"
        print(f"  OK [ST-BaiBai-Image] loaded {js_rel} local_hits={len(local_hits)} blocked_ext=0 errors=0")


def test_optional_real_plugins(browser):
    print("\n=== TEST 5: optional 6-plugin offline load (faithful asset routing) ===")
    all_needs = Path("/home/antigravity/ext-plugins/all-needs-extracted")
    baibai = Path("/home/antigravity/ext-plugins/ST-BaiBai-Image")
    candidates = [
        ("ST-Prompt-Template-1.16", all_needs / "ST-Prompt-Template-1.16"),
        ("LittleWhiteBox-3.1.7", all_needs / "LittleWhiteBox-3.1.7"),
        ("ST-iPhonie-main", all_needs / "ST-iPhonie-main"),
        ("JS-Slash-Runner-main", all_needs / "JS-Slash-Runner-main"),
        ("st-memory-enhancement-2.2.0", all_needs / "st-memory-enhancement-2.2.0"),
        ("ST-BaiBai-Image", baibai),
    ]
    present = [(name, root) for name, root in candidates if (root / "manifest.json").is_file()]
    if not present:
        print("  [SKIP] No optional local plugin fixtures found on disk.")
        return

    import re
    import urllib.parse

    suffix_re = re.compile(r"(?i)-(?:main|master|dev|release|v?\d+(?:\.\d+)*(?:-[a-z0-9._-]+)?)$")
    jquery_re = re.compile(r"^jquery(?:-\d+(?:\.\d+)*)?(?:\.min)?\.js$")
    lodash_re = re.compile(r"^lodash(?:-\d+(?:\.\d+)*)?(?:\.min)?\.js$")
    dever_re = re.compile(r"^/npm/((?:@[^/]+/)?[^/@]+)@[^/]+(.*)$")
    offline_hosts = {"fonts.googleapis.com", "fonts.gstatic.com", "use.fontawesome.com", "kit.fontawesome.com", "at.alicdn.com", "ka-f.fontawesome.com"}
    cdn_hosts = {"cdn.jsdelivr.net", "testingcf.jsdelivr.net", "fastly.jsdelivr.net", "gcore.jsdelivr.net", "cdnjs.cloudflare.com", "unpkg.com", "esm.sh", "cdn.bootcdn.net", "s4.zstatic.net"}

    def is_plausible(rel: str) -> bool:
        if not (rel.endswith(".js") or rel.endswith(".mjs")):
            return False
        return all(seg and seg not in (".", "..") and re.fullmatch(r"[A-Za-z0-9_.\-]+", seg) for seg in rel.split("/"))

    def resolve_st_compat(path: str):
        if path == "/script.js" or (path.endswith("/script.js") and path.startswith("/scripts/")):
            return "st-runtime/st-compat/script.js"
        if path == "/lib.js" or (path.endswith("/lib.js") and path.startswith("/scripts/")):
            return "st-runtime/st-compat/lib.js"
        m = re.fullmatch(r"/(?:[A-Za-z0-9_.-]+/)*lib/([A-Za-z0-9_.-]+)", path)
        if m:
            rel = m.group(1)
            return f"st-runtime/vendor/lib/{rel}" if is_plausible(rel) else None
        if path.startswith("/scripts/extensions/"):
            inner = path[len("/scripts/extensions/"):]
            if is_plausible(inner) and (ASSETS / "st-runtime/st-compat" / inner).is_file():
                return f"st-runtime/st-compat/{inner}"
            without_ext = path[len("/scripts/"):]
            return f"st-runtime/st-compat/{without_ext}" if is_plausible(without_ext) else None
        if path == "/scripts/events.js":
            return "st-runtime/vendor/st/events.js"
        if path == "/scripts/eventemitter.js":
            return "st-runtime/vendor/st/eventemitter.js"
        for prefix, target in (
            ("/shims/", "st-runtime/shims/"),
            ("/vendor/", "st-runtime/vendor/"),
            ("/st-compat/", "st-runtime/st-compat/"),
            ("/scripts/", "st-runtime/st-compat/"),
        ):
            if path.startswith(prefix):
                rel = path[len(prefix):]
                return f"{target}{rel}" if is_plausible(rel) else None
        if path.startswith("/") and "/" not in path[1:]:
            rel = path[1:]
            if is_plausible(rel) and (ASSETS / "st-runtime/st-compat" / rel).is_file():
                return f"st-runtime/st-compat/{rel}"
        return None

    def resolve_cdn_fallback(path: str):
        lower = path.split("?", 1)[0].split("#", 1)[0].lower()
        fname = lower.rsplit("/", 1)[-1]
        if not fname:
            return None
        if jquery_re.match(fname):
            return ("asset", "st-runtime/vendor/lib/jquery-3.5.1.min.js")
        if fname in ("vue-router.global.prod.min.js", "vue-router.global.prod.js"):
            return ("asset", "st-runtime/vendor/lib/vue-router.global.prod.js")
        if fname in ("vue.runtime.global.prod.min.js", "vue.runtime.global.prod.js"):
            return ("asset", "st-runtime/vendor/lib/vue.runtime.global.prod.js")
        if lodash_re.match(fname):
            return ("asset", "st-runtime/vendor/lib/lodash.min.js")
        if fname.startswith("toastr") and fname.endswith(".js"):
            return ("asset", "st-runtime/vendor/lib/toastr.min.js")
        if fname.startswith("select2") and fname.endswith(".js"):
            return ("asset", "st-runtime/vendor/lib/select2.min.js")
        if fname.startswith("select2") and fname.endswith(".css"):
            return ("asset", "st-runtime/vendor/lib/select2.min.css")
        if fname.startswith("katex") and fname.endswith(".js"):
            return ("asset", "st-runtime/vendor/katex/katex.min.js")
        if fname.startswith("katex") and fname.endswith(".css"):
            return ("asset", "st-runtime/vendor/katex/katex.min.css")
        if "font-awesome" in fname or "fontawesome" in fname or fname.endswith((".css", ".woff2", ".woff", ".ttf")):
            return ("empty", lower)
        return None

    for folder, root in present:
        manifest = json.loads((root / "manifest.json").read_text(encoding="utf-8"))
        js_rel = manifest.get("js", "index.js")
        alias = suffix_re.sub("", folder.strip()).lower()
        blocked_ext, missing_local, page_errors, local_hits = [], [], [], []

        def make_router(root=root, folder=folder, alias=alias, blocked_ext=blocked_ext, missing_local=missing_local, local_hits=local_hits):
            def serve_tp(route, tp_path):
                rest = tp_path[len("/scripts/extensions/third-party/"):]
                segs = [s for s in rest.split("/") if s]
                if len(segs) >= 2 and (segs[0] == folder or suffix_re.sub("", segs[0].strip()).lower() == alias):
                    fp = root / "/".join(segs[1:])
                    if fp.is_file():
                        local_hits.append(f"ext:{folder}")
                        route.fulfill(status=200, content_type=mime_for(fp), body=fp.read_bytes())
                        return
                missing_local.append(tp_path)
                route.fulfill(status=404, body="missing tp")

            def handler(route):
                url = route.request.url
                if url.startswith(("data:", "about:", "blob:")):
                    route.continue_()
                    return
                parsed = urllib.parse.urlparse(url)
                host = (parsed.hostname or "").lower()
                path = urllib.parse.unquote(parsed.path or "")
                lower = path.lower()
                if host == "api.muyoo.com.cn":
                    route.fulfill(status=200, content_type="application/json", body='{"success":true,"isLatest":true}')
                    return
                if host in offline_hosts:
                    is_font = lower.endswith((".woff2", ".woff", ".ttf", ".otf"))
                    route.fulfill(status=200, content_type="font/woff2" if is_font else "text/css", body=b"" if is_font else b"/* offline */")
                    return
                if host in cdn_hosts:
                    cand = ASSETS / ("st-runtime/vendor" + path)
                    if cand.is_file():
                        local_hits.append(f"cdn:{path}")
                        route.fulfill(status=200, content_type=mime_for(cand), body=cand.read_bytes())
                        return
                    m = dever_re.match(path)
                    if m:
                        cand2 = ASSETS / ("st-runtime/vendor/npm/" + m.group(1) + m.group(2))
                        if cand2.is_file():
                            local_hits.append(f"cdn-dever:{path}")
                            route.fulfill(status=200, content_type=mime_for(cand2), body=cand2.read_bytes())
                            return
                    fb = resolve_cdn_fallback(path)
                    if fb:
                        kind, val = fb
                        if kind == "asset":
                            fp = ASSETS / val
                            if fp.is_file():
                                local_hits.append(f"cdn-fb:{val}")
                                route.fulfill(status=200, content_type=mime_for(fp), body=fp.read_bytes())
                                return
                        else:
                            is_font = val.endswith((".woff2", ".woff", ".ttf", ".otf"))
                            route.fulfill(status=200, content_type="font/woff2" if is_font else "text/css", body=b"" if is_font else b"/* offline */")
                            return
                    blocked_ext.append(url)
                    route.abort()
                    return
                if host != "appassets.androidplatform.net":
                    blocked_ext.append(url)
                    route.abort()
                    return
                if path.startswith("/scripts/extensions/third-party/"):
                    serve_tp(route, path); return
                if path.startswith("/st-runtime/scripts/extensions/third-party/"):
                    serve_tp(route, path[len("/st-runtime"):]); return
                if path.startswith("/third-party/"):
                    serve_tp(route, "/scripts/extensions" + path); return
                if path == "/version":
                    route.fulfill(status=200, content_type="application/json", body='{"pkgVersion":"1.19.0","gitBranch":"release"}'); return
                if path.startswith("/api/"):
                    route.fulfill(status=200, content_type="application/json", body='{}'); return
                mapped = resolve_st_compat(path)
                if mapped and (ASSETS / mapped).is_file():
                    fp = ASSETS / mapped
                    route.fulfill(status=200, content_type=mime_for(fp), body=fp.read_bytes()); return
                if path.startswith("/npm/") and (ASSETS / ("st-runtime/vendor" + path)).is_file():
                    fp = ASSETS / ("st-runtime/vendor" + path)
                    route.fulfill(status=200, content_type=mime_for(fp), body=fp.read_bytes()); return
                fp = ASSETS / path.lstrip("/")
                if fp.is_file():
                    route.fulfill(status=200, content_type=mime_for(fp), body=fp.read_bytes()); return
                missing_local.append(url)
                route.fulfill(status=404, body="not found")
            return handler

        ctx = browser.new_context()
        page = ctx.new_page()
        page.on("pageerror", lambda e, pe=page_errors: pe.append(str(e)))
        page.add_init_script("""
            window.__ev = [];
            window.RikkaBridge = {
                emitEvent: (n) => window.__ev.push(n),
                log: () => {},
                getSettingsJson: () => '{}', getChatJson: () => '[]', getCharacterJson: () => '{}',
                getPresetsJson: () => '{}', getActivePresetName: () => '', getLorebooksJson: () => '[]',
                getRegexScriptsJson: () => '[]', getQuickRepliesJson: () => '[]', getTavernScriptsJson: () => '[]',
                getAllThirdPartyExtensionsJson: () => '[]', getThirdPartyDisabledJson: () => '[]',
                getVariablesJson: () => '{}', getGlobalVariablesJson: () => '{}', getWorldInfoSettingsJson: () => '{}',
                getPersonasJson: () => '[]', getGroupChatsJson: () => '[]', getApiConnectionsJson: () => '[]',
            };
        """)
        page.route("**/*", make_router())
        page.goto("https://appassets.androidplatform.net/st-runtime/index.html", wait_until="load")
        page.wait_for_function("() => window.__ev.includes('runtime_imported')", timeout=10000)
        res = page.evaluate(
            """async (url) => {
                try { await import(url); return { ok: true, err: '' }; }
                catch (e) { return { ok: false, err: String(e && e.stack ? e.stack : e) }; }
            }""",
            f"https://appassets.androidplatform.net/scripts/extensions/third-party/{folder}/{js_rel}",
        )
        page.wait_for_timeout(600)
        page.unroute_all(behavior="ignoreErrors")
        ctx.close()
        assert res["ok"], f"{folder} import failed: {res['err']}"
        assert not page_errors, f"{folder} pageerrors: {page_errors}"
        if folder == "JS-Slash-Runner-main":
            assert not any("vue.runtime" in u or "vue-router" in u for u in blocked_ext), f"Vue CDN leaked externally: {blocked_ext}"
        print(f"  OK [{folder}] js={js_rel} page_err=0 missing_local={len(missing_local)} blocked_ext={len(blocked_ext)}")


def main() -> int:
    with sync_playwright() as p:
        browser = p.chromium.launch(headless=True)
        try:
            test_mark_html(browser)
            test_chat_stream(browser)
            test_panel_lite_anti_flicker(browser)
            test_runtime_host_and_ext_settings(browser)
            test_optional_real_plugins(browser)
        finally:
            browser.close()
    print("\nALL OFFLINE PLAYWRIGHT SMOKE TESTS PASSED!")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
