/**
 * rikkaST st-compat: extensions.js
 * ============================================================
 * 模拟 SillyTavern 1.19.0 `public/scripts/extensions.js` 的完整导出面。
 * 第三方扩展最高频的 `getContext` / `extension_settings` / `renderExtensionTemplateAsync` / `ModuleWorkerWrapper` 均由此提供。
 */

import { SimpleMutex } from './util/SimpleMutex.js';

const rootWin = () => (typeof window !== 'undefined' ? window : globalThis);
const st = () => { const w = rootWin(); return (w && w.SillyTavern && w.SillyTavern.getContext ? w.SillyTavern.getContext() : {}); };
const host = () => (window.__rikkaSt || {});

export const UNSET_VALUE = undefined;
export const EMPTY_AUTHOR = Object.freeze({ name: '', url: '' });
export { SimpleMutex, SimpleMutex as ModuleWorkerWrapper };

/**
 * 兼容冗余（超出 ST 1.19.0 的导出面）。
 *
 * ST 1.19.0 的 public/scripts/extensions.js 只导出
 *   { getContext, getApiUrl, SimpleMutex as ModuleWorkerWrapper }
 * —— 它内部 import 了 saveSettingsDebounced 但**没有再导出**。
 *
 * 但真实生态里有插件写：
 *   import * as ext from '.../scripts/extensions.js';
 *   const { saveSettingsDebounced } = ext;   // ← 上游为 undefined
 * 然后无保护地调用它，在 ST 里同样会崩（ZerxzLib 就是这样）。
 *
 * 我们多导出一个指向 script.js 同名函数的转发，插件能跑起来，
 * 且对按上游正确写法调用的插件没有任何影响。
 */
export function saveSettingsDebounced(...args) {
    const fn = rootWin()?.__rikkaStSaveSettingsDebounced;
    if (typeof fn === 'function') return fn(...args);
    const ctx = st();
    if (typeof ctx.saveSettingsDebounced === 'function') return ctx.saveSettingsDebounced(...args);
}

/** 全扩展共享的设置对象（live：runtime refreshAll 后自动同步）。 */
export let extension_settings = st().extensionSettings || {};
export let extensionNames = [];
export let modules = [];

try {
    if (typeof window !== 'undefined' && window.addEventListener) window.addEventListener('rikka-st-refresh', () => {
        try {
            const c = st();
            if (c.extensionSettings && typeof c.extensionSettings === 'object') {
                extension_settings = c.extensionSettings;
            }
        } catch (_e) { /* noop */ }
        try { __rikkaRefreshExtensionTypes(); } catch (_e) { /* noop */ }
    });
} catch (_e) { /* noop */ }

/**
 * ── [v202] 预置 `extension_settings.tavern_helper` 的完整默认形状 ──────────
 */
function __rikkaSeedTavernHelperSettings(settings) {
    try {
        if (!settings || typeof settings !== 'object') return;
        const s = settings.script && typeof settings.script === 'object' ? settings.script : (settings.script = {});
        const e = s.enabled && typeof s.enabled === 'object' ? s.enabled : (s.enabled = {});
        if (!Array.isArray(e.presets)) e.presets = [];
        if (!Array.isArray(e.characters)) e.characters = [];
        if (typeof e.global !== 'boolean') e.global = true;
        const pu = s.popuped && typeof s.popuped === 'object' ? s.popuped : (s.popuped = {});
        if (!Array.isArray(pu.presets)) pu.presets = [];
        if (!Array.isArray(pu.characters)) pu.characters = [];
        if (!Array.isArray(s.scripts)) s.scripts = [];
    } catch (_e) { /* noop */ }
}

export function __rikkaEnsureTavernHelperSeed() {
    try {
        __rikkaSeedTavernHelperSettings(extension_settings.tavern_helper);
    } catch (_e) { /* noop */ }
}

try { __rikkaEnsureTavernHelperSeed(); } catch (_e) { /* noop */ }

function normalizeFolderAlias(raw) {
    return String(raw == null ? '' : raw)
        .trim()
        .replace(/^third-party\//i, '')
        .replace(/-(?:main|master|dev|release|v?\d+(?:\.\d+)*(?:-[a-z0-9._-]+)?)$/i, '')
        .toLowerCase();
}

/**
 * [v243 BUGFIX C2] 扩展类型表。
 * 同时提供保留常量键与 `third-party/<folder>` 映射（含去版本后缀别名）。
 */
export let extensionTypes = { SYSTEM: 'system', LOCAL: 'local', GLOBAL: 'global' };

function __rikkaRefreshExtensionTypes() {
    try {
        const list = host().extensions || [];
        const names = [];
        for (const e of list) {
            if (e && e.folder) {
                const f = String(e.folder);
                const fullName = 'third-party/' + f;
                extensionTypes[fullName] = 'local';
                names.push(fullName);
                const alias = normalizeFolderAlias(f);
                if (alias && alias !== f.toLowerCase()) {
                    extensionTypes['third-party/' + alias] = 'local';
                }
            }
        }
        extensionNames = names;
    } catch (_e) { /* noop */ }
}
try { __rikkaRefreshExtensionTypes(); } catch (_e) { /* noop */ }

export function getContext() {
    return st();
}

export function getApiUrl() {
    return (extension_settings && extension_settings.apiUrl) || 'http://127.0.0.1:5100';
}

export async function doExtrasFetch(url, options = {}) {
    return fetch(url, options);
}

/** 写扩展字段的便捷函数（对齐 ST：extension_settings[name][field] = value）。 */
/**
 * 写角色卡的扩展字段。
 *
 * [v246 修正] 旧实现语义完全错了：
 *   旧：(extensionName, fieldName, value) → 写 `extension_settings[extensionName][fieldName]`
 *   真：(characterId, key, value)          → 写 `characters[characterId].data.extensions[key]`
 *
 * 证据：ST 1.19.0 `public/scripts/extensions.js:2070`
 *   `export async function writeExtensionField(characterId, key, value)`
 *   `const character = context.characters[characterId];`
 *   `const extensionPath = \`data.extensions.${key}\`;`
 *
 * 影响：Tavern Helper 的 `src/function/extension.ts` 与 `src/util/tavern.ts`
 * 都用它给角色卡写扩展数据（如卡片的自定义状态）。旧实现把这些数据
 * 写进了 `extension_settings`，角色卡永远读不到 —— 表现为「卡片存的状态下次没了」。
 *
 * @param {number|string} characterId 角色在 characters[] 里的下标
 * @param {string} key 扩展字段名
 * @param {any} value 值；传 `UNSET_VALUE` 表示删除
 */
export async function writeExtensionField(characterId, key, value) {
    try {
        const k = String(key ?? '');
        if (!k || k === '__proto__' || k === 'constructor' || k === 'prototype') return;
        const c = st();
        const chars = c.characters || [];
        const rawCid = String(characterId ?? '');
        const numIdx = Number(characterId);
        const character = (Number.isFinite(numIdx) && chars[numIdx])
            ? chars[numIdx]
            : chars.find((ch) => ch && ch.avatar === rawCid);
        if (!character) {
            // 与 ST 一致：只 warn 不抛错
            try { console.warn('writeExtensionField: character not found', characterId); } catch (_e) { /* noop */ }
            return;
        }
        const isDelete = (value === UNSET_VALUE || value === undefined || (c.symbols && value === c.symbols.unset));
        if (!character.data) character.data = {};
        if (!character.data.extensions) character.data.extensions = {};
        if (isDelete) {
            delete character.data.extensions[k];
        } else {
            character.data.extensions[k] = value;
        }
        try {
            const liveExt = (c && c.extensionSettings && typeof c.extensionSettings === 'object') ? c.extensionSettings : extension_settings;
            const cid = character.avatar ? String(character.avatar) : rawCid;
            if (cid && cid !== '__proto__' && cid !== 'constructor' && cid !== 'prototype') {
                if (!Object.prototype.hasOwnProperty.call(liveExt, '__extension_fields__') || typeof liveExt['__extension_fields__'] !== 'object' || !liveExt['__extension_fields__']) {
                    liveExt['__extension_fields__'] = Object.create(null);
                }
                const bucket = liveExt['__extension_fields__'];
                if (!Object.prototype.hasOwnProperty.call(bucket, cid) || typeof bucket[cid] !== 'object' || !bucket[cid]) {
                    bucket[cid] = {};
                }
                if (isDelete) delete bucket[cid][k];
                else bucket[cid][k] = value;
            }
        } catch (_eb) { /* noop */ }
        try { saveMetadataDebounced(); } catch (_e) { /* noop */ }
        try { if (typeof c.saveSettingsDebounced === 'function') c.saveSettingsDebounced(); } catch (_es) { /* noop */ }
    } catch (_e) { /* noop */ }
}


export function writeExtensionFieldBulk(extensionName, fields = {}) {
    try {
        if (!extension_settings[extensionName]) extension_settings[extensionName] = {};
        if (fields && typeof fields === 'object') {
            Object.assign(extension_settings[extensionName], fields);
        }
        saveMetadataDebounced();
    } catch (_e) { /* noop */ }
}

export function loadExtensionSettings(_settings = {}) {
    try {
        __rikkaRefreshExtensionTypes();
    } catch (_e) { /* noop */ }
}

export function isOfficialExtension(url) {
    if (!url || typeof url !== 'string') return false;
    try {
        const parsed = new URL(url);
        const segs = parsed.pathname.split('/').filter(Boolean);
        return parsed.host === 'github.com' && segs.length >= 2 && segs[0].toLowerCase() === 'sillytavern';
    } catch (_e) {
        return false;
    }
}

export function cancelDebouncedMetadataSave() {}

export async function runGenerationInterceptors(chat, contextSize, abort, type) {
    let aborted = false;
    const abortFn = (stop = true) => {
        if (stop) aborted = true;
        if (typeof abort === 'function') {
            try { abort(stop); } catch (_e) {}
        }
    };
    const root = typeof globalThis !== 'undefined' ? globalThis : {};
    const ctx = (root.SillyTavern && typeof root.SillyTavern.getContext === 'function')
        ? root.SillyTavern.getContext()
        : {};
    const disabled = new Set(
        Array.isArray(ctx?.extensionSettings?.disabledExtensions)
            ? ctx.extensionSettings.disabledExtensions
            : (Array.isArray(extension_settings?.disabledExtensions) ? extension_settings.disabledExtensions : [])
    );
    const manifestMap = (ctx && ctx.extensionManifests)
        || (root.__rikkaExtensionManifests)
        || {};
    const ordered = Object.entries(manifestMap || {})
        .filter(([name, m]) => m && m.generate_interceptor && !disabled.has(name))
        .sort((a, b) => Number(a[1].loading_order ?? 100) - Number(b[1].loading_order ?? 100));

    for (const [_name, manifest] of ordered) {
        const fnName = String(manifest.generate_interceptor);
        const fn = root[fnName] || (typeof window !== 'undefined' ? window[fnName] : null);
        if (typeof fn === 'function') {
            await fn(chat, contextSize, abortFn, type);
            if (aborted) return true;
        }
    }
    return aborted;
}

/**
 * 扩展模板渲染（异步与同步兼容）。
 * 真正实现由 runtime.js 挂到 window.renderExtensionTemplateAsync / window.renderTemplateAsync。
 */
export function renderExtensionTemplateAsync(extensionName, templateId, templateData = {}, sanitize = true, localize = true) {
    try {
        const f = window.renderExtensionTemplateAsync;
        if (typeof f === 'function') return f(extensionName, templateId, templateData, sanitize, localize);
    } catch (_e) { /* noop */ }
    return Promise.resolve('');
}

export function renderExtensionTemplate(extensionName, templateId, templateData = {}, sanitize = true, localize = true) {
    try {
        const f = window.renderExtensionTemplate;
        if (typeof f === 'function') return f(extensionName, templateId, templateData, sanitize, localize);
    } catch (_e) { /* noop */ }
    return '';
}

export function renderTemplateAsync(pathOrTemplateId, nameOrData, data) {
    try {
        const f = window.renderTemplateAsync;
        if (typeof f === 'function') return f(pathOrTemplateId, nameOrData, data);
    } catch (_e) { /* noop */ }
    return Promise.resolve('');
}

export function renderTemplate(pathOrTemplateId, nameOrData, data) {
    try {
        const f = window.renderTemplate;
        if (typeof f === 'function') return f(pathOrTemplateId, nameOrData, data);
    } catch (_e) { /* noop */ }
    return '';
}

export function saveMetadataDebounced() {
    try {
        const f = st().saveMetadataDebounced;
        if (typeof f === 'function') f();
    } catch (_e) { /* noop */ }
}

// ---------------------------------------------------------------- 兼容测试钩子（部分扩展/工具链 import）
export function __setExtensionSettings(obj) {
    try {
        Object.assign(extension_settings, obj || {});
    } catch (_e) { /* noop */ }
}

export const __setReplayContext = () => {};

export function openThirdPartyExtensionMenu() {
    const root = typeof globalThis !== 'undefined' ? globalThis : {};
    const ctx = (root.SillyTavern && typeof root.SillyTavern.getContext === 'function') ? root.SillyTavern.getContext() : {};
    if (ctx.eventSource && typeof ctx.eventSource.emit === 'function') {
        ctx.eventSource.emit('open_third_party_extension_menu');
    }
    return true;
}

/**
 * [v243 BUGFIX C1 + ST 1.19.0 别名支持] 扩展清单查询。
 */
export function getExtensionManifest(extensionName) {
    try {
        const c = st();
        if (c && typeof c.getExtensionManifest === 'function') {
            const m = c.getExtensionManifest(extensionName);
            if (m) return m;
        }
        const list = host().extensions || [];
        const want = String(extensionName == null ? '' : extensionName).trim().toLowerCase();
        if (!want) return null;
        const wantAlias = normalizeFolderAlias(want);
        const norm = (v) => String(v == null ? '' : v).trim().toLowerCase();
        return list.find((e) => e && (
            norm(e.folder) === want ||
            norm(e.name) === want ||
            norm(e.displayName) === want ||
            (wantAlias && normalizeFolderAlias(e.folder) === wantAlias)
        )) || null;
    } catch (_e) { return null; }
}

// ---- [ST 1.19.0 Full Export Parity] ----
async function invokeExtensionLifecycleHook(name, hookName) {
    const root = typeof globalThis !== 'undefined' ? globalThis : {};
    const hooksMap = root.__rikkaExtensionHooks || {};
    const entry = hooksMap[name];
    if (entry && typeof entry[hookName] === 'function') {
        await entry[hookName]();
    }
}

export async function enableExtension(name) {
    const key = String(name || '');
    if (!key) return false;
    const root = typeof globalThis !== 'undefined' ? globalThis : {};
    const ctx = (root.SillyTavern && typeof root.SillyTavern.getContext === 'function') ? root.SillyTavern.getContext() : {};
    const settings = ctx.extensionSettings || extension_settings || {};
    if (!Array.isArray(settings.disabledExtensions)) settings.disabledExtensions = [];
    settings.disabledExtensions = settings.disabledExtensions.filter((x) => x !== key);
    await invokeExtensionLifecycleHook(key, 'enable');
    await invokeExtensionLifecycleHook(key, 'activate');
    if (typeof ctx.saveSettingsDebounced === 'function') ctx.saveSettingsDebounced();
    if (ctx.eventSource && typeof ctx.eventSource.emit === 'function') {
        await ctx.eventSource.emit('extension_enabled', key);
    }
    return true;
}

export async function disableExtension(name) {
    const key = String(name || '');
    if (!key) return false;
    const root = typeof globalThis !== 'undefined' ? globalThis : {};
    const ctx = (root.SillyTavern && typeof root.SillyTavern.getContext === 'function') ? root.SillyTavern.getContext() : {};
    const settings = ctx.extensionSettings || extension_settings || {};
    if (!Array.isArray(settings.disabledExtensions)) settings.disabledExtensions = [];
    if (!settings.disabledExtensions.includes(key)) settings.disabledExtensions.push(key);
    await invokeExtensionLifecycleHook(key, 'disable');
    if (typeof ctx.saveSettingsDebounced === 'function') ctx.saveSettingsDebounced();
    if (ctx.eventSource && typeof ctx.eventSource.emit === 'function') {
        await ctx.eventSource.emit('extension_disabled', key);
    }
    return true;
}

export async function deleteExtension(name) {
    const key = String(name || '');
    if (!key) return false;
    const root = typeof globalThis !== 'undefined' ? globalThis : {};
    const ctx = (root.SillyTavern && typeof root.SillyTavern.getContext === 'function') ? root.SillyTavern.getContext() : {};
    await invokeExtensionLifecycleHook(key, 'delete');
    if (root.__rikkaExtensionManifests && key in root.__rikkaExtensionManifests) {
        delete root.__rikkaExtensionManifests[key];
    }
    if (ctx.eventSource && typeof ctx.eventSource.emit === 'function') {
        await ctx.eventSource.emit('extension_deleted', key);
    }
    return true;
}
export function doDailyExtensionUpdatesCheck(..._args) { return null; }
export function findExtension(name) {
    if (!name || typeof name !== 'string') return null;
    const norm = (s) => String(s || '').normalize('NFD').replace(/[\u0300-\u036f]/g, '').toLowerCase();
    const target = norm(name);
    const targetThirdParty = norm(`third-party/${name}`);
    const internalExtensionName = extensionNames.find((extName) => {
        const n = norm(extName);
        return n === target || n === targetThirdParty;
    });
    if (!internalExtensionName) return null;
    const disabled = Array.isArray(extension_settings?.disabledExtensions) ? extension_settings.disabledExtensions : [];
    return { name: internalExtensionName, enabled: !disabled.includes(internalExtensionName) };
}
export function getAuthorFromUrl(url) {
    const result = { name: EMPTY_AUTHOR.name, url: EMPTY_AUTHOR.url };
    if (!url || typeof url !== 'string') return result;
    try {
        const parsedUrl = new URL(url);
        const pathSegments = parsedUrl.pathname.split('/').filter((s) => s.length > 0);
        if (parsedUrl.host === 'github.com' && pathSegments.length >= 2) {
            result.name = pathSegments[0];
            result.url = `${parsedUrl.protocol}//${parsedUrl.hostname}/${result.name}`;
        }
    } catch (_e) { /* noop */ }
    return result;
}
export async function initExtensions(..._args) { return null; }
export async function installExtension(..._args) { return null; }
