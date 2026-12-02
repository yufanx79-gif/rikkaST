import assert from 'node:assert/strict';
import path from 'node:path';
import { pathToFileURL } from 'node:url';

// 构造最小浏览器全局桩（在导入 st-compat/world-info.js 前挂载）
const sharedSelected = ['BookA'];
const sharedWorldInfo = { globalSelect: sharedSelected, charLore: [] };
const ctx = {
    selected_world_info: sharedSelected,
    world_info: sharedWorldInfo,
    world_names: ['BookA', 'BookB'],
};

globalThis.window = {
    SillyTavern: { getContext: () => ctx },
    addEventListener: () => {},
};

const modUrl = pathToFileURL(
    path.resolve('app/src/main/assets/st-runtime/st-compat/world-info.js')
).href;

const wi = await import(modUrl);

let passed = 0;
let failed = 0;

async function runTest(name, fn) {
    try {
        await fn();
        console.log(`PASS: ${name}`);
        passed++;
    } catch (err) {
        console.error(`FAIL: ${name}\n  ${err.message}`);
        failed++;
    }
}

await runTest('updateWorldInfoSettings updates live getWorldInfoSettings() values', () => {
    wi.updateWorldInfoSettings({
        world_info_depth: 6,
        world_info_min_activations: 3,
        world_info_min_activations_depth_max: 12,
        world_info_recursive: true,
        world_info_budget: 40,
        world_info_budget_cap: 2048,
        world_info_use_group_scoring: true,
    });
    const s = wi.getWorldInfoSettings();
    assert.equal(s.world_info_depth, 6, 'world_info_depth should reflect updated value');
    assert.equal(s.world_info_min_activations, 3, 'world_info_min_activations should reflect updated value');
    assert.equal(s.world_info_min_activations_depth_max, 12, 'world_info_min_activations_depth_max should reflect updated value');
    assert.equal(s.world_info_recursive, true, 'world_info_recursive should reflect updated value');
    assert.equal(s.world_info_budget, 40, 'world_info_budget should reflect updated value');
    assert.equal(s.world_info_budget_cap, 2048, 'world_info_budget_cap should reflect updated value');
    assert.equal(s.world_info_use_group_scoring, true, 'world_info_use_group_scoring should reflect updated value');
});

await runTest('updateWorldInfoSettings and onWorldInfoChange preserve selected_world_info array identity', async () => {
    assert.equal(wi.selected_world_info, sharedSelected, 'initial selected_world_info must share ctx reference');
    wi.updateWorldInfoSettings({}, ['BookA', 'BookB']);
    assert.equal(wi.selected_world_info, sharedSelected, 'updateWorldInfoSettings must mutate selected_world_info in place');
    assert.deepEqual(sharedSelected, ['BookA', 'BookB']);

    await wi.onWorldInfoChange({ state: false }, 'BookA');
    assert.equal(wi.selected_world_info, sharedSelected, 'onWorldInfoChange must preserve shared reference');
    assert.deepEqual(sharedSelected, ['BookB']);
});

await runTest('getWorldInfoPrompt fallback matches upstream ST shapes (outletEntries={}, anBefore=[], anAfter=[])', async () => {
    const res = await wi.getWorldInfoPrompt([], 4096, true, {});
    assert.ok(res && typeof res === 'object');
    assert.ok(!Array.isArray(res.outletEntries) && typeof res.outletEntries === 'object', 'outletEntries must be plain object map');
    assert.ok(Array.isArray(res.anBefore), 'anBefore must be an array');
    assert.ok(Array.isArray(res.anAfter), 'anAfter must be an array');
});


await runTest('updateWorldInfoSettings ignores undefined and non-finite numeric values without NaN pollution', () => {
    wi.updateWorldInfoSettings({
        world_info_depth: 7,
        world_info_budget: 33,
        world_info_recursive: true,
    });
    wi.updateWorldInfoSettings({
        world_info_depth: undefined,
        world_info_budget: 'not-a-number',
        world_info_recursive: undefined,
    });
    const s = wi.getWorldInfoSettings();
    assert.equal(s.world_info_depth, 7, 'undefined depth must not overwrite with NaN');
    assert.equal(s.world_info_budget, 33, 'non-finite budget must not overwrite with NaN');
    assert.equal(s.world_info_recursive, true, 'undefined boolean must not reset to false');
});

await runTest('__replaceSelectedInPlace preserves separate world_info.globalSelect array identity', async () => {
    const separateGlobal = ['BookB'];
    sharedWorldInfo.globalSelect = separateGlobal;
    wi.updateWorldInfoSettings({}, ['BookA', 'BookB']);
    assert.equal(sharedWorldInfo.globalSelect, separateGlobal, 'world_info.globalSelect must be mutated in place');
    assert.deepEqual(separateGlobal, ['BookA', 'BookB']);
});

await runTest('parseRegexFromString rejects unescaped internal slash and unescapes \\/ like upstream world-info.js:2901', () => {
    assert.equal(wi.parseRegexFromString('/usr/bin/g'), null, 'unescaped internal slash must return null');
    assert.equal(wi.parseRegexFromString('plain text'), null, 'non-regex string must return null');
    const rx = wi.parseRegexFromString('/foo\\/bar/i');
    assert.ok(rx instanceof RegExp, 'escaped slash regex must compile');
    assert.equal(rx.test('FOO/BAR'), true, 'escaped slash regex must match literal slash case-insensitively');
});

await runTest('getWorldInfoPrompt normalizes legacy RikkaBridge string anBefore/anAfter and array outletEntries to ST shapes', async () => {
    const prevBridge = globalThis.window.RikkaBridge;
    try {
        globalThis.window.RikkaBridge = {
            getWorldInfoPrompt: () => JSON.stringify({
                worldInfoString: 'before\nafter',
                worldInfoBefore: 'before',
                worldInfoAfter: 'after',
                worldInfoExamples: [],
                worldInfoDepth: [],
                anBefore: 'note-top',
                anAfter: '',
                outletEntries: [
                    { outletName: 'lore', content: 'A' },
                    { outletName: 'lore', content: 'B' },
                    { outletName: 'stats', content: 'HP=10' },
                ],
            }),
        };
        const res = await wi.getWorldInfoPrompt(['hi'], 4096, true, {});
        assert.deepEqual(res.anBefore, ['note-top'], 'non-empty string anBefore must normalize to 1-element array');
        assert.deepEqual(res.anAfter, [], 'empty string anAfter must normalize to empty array');
        assert.deepEqual(res.outletEntries, { lore: 'A\nB', stats: 'HP=10' }, 'array outletEntries must normalize to Record<string, string>');
    } finally {
        if (prevBridge === undefined) delete globalThis.window.RikkaBridge;
        else globalThis.window.RikkaBridge = prevBridge;
    }
});

console.log(`\nSummary: total=${passed + failed}, passed=${passed}, failed=${failed}`);
if (failed > 0) process.exit(1);
