import test from 'node:test';
import assert from 'node:assert/strict';
import path from 'node:path';
import { pathToFileURL } from 'node:url';

const ROOT = process.cwd();
const COMPAT = path.join(ROOT, 'app/src/main/assets/st-runtime/st-compat');

async function importCompat(rel) {
    return import(`${pathToFileURL(path.join(COMPAT, rel)).href}?t=${Date.now()}-${Math.random()}`);
}

function setupMockWindow(ctx, bridge = null) {
    globalThis.window = {
        SillyTavern: { getContext: () => ctx },
        RikkaBridge: bridge,
        toastr: {
            warnings: [],
            infos: [],
            warning(msg) { this.warnings.push(msg); },
            info(msg) { this.infos.push(msg); },
        },
    };
    globalThis.SillyTavern = globalThis.window.SillyTavern;
}

test('1. variables.js: evalBoolean case-insensitive & substring in/nin parity with SillyTavern', async () => {
    const vars = await importCompat('variables.js');
    // ST variables.js:545-560: case-insensitive string eq/neq and substring includes for in/nin
    assert.equal(vars.evalBoolean('eq', 'Alice', 'alice'), true);
    assert.equal(vars.evalBoolean('neq', 'Alice', 'alice'), false);
    assert.equal(vars.evalBoolean('in', 'Hello World', 'world'), true);
    assert.equal(vars.evalBoolean('nin', 'Hello World', 'world'), false);
    assert.equal(vars.evalBoolean('in', 12345, 45), true);
    assert.equal(vars.evalBoolean('nin', 12345, 99), true);
    // Numeric comparisons
    assert.equal(vars.evalBoolean('gt', 10, 2), true);
    assert.equal(vars.evalBoolean('lt', 2, 10), true);
    // Truthy single-operand check
    assert.equal(vars.evalBoolean(undefined, 'yes'), true);
    assert.equal(vars.evalBoolean('not', 'no'), true);
    // Negative parity with ST variables.js:549-560: non-numeric gt/gte/lt/lte/binary-not must throw
    assert.throws(() => vars.evalBoolean('gt', '10', '2'), /Unknown boolean comparison rule for type string/);
    assert.throws(() => vars.evalBoolean('lte', 'a', 'b'), /Unknown boolean comparison rule for type string/);
    assert.throws(() => vars.evalBoolean('not', 'a', 'b'), /Unknown boolean comparison rule for type string/);
});

test('2. variables.js: parseBooleanOperands aliases, _scope, numeric literals & undefined rule', async () => {
    const localVars = { hp: '42', tag: 'hero' };
    const globalVars = { world: 'Eldoria' };
    setupMockWindow({
        chatMetadata: { variables: localVars },
        extensionSettings: { variables: { global: globalVars } },
        saveMetadataDebounced() {},
        saveSettingsDebounced() {},
    });
    const vars = await importCompat('variables.js');

    // Single operand truthy check must preserve rule=undefined so evalBoolean(rule, a, b) works
    const single = vars.parseBooleanOperands({ first: 'yes' });
    assert.equal(single.rule, undefined);
    assert.equal(single.b, undefined);
    assert.equal(vars.evalBoolean(single.rule, single.a, single.b), true);

    // Numeric literal takes precedence over variable lookup & aliases x/y work
    const numCmp = vars.parseBooleanOperands({ x: '10', y: '2', rule: 'gt' });
    assert.equal(numCmp.a, 10);
    assert.equal(numCmp.b, 2);
    assert.equal(vars.evalBoolean(numCmp.rule, numCmp.a, numCmp.b), true);

    // _scope takes precedence over local/global
    const scope = {
        existsVariable: (k) => k === 'hp',
        getVariable: (k) => (k === 'hp' ? 100 : undefined),
    };
    const scoped = vars.parseBooleanOperands({ a: 'hp', b: '50', rule: 'gt', _scope: scope });
    assert.equal(scoped.a, 100);
    assert.equal(vars.evalBoolean(scoped.rule, scoped.a, scoped.b), true);
});

test('3. variables.js: args.key, numeric args.index creates array, args.as conversion, empty name throws', async () => {
    const localVars = {};
    const globalVars = {};
    setupMockWindow({
        chatMetadata: { variables: localVars },
        extensionSettings: { variables: { global: globalVars } },
        saveMetadataDebounced() {},
        saveSettingsDebounced() {},
    });
    const vars = await importCompat('variables.js');

    assert.throws(() => vars.setLocalVariable('', 'x'), /cannot be empty/i);
    assert.throws(() => vars.setGlobalVariable('', 'x'), /cannot be empty/i);

    vars.setLocalVariable('items', '123', { index: 0, as: 'number' });
    assert.equal(localVars.items, '[123]');
    assert.equal(vars.getLocalVariable('ignored', { key: 'items', index: 0 }), 123);

    vars.setGlobalVariable('cfg', 'true', { index: 'enabled', as: 'boolean' });
    assert.equal(globalVars.cfg, '{"enabled":true}');
    assert.equal(vars.getGlobalVariable('ignored', { key: 'cfg', index: 'enabled' }), true);
});

test('4. swipe-picker.js: jumpToSwipe uses RikkaBridge.selectMessageSwipe without double MESSAGE_SWIPED', async () => {
    const emitted = [];
    const bridgeCalls = [];
    const chat = [
        { mes: 'v0', swipe_id: 0, swipes: ['v0', 'v1', 'v2'], is_user: false },
        { mes: 'hi', swipe_id: 0, swipes: ['hi', 'hey'], is_user: true },
    ];
    setupMockWindow(
        {
            chat,
            event_types: { MESSAGE_SWIPED: 'message_swiped' },
            eventSource: { emit: async (ev, payload) => { emitted.push([ev, payload]); } },
            saveChatConditional: async () => true,
        },
        {
            selectMessageSwipe: (mesId, swipeId) => {
                bridgeCalls.push([mesId, swipeId]);
                return swipeId !== 1; // reject swipe 1 to test failure rollback
            },
        },
    );

    const sp = await importCompat('swipe-picker.js');
    // User message cannot open swipe picker
    assert.equal(sp.canOpenSwipePickerForMessage(1), false);
    assert.equal(sp.canOpenSwipePickerForMessage(0), true);

    // Bridge rejection must NOT mutate JS memory or emit event
    assert.equal(await sp.jumpToSwipe(0, 1), false);
    assert.equal(chat[0].swipe_id, 0);
    assert.equal(chat[0].mes, 'v0');
    assert.equal(emitted.length, 0);

    // Bridge acceptance updates JS memory and does NOT double-emit (Kotlin emits MESSAGE_SWIPED)
    assert.equal(await sp.jumpToSwipe(0, 2), true);
    assert.deepEqual(bridgeCalls, [[0, 1], [0, 2]]);
    assert.equal(chat[0].swipe_id, 2);
    assert.equal(chat[0].mes, 'v2');
    assert.equal(emitted.length, 0);
});

test('5. bookmarks.js: createNewBookmark uses createCheckpoint & forceName, updates extra metadata', async () => {
    const checkpointCalls = [];
    const branchCalls = [];
    const convertCalls = [];
    const chat = [
        { mes: 'hello', extra: {} },
    ];
    setupMockWindow(
        { chat },
        {
            createCheckpoint: (mesId, title) => {
                checkpointCalls.push([mesId, title]);
                return JSON.stringify({ ok: true, id: 'cp-uuid-1' });
            },
            branchConversation: (mesId, swipeId, title) => {
                branchCalls.push([mesId, swipeId, title]);
                return JSON.stringify({ ok: true, id: 'br-uuid-1' });
            },
            convertSoloToGroupChat: () => {
                convertCalls.push(true);
                return JSON.stringify({ ok: true, id: 'grp-uuid-1' });
            },
        },
    );

    const bm = await importCompat('bookmarks.js');

    const cpId = await bm.createNewBookmark(0, { forceName: 'Before Boss' });
    assert.equal(cpId, 'cp-uuid-1');
    assert.deepEqual(checkpointCalls, [[0, 'Before Boss']]);
    assert.equal(chat[0].extra.bookmark_link, 'cp-uuid-1');

    const brId = await bm.createBranch(0, { swipeId: 1 });
    assert.equal(brId, 'br-uuid-1');
    assert.deepEqual(branchCalls, [[0, 1, '']]);
    assert.deepEqual(chat[0].extra.branches, ['br-uuid-1']);

    const grpId = await bm.convertSoloToGroupChat();
    assert.equal(grpId, 'grp-uuid-1');
    assert.equal(convertCalls.length, 1);
});

test('6. swipe-picker.js: fallback without RikkaBridge emits MESSAGE_SWIPED once and calls saveChatConditional', async () => {
    const emitted = [];
    let saveCalls = 0;
    const chat = [
        { mes: 'v0', swipe_id: 0, swipes: ['v0', 'v1', 'v2'], is_user: false },
    ];
    setupMockWindow(
        {
            chat,
            event_types: { MESSAGE_SWIPED: 'message_swiped' },
            eventSource: { emit: async (ev, payload) => { emitted.push([ev, payload]); } },
            saveChatConditional: async () => { saveCalls += 1; return true; },
        },
        null, // no RikkaBridge
    );

    const sp = await importCompat('swipe-picker.js');
    assert.equal(await sp.jumpToSwipe(0, 1), true);
    assert.equal(chat[0].swipe_id, 1);
    assert.equal(chat[0].mes, 'v1');
    assert.deepEqual(emitted, [['message_swiped', 0]]);
    assert.equal(saveCalls, 1);
});

test('7. variables.js: parseBooleanOperands coerces numeric-string local/global/_scope vars for evalBoolean gt/lte', async () => {
    const localVars = { hp: '42', tag: 'hero' };
    const globalVars = { level: '10', world: 'Eldoria' };
    setupMockWindow({
        chatMetadata: { variables: localVars },
        extensionSettings: { variables: { global: globalVars } },
        saveMetadataDebounced() {},
        saveSettingsDebounced() {},
    });
    const vars = await importCompat('variables.js');

    // Local numeric-string variable '42' > 10
    const localCmp = vars.parseBooleanOperands({ a: 'hp', b: '10', rule: 'gt' });
    assert.equal(localCmp.a, 42);
    assert.equal(localCmp.b, 10);
    assert.equal(vars.evalBoolean(localCmp.rule, localCmp.a, localCmp.b), true);

    // Global numeric-string variable '10' <= 10
    const globalCmp = vars.parseBooleanOperands({ a: 'level', b: '10', rule: 'lte' });
    assert.equal(globalCmp.a, 10);
    assert.equal(globalCmp.b, 10);
    assert.equal(vars.evalBoolean(globalCmp.rule, globalCmp.a, globalCmp.b), true);

    // _scope numeric-string variable '7' < 20
    const scope = {
        existsVariable: (k) => k === 'score',
        getVariable: (k) => (k === 'score' ? '7' : undefined),
    };
    const scopedCmp = vars.parseBooleanOperands({ a: 'score', b: '20', rule: 'lt', _scope: scope });
    assert.equal(scopedCmp.a, 7);
    assert.equal(vars.evalBoolean(scopedCmp.rule, scopedCmp.a, scopedCmp.b), true);

    // Non-numeric string variable remains string for case-insensitive eq
    const strCmp = vars.parseBooleanOperands({ a: 'world', b: 'eldoria', rule: 'eq' });
    assert.equal(strCmp.a, 'Eldoria');
    assert.equal(vars.evalBoolean(strCmp.rule, strCmp.a, strCmp.b), true);
});

test('8. bookmarks.js: malformed JSON with control chars or ok:false fails closed without polluting msg.extra', async () => {
    const chat = [
        { mes: 'hello', extra: {} },
    ];
    setupMockWindow(
        { chat },
        {
            createCheckpoint: () => '{"ok":false,"error":"bad\r\nline"}',
            branchConversation: () => '{"ok":false,"error":"boom"}',
        },
    );
    const bm = await importCompat('bookmarks.js');

    // Malformed JSON containing raw CR/LF control characters must return null, never pollute bookmark_link
    const cpId = await bm.createNewBookmark(0, { forceName: 'Bad' });
    assert.equal(cpId, null);
    assert.equal(chat[0].extra.bookmark_link, undefined);

    // Explicit ok:false JSON must return null and not pollute branches
    const brId = await bm.createBranch(0, { swipeId: 0 });
    assert.equal(brId, null);
    assert.equal(chat[0].extra.branches, undefined);
});

test('9. variables.js: writeIndexedValue preserves non-JSON strings and legacy 2-arg evalBoolean handles numeric comparisons', async () => {
    const localVars = { plain: 'hello', numStr: '123' };
    const globalVars = { gplain: 'world' };
    setupMockWindow({
        chatMetadata: { variables: localVars },
        extensionSettings: { variables: { global: globalVars } },
        saveMetadataDebounced() {},
        saveSettingsDebounced() {},
    });
    const vars = await importCompat('variables.js');

    // Non-JSON string must NOT be overwritten when writing with args.index (upstream variables.js:58-80)
    const retLocal = vars.setLocalVariable('plain', 'val', { index: 'a' });
    assert.equal(retLocal, 'val');
    assert.equal(localVars.plain, 'hello');

    const retNum = vars.setLocalVariable('numStr', 'val', { index: 'a' });
    assert.equal(retNum, 'val');
    assert.equal(localVars.numStr, '123');

    const retGlobal = vars.setGlobalVariable('gplain', 'val', { index: 'k' });
    assert.equal(retGlobal, 'val');
    assert.equal(globalVars.gplain, 'world');

    // Legacy 2-arg evalBoolean(expr, scope) must coerce numeric literals instead of throwing
    assert.equal(vars.evalBoolean('10 > 2', {}), true);
    assert.equal(vars.evalBoolean('2 >= 10', {}), false);
    assert.equal(vars.evalBoolean('Alice == alice', {}), true);
});

test('10. variables.js: ST parity for numeric coercion, empty fallback, empty-string increment, and JSON array add return value', async () => {
    const localVars = { hp: '42', cnt: '', arr: '["a"]' };
    const globalVars = { mp: '15', gcnt: '   ', garr: '["x"]' };
    setupMockWindow({
        chatMetadata: { variables: localVars },
        extensionSettings: { variables: { global: globalVars } },
        saveMetadataDebounced() {},
        saveSettingsDebounced() {},
    });
    const vars = await importCompat('variables.js');

    // Case A: numeric string variable returns Number
    assert.strictEqual(vars.getLocalVariable('hp'), 42);
    assert.strictEqual(vars.getGlobalVariable('mp'), 15);

    // Case B: missing variable returns empty string "", while exists* remains false
    assert.strictEqual(vars.getLocalVariable('nonexistent'), '');
    assert.strictEqual(vars.getGlobalVariable('nonexistent'), '');
    assert.strictEqual(vars.existsLocalVariable('nonexistent'), false);
    assert.strictEqual(vars.existsGlobalVariable('nonexistent'), false);

    // Case C: incrementing empty/whitespace string yields number 1, not "1"
    assert.strictEqual(vars.incrementLocalVariable('cnt'), 1);
    assert.strictEqual(localVars.cnt, 1);
    assert.strictEqual(vars.incrementGlobalVariable('gcnt'), 1);
    assert.strictEqual(globalVars.gcnt, 1);

    // Case D: addLocalVariable / addGlobalVariable on JSON array string returns Array and stores JSON string
    const nextLocalArr = vars.addLocalVariable('arr', 'b');
    assert.equal(Array.isArray(nextLocalArr), true);
    assert.deepEqual(nextLocalArr, ['a', 'b']);
    assert.equal(localVars.arr, '["a","b"]');

    const nextGlobalArr = vars.addGlobalVariable('garr', 'y');
    assert.equal(Array.isArray(nextGlobalArr), true);
    assert.deepEqual(nextGlobalArr, ['x', 'y']);
    assert.equal(globalVars.garr, '["x","y"]');
});

test('11. swipe-picker.js & bookmarks.js: ST parity for historical canJumpToSwipeForMessage and createBranch bounds', async () => {
    const bridgeCalls = [];
    const chat = [
        { mes: 'old0', is_user: false, swipe_id: 0, swipes: ['old0', 'old1'], extra: {} },
        { mes: 'last0', is_user: false, swipe_id: 0, swipes: ['last0', 'last1'], extra: {} },
    ];
    globalThis.window = {
        RikkaBridge: {
            branchConversation: (mesId, swipeId, title) => {
                bridgeCalls.push(['branchConversation', mesId, swipeId, title]);
                return JSON.stringify({ ok: true, id: 'branch-ok' });
            },
            createCheckpoint: (mesId, title) => {
                bridgeCalls.push(['createCheckpoint', mesId, title]);
                return JSON.stringify({ ok: true, id: 'cp-ok' });
            },
        },
        SillyTavern: { getContext: () => ({ chat }) },
    };
    globalThis.SillyTavern = globalThis.window.SillyTavern;

    const sp = await importCompat('swipe-picker.js');
    // Historical AI message can open picker for inspection/branching, but cannot jump-to-swipe (ST script.js:9196)
    assert.equal(sp.canOpenSwipePickerForMessage(0), true);
    assert.equal(sp.canJumpToSwipeForMessage(0), false);
    assert.equal(sp.canOpenSwipePickerForMessage(1), true);
    assert.equal(sp.canJumpToSwipeForMessage(1), true);

    const bm = await importCompat('bookmarks.js');
    // Out-of-bounds mesId or invalid swipeId must fail closed without invoking bridge
    assert.equal(await bm.createBranch(-1), null);
    assert.equal(await bm.createBranch(5), null);
    assert.equal(await bm.createBranch(0, { swipeId: 'bad' }), null);
    assert.equal(await bm.createBranch(0, { swipeId: 9 }), null);
    assert.equal(await bm.createNewBookmark(-1), null);
    assert.equal(await bm.createNewBookmark(5), null);
    assert.equal(await bm.createNewBookmark(0, { swipeId: 'bad' }), null);
    assert.equal(await bm.createNewBookmark(0, { swipeId: 9 }), null);
    assert.equal(bridgeCalls.length, 0);

    // Valid call succeeds
    assert.equal(await bm.createBranch(0, { swipeId: 1 }), 'branch-ok');
    assert.equal(bridgeCalls.length, 1);
    assert.deepEqual(bridgeCalls[0], ['branchConversation', 0, 1, '']);
});

test('12. variables.js: ST parity for readIndexedValue non-JSON fallback, empty-string writeIndexedValue guard, and iterable getVariableMacros', async () => {
    const localMap = {};
    const globalMap = {};
    globalThis.window = {
        SillyTavern: {
            getContext: () => ({
                chatMetadata: { variables: localMap },
                extensionSettings: { variables: { global: globalMap } },
                saveMetadataDebounced: () => {},
                saveSettingsDebounced: () => {},
            }),
        },
    };
    globalThis.SillyTavern = globalThis.window.SillyTavern;

    const v = await importCompat('variables.js');
    // readIndexedValue on non-JSON string preserves original value (ST variables.js:28-43)
    v.setLocalVariable('plain', 'hello');
    assert.equal(v.getLocalVariable('plain', { index: 'a' }), 'hello');
    // readIndexedValue on JSON null property stringifies to "null"
    v.setLocalVariable('obj', JSON.stringify({ k: null }));
    assert.equal(v.getLocalVariable('obj', { index: 'k' }), 'null');

    // writeIndexedValue on existing empty string does not overwrite (ST variables.js:59 JSON.parse('') throws)
    v.setLocalVariable('emptyStr', '');
    v.setLocalVariable('emptyStr', 'val', { index: 'a' });
    assert.equal(localMap.emptyStr, '');

    // getVariableMacros returns 10-element iterable array matching ST variables.js:238-261
    const macros = v.getVariableMacros();
    assert.equal(Array.isArray(macros), true);
    assert.equal(macros.length, 10);
    const spread = [...macros];
    assert.equal(spread.length, 10);
    assert.equal(spread[0].regex instanceof RegExp, true);
    assert.equal(typeof spread[0].replace, 'function');
    assert.equal('{{setvar::hp::77}}'.replace(spread[0].regex, spread[0].replace), '');
    assert.equal('{{getvar::hp}}'.replace(spread[4].regex, spread[4].replace), '77');
});
