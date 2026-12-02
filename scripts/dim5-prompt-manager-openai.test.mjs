import test from 'node:test';
import assert from 'node:assert/strict';

// Minimal browser/bridge mock before dynamic import
let savedPresets = [];
let mockActivePreset = {
  temperature: 0.85,
  top_p: 0.92,
  dry_multiplier: 0.7,
  prompts: [
    { identifier: 'main', name: 'Main Prompt', role: 'system', content: 'MAIN_ORIG', system_prompt: true, enabled: true },
    { identifier: 'nsfw', name: 'Auxiliary Prompt', role: 'system', content: 'NSFW_ORIG', system_prompt: true, enabled: true },
    { identifier: 'custom_cont', name: 'Continue Only', role: 'user', content: 'CONT_ONLY', injection_trigger: ['continue'], enabled: true },
  ],
  prompt_order: [
    {
      character_id: 100001,
      order: [
        { identifier: 'main', enabled: true },
        { identifier: 'nsfw', enabled: true },
        { identifier: 'custom_cont', enabled: true },
      ],
    },
  ],
};

const emittedEvents = [];
globalThis.window = {
  RikkaBridge: {
    getTavernPresetJson: () => JSON.stringify(mockActivePreset),
    saveTavernPreset: (name, rawJson) => {
      savedPresets.push({ name, parsed: JSON.parse(rawJson) });
      mockActivePreset = JSON.parse(rawJson);
      return true;
    },
    emitEvent: (name, payload) => emittedEvents.push({ name, payload }),
    getProxyPresetNamesJson: () => '["MyProxy"]',
  },
  SillyTavern: {
    getContext: () => ({
      chatCompletionSettings: {
        temp_openai: 0.85,
        top_p_openai: 0.92,
        openai_max_tokens: 512,
        prompts: mockActivePreset.prompts,
        prompt_order: mockActivePreset.prompt_order,
      },
      name1: 'Tester',
      name2: 'Alice',
    }),
  },
  addEventListener: () => {},
};

const pmMod = await import('../app/src/main/assets/st-runtime/st-compat/PromptManager.js');
const oaiMod = await import('../app/src/main/assets/st-runtime/st-compat/openai.js');

test('openai.js getPromptPosition & getPromptRole align with upstream ST openai.js:1140-1168', () => {
  assert.equal(oaiMod.getPromptPosition(2), 'start'); // BEFORE_PROMPT = 2
  assert.equal(oaiMod.getPromptPosition(0), 'end');   // IN_PROMPT = 0
  assert.equal(oaiMod.getPromptPosition(1), false);   // IN_CHAT = 1
  assert.equal(oaiMod.getPromptPosition(99), false);

  assert.equal(oaiMod.getPromptRole(0), 'system');
  assert.equal(oaiMod.getPromptRole(1), 'user');
  assert.equal(oaiMod.getPromptRole(2), 'assistant');
  assert.equal(oaiMod.getPromptRole(99), 'system');
});

test('openai.js getChatCompletionPreset builds deep-cloned preset body from settingsToUpdate', () => {
  const preset = oaiMod.getChatCompletionPreset();
  assert.ok(preset && typeof preset === 'object', 'getChatCompletionPreset must return an object, not null');
  assert.equal(preset.temperature, 0.85);
  assert.equal(preset.top_p, 0.92);
  assert.equal(preset.openai_max_tokens, 512);
  assert.ok(Array.isArray(preset.prompts) && preset.prompts.length >= 2);
  // Deep clone check: mutating returned preset must not mutate oai_settings
  preset.prompts[0].content = 'MUTATED_LOCAL';
  assert.notEqual(oaiMod.oai_settings.prompts[0].content, 'MUTATED_LOCAL');
});

test('PromptCollection.override(prompt, position) supports both positional and identifier override', () => {
  const pc = new pmMod.PromptCollection();
  pc.add({ identifier: 'main', content: 'A' });
  pc.add({ identifier: 'nsfw', content: 'B' });

  const replacement = pmMod.Prompt.from({ identifier: 'nsfw', content: 'B_OVERRIDDEN' });
  pc.override(replacement, 1);
  assert.equal(pc.collection[1].content, 'B_OVERRIDDEN');
  assert.ok(pc.overriddenPrompts.includes('nsfw'));
});

test('PromptManager exposes ST 1.19 methods (isValidName, sanitizeName, shouldTrigger, getPromptOrderEntry, configuration, activeCharacter, renderDebounced)', () => {
  const pm = oaiMod.setupChatCompletionPromptManager(mockActivePreset);
  assert.equal(typeof pm.isValidName, 'function');
  assert.equal(typeof pm.sanitizeName, 'function');
  assert.equal(typeof pm.shouldTrigger, 'function');
  assert.equal(typeof pm.getPromptOrderEntry, 'function');
  assert.equal(typeof pm.renderDebounced, 'function');
  assert.equal(pm.configuration?.promptOrder?.dummyId, 100001);
  assert.equal(pm.activeCharacter?.id, 100001);

  assert.equal(pm.isValidName('Alice_01'), true);
  assert.equal(pm.isValidName('Alice Smith!'), false);
  assert.equal(pm.sanitizeName('Alice Smith!'), 'Alice_Smith_');

  const contPrompt = pm.getPromptById('custom_cont');
  assert.equal(pm.shouldTrigger(contPrompt, 'normal'), false);
  assert.equal(pm.shouldTrigger(contPrompt, 'continue'), true);

  const normalCol = pm.getPromptCollection('normal');
  assert.equal(normalCol.has('main'), true);
  assert.equal(normalCol.has('custom_cont'), false);

  const contCol = pm.getPromptCollection('continue');
  assert.equal(contCol.has('custom_cont'), true);
});

test('PromptManager.getPromptCollection emits empty vegan placeholder when main is disabled (ST PromptManager.js:1533)', () => {
  const disabledPreset = structuredClone(mockActivePreset);
  disabledPreset.prompt_order[0].order[0].enabled = false;
  const pm = new pmMod.PromptManager({}, disabledPreset);
  const col = pm.getPromptCollection('normal');
  assert.equal(col.has('main'), true);
  assert.equal(col.get('main').content, '');
});

test('PromptManager.override incrementally patches full Kotlin preset without wiping unrelated sampler fields', () => {
  savedPresets = [];
  const pm = new pmMod.PromptManager({}, {
    prompts: [{ identifier: 'main', content: 'MAIN_ORIG', role: 'system' }],
    prompt_order: [{ character_id: 100001, order: [{ identifier: 'main', enabled: true }] }],
  });
  pm.override({ identifier: 'main', content: 'MAIN_UPDATED_FROM_JS', role: 'user' });
  assert.equal(savedPresets.length, 1, 'override must persist back via RikkaBridge.saveTavernPreset');
  assert.equal(savedPresets[0].name, 'in_use');
  // Must preserve unrelated fields from full Kotlin preset!
  assert.equal(savedPresets[0].parsed.temperature, 0.85);
  assert.equal(savedPresets[0].parsed.dry_multiplier, 0.7);
  const savedMain = savedPresets[0].parsed.prompts.find((p) => p.identifier === 'main');
  assert.equal(savedMain.content, 'MAIN_UPDATED_FROM_JS');
  assert.equal(savedMain.role, 'user');
});

test('PromptManager keeps separate prompts and serviceSettings.prompts in sync without cross-index corruption', () => {
  savedPresets = [];
  const pm = new pmMod.PromptManager({}, {
    prompts: [
      { identifier: 'p0', content: 'S0', role: 'system' },
      { identifier: 'p1', content: 'S1', role: 'system' },
      { identifier: 'target', content: 'S_TARGET', role: 'system', extraFlag: true },
    ],
    prompt_order: [{ character_id: 100001, order: [
      { identifier: 'p0', enabled: true },
      { identifier: 'p1', enabled: true },
      { identifier: 'target', enabled: true },
    ] }],
  });
  // Deliberately decouple pm.prompts with different length & order from serviceSettings.prompts
  pm.prompts = [
    { identifier: 'only_local', content: 'LOCAL_0', role: 'system' },
  ];

  // 1. addPrompt for 'target' (index 2 in serviceSettings.prompts, absent in pm.prompts) must NOT create sparse hole at pm.prompts[2]
  pm.addPrompt({ identifier: 'target', content: 'S_TARGET_ADDED' });
  assert.equal(pm.prompts.length, 2, 'pm.prompts must append cleanly with no sparse holes');
  assert.equal(1 in pm.prompts, true);
  assert.equal(pm.prompts[0].identifier, 'only_local', 'pm.prompts[0] must not be overwritten');
  assert.equal(pm.prompts[1].identifier, 'target');
  assert.equal(pm.serviceSettings.prompts[2].content, 'S_TARGET_ADDED');

  // 2. updatePromptByIdentifier for 'p1' (index 1 in serviceSettings.prompts, absent in pm.prompts) must NOT overwrite pm.prompts[1] ('target')
  pm.updatePromptByIdentifier('p1', { content: 'S1_UPDATED' });
  assert.equal(pm.prompts[1].identifier, 'target', 'pm.prompts[1] (target) must not be overwritten by p1 index from serviceSettings');
  assert.equal(pm.prompts.find((p) => p.identifier === 'p1')?.content, 'S1_UPDATED');
  assert.equal(pm.getPromptById('p1')?.content, 'S1_UPDATED');

  // 3. positional override(prompt, position) must sync back to serviceSettings.prompts so getPromptById / getPromptCollection see it
  pm.override({ identifier: 'target', content: 'TARGET_POS_OVERRIDDEN', role: 'user' }, 1);
  assert.equal(pm.prompts[1].content, 'TARGET_POS_OVERRIDDEN');
  assert.equal(pm.getPromptById('target')?.content, 'TARGET_POS_OVERRIDDEN', 'getPromptById must reflect positional override');
  assert.equal(pm.getPromptCollection('normal').get('target')?.content, 'TARGET_POS_OVERRIDDEN');
  assert.equal(pm.serviceSettings.prompts[1].identifier, 'p1', 'serviceSettings.prompts[1] must not be clobbered by pm.prompts position 1');

  // 4. removePrompt must remove from both separate arrays
  pm.removePrompt('p1');
  assert.equal(pm.prompts.some((p) => p && p.identifier === 'p1'), false);
  assert.equal(pm.getPromptById('p1'), null);
});

test('PromptManager.render works when detached/unbound (JS-Slash-Runner builtin.ts:27)', () => {
  const beforeCount = emittedEvents.length;
  const pm = new pmMod.PromptManager();
  pm.setServiceSettings({
    prompts: [{ identifier: 'main', name: 'Main', role: 'system', content: 'Detached render test' }],
    prompt_order: [{ character_id: 100001, order: [{ identifier: 'main', enabled: true }] }],
  });
  const detachedRender = pm.render;
  detachedRender(false);
  assert.equal(emittedEvents.length, beforeCount + 1);
  const last = emittedEvents[emittedEvents.length - 1];
  assert.equal(last.name, 'prompt_manager_rendered');
  assert.ok(last.payload.includes('Detached render test'));
});

test('PromptManager lazy-load from Kotlin keeps serviceSettings.prompts synced after addPrompt and positional override', () => {
    const prevBridge = globalThis.window.RikkaBridge;
    try {
        let savedJson = null;
        globalThis.window.RikkaBridge = {
            getTavernPresetJson: () => JSON.stringify({
                prompts: [
                    { identifier: 'main', name: 'Main Prompt', role: 'system', content: 'MAIN_FROM_KOTLIN', enabled: true },
                    { identifier: 'nsfw', name: 'Auxiliary', role: 'system', content: 'AUX_FROM_KOTLIN', enabled: true },
                ],
                prompt_order: [{ character_id: 100001, order: [{ identifier: 'main', enabled: true }, { identifier: 'nsfw', enabled: true }] }],
                temperature: 0.9,
            }),
            saveTavernPreset: (_name, jsonStr) => { savedJson = jsonStr; return true; },
        };

        // Scenario A: cold-started with empty oai_settings-like serviceSettings, read then addPrompt
        const settingsA = { prompts: [], prompt_order: [] };
        const pmA = new pmMod.PromptManager({}, settingsA);
        assert.equal(pmA.getPromptById('main')?.content, 'MAIN_FROM_KOTLIN');
        pmA.addPrompt({ identifier: 'plugin_custom', name: 'Plugin Custom', role: 'system', content: 'CUSTOM_BODY' });
        assert.equal(pmA.getPromptById('main')?.content, 'MAIN_FROM_KOTLIN', 'main prompt must not disappear after addPrompt');
        assert.equal(pmA.getPromptById('plugin_custom')?.content, 'CUSTOM_BODY');
        assert.equal(pmA.getPromptCollection().collection.length, 3);

        // Scenario B: cold-started, first call is positional override(prompt, 0) without prior read
        const settingsB = { prompts: [], prompt_order: [] };
        const pmB = new pmMod.PromptManager({}, settingsB);
        const overridden = pmB.override({ content: 'MAIN_PATCHED' }, 0);
        assert.equal(overridden?.identifier, 'main', 'positional override on cold-started PromptManager must lazy-load and preserve identifier');
        assert.equal(pmB.getPromptById('nsfw')?.content, 'AUX_FROM_KOTLIN');
        assert.ok(savedJson, 'positional override should persist incremental patch to Kotlin');
        const parsedSaved = JSON.parse(savedJson);
        assert.equal(parsedSaved.temperature, 0.9);
        assert.equal(parsedSaved.prompts.find((x) => x.identifier === 'main')?.content, 'MAIN_PATCHED');
    } finally {
        if (prevBridge === undefined) delete globalThis.window.RikkaBridge;
        else globalThis.window.RikkaBridge = prevBridge;
    }
});
