/**
 * rikkaST st-compat: PromptManager.js
 * ============================================================
 * 对齐 SillyTavern `public/scripts/PromptManager.js` 的 Prompt / PromptCollection / PromptManager
 * 与 Kotlin 侧激活预设增量同步（通过既有 `RikkaBridge.getTavernPresetJson` / `saveTavernPreset`）。
 */

export const INJECTION_POSITION = {
    RELATIVE: 0,
    ABSOLUTE: 1,
};

function _cloneSafe(obj) {
    if (obj == null || typeof obj !== 'object') return obj;
    try {
        if (typeof structuredClone === 'function') return structuredClone(obj);
    } catch (_e) { /* fallback */ }
    try {
        return JSON.parse(JSON.stringify(obj));
    } catch (_e) {
        return Array.isArray(obj) ? obj.slice() : Object.assign({}, obj);
    }
}

function _readKotlinActivePreset() {
    try {
        if (typeof window === 'undefined' || !window.RikkaBridge || typeof window.RikkaBridge.getTavernPresetJson !== 'function') {
            return null;
        }
        const presetJsonText = window.RikkaBridge.getTavernPresetJson();
        if (typeof presetJsonText !== 'string' || !presetJsonText || presetJsonText === 'null') return null;
        const parsed = JSON.parse(presetJsonText);
        return (parsed && typeof parsed === 'object' && !Array.isArray(parsed)) ? parsed : null;
    } catch (_e) {
        return null;
    }
}

function _persistIncrementalPromptPatch(updatedPrompt, updatedPromptOrder = null) {
    try {
        if (typeof window === 'undefined' || !window.RikkaBridge || typeof window.RikkaBridge.saveTavernPreset !== 'function') {
            return false;
        }
        // 10 号架构铁律：先从 Kotlin 读出完整当前预设，仅增量 patch prompts / prompt_order，绝不覆写采样器与其他字段
        const fullPreset = _readKotlinActivePreset();
        if (!fullPreset) return false;

        if (updatedPrompt && typeof updatedPrompt === 'object') {
            const id = updatedPrompt.identifier || updatedPrompt.id;
            if (id) {
                if (!Array.isArray(fullPreset.prompts)) fullPreset.prompts = [];
                const idx = fullPreset.prompts.findIndex((p) => p && (p.identifier === id || p.id === id));
                const cleanPatch = {};
                for (const [k, v] of Object.entries(updatedPrompt)) {
                    if (k === 'collection' || k === 'extra' || typeof v === 'function') continue;
                    cleanPatch[k] = v;
                }
                if (idx >= 0) {
                    fullPreset.prompts[idx] = Object.assign({}, fullPreset.prompts[idx], cleanPatch);
                } else {
                    fullPreset.prompts.push(cleanPatch);
                }
            }
        }
        if (Array.isArray(updatedPromptOrder) && updatedPromptOrder.length > 0) {
            fullPreset.prompt_order = _cloneSafe(updatedPromptOrder);
        }
        return Boolean(window.RikkaBridge.saveTavernPreset('in_use', JSON.stringify(fullPreset)));
    } catch (_e) {
        return false;
    }
}

export class Prompt {
    constructor(collection, identifier, ...rest) {
        this.collection = collection;
        this.identifier = identifier;
        this.role = 'system';
        this.content = '';
        this.enabled = true;
        this.injection_position = 0;
        this.injection_depth = 4;
        this.injection_order = 100;
        this.extra = rest;
    }

    static from(props) {
        const p = new Prompt(props && props.collection, props && (props.identifier || props.id), props);
        if (props && typeof props === 'object') Object.assign(p, props);
        return p;
    }
}

export class PromptCollection {
    constructor(...initialPrompts) {
        this.collection = [];
        this.overriddenPrompts = [];
        for (const p of initialPrompts) {
            if (p) this.add(p);
        }
    }

    add(...prompts) {
        let last = null;
        for (const prompt of prompts) {
            try {
                const p = prompt instanceof Prompt ? prompt : Prompt.from(prompt);
                this.collection.push(p);
                last = p;
            } catch (_e) {
                last = prompt;
            }
        }
        return last;
    }

    set(prompt, position) {
        const p = prompt instanceof Prompt ? prompt : Prompt.from(prompt);
        if (typeof position === 'number' && Number.isInteger(position) && position >= 0) {
            this.collection[position] = p;
        } else {
            const id = p && (p.identifier || p.id);
            const existingIdx = id ? this.index(id) : -1;
            if (existingIdx >= 0) {
                this.collection[existingIdx] = Object.assign(this.collection[existingIdx], p);
            } else {
                this.collection.push(p);
            }
        }
        return p;
    }

    get(id) {
        try {
            return this.collection.find((p) => p && (p.identifier === id || p.id === id)) || null;
        } catch (_e) {
            return null;
        }
    }

    has(id) {
        return !!this.get(id);
    }

    index(id) {
        return this.collection.findIndex((p) => p && (p.identifier === id || p.id === id));
    }

    override(prompt, position = undefined) {
        if (!prompt) return;
        const p = prompt instanceof Prompt ? prompt : Prompt.from(prompt);
        const id = p.identifier || p.id;
        if (typeof position === 'number' && Number.isInteger(position) && position >= 0) {
            this.set(p, position);
        } else {
            const existingIdx = id ? this.index(id) : -1;
            if (existingIdx >= 0) {
                this.collection[existingIdx] = Object.assign(this.collection[existingIdx], p);
            } else {
                this.add(p);
            }
        }
        if (id && !this.overriddenPrompts.includes(id)) {
            this.overriddenPrompts.push(id);
        }
    }

    render() {
        try {
            if (typeof window !== 'undefined' && window.RikkaBridge && typeof window.RikkaBridge.emitEvent === 'function') {
                window.RikkaBridge.emitEvent('prompt_manager_rendered', JSON.stringify(this.collection));
            }
        } catch (_e) { /* noop */ }
    }
}

export let promptManager = new PromptCollection();

// ---- [ST 1.19.0 Full Export Parity] ----
export class PromptManager {
    constructor(configuration = {}, serviceSettings = {}) {
        const defaultConfig = {
            version: 1,
            prefix: 'completion_',
            containerIdentifier: 'completion_prompt_manager',
            listIdentifier: 'completion_prompt_manager_list',
            toggleDisabled: [],
            promptOrder: {
                strategy: 'global',
                dummyId: 100001,
            },
        };
        this.configuration = Object.assign({}, defaultConfig, configuration || {});
        if (!this.configuration.promptOrder || typeof this.configuration.promptOrder !== 'object') {
            this.configuration.promptOrder = { strategy: 'global', dummyId: 100001 };
        }
        this.systemPrompts = ['main', 'nsfw', 'jailbreak', 'enhanceDefinitions'];
        this.overridablePrompts = ['main', 'jailbreak'];
        this.overriddenPrompts = [];
        this.activeCharacter = { id: this.configuration.promptOrder.dummyId ?? 100001 };
        this.tokenHandler = {
            counts: {},
            getCounts() { return this.counts; },
            resetCounts() { this.counts = {}; },
        };
        this.serviceSettings = serviceSettings || {};
        this.prompts = Array.isArray(this.serviceSettings.prompts) ? this.serviceSettings.prompts : [];
        this.promptOrder = Array.isArray(this.serviceSettings.prompt_order) ? this.serviceSettings.prompt_order : [];
        this.messages = null;
        this.chatCompletion = null;

        let debounceTimer = null;
        this.render = this.render.bind(this);
        this.renderDebounced = (afterTryGenerate = true) => {
            if (debounceTimer) clearTimeout(debounceTimer);
            debounceTimer = setTimeout(() => {
                debounceTimer = null;
                this.render(afterTryGenerate);
            }, 50);
        };
    }

    _resolveCharacterId(character) {
        if (character && typeof character === 'object' && character.id !== undefined) {
            return Number(character.id);
        }
        if (character !== undefined && character !== null && !Number.isNaN(Number(character))) {
            return Number(character);
        }
        return Number(this.configuration?.promptOrder?.dummyId ?? 100001);
    }

    _ensureLoadedFromKotlinIfEmpty() {
        if (this.prompts.length > 0 || this.promptOrder.length > 0) return;
        const active = _readKotlinActivePreset();
        if (!active) return;
        if (Array.isArray(active.prompts)) {
            this.prompts = active.prompts;
            if (this.serviceSettings && (!Array.isArray(this.serviceSettings.prompts) || this.serviceSettings.prompts.length === 0)) {
                this.serviceSettings.prompts = this.prompts;
            }
        }
        if (Array.isArray(active.prompt_order)) {
            this.promptOrder = active.prompt_order;
            if (this.serviceSettings && (!Array.isArray(this.serviceSettings.prompt_order) || this.serviceSettings.prompt_order.length === 0)) {
                this.serviceSettings.prompt_order = this.promptOrder;
            }
        }
    }

    setServiceSettings(serviceSettings = {}) {
        this.serviceSettings = serviceSettings || {};
        if (Array.isArray(this.serviceSettings.prompts)) this.prompts = this.serviceSettings.prompts;
        if (Array.isArray(this.serviceSettings.prompt_order)) this.promptOrder = this.serviceSettings.prompt_order;
    }

    getPromptOrderForCharacter(character = 100001) {
        this._ensureLoadedFromKotlinIfEmpty();
        const cid = this._resolveCharacterId(character);
        const orderList = Array.isArray(this.serviceSettings?.prompt_order) && this.serviceSettings.prompt_order.length > 0
            ? this.serviceSettings.prompt_order
            : this.promptOrder;
        const entry = orderList.find((o) => o && Number(o.character_id) === cid)
            || orderList.find((o) => o && Number(o.character_id) === 100001)
            || orderList[0];
        if (!entry) return [];
        return Array.isArray(entry.order) ? entry.order : (Array.isArray(entry) ? entry : []);
    }

    getPromptOrderEntry(character, identifier) {
        const order = this.getPromptOrderForCharacter(character);
        return order.find((o) => o && o.identifier === identifier) || null;
    }

    getPromptById(id) {
        this._ensureLoadedFromKotlinIfEmpty();
        const list = Array.isArray(this.serviceSettings?.prompts) && this.serviceSettings.prompts.length > 0
            ? this.serviceSettings.prompts
            : this.prompts;
        return list.find((p) => p && (p.identifier === id || p.id === id)) || null;
    }

    getPromptIndexById(id) {
        this._ensureLoadedFromKotlinIfEmpty();
        const list = Array.isArray(this.serviceSettings?.prompts) && this.serviceSettings.prompts.length > 0
            ? this.serviceSettings.prompts
            : this.prompts;
        return list.findIndex((p) => p && (p.identifier === id || p.id === id));
    }

    shouldTrigger(prompt, generationType = 'normal') {
        if (!Array.isArray(prompt?.injection_trigger)) return true;
        if (!prompt.injection_trigger.length) return true;
        const genType = String(generationType || 'normal').toLowerCase().trim();
        return prompt.injection_trigger.map((t) => String(t).toLowerCase().trim()).includes(genType);
    }

    preparePrompt(prompt, original = null) {
        const cloned = _cloneSafe(prompt) || {};
        if (original && typeof cloned.content === 'string' && /\{\{\s*original\s*\}\}/i.test(cloned.content)) {
            cloned.content = cloned.content.replace(/\{\{\s*original\s*\}\}/gi, String(original));
        }
        return Prompt.from(cloned);
    }

    getPromptCollection(generationType = undefined) {
        this._ensureLoadedFromKotlinIfEmpty();
        const pc = new PromptCollection();
        if (generationType === undefined) {
            const list = Array.isArray(this.serviceSettings?.prompts) && this.serviceSettings.prompts.length > 0
                ? this.serviceSettings.prompts
                : this.prompts;
            for (const p of list) {
                if (p) pc.add(this.preparePrompt(p));
            }
            return pc;
        }
        const genType = String(generationType || 'normal').toLowerCase().trim();
        const promptOrder = this.getPromptOrderForCharacter(this.activeCharacter);

        if (promptOrder.length > 0) {
            for (const entry of promptOrder) {
                if (!entry || !entry.identifier) continue;
                const prompt = this.getPromptById(entry.identifier);
                if (!prompt) continue;
                const allowedTrigger = (entry.enabled !== false) && this.shouldTrigger(prompt, genType);
                if (allowedTrigger) {
                    pc.add(this.preparePrompt(prompt));
                } else if (entry.identifier === 'main') {
                    // 对齐 ST PromptManager.js:1533-1538：main 禁用时保留空内容占位，避免相对插入失效
                    const replacement = _cloneSafe(prompt);
                    replacement.content = '';
                    pc.add(this.preparePrompt(replacement));
                }
            }
            return pc;
        }

        const list = Array.isArray(this.serviceSettings?.prompts) && this.serviceSettings.prompts.length > 0
            ? this.serviceSettings.prompts
            : this.prompts;
        for (const p of list) {
            if (!p) continue;
            if (p.enabled !== false && this.shouldTrigger(p, genType)) {
                pc.add(this.preparePrompt(p));
            }
        }
        return pc;
    }

    addPrompt(prompt) {
        if (!prompt) return prompt;
        this._ensureLoadedFromKotlinIfEmpty();
        const id = prompt.identifier || prompt.id;
        const pIdx = id ? this.prompts.findIndex((p) => p && (p.identifier === id || p.id === id)) : -1;
        if (pIdx >= 0) {
            this.prompts[pIdx] = Object.assign({}, this.prompts[pIdx], prompt);
        } else {
            this.prompts.push(prompt);
        }
        if (this.serviceSettings && Array.isArray(this.serviceSettings.prompts) && this.serviceSettings.prompts !== this.prompts) {
            const sIdx = id ? this.serviceSettings.prompts.findIndex((p) => p && (p.identifier === id || p.id === id)) : -1;
            if (sIdx >= 0) this.serviceSettings.prompts[sIdx] = Object.assign({}, this.serviceSettings.prompts[sIdx], prompt);
            else this.serviceSettings.prompts.push(prompt);
        }
        return prompt;
    }

    removePrompt(prompt) {
        if (!prompt) return;
        this._ensureLoadedFromKotlinIfEmpty();
        const id = typeof prompt === 'string' ? prompt : (prompt.identifier || prompt.id);
        const pIdx = id ? this.prompts.findIndex((p) => p && (p.identifier === id || p.id === id)) : this.prompts.indexOf(prompt);
        if (pIdx >= 0) this.prompts.splice(pIdx, 1);
        if (this.serviceSettings && Array.isArray(this.serviceSettings.prompts) && this.serviceSettings.prompts !== this.prompts) {
            const sIdx = id
                ? this.serviceSettings.prompts.findIndex((p) => p && (p.identifier === id || p.id === id))
                : this.serviceSettings.prompts.indexOf(prompt);
            if (sIdx >= 0) this.serviceSettings.prompts.splice(sIdx, 1);
        }
    }

    updatePromptByIdentifier(identifier, updatePrompt) {
        if (!identifier || !updatePrompt) return null;
        const basePrompt = this.getPromptById(identifier);
        const merged = basePrompt
            ? Object.assign({}, basePrompt, updatePrompt, { identifier })
            : Object.assign({}, updatePrompt, { identifier });
        const pIdx = this.prompts.findIndex((p) => p && (p.identifier === identifier || p.id === identifier));
        if (pIdx >= 0) {
            this.prompts[pIdx] = merged;
        } else {
            this.prompts.push(merged);
        }
        if (this.serviceSettings && Array.isArray(this.serviceSettings.prompts) && this.serviceSettings.prompts !== this.prompts) {
            const sIdx = this.serviceSettings.prompts.findIndex((p) => p && (p.identifier === identifier || p.id === identifier));
            if (sIdx >= 0) this.serviceSettings.prompts[sIdx] = merged;
            else this.serviceSettings.prompts.push(merged);
        }
        if (!this.overriddenPrompts.includes(identifier)) {
            this.overriddenPrompts.push(identifier);
        }
        _persistIncrementalPromptPatch(merged);
        return merged;
    }

    override(prompt, position = undefined) {
        if (!prompt || typeof prompt !== 'object') return null;
        this._ensureLoadedFromKotlinIfEmpty();
        const id = prompt.identifier || prompt.id;
        if (typeof position === 'number' && Number.isInteger(position) && position >= 0) {
            const hasSeparateSettings = Boolean(
                this.serviceSettings &&
                Array.isArray(this.serviceSettings.prompts) &&
                this.serviceSettings.prompts !== this.prompts,
            );
            const existing = this.prompts[position] || (hasSeparateSettings ? this.serviceSettings.prompts[position] : undefined);
            const merged = existing ? Object.assign({}, existing, prompt) : Object.assign({}, prompt);
            this.prompts[position] = merged;
            const resolvedId = merged.identifier || merged.id;
            if (hasSeparateSettings) {
                const sIdx = resolvedId
                    ? this.serviceSettings.prompts.findIndex((p) => p && (p.identifier === resolvedId || p.id === resolvedId))
                    : -1;
                if (sIdx >= 0) {
                    this.serviceSettings.prompts[sIdx] = merged;
                } else if (position < this.serviceSettings.prompts.length) {
                    this.serviceSettings.prompts[position] = merged;
                } else {
                    this.serviceSettings.prompts.push(merged);
                }
            }
            if (resolvedId && !this.overriddenPrompts.includes(resolvedId)) {
                this.overriddenPrompts.push(resolvedId);
            }
            _persistIncrementalPromptPatch(merged);
            return merged;
        }
        if (id) {
            return this.updatePromptByIdentifier(id, prompt);
        }
        return null;
    }

    overridePrompt(prompt, position = undefined) {
        return this.override(prompt, position);
    }

    isPromptDisabledFor(characterId, id) {
        const order = this.getPromptOrderForCharacter(characterId);
        const item = order.find((o) => o && o.identifier === id);
        if (item && typeof item.enabled === 'boolean') return !item.enabled;
        const p = this.getPromptById(id);
        return p ? p.enabled === false : false;
    }

    isPromptDisabledForActiveCharacter(id) {
        return this.isPromptDisabledFor(this.activeCharacter, id);
    }

    isValidName(name) {
        if (typeof name !== 'string') return false;
        return /^[a-zA-Z0-9_]{1,64}$/.test(name);
    }

    sanitizeName(name) {
        return String(name ?? '').replace(/[^a-zA-Z0-9_]/g, '_').substring(0, 64);
    }

    setMessages(messages) {
        this.messages = messages;
    }

    setChatCompletion(chatCompletion) {
        this.chatCompletion = chatCompletion;
    }

    render(_afterTryGenerate = true) {
        return this.getPromptCollection().render();
    }
}

export const chatCompletionDefaultPrompts = {
    prompts: [
        { name: 'Main Prompt', system_prompt: true, role: 'system', content: "Write {{char}}'s next reply in a fictional chat between {{charIfNotGroup}} and {{user}}.", identifier: 'main' },
        { name: 'Auxiliary Prompt', system_prompt: true, role: 'system', content: '', identifier: 'nsfw' },
        { identifier: 'dialogueExamples', name: 'Chat Examples', system_prompt: true, marker: true },
        { name: 'Post-History Instructions', system_prompt: true, role: 'system', content: '', identifier: 'jailbreak' },
        { identifier: 'chatHistory', name: 'Chat History', system_prompt: true, marker: true },
        { identifier: 'worldInfoAfter', name: 'World Info (after)', system_prompt: true, marker: true },
        { identifier: 'worldInfoBefore', name: 'World Info (before)', system_prompt: true, marker: true },
        { identifier: 'enhanceDefinitions', role: 'system', name: 'Enhance Definitions', content: "If you have more knowledge of {{char}}, add to the character's lore and personality to enhance them but keep the Character Sheet's definitions absolute.", system_prompt: true, marker: false },
        { identifier: 'charDescription', name: 'Char Description', system_prompt: true, marker: true },
        { identifier: 'charPersonality', name: 'Char Personality', system_prompt: true, marker: true },
        { identifier: 'scenario', name: 'Scenario', system_prompt: true, marker: true },
        { identifier: 'personaDescription', name: 'Persona Description', system_prompt: true, marker: true },
    ],
};
export const promptManagerDefaultPromptOrders = {
    prompt_order: [
        { identifier: 'main', enabled: true },
        { identifier: 'worldInfoBefore', enabled: true },
        { identifier: 'personaDescription', enabled: true },
        { identifier: 'charDescription', enabled: true },
        { identifier: 'charPersonality', enabled: true },
        { identifier: 'scenario', enabled: true },
        { identifier: 'enhanceDefinitions', enabled: false },
        { identifier: 'nsfw', enabled: true },
        { identifier: 'worldInfoAfter', enabled: true },
        { identifier: 'dialogueExamples', enabled: true },
        { identifier: 'chatHistory', enabled: true },
        { identifier: 'jailbreak', enabled: true },
    ],
};
export const registerPromptManagerMigration = () => {};
