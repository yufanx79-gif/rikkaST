import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import { pathToFileURL } from 'node:url';

const REPO_ROOT = process.cwd();
const ST_RUNTIME = path.join(REPO_ROOT, 'app/src/main/assets/st-runtime');
const ST_COMPAT = path.join(ST_RUNTIME, 'st-compat');
const PLUGINS_DIR = process.env.RIKKAST_TEST_PLUGINS_DIR || '';

function importCompat(relPath) {
    return import(pathToFileURL(path.join(ST_COMPAT, relPath)).href);
}

test('1. Five real plugins manifests, loading_order & static /scripts/ import resolution', () => {
    if (!PLUGINS_DIR || !fs.existsSync(PLUGINS_DIR)) {
        // Portable skip only if env var not provided in external CI
        assert.ok(true);
        return;
    }
    const expectedPlugins = [
        'JS-Slash-Runner-main',
        'LittleWhiteBox-3.1.7',
        'ST-Prompt-Template-1.16',
        'ST-iPhonie-main',
        'st-memory-enhancement-2.2.0',
    ];
    const loaded = [];
    for (const dirName of expectedPlugins) {
        const pDir = path.join(PLUGINS_DIR, dirName);
        assert.ok(fs.existsSync(pDir), `Plugin dir missing: ${dirName}`);
        const manifest = JSON.parse(fs.readFileSync(path.join(pDir, 'manifest.json'), 'utf8'));
        assert.ok(manifest.js, `${dirName} manifest missing js entry`);
        assert.ok(fs.existsSync(path.join(pDir, manifest.js)), `${dirName} js entry missing: ${manifest.js}`);
        loaded.push({ dirName, order: Number(manifest.loading_order ?? 100), js: manifest.js });
    }
    loaded.sort((a, b) => a.order - b.order);
    assert.equal(loaded[0].dirName, 'ST-Prompt-Template-1.16');
    assert.equal(loaded[1].dirName, 'LittleWhiteBox-3.1.7');

    // Verify every core ST /scripts/*.js imported by the 5 plugins resolves in st-compat/
    const coreImports = [
        'PromptManager.js',
        'RossAscends-mods.js',
        'authors-note.js',
        'custom-request.js',
        'extensions.js',
        'extensions/regex/engine.js',
        'extensions/connection-manager/index.js',
        'extensions/quick-reply/api/QuickReplyApi.js',
        'extensions/quick-reply/index.js',
        'f-localStorage.js',
        'group-chats.js',
        'i18n.js',
        'kai-settings.js',
        'macros.js',
        'macros/engine/MacroEngine.js',
        'macros/engine/MacroLexer.js',
        'macros/engine/MacroParser.js',
        'macros/engine/MacroCstWalker.js',
        'openai.js',
        'personas.js',
        'popup.js',
        'power-user.js',
        'preset-manager.js',
        'reasoning.js',
        'slash-commands.js',
        'slash-commands/SlashCommand.js',
        'slash-commands/SlashCommandArgument.js',
        'slash-commands/SlashCommandCommonEnumsProvider.js',
        'slash-commands/SlashCommandEnumValue.js',
        'slash-commands/SlashCommandParser.js',
        'sse-stream.js',
        'swipe-picker.js',
        'templates.js',
        'textgen-settings.js',
        'tokenizers.js',
        'user.js',
        'utils.js',
        'world-info.js',
    ];
    for (const rel of coreImports) {
        const full = path.join(ST_COMPAT, rel);
        assert.ok(fs.existsSync(full), `Missing st-compat module: ${rel}`);
    }
});

test('2. ConnectionManagerRequestService streaming & non-streaming parity', async () => {
    const extSettings = {
        connectionManager: {
            selectedProfile: 'prof-1',
            profiles: [{ id: 'prof-1', name: 'DeepSeek', api: 'openai', model: 'deepseek-chat' }],
        },
    };
    globalThis.SillyTavern = {
        getContext: () => ({
            extensionSettings: extSettings,
            generateRaw: async ({ prompt }) => `ECHO:${prompt}`,
        }),
    };

    const cm = await importCompat('extensions/connection-manager/index.js');
    assert.equal(cm.ConnectionManagerRequestService.isProfileSupported('prof-1'), true);
    assert.equal(cm.ConnectionManagerRequestService.isProfileSupported('missing'), false);
    assert.equal(cm.ConnectionManagerRequestService.getSupportedProfiles().length, 1);
    assert.equal(cm.ConnectionManagerRequestService.validateProfile({ id: 'a', api: 'openai' }).valid, true);
    assert.equal(cm.ConnectionManagerRequestService.validateProfile({}).valid, false);

    const nonStream = await cm.ConnectionManagerRequestService.sendRequest('prof-1', 'hello', 128, { stream: false });
    assert.equal(nonStream.content, 'ECHO:hello');

    const streamGen = await cm.ConnectionManagerRequestService.sendRequest('prof-1', [{ role: 'user', content: 'hi' }], 128, { stream: true });
    const chunks = [];
    for await (const chunk of streamGen()) {
        chunks.push(chunk.content);
    }
    assert.deepEqual(chunks, ['ECHO:hi']);
});

test('3. QuickReplyApi full set & item CRUD + execution', async () => {
    const executed = [];
    const extSettings = {};
    let savedCount = 0;
    globalThis.SillyTavern = {
        getContext: () => ({
            extensionSettings: extSettings,
            saveSettingsDebounced: () => { savedCount++; },
            executeSlashCommandsWithOptions: async (cmd, opts) => {
                executed.push({ cmd, opts });
                return { pipe: `RAN:${cmd}` };
            },
        }),
    };

    const qrMod = await importCompat('extensions/quick-reply/index.js');
    const api = qrMod.quickReplyApi;
    assert.ok(api instanceof qrMod.QuickReplyApi);

    await api.createSet('BattleSet', { color: '#ff0000' });
    await api.addGlobalSet('BattleSet');
    assert.deepEqual(api.listSets(), ['BattleSet']);
    assert.deepEqual(api.listGlobalSets(), ['BattleSet']);

    api.createQuickReply('BattleSet', 'Attack', { message: '/echo Strike!' });
    assert.deepEqual(api.listQuickReplies('BattleSet'), ['Attack']);
    const res = await api.executeQuickReply('BattleSet', 'Attack', { dryRun: false });
    assert.equal(res.pipe, 'RAN:/echo Strike!');
    assert.equal(executed.length, 1);

    api.updateQuickReply('BattleSet', 'Attack', { message: '/echo Heavy Strike!' });
    assert.equal(api.getQrByLabel('BattleSet', 'Attack').message, '/echo Heavy Strike!');
    assert.equal(api.deleteQuickReply('BattleSet', 'Attack'), true);
    assert.equal(await api.deleteSet('BattleSet'), true);
    assert.ok(savedCount >= 4);
});

test('4. MacroLexer + MacroParser + MacroCstWalker + MacroEngine nested evaluation', async () => {
    delete globalThis.window;
    const { MacroLexer } = await importCompat('macros/engine/MacroLexer.js');
    const { MacroParser } = await importCompat('macros/engine/MacroParser.js');
    const { MacroEngine } = await importCompat('macros/engine/MacroEngine.js');

    const lex = MacroLexer.tokenize('Hi {{upper::{{user}}}}!');
    assert.ok(lex.tokens.some((t) => t.type === 'MACRO_OPEN'));
    const parsed = MacroParser.parse('Hi {{upper::{{user}}}}!');
    assert.equal(parsed.cst.name, 'document');

    const env = { user: 'Alice', char: 'Bob', variables: {}, globalVariables: {} };
    const out1 = MacroEngine.evaluate(
        '{{setvar::hero::Alice}}{{setvar::hp::10}}{{addvar::hp::5}}{{incvar::hp}} {{upper::{{getvar::hero}}}} {{reverse::abc}} {{// hidden}}',
        env,
    );
    assert.equal(out1.trim(), '16 ALICE cba');
    assert.equal(env.variables.hp, '16');

    const rolled = Number(MacroEngine.evaluate('{{roll:2d6+3}}', env));
    assert.ok(rolled >= 5 && rolled <= 15, `2d6+3 out of range: ${rolled}`);

    const trimmed = MacroEngine.evaluate('Hello   {{trim}}   World', env);
    assert.equal(trimmed, 'HelloWorld');

    MacroEngine.registerMacro('double', ({ unnamedArgs }) => String((Number(unnamedArgs[0]) || 0) * 2));
    assert.equal(MacroEngine.evaluate('{{double::21}}', env), '42');
    MacroEngine.unregisterMacro('double');
});

test('5. swipe-picker, group-chats, PromptManager & textgen-settings parity', async () => {
    const emitted = [];
    const chat = [
        { mes: 'v0', swipe_id: 0, swipes: ['v0', 'v1', 'v2'] },
    ];
    globalThis.SillyTavern = {
        getContext: () => ({
            chat,
            groups: [{ id: 'g1', name: 'Party', members: ['a.png'], chats: ['c1'] }],
            event_types: { MESSAGE_SWIPED: 'message_swiped', CHAT_CHANGED: 'chat_id_changed' },
            eventSource: { emit: async (ev, payload) => { emitted.push([ev, payload]); } },
            saveChatConditional: async () => true,
        }),
    };

    const sp = await importCompat('swipe-picker.js');
    assert.equal(sp.canJumpToSwipeForMessage(0), true);
    assert.equal(await sp.jumpToSwipe(0, 2), true);
    assert.equal(chat[0].mes, 'v2');
    assert.equal(chat[0].swipe_id, 2);
    assert.deepEqual(emitted[0], ['message_swiped', 0]);

    const pmMod = await importCompat('PromptManager.js');
    const pm = new pmMod.PromptManager({}, {
        prompts: [{ identifier: 'nsfw', role: 'user', content: 'aux' }],
        prompt_order: [{ character_id: 100001, order: [{ identifier: 'nsfw', enabled: false }] }],
    });
    assert.equal(pm.getPromptById('nsfw').role, 'user');
    assert.equal(pm.isPromptDisabledForActiveCharacter('nsfw'), true);
    assert.equal(pm.getPromptCollection().has('nsfw'), true);

    const tg = await importCompat('textgen-settings.js');
    assert.equal(tg.textgenerationwebui_settings.dry_base, 1.75);
    assert.equal(tg.textgenerationwebui_settings.xtc_threshold, 0.1);
    assert.equal(tg.textgenerationwebui_settings.mirostat_mode, 0);
    assert.equal(tg.textgenerationwebui_settings.dynatemp, false);
    assert.equal(tg.textgenerationwebui_settings.smoothing_factor, 0.0);
});

test('6. runtime.js getContext() exposes upgraded ST APIs without empty stubs', () => {
    const rt = fs.readFileSync(path.join(ST_RUNTIME, 'runtime.js'), 'utf8');
    for (const sym of [
        'get QuickReplyApi()',
        'get quickReplyApi()',
        'createWorldInfoEntry:',
        'deleteWorldInfoEntry:',
        'saveChatConditional:',
        'isGenerationStopped:',
        'get SendSystemMessage()',
        'getSelectedPresetName:',
        'savePreset:',
        'selectPreset:',
    ]) {
        assert.ok(rt.includes(sym), `runtime.js missing upgraded symbol: ${sym}`);
    }
});

test('7. Empty-stub elimination: extensions lifecycle/interceptors, group-chats, world-info, openai <START>, i18n, and 10 ESM forwarders', async () => {
    const lifecycleLog = [];
    const extSettings = { disabledExtensions: [] };
    const chatMeta = {};
    const characters = [{ name: 'Alice', data: { extensions: {} } }];
    const wiSettings = { charLore: [] };
    const emitted = [];

    globalThis.__rikkaExtensionManifests = {
        'third-party/first': { loading_order: 1, generate_interceptor: 'firstInterceptor' },
        'third-party/second': { loading_order: 20, generate_interceptor: 'secondInterceptor' },
    };
    globalThis.__rikkaExtensionHooks = {
        'third-party/first': {
            activate: async () => lifecycleLog.push('activate'),
            enable: async () => lifecycleLog.push('enable'),
            disable: async () => lifecycleLog.push('disable'),
            delete: async () => lifecycleLog.push('delete'),
        },
    };
    globalThis.firstInterceptor = async (chat) => { chat.push({ mes: 'from_first' }); };
    globalThis.secondInterceptor = async (chat, _ctxSize, abort) => {
        chat.push({ mes: 'from_second' });
        abort(true);
    };
    globalThis.SillyTavern = {
        getContext: () => ({
            extensionSettings: extSettings,
            chatMetadata: chatMeta,
            characters,
            characterId: 0,
            world_info: wiSettings,
            saveSettingsDebounced: () => {},
            saveMetadata: async () => {},
            generateRaw: async ({ prompt }) => `GROUP_REPLY:${prompt}`,
            event_types: { GROUP_WRAPPER_FINISHED: 'group_wrapper_finished' },
            eventSource: { emit: async (ev, payload) => emitted.push([ev, payload]) },
        }),
    };

    const extMod = await importCompat('extensions.js');
    const chatArr = [];
    const aborted = await extMod.runGenerationInterceptors(chatArr, 4096, null, 'normal');
    assert.equal(aborted, true);
    assert.deepEqual(chatArr.map((m) => m.mes), ['from_first', 'from_second']);

    await extMod.disableExtension('third-party/first');
    assert.ok(extSettings.disabledExtensions.includes('third-party/first'));
    await extMod.enableExtension('third-party/first');
    assert.ok(!extSettings.disabledExtensions.includes('third-party/first'));
    await extMod.deleteExtension('third-party/first');
    assert.deepEqual(lifecycleLog, ['disable', 'enable', 'activate', 'delete']);

    const gcMod = await importCompat('group-chats.js');
    const groupOut = await gcMod.generateGroupWrapper(false, 'normal', { prompt: 'hi group' });
    assert.equal(groupOut, 'GROUP_REPLY:hi group');

    const wiMod = await importCompat('world-info.js');
    const wiData = { entries: { 0: { uid: 0, content: 'old' } } };
    assert.equal(wiMod.setWIOriginalDataValue(wiData, 0, 'content', 'new'), true);
    assert.equal(wiData.entries[0].content, 'new');
    await wiMod.charUpdatePrimaryWorld('MainBook');
    assert.equal(characters[0].data.extensions.world, 'MainBook');
    await wiMod.assignLorebookToChat('ChatBook');
    assert.equal(chatMeta.world_info, 'ChatBook');
    await wiMod.charSetAuxWorlds('alice.png', ['Aux1', 'Aux2']);
    assert.deepEqual(wiSettings.charLore[0].extraBooks, ['Aux1', 'Aux2']);

    const oaiMod = await importCompat('openai.js');
    const parsedExamples = oaiMod.parseExampleIntoIndividual('<START>\nUser: Hi\nChar: Hello\n<START>\nUser: Bye\nChar: See ya');
    assert.equal(parsedExamples.length, 2);
    assert.ok(parsedExamples[0].includes('User: Hi'));
    assert.ok(parsedExamples[1].includes('User: Bye'));
    oaiMod.setOpenAIMessages([{ role: 'user', content: 'test' }]);
    const pm = oaiMod.setupChatCompletionPromptManager({ prompts: [{ identifier: 'main' }] });
    assert.equal(pm.getMessages().length, 1);

    const i18nMod = await importCompat('i18n.js');
    i18nMod.addLocaleData('zh-cn', { hello_world: '你好，世界' });
    i18nMod.applyLocale('zh-cn');
    assert.equal(i18nMod.t('hello_world'), '你好，世界');

    // Verify all 10 ESM forward bridges exist in st-runtime/scripts/
    for (const rel of [
        'custom-request.js', 'f-localStorage.js', 'popup.js', 'constants.js',
        'events.js', 'st-context.js', 'tags.js', 'tokenizers.js', 'variables.js',
        'util/AccountStorage.js',
    ]) {
        assert.ok(fs.existsSync(path.join(ST_RUNTIME, 'scripts', rel)), `Missing ESM forward bridge: scripts/${rel}`);
    }
});

test('8. Anti-phantom RikkaBridge contract guard & cold-start TDZ / QuickReplyApi safety', async () => {
    // Parse every real @JavascriptInterface method from TavernRuntimeManager.kt
    const trmSrc = fs.readFileSync(
        path.join(REPO_ROOT, 'app/src/main/java/me/rerere/rikkahub/data/st/runtime/TavernRuntimeManager.kt'),
        'utf8',
    );
    const realMethods = new Set();
    const ifaceRe = /@JavascriptInterface\s+(?:@[A-Za-z0-9_()]+\s+)*fun\s+([A-Za-z0-9_]+)\s*\(/g;
    let m;
    while ((m = ifaceRe.exec(trmSrc)) !== null) {
        realMethods.add(m[1]);
    }
    assert.ok(realMethods.size >= 50, `Expected >=50 @JavascriptInterface methods, got ${realMethods.size}`);

    // Verify all RikkaBridge.<method>( calls in our modified Unit 5 JS files exist in TavernRuntimeManager.kt
    const checkedFiles = [
        'app/src/main/assets/st-runtime/st-compat/extensions.js',
        'app/src/main/assets/st-runtime/st-compat/group-chats.js',
        'app/src/main/assets/st-runtime/st-compat/world-info.js',
        'app/src/main/assets/st-runtime/st-compat/openai.js',
        'app/src/main/assets/st-runtime/st-compat/i18n.js',
        'app/src/main/assets/st-runtime/st-compat/swipe-picker.js',
        'app/src/main/assets/st-runtime/st-compat/extensions/connection-manager/index.js',
        'app/src/main/assets/st-runtime/st-compat/extensions/quick-reply/api/QuickReplyApi.js',
        'app/src/main/assets/st-runtime/st-compat/extensions/quick-reply/index.js',
    ];
    const callRe = /\bRikkaBridge\.([A-Za-z0-9_]+)\s*\(/g;
    const phantoms = [];
    for (const rel of checkedFiles) {
        const src = fs.readFileSync(path.join(REPO_ROOT, rel), 'utf8');
        let cm;
        while ((cm = callRe.exec(src)) !== null) {
            if (!realMethods.has(cm[1])) {
                phantoms.push(`${rel}: RikkaBridge.${cm[1]}()`);
            }
        }
    }
    // Also specifically guard against the 4 phantom preset methods in runtime.js
    const rtSrc = fs.readFileSync(path.join(ST_RUNTIME, 'runtime.js'), 'utf8');
    for (const banned of ['RikkaBridge.getPresetNames', 'RikkaBridge.getActivePresetName', 'RikkaBridge.getPresetJson', 'RikkaBridge.savePresetJson', 'RikkaBridge.generateGroupReply']) {
        if (rtSrc.includes(banned)) phantoms.push(`runtime.js: ${banned}`);
    }
    assert.deepEqual(phantoms, [], `Phantom RikkaBridge calls detected: ${phantoms.join(', ')}`);

    // Verify cold-start runGenerationInterceptors with NO global manifest map does NOT throw TDZ ReferenceError
    delete globalThis.__rikkaExtensionManifests;
    globalThis.SillyTavern = { getContext: () => ({}) };
    const extMod = await importCompat('extensions.js');
    const aborted = await extMod.runGenerationInterceptors([], 1024, null, 'normal');
    assert.equal(aborted, false);

    // Verify runtime.js defines RikkaBuiltinQuickReplyApi so getContext().quickReplyApi is never null on cold start
    assert.ok(rtSrc.includes('class RikkaBuiltinQuickReplyApi'), 'runtime.js must define RikkaBuiltinQuickReplyApi');
    assert.ok(rtSrc.includes('window.__rikkaExtensionManifests = manifestMap'), 'runtime.js must populate __rikkaExtensionManifests');
});
