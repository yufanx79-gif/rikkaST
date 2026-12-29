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

    node2 = {**node0, "nodeId": "n-2", "messageId": "m-2", "index": 2, "hash": "h2a", "role": "assistant", "blocks": [{"type": "text", "isHtmlPanel": False, "hasScript": False, "raw": "流式输出中..."}]}
    page.evaluate("(p) => window.__rikkaChatStreamSync(p)", {**payload1, "nodes": [node0, node1, node2], "loading": True, "suggestions": []})
    page.wait_for_timeout(120)
    node2b = {**node2, "hash": "h2b", "blocks": [{"type": "text", "isHtmlPanel": False, "hasScript": False, "raw": "流式输出完成。"}]}
    page.evaluate("(p) => window.__rikkaChatStreamSync(p)", {**payload1, "nodes": [node0, node1, node2b], "loading": False})
    page.wait_for_timeout(120)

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
    assert not page_errors and not console_errors
    print(f"  OK: shadow=1 iframe_preserved=True katex=1 cmds={len(after['panelCmds'])} actions={len(after['actions'])}")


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
        info = page.evaluate("""() => {
            const ev = window.__emittedEvents.find(e => e.name === 'runtime_imported');
            const ctx = window.SillyTavern && typeof window.SillyTavern.getContext === 'function'
                ? window.SillyTavern.getContext() : null;
            return {
                mode: ev && ev.payload ? ev.payload.mode : '',
                hasCtx: !!ctx,
                hasPresetMgr: !!(ctx && typeof ctx.getPresetManager === 'function'),
                hasSlashParser: !!(ctx && ctx.SlashCommandParser && ctx.SlashCommandParser.commands),
                hasSnapHook: typeof window.__rikkaSetHeightTransitionDisabled === 'function',
            };
        }""")
        ctx.close()
        assert info["mode"] == expected_mode, f"{page_name}: expected mode={expected_mode}, got {info}"
        assert info["hasCtx"] and info["hasPresetMgr"] and info["hasSlashParser"], info
        if expected_mode == "panel":
            assert info["hasSnapHook"], f"{page_name} missing __rikkaSetHeightTransitionDisabled: {info}"
        assert not blocked_ext, f"{page_name} leaked external requests: {blocked_ext}"
        assert not page_errors, f"{page_name} pageerror: {page_errors}"
        print(f"  OK [{page_name}] mode={info['mode']} elapsed={elapsed_ms}ms snapHook={info['hasSnapHook']} local_hits={len(local_hits)} blocked_ext=0 errors=0")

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


def main() -> int:
    with sync_playwright() as p:
        browser = p.chromium.launch(headless=True)
        try:
            test_mark_html(browser)
            test_chat_stream(browser)
            test_panel_lite_anti_flicker(browser)
            test_runtime_host_and_ext_settings(browser)
        finally:
            browser.close()
    print("\nALL OFFLINE PLAYWRIGHT SMOKE TESTS PASSED!")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
