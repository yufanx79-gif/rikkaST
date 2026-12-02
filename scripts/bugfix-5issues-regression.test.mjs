import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const rootDir = path.resolve(__dirname, '..');
const runtimeDir = path.join(rootDir, 'app/src/main/assets/st-runtime');

test('1. rikkast-entry.js declares ignoreUpdates (watchIgnorable) BEFORE watch() uses it in all stores', () => {
    const src = fs.readFileSync(path.join(runtimeDir, 'tavern-helper/rikkast-entry.js'), 'utf8');
    const stores = [
        'var useCharacterSettingsStore = defineStore(',
        'var useChatSettingsStore = defineStore(',
        'var usePresetSettingsStore = defineStore(',
    ];
    for (const marker of stores) {
        const start = src.indexOf(marker);
        assert.notEqual(start, -1, `Expected store marker not found: ${marker}`);
        // Take the next 4000 chars of that store body
        const body = src.slice(start, start + 4000);
        const declIdx = body.indexOf('const { ignoreUpdates } = watchIgnorable(');
        const firstCallIdx = body.indexOf('ignoreUpdates(');
        assert.notEqual(declIdx, -1, `watchIgnorable declaration missing in ${marker}`);
        assert.notEqual(firstCallIdx, -1, `ignoreUpdates call missing in ${marker}`);
        assert.ok(
            declIdx < firstCallIdx,
            `TDZ bug in ${marker}: ignoreUpdates() called at +${firstCallIdx} before declaration at +${declIdx}`,
        );
    }
});

test('2. button-shims.js supports 2-arg JSR form (scriptId, buttons) and preserves other scripts buttons (2 + 1 = 3)', async () => {
    const reported = [];
    globalThis.window = {
        __RIKKA_PANEL_MODE__: false,
        RikkaBridge: {
            onScriptButtons(json) {
                reported.push(JSON.parse(json));
            },
        },
    };
    const mod = await import(`file://${path.join(runtimeDir, 'shims/button-shims.js')}?t=${Date.now()}`);

    // Script A has 2 declared buttons; Script B is newly imported
    mod.syncDeclared(
        [
            { scriptId: 'script-4a', scriptName: '4A专用版', buttons: [{ name: '🛡️ 防路由状态' }, { name: '⚙️ 切换防路由模式' }] },
            { scriptId: 'script-twintail', scriptName: '双马尾插件', buttons: [{ name: '⚙ 双马尾插件' }] },
        ],
        ['script-4a', 'script-twintail'],
    );
    assert.equal(mod.allEnabledButtons().length, 3, 'Declared sync should have 3 buttons');

    // Script B calls 2-arg JSR form: appendInexistentScriptButtons(scriptId, buttons)
    mod.appendButtons('script-twintail', '双马尾插件', 'script-twintail', [{ name: '⚙ 双马尾插件', visible: true }]);
    let names = mod.allEnabledButtons().map((b) => b.name);
    assert.deepEqual(names, ['🛡️ 防路由状态', '⚙️ 切换防路由模式', '⚙ 双马尾插件']);

    // Script B calls 2-arg replaceButtons(scriptId, buttons)
    mod.replaceButtons('script-twintail', '双马尾插件', 'script-twintail', [{ name: '⚙ 双马尾插件', visible: true }]);
    names = mod.allEnabledButtons().map((b) => b.name);
    assert.deepEqual(names, ['🛡️ 防路由状态', '⚙️ 切换防路由模式', '⚙ 双马尾插件']);

    // Panel mode must NOT overwrite host scriptButtonsFlow
    const beforePanelCount = reported.length;
    globalThis.window.__RIKKA_PANEL_MODE__ = true;
    mod.appendButtons('panel-only', 'panel', [{ name: 'PanelBtn', visible: true }]);
    assert.equal(reported.length, beforePanelCount, 'PANEL mode must not call RikkaBridge.onScriptButtons');
});

test('3. runtime.js syncDeclaredScriptButtons uses same fallback id as mountScriptIframe', () => {
    const src = fs.readFileSync(path.join(runtimeDir, 'runtime.js'), 'utf8');
    const fnStart = src.indexOf('function syncDeclaredScriptButtons(scripts)');
    assert.notEqual(fnStart, -1);
    const fnBody = src.slice(fnStart, fnStart + 1800);
    assert.ok(
        !fnBody.includes("const scriptId = String(sc.id == null ? '' : sc.id);"),
        'syncDeclaredScriptButtons should fall back to sc.name when sc.id is empty, matching mountScriptIframe',
    );
});

test('4. runtime.js notifyChatReady() pulls fresh chat before emitting chat_changed', () => {
    const src = fs.readFileSync(path.join(runtimeDir, 'runtime.js'), 'utf8');
    const fnStart = src.indexOf('function notifyChatReady()');
    assert.notEqual(fnStart, -1);
    const fnBody = src.slice(fnStart, fnStart + 900);
    assert.ok(
        fnBody.includes('pullChat(true)'),
        'notifyChatReady() must call pullChat(true) before emitting chat_changed so MVU sees loaded opening message',
    );
});

test('5. runtime.js panelSelfId() strips #p<N> sub-panel suffix when matching chat[i].id', () => {
    const src = fs.readFileSync(path.join(runtimeDir, 'runtime.js'), 'utf8');
    const fnStart = src.indexOf('function panelSelfId()');
    assert.notEqual(fnStart, -1);
    const fnBody = src.slice(fnStart, fnStart + 800);
    assert.ok(
        fnBody.includes('#p'),
        'panelSelfId() must normalize sub-panel key suffix (#p0/#p1/...) before matching chat[i].id',
    );
});
