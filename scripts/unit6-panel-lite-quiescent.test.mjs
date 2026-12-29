import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import vm from 'node:vm';

const REPO_ROOT = process.cwd();
const ST_RUNTIME = path.join(REPO_ROOT, 'app/src/main/assets/st-runtime');

test('1. panel-lite-bootstrap.js real execution: boot mount, quiescent rAF/interval pause & diff replay', () => {
    const code = fs.readFileSync(path.join(ST_RUNTIME, 'panel-lite-bootstrap.js'), 'utf8');
    // Grown from <15KB to ~21.7KB after Route 1 anti-flicker CSS, height-transition snap & font-ready handling.
    assert.ok(Buffer.byteLength(code, 'utf8') < 25 * 1024, 'panel-lite-bootstrap.js must be <25KB');

    const panelLiteHtml = fs.readFileSync(path.join(ST_RUNTIME, 'panel-lite.html'), 'utf8');
    assert.ok(panelLiteHtml.includes('./panel-lite-bootstrap.js'), 'panel-lite.html must load panel-lite-bootstrap.js');
    assert.ok(!panelLiteHtml.includes('./runtime.js'), 'panel-lite.html must NOT load 483KB runtime.js');
    assert.ok(!panelLiteHtml.includes('vue.runtime.global.prod.js"></script>'), 'panel-lite.html must NOT preload Vue');

    const calls = { ready: 0, rendered: [], resized: [], settled: 0, errors: [] };
    const classes = new Set();
    const dispatched = [];
    const intervals = [];
    const rafs = [];

    const container = {
        innerHTML: '',
        scrollHeight: 240,
        querySelectorAll: () => [],
    };
    const sandbox = {
        window: null,
        document: {
            readyState: 'complete',
            documentElement: {
                scrollHeight: 240,
                classList: {
                    add: (c) => classes.add(c),
                    remove: (c) => classes.delete(c),
                    contains: (c) => classes.has(c),
                },
                appendChild: () => {},
            },
            head: { appendChild: () => {} },
            body: { scrollHeight: 240 },
            getElementById: (id) => (id === 'rikka-panel-root' ? container : null),
            createElement: () => ({ setAttribute: () => {}, parentNode: null }),
            addEventListener: () => {},
        },
        Event: class Event { constructor(type) { this.type = type; } },
        dispatchEvent: (ev) => dispatched.push(ev.type),
        requestAnimationFrame: (cb) => { rafs.push(cb); return rafs.length; },
        setInterval: (fn, delay) => { intervals.push({ fn, delay }); return intervals.length; },
        setTimeout: (fn) => { fn(); return 1; },
        RikkaPanel: {
            onPanelRuntimeReady: () => { calls.ready++; },
            getPendingHtml: () => '<div class="card">Hello Lite</div>',
            getPendingKey: () => 'floor_1',
            onRenderReady: (k, h) => calls.rendered.push([k, h]),
            panelResize: (h) => calls.resized.push(h),
            onPanelResourcesSettled: () => { calls.settled++; },
            onPanelError: (e) => calls.errors.push(e),
        },
        Array,
        Set,
        Math,
        String,
        Number,
        Boolean,
        Object,
        Promise,
    };
    sandbox.window = sandbox;
    vm.runInNewContext(code, sandbox);

    assert.equal(calls.ready, 1);
    assert.equal(calls.errors.length, 0);

    // Flush Route 1 double-rAF boot sequence so onRenderReady and settled fire
    while (rafs.length > 0) rafs.shift()();
    assert.deepEqual(calls.rendered, [['floor_1', 240]]);
    assert.equal(calls.settled, 1);

    // Test rikka-quiescent pause: intervals & rAF do NOT execute while offscreen
    let intervalTicks = 0;
    sandbox.setInterval(() => { intervalTicks++; }, 50);
    assert.equal(intervals.length, 1);
    intervals[0].fn();
    assert.equal(intervalTicks, 1);

    sandbox.__rikkaPauseOffscreen();
    assert.equal(classes.has('rikka-quiescent'), true);
    assert.equal(sandbox.__rikkaIsQuiescent, true);

    intervals[0].fn();
    assert.equal(intervalTicks, 1, 'Interval callback must be skipped while quiescent');

    let rafRan = false;
    sandbox.requestAnimationFrame(() => { rafRan = true; });
    assert.equal(rafs.length, 0, 'rAF must be queued, not scheduled, while quiescent');

    assert.equal(sandbox.__rikkaQueueQuiescentEvent('rikka-st-refresh'), true);

    // Resume: class removed, queued rAF scheduled, queued events replayed + rikka-quiescent-resumed emitted
    sandbox.__rikkaResumeOffscreen();
    assert.equal(classes.has('rikka-quiescent'), false);
    assert.equal(sandbox.__rikkaIsQuiescent, false);
    assert.equal(rafs.length, 1);
    rafs.shift()();
    assert.equal(rafRan, true);
    assert.deepEqual(dispatched, ['rikka-st-refresh', 'rikka-quiescent-resumed']);

    intervals[0].fn();
    assert.equal(intervalTicks, 2, 'Interval callback resumes after returning to viewport');
});

test('2. Anti-phantom RikkaPanel contract guard for panel-lite-bootstrap.js', () => {
    const mhbSrc = fs.readFileSync(
        path.join(REPO_ROOT, 'app/src/main/java/me/rerere/rikkahub/ui/components/message/PanelMountBridge.kt'),
        'utf8',
    );
    const realMethods = new Set();
    const re = /@JavascriptInterface\s+(?:@[A-Za-z0-9_()]+\s+)*fun\s+([A-Za-z0-9_]+)\s*\(/g;
    let m;
    while ((m = re.exec(mhbSrc)) !== null) realMethods.add(m[1]);
    assert.ok(realMethods.size >= 8, `Expected >=8 RikkaPanel methods, got ${realMethods.size}`);

    const liteSrc = fs.readFileSync(path.join(ST_RUNTIME, 'panel-lite-bootstrap.js'), 'utf8');
    const callRe = /\bRikkaPanel\.([A-Za-z0-9_]+)\s*\(/g;
    const phantoms = [];
    let cm;
    while ((cm = callRe.exec(liteSrc)) !== null) {
        if (!realMethods.has(cm[1])) phantoms.push(`RikkaPanel.${cm[1]}()`);
    }
    assert.deepEqual(phantoms, [], `Phantom RikkaPanel calls: ${phantoms.join(', ')}`);
});

test('3. runtime.js upgrades varsWait to event-driven + 1000ms quiescent-aware fallback and rikka-quiescent interval throttling', () => {
    const rt = fs.readFileSync(path.join(ST_RUNTIME, 'runtime.js'), 'utf8');
    assert.ok(rt.includes("window.addEventListener('rikka-st-refresh', onVarsSignal)"), 'varsWait must listen to rikka-st-refresh');
    assert.ok(rt.includes("window.addEventListener('rikka-quiescent-resumed', onVarsSignal)"), 'varsWait must listen to rikka-quiescent-resumed');
    assert.ok(rt.includes('if (window.__rikkaIsQuiescent) return;'), 'varsWait fallback must skip while quiescent');
    assert.ok(rt.includes('__rikkaIntervalQuiescentWrapped'), 'runtime.js must throttle intervals while quiescent');
    assert.ok(rt.includes("classList.add('rikka-quiescent')"), 'runtime.js must toggle rikka-quiescent class');
});

test('4. panel.html includes rikka-quiescent CSS and panel-lite-bootstrap.js deduplicates duplicate mount calls', () => {
    const panelHtml = fs.readFileSync(path.join(ST_RUNTIME, 'panel.html'), 'utf8');
    assert.ok(panelHtml.includes('html.rikka-quiescent'), 'panel.html must include html.rikka-quiescent CSS rule');

    const code = fs.readFileSync(path.join(ST_RUNTIME, 'panel-lite-bootstrap.js'), 'utf8');
    let scriptExecCount = 0;
    const fakeScript = {
        attributes: [],
        textContent: 'const x = 1;',
        parentNode: {
            replaceChild: () => { scriptExecCount++; },
        },
    };
    const container = {
        innerHTML: '',
        scrollHeight: 120,
        querySelectorAll: () => [fakeScript],
    };
    const sandbox = {
        window: null,
        document: {
            readyState: 'complete',
            documentElement: { scrollHeight: 120, classList: { add() {}, remove() {} } },
            body: { scrollHeight: 120 },
            getElementById: (id) => (id === 'rikka-panel-root' ? container : null),
            createElement: () => ({ setAttribute() {}, textContent: '' }),
            addEventListener: () => {},
        },
        Event: class Event { constructor(t) { this.type = t; } },
        dispatchEvent: () => {},
        requestAnimationFrame: (cb) => { cb(); return 1; },
        setInterval: () => 1,
        setTimeout: (fn) => { fn(); return 1; },
        RikkaPanel: {
            onPanelRuntimeReady: () => {
                // Simulate Kotlin immediately calling __rikkaPanelMount on ready
                if (sandbox.__rikkaPanelMount) sandbox.__rikkaPanelMount('<div><script>const x=1;</script></div>', 'ready');
            },
            getPendingHtml: () => '<div><script>const x=1;</script></div>',
            getPendingKey: () => 'k1',
            onRenderReady: () => {},
            panelResize: () => {},
            onPanelResourcesSettled: () => {},
            onPanelError: () => {},
        },
        Array, Set, Math, String, Number, Boolean, Object, Promise,
    };
    sandbox.window = sandbox;
    vm.runInNewContext(code, sandbox);

    // boot() calls onPanelRuntimeReady() (which mounts) AND getPendingHtml() -> must still execute inline script ONLY ONCE!
    assert.equal(scriptExecCount, 1, `Inline script must execute exactly once, got ${scriptExecCount}`);

    // Duplicate host call with same HTML also no-ops
    sandbox.__rikkaPanelMount('<div><script>const x=1;</script></div>', 'update');
    assert.equal(scriptExecCount, 1);

    // After reset, mounting again executes once more
    sandbox.__rikkaPanelReset();
    sandbox.__rikkaPanelMount('<div><script>const x=1;</script></div>', 'remount');
    assert.equal(scriptExecCount, 2);
});

test('5. panel-lite-bootstrap.js reports inner vertical scroll zones via RikkaPanel.onInnerVScrollZones', () => {
    const code = fs.readFileSync(path.join(ST_RUNTIME, 'panel-lite-bootstrap.js'), 'utf8');
    const zonePayloads = [];
    const scrollBox = {
        isConnected: true,
        clientHeight: 120,
        scrollHeight: 360,
        scrollTop: 20,
        getBoundingClientRect: () => ({ left: 10.2, top: 40.6, right: 310.4, bottom: 160.8, width: 300.2, height: 120.2 }),
        _overflowY: 'auto',
    };
    const staticBox = {
        isConnected: true,
        clientHeight: 100,
        scrollHeight: 100,
        scrollTop: 0,
        getBoundingClientRect: () => ({ left: 0, top: 0, right: 300, bottom: 100, width: 300, height: 100 }),
        _overflowY: 'visible',
    };
    const container = {
        innerHTML: '',
        scrollHeight: 400,
        querySelectorAll: (sel) => (sel === '*' ? [scrollBox, staticBox] : []),
    };
    const docListeners = new Map();
    const sandbox = {
        window: null,
        innerWidth: 360,
        getComputedStyle: (el) => ({ overflowY: el._overflowY || 'visible' }),
        document: {
            readyState: 'complete',
            documentElement: { scrollHeight: 400, classList: { add() {}, remove() {} } },
            body: { scrollHeight: 400 },
            getElementById: (id) => (id === 'rikka-panel-root' ? container : null),
            createElement: () => ({ setAttribute() {}, textContent: '' }),
            addEventListener: (ev, fn) => {
                if (!docListeners.has(ev)) docListeners.set(ev, []);
                docListeners.get(ev).push(fn);
            },
        },
        addEventListener: () => {},
        Event: class Event { constructor(t) { this.type = t; } },
        dispatchEvent: () => {},
        requestAnimationFrame: (cb) => { cb(); return 1; },
        cancelAnimationFrame: () => {},
        setInterval: () => 1,
        setTimeout: (fn) => { fn(); return 1; },
        clearTimeout: () => {},
        RikkaPanel: {
            onPanelRuntimeReady: () => {},
            getPendingHtml: () => '<div class="scroll">content</div>',
            getPendingKey: () => 'lite_scroll',
            onRenderReady: () => {},
            panelResize: () => {},
            onPanelResourcesSettled: () => {},
            onInnerVScrollZones: (json) => zonePayloads.push(JSON.parse(json)),
            onPanelError: (e) => { throw new Error('Unexpected panel error: ' + e); },
        },
        Array, Set, Map, Math, String, Number, Boolean, Object, Promise, JSON,
    };
    sandbox.window = sandbox;
    vm.runInNewContext(code, sandbox);

    assert.equal(typeof sandbox.__rikkaReportZones, 'function', 'panel-lite must expose __rikkaReportZones');
    assert.ok(zonePayloads.length >= 1, 'panel-lite must report inner vertical scroll zones');
    const last = zonePayloads[zonePayloads.length - 1];
    assert.equal(last.vw, 360);
    assert.deepEqual(last.z, [[10.2, 40.6, 310.4, 160.8, 1, 1]]);
});

test('6. panel-lite-bootstrap.js supports lightweight dehydrate, hydrate and replayClick', () => {
    const code = fs.readFileSync(path.join(ST_RUNTIME, 'panel-lite-bootstrap.js'), 'utf8');
    const makeEl = (tag, props = {}) => {
        const attrs = new Map(Object.entries(props.attrs || {}));
        const classes = new Set(props.classes || []);
        return {
            tagName: tag.toUpperCase(),
            className: Array.from(classes).join(' '),
            type: props.type || '',
            open: Boolean(props.open),
            value: props.value ?? '',
            checked: Boolean(props.checked),
            selectedIndex: props.selectedIndex ?? 0,
            scrollTop: props.scrollTop ?? 0,
            scrollLeft: props.scrollLeft ?? 0,
            clicked: 0,
            click() { this.clicked++; },
            getAttribute: (k) => (attrs.has(k) ? attrs.get(k) : null),
            setAttribute: (k, v) => attrs.set(k, String(v)),
            removeAttribute: (k) => attrs.delete(k),
            classList: {
                add: (c) => classes.add(c),
                remove: (c) => classes.delete(c),
                contains: (c) => classes.has(c),
            },
            dispatchEvent: () => {},
        };
    };

    const detailsEl = makeEl('details', { open: true });
    const inputEl = makeEl('input', { type: 'text', value: 'Hero' });
    const checkEl = makeEl('input', { type: 'checkbox', checked: true });
    const scrollEl = makeEl('div', { scrollTop: 85, scrollLeft: 12, classes: ['active'] });
    const allEls = [detailsEl, inputEl, checkEl, scrollEl];

    const container = {
        innerHTML: '<details open></details><input><div class="active"></div>',
        scrollHeight: 200,
        querySelectorAll: (sel) => {
            if (sel === '*') return allEls;
            if (sel === 'details') return [detailsEl];
            if (sel === 'input, textarea, select') return [inputEl, checkEl];
            return [];
        },
        querySelector: (sel) => {
            const m = /data-rikka-did="([^"]+)"/.exec(sel);
            if (!m) return null;
            return allEls.find((e) => e.getAttribute('data-rikka-did') === m[1]) || null;
        },
    };

    const sandbox = {
        window: null,
        document: {
            readyState: 'complete',
            documentElement: { scrollHeight: 200, classList: { add() {}, remove() {} } },
            body: { scrollHeight: 200 },
            getElementById: (id) => (id === 'rikka-panel-root' ? container : null),
            createElement: () => ({ setAttribute() {}, textContent: '' }),
            addEventListener: () => {},
            elementFromPoint: (x, y) => (x === 50 && y === 60 ? detailsEl : null),
        },
        Event: class Event { constructor(t) { this.type = t; } },
        dispatchEvent: () => {},
        requestAnimationFrame: (cb) => { cb(); return 1; },
        cancelAnimationFrame: () => {},
        setInterval: () => 1,
        setTimeout: (fn) => { fn(); return 1; },
        clearTimeout: () => {},
        RikkaPanel: {
            onPanelRuntimeReady: () => {},
            getPendingHtml: () => '',
            getPendingKey: () => 'lite_state',
            onRenderReady: () => {},
            panelResize: () => {},
            onPanelResourcesSettled: () => {},
            onPanelError: (e) => { throw new Error('Unexpected panel error: ' + e); },
        },
        Array, Set, Map, Math, String, Number, Boolean, Object, Promise, JSON,
    };
    sandbox.window = sandbox;
    vm.runInNewContext(code, sandbox);

    assert.equal(typeof sandbox.__rikkaDehydratePanel, 'function');
    assert.equal(typeof sandbox.__rikkaHydrateState, 'function');
    assert.equal(typeof sandbox.__rikkaReplayClick, 'function');

    const raw = sandbox.__rikkaDehydratePanel();
    const parsed = JSON.parse(raw);
    assert.equal(parsed.state.details[0].open, true);
    assert.equal(parsed.state.inputs[0].value, 'Hero');
    assert.equal(parsed.state.inputs[1].checked, true);
    assert.equal(parsed.state.scrolls[0].top, 85);
    assert.equal(parsed.state.actives.length, 1);

    // Reset DOM state and verify hydrate restores it
    detailsEl.open = false;
    inputEl.value = '';
    checkEl.checked = false;
    scrollEl.scrollTop = 0;
    scrollEl.classList.remove('active');

    assert.equal(sandbox.__rikkaHydrateState(JSON.stringify(parsed.state)), true);
    assert.equal(detailsEl.open, true);
    assert.equal(inputEl.value, 'Hero');
    assert.equal(checkEl.checked, true);
    assert.equal(scrollEl.scrollTop, 85);
    assert.equal(scrollEl.classList.contains('active'), true);

    assert.equal(sandbox.__rikkaReplayClick(50, 60), true);
    assert.equal(detailsEl.clicked, 1);
    assert.equal(sandbox.__rikkaReplayClick(999, 999), false);
});

test('7. runtime.js merges double setInterval wrapper, supports negative cancelAnimationFrame and __rikkaQuiescePanel does not kill visible panel timers', () => {
    const rt = fs.readFileSync(path.join(ST_RUNTIME, 'runtime.js'), 'utf8');
    const startIdx = rt.indexOf('const panelIntervals = new Set();');
    const endIdx = rt.indexOf('window.__rikkaSyncAfterHostRestart');
    assert.ok(startIdx > 0 && endIdx > startIdx, 'Must locate panel timer section in runtime.js');
    const section = rt.slice(startIdx, endIdx);

    const setIntervalWraps = section.match(/window\.setInterval\s*=\s*function/g) || [];
    assert.equal(setIntervalWraps.length, 1, `Expected single merged window.setInterval wrapper, got ${setIntervalWraps.length}`);
    assert.ok(section.includes('window.cancelAnimationFrame = function'), 'runtime.js must wrap cancelAnimationFrame for negative offscreen IDs');

    const quiesceStart = section.indexOf('window.__rikkaQuiescePanel = () =>');
    const quiesceSection = section.slice(quiesceStart);
    assert.ok(!quiesceSection.includes('for (const id of Array.from(panelIntervals))'), '__rikkaQuiescePanel must NOT permanently kill visible panelIntervals');
});

test('8. panel-lite-bootstrap.js __rikkaHydrateState escapes backslashes/quotes and isolates querySelector errors', () => {
    const code = fs.readFileSync(path.join(ST_RUNTIME, 'panel-lite-bootstrap.js'), 'utf8');
    // Grown from <15KB to ~22KB after Route 1 anti-flicker CSS, height-transition snap & font-ready handling.
    assert.ok(Buffer.byteLength(code, 'utf8') < 25 * 1024, 'panel-lite-bootstrap.js must remain <25KB');

    const detailsEl = { open: false };
    const inputEl = { value: '' };
    const seenSelectors = [];
    const container = {
        innerHTML: '',
        scrollHeight: 150,
        querySelectorAll: (sel) => {
            if (sel === 'details') return [detailsEl];
            if (sel === 'input, textarea, select') return [inputEl];
            return [];
        },
        querySelector: (sel) => {
            seenSelectors.push(sel);
            if (sel.includes('throw_me')) throw new Error('DOMException: SyntaxError');
            return null;
        },
    };
    const sandbox = {
        window: null,
        document: {
            readyState: 'complete',
            documentElement: { scrollHeight: 150, classList: { add() {}, remove() {} } },
            body: { scrollHeight: 150 },
            getElementById: (id) => (id === 'rikka-panel-root' ? container : null),
            createElement: () => ({ setAttribute() {}, textContent: '' }),
            addEventListener: () => {},
        },
        Event: class Event { constructor(t) { this.type = t; } },
        dispatchEvent: () => {},
        requestAnimationFrame: (cb) => { cb(); return 1; },
        cancelAnimationFrame: () => {},
        setInterval: () => 1,
        setTimeout: (fn) => { fn(); return 1; },
        clearTimeout: () => {},
        RikkaPanel: {
            onPanelRuntimeReady: () => {},
            getPendingHtml: () => '',
            getPendingKey: () => 'lite_escape',
            onRenderReady: () => {},
            panelResize: () => {},
            onPanelResourcesSettled: () => {},
            onPanelError: () => {},
        },
        Array, Set, Map, Math, String, Number, Boolean, Object, Promise, JSON,
    };
    sandbox.window = sandbox;
    vm.runInNewContext(code, sandbox);

    const ok = sandbox.__rikkaHydrateState(JSON.stringify({
        details: [{ idx: 0, id: 'throw_me\\"bad', open: true }],
        inputs: [{ idx: 0, id: 'a\\b"c', tag: 'input', value: 'Recovered' }],
    }));
    assert.equal(ok, true, 'Hydration must succeed despite malformed/throwing selector');
    assert.equal(detailsEl.open, true, 'Fallback by idx must still restore details when querySelector throws');
    assert.equal(inputEl.value, 'Recovered', 'Subsequent elements must still hydrate cleanly');
    assert.ok(seenSelectors.some((s) => s.includes('a\\\\b\\"c')), 'Backslash and quote must both be escaped in selector');
});
