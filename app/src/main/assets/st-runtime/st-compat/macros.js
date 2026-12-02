/**
 * rikkaST st-compat: macros.js
 * ============================================================
 * 模拟 SillyTavern `public/scripts/macros.js` 的最小导出面（P0）。
 * JSR 的真实调用是 `MacrosParser.registerMacro(...)` 静态方法；
 * 之前 shim 只给了实例方法，导致 registerMacros() 抛 TypeError，
 * 后续 `app.mount()` 永远不执行，酒馆助手设置页黑屏。
 *
 * [v234 S2] MacrosParser JS→Kotlin 双向同步：
 * - registerMacro / unregisterMacro 变更后把全量注册表快照推给宿主（emitToHost 'macros_updated'）；
 * - 字符串宏由宿主提示词组装（StMacroSupport dynamicMacros）直接展开；
 * - 函数宏（typeof value === 'function'，ST 用 nonce 调用后 sanitize 返回值）由宿主
 *   MacrosMacroPass 挂起回 JS `__rikkaEvalMacrosBatch` 执行（对齐 ST scripts/macros.js
 *   #registerMacroInNewEngine 的 handler 包装修改：nonce = 宿主生成的 uuid）。
 */

const st = () => (typeof window !== 'undefined' && window.SillyTavern && window.SillyTavern.getContext ? window.SillyTavern.getContext() : {});

function pickNonEmptyString(...candidates) {
    for (const c of candidates) {
        if (typeof c === 'string' && c.length > 0) return c;
    }
    return undefined;
}

/**
 * 安全序列化传给 `RikkaBridge.substituteParams` 的扁平上下文 JSON。
 * - 显式传入的 `env.name1`/`env.user`/`env.names.user` 等优先于 `SillyTavern.getContext()`；
 * - 只提取标量字符串字段，彻底避免循环引用对象导致 `JSON.stringify` 抛错静默跳过宏替换。
 */
export function serializeBridgeEnv(env = {}) {
    const e = env && typeof env === 'object' ? env : {};
    const names = e.names && typeof e.names === 'object' ? e.names : {};
    const ctx = st() || {};
    const out = {};
    const name1 = pickNonEmptyString(e.name1, e.user, names.user, ctx.name1);
    const name2 = pickNonEmptyString(e.name2, e.char, names.char, ctx.name2);
    const group = pickNonEmptyString(e.group, names.group, typeof ctx.group === 'string' ? ctx.group : undefined);
    const original = pickNonEmptyString(e.original);
    if (name1 !== undefined) out.name1 = name1;
    if (name2 !== undefined) out.name2 = name2;
    if (group !== undefined) out.group = group;
    if (original !== undefined) out.original = original;
    return JSON.stringify(out);
}

/**
 * 预处理 SillyTavern legacy 宏语法（对齐 MacroEngine.js #registerCorePreProcessors）。
 */
export function normalizeLegacyMacros(text) {
    let out = String(text ?? '');
    if (!out) return '';
    if (out.includes('{{') || out.includes('<')) {
        out = out
            .replace(/\{\{time_(UTC[+-]\d+)\}\}/gi, (_m, offset) => `{{time::${offset}}}`)
            .replace(/<USER>/gi, '{{user}}')
            .replace(/<BOT>/gi, '{{char}}')
            .replace(/<CHAR>/gi, '{{char}}')
            .replace(/<GROUP>/gi, '{{group}}')
            .replace(/<CHARIFNOTGROUP>/gi, '{{charIfNotGroup}}');
    }
    return out;
}

/** 快照推送去抖（多宏连续注册时合并为一次推送） */
let pushTimer = null;
function pushMacrosSnapshot() {
    if (pushTimer) clearTimeout(pushTimer);
    pushTimer = setTimeout(() => {
        pushTimer = null;
        try {
            const out = {};
            for (const [k, v] of MacrosParser.macros.entries()) {
                out[k] = { type: typeof v === 'function' ? 'function' : 'string', value: typeof v === 'function' ? null : String(v) };
            }
            emitToHostSafely(out);
        } catch (_e) { /* noop */ }
    }, 60);
}

function emitToHostSafely(snapshot) {
    try { callHostBridge('emitEvent', 'macros_updated', JSON.stringify(snapshot)); } catch (_e) { /* noop */ }
}

/** 与 runtime.js 的 callBridge 同语义（macros.js 被 runtime 一并装载，callBridge 在全局） */
function callHostBridge(name) {
    const args = Array.prototype.slice.call(arguments, 1);
    try {
        const bridge = typeof window !== 'undefined' ? window.RikkaBridge : null;
        if (bridge && typeof bridge[name] === 'function') {
            return bridge[name].apply(bridge, args);
        }
    } catch (_e) { /* noop */ }
}

export class MacrosParser {
    /** 静态注册表，对齐 ST 的 MacrosParser.registerMacro / getMacro 语义。 */
    static macros = new Map();

    static registerMacro(name, value) {
        try {
            MacrosParser.macros.set(String(name), value);
            if (typeof window !== 'undefined' && window.RikkaBridge) pushMacrosSnapshot();
        } catch (_e) { /* noop */ }
        return value;
    }

    static unregisterMacro(name) {
        try {
            const raw = String(name);
            const lower = raw.toLowerCase();
            MacrosParser.macros.delete(raw);
            for (const k of Array.from(MacrosParser.macros.keys())) {
                if (k.toLowerCase() === lower) {
                    MacrosParser.macros.delete(k);
                }
            }
            if (typeof window !== 'undefined' && window.RikkaBridge) pushMacrosSnapshot();
        } catch (_e) { /* noop */ }
    }

    static getMacro(name) {
        return MacrosParser.macros.get(String(name)) ?? null;
    }

    // 兼容个别扩展使用实例写法的老代码。
    constructor() {
        this.macros = MacrosParser.macros;
    }

    registerMacro(name, value) {
        return MacrosParser.registerMacro(name, value);
    }

    unregisterMacro(name) {
        MacrosParser.unregisterMacro(name);
    }

    getMacro(name) {
        return MacrosParser.getMacro(name);
    }
}

/**
 * 最后一条消息的索引。
 *
 * [v246] 补齐 `filter` 参数：ST 1.19 的 `getLastMessageId({filter})` 会从末尾往前找
 * 第一个满足 filter 的消息（Tavern Helper 的 `formatAsDisplayedMessage` 用它定位
 * `last_user` / `last_char` 楼层）。
 *
 * 同时补齐 `exclude_swipe_in_propress`（ST 原拼写，保留以对齐）：
 * swipe 进行中的消息不算「最后一条」，否则格式化会读到半成品 swipe。
 *
 * @param {{exclude_swipe_in_propress?: boolean, filter?: ((m:any)=>boolean)|null}} [opts]
 * @returns {number|null} 找不到时返回 null（与 ST 一致，不是 -1）
 */
export function getLastMessageId({ exclude_swipe_in_propress = true, filter = null } = {}) {
    try {
        const c = st().chat || [];
        if (!Array.isArray(c) || c.length === 0) return null;
        for (let i = c.length - 1; i >= 0; i--) {
            const m = c[i];
            if (exclude_swipe_in_propress && m && m.swipes && m.swipe_id >= m.swipes.length) continue;
            if (!filter || filter(m)) return i;
        }
        return null;
    } catch (_e) {
        return null;
    }
}

export function initMacros() {}

/**
 * 宏替换（ST macros.js:610 `evaluateMacros(content, env, postProcessFn)`）。
 *
 * @param {string} text
 * @param {object} [env]
 * @param {(s: string) => string} [postProcessFn]
 * @returns {string}
 */
const RESERVED_EVAL_ENV_KEYS = new Set([
    'name1', 'name2', 'user', 'char', 'group', 'original',
    'names', 'variables', 'globalVariables', 'dynamicMacros',
    'character', 'system', 'state', 'chat', 'functions', 'extra',
    'content', 'contentHash',
]);

function generateMacroNonce() {
    try {
        if (typeof globalThis !== 'undefined' && globalThis.crypto && typeof globalThis.crypto.randomUUID === 'function') {
            return globalThis.crypto.randomUUID();
        }
    } catch (_e) { /* fallback */ }
    return `nonce-${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 10)}`;
}

function isCommentOpenInner(rawInner) {
    const t = rawInner.trim();
    return t === '//' || /^comment$/i.test(t);
}

function isCommentCloseInner(rawInner) {
    const t = rawInner.trim();
    return /^\/{3,}$/.test(t) || /^\/\s*comment$/i.test(t);
}

function isAnyCommentInner(rawInner) {
    const t = rawInner.trim();
    return t.startsWith('//') || /^comment(?:\s|:|$)/i.test(t);
}

function findMatchingCloseBrace(text, openIdx) {
    let depth = 1;
    let j = openIdx + 2;
    const n = text.length;
    while (j < n - 1) {
        if (text[j] === '\\' && (text[j + 1] === '\\' || text[j + 1] === '{' || text[j + 1] === '}')) {
            j += 2;
            continue;
        }
        if (text[j] === '{' && text[j + 1] === '{') {
            depth++;
            j += 2;
            continue;
        }
        if (text[j] === '}' && text[j + 1] === '}') {
            depth--;
            if (depth === 0) return j;
            j += 2;
            continue;
        }
        j++;
    }
    return -1;
}

function findMatchingScopedCommentEnd(text, afterOpenIdx) {
    let depth = 1;
    let i = afterOpenIdx;
    const n = text.length;
    while (i < n - 1) {
        if (text[i] === '\\' && (text[i + 1] === '\\' || text[i + 1] === '{' || text[i + 1] === '}')) {
            i += 2;
            continue;
        }
        if (text[i] === '{' && text[i + 1] === '{') {
            if (text[i + 2] === '{') {
                i++;
                continue;
            }
            const closeIdx = findMatchingCloseBrace(text, i);
            if (closeIdx === -1) {
                i += 2;
                continue;
            }
            const inner = text.slice(i + 2, closeIdx);
            if (isCommentCloseInner(inner)) {
                depth--;
                if (depth === 0) return closeIdx + 2;
            } else if (isCommentOpenInner(inner)) {
                depth++;
            }
            i = closeIdx + 2;
            continue;
        }
        i++;
    }
    return -1;
}

/**
 * 收集本次求值可见的全部 JS 自定义宏（含 MacrosParser.macros、MacroRegistry 自定义宏与运行期别名、env.dynamicMacros 与非保留 env 键）。
 * 每项规范化为 `{ kind: 'ctx' | 'legacy' | 'value', fn?, value? }`，明确区分新引擎上下文 handler 与旧式 `(nonce: string) => string`。
 */
if (typeof globalThis !== 'undefined') {
    globalThis.__rikkaLegacyMacrosMap = MacrosParser.macros;
}

function collectCustomMacros(env) {
    const map = new Map();

    // 1. MacroRegistry 维护的自定义宏及其全部别名 + 运行期动态注册的内置宏别名
    const customSet = (typeof globalThis !== 'undefined' && globalThis.__rikkaCustomRegisteredMacros) || null;
    const resolver = (typeof globalThis !== 'undefined' && typeof globalThis.__rikkaResolveRegisteredMacro === 'function')
        ? globalThis.__rikkaResolveRegisteredMacro
        : null;
    if (customSet && resolver) {
        for (const name of customSet) {
            const lower = String(name).toLowerCase();
            const entry = resolver(name);
            if (!entry) continue;
            if (!entry.__isCustom && entry.name) {
                // 运行期注册的内置宏别名：规范化重写为目标内置宏，由下游单次 RikkaBridge 或纯 JS 兜底统一求值
                map.set(lower, { kind: 'builtinAlias', targetName: entry.name });
            } else if (typeof entry.handler === 'function') {
                map.set(lower, { kind: 'ctx', fn: entry.handler });
            }
        }
    }

    // 2. MacrosParser.macros（含通过 MacroRegistry 同步写入的 __rikkaMacroCtxHandler，以及插件直接覆盖注册的旧式 (nonce)=>string）
    for (const [k, v] of MacrosParser.macros.entries()) {
        if (v === undefined || v === null) continue;
        const lower = String(k).toLowerCase();
        if (typeof v === 'function') {
            map.set(lower, v.__rikkaMacroCtxHandler ? { kind: 'ctx', fn: v } : { kind: 'legacy', fn: v });
        } else {
            map.set(lower, { kind: 'value', value: String(v) });
        }
    }

    // 3. env.dynamicMacros 与非保留自定义 env 键（显式 env 优先于全局注册表）
    if (env && typeof env === 'object') {
        const dyn = env.dynamicMacros;
        if (dyn && typeof dyn === 'object') {
            for (const key of Object.keys(dyn)) {
                const v = dyn[key];
                const lower = key.toLowerCase();
                if (typeof v === 'function') {
                    map.set(lower, v.__rikkaMacroCtxHandler ? { kind: 'ctx', fn: v } : { kind: 'legacy', fn: v });
                } else if (v && typeof v === 'object' && typeof v.handler === 'function') {
                    map.set(lower, { kind: 'ctx', fn: v.handler });
                } else if (typeof v === 'string' || typeof v === 'number' || typeof v === 'boolean') {
                    map.set(lower, { kind: 'value', value: String(v) });
                }
            }
        }
        for (const key of Object.keys(env)) {
            if (RESERVED_EVAL_ENV_KEYS.has(key)) continue;
            const v = env[key];
            const lower = key.toLowerCase();
            if (typeof v === 'function') {
                map.set(lower, v.__rikkaMacroCtxHandler ? { kind: 'ctx', fn: v } : { kind: 'legacy', fn: v });
            } else if (typeof v === 'string' || typeof v === 'number' || typeof v === 'boolean') {
                map.set(lower, { kind: 'value', value: String(v) });
            }
        }
    }
    return map;
}

function expandCustomPass(text, customMap, env, nonce) {
    if (customMap.size === 0 || !text.includes('{{')) return text;
    let out = '';
    let i = 0;
    const n = text.length;
    while (i < n) {
        if (text[i] === '\\' && i + 1 < n && (text[i + 1] === '\\' || text[i + 1] === '{' || text[i + 1] === '}')) {
            out += text.slice(i, i + 2);
            i += 2;
            continue;
        }
        if (text[i] === '{' && text[i + 1] === '{') {
            if (text[i + 2] === '{') {
                out += '{';
                i++;
                continue;
            }
            const closeIdx = findMatchingCloseBrace(text, i);
            if (closeIdx === -1) {
                out += '{{';
                i += 2;
                continue;
            }
            const rawInner = text.slice(i + 2, closeIdx);
            // 1. 作用域注释块 {{//}}...{{///}} 或 {{comment}}...{{/comment}}：整段原样保留，绝不触发内部自定义宏副作用
            if (isCommentOpenInner(rawInner)) {
                const scopedEnd = findMatchingScopedCommentEnd(text, closeIdx + 2);
                if (scopedEnd !== -1) {
                    out += text.slice(i, scopedEnd);
                    i = scopedEnd;
                    continue;
                }
            }
            // 2. 行内注释宏 {{// ...}} 或 {{comment::...}}：原样保留
            if (isAnyCommentInner(rawInner)) {
                out += `{{${rawInner}}}`;
                i = closeIdx + 2;
                continue;
            }
            const inner = expandCustomPass(rawInner, customMap, env, nonce);
            const trimmed = inner.trim();
            let name = trimmed;
            let args = [];
            if (trimmed.includes('::')) {
                const parts = trimmed.split('::');
                name = parts[0].trim();
                args = parts.slice(1);
            } else if (/^[a-zA-Z][\w-]*\s*:/.test(trimmed)) {
                const colonIdx = trimmed.indexOf(':');
                name = trimmed.slice(0, colonIdx).trim();
                args = [trimmed.slice(colonIdx + 1)];
            }
            const lower = name.toLowerCase();
            if (name && customMap.has(lower)) {
                const entry = customMap.get(lower);
                if (entry.kind === 'builtinAlias') {
                    out += `{{${entry.targetName}${args.length ? '::' + args.join('::') : ''}}}`;
                    i = closeIdx + 2;
                    continue;
                }
                if (entry.kind === 'ctx') {
                    try {
                        const res = entry.fn({ name, unnamedArgs: args, list: args, env, raw: inner });
                        out += res == null ? '' : String(res);
                        i = closeIdx + 2;
                        continue;
                    } catch (_e) { /* keep raw on handler error */ }
                } else if (entry.kind === 'legacy') {
                    try {
                        const res = entry.fn(nonce);
                        out += res == null ? '' : String(res);
                        i = closeIdx + 2;
                        continue;
                    } catch (_e) { /* keep raw on handler error */ }
                } else if (entry.kind === 'value' && args.length === 0) {
                    out += entry.value;
                    i = closeIdx + 2;
                    continue;
                }
            }
            out += `{{${inner}}}`;
            i = closeIdx + 2;
            continue;
        }
        out += text[i];
        i++;
    }
    return out;
}

/**
 * 统一自定义宏展开入口（供 `evaluateMacros` 与 `MacroEngine.evaluate` 共同复用，消除双份扫描器漂移）。
 */
export function expandRegisteredCustomMacros(text, env = {}) {
    const customMap = collectCustomMacros(env);
    if (customMap.size === 0 || !text.includes('{{')) return text;
    const nonce = generateMacroNonce();
    return expandCustomPass(text, customMap, env, nonce);
}

export function evaluateMacros(text, env = {}, postProcessFn) {
    const s = String(text ?? '');
    // ST :611-613 —— 空内容直接返回空串（不跑后处理）
    if (!s) return '';
    // ST :615 —— 后处理钩子，非法值退化为恒等
    const post = typeof postProcessFn === 'function' ? postProcessFn : ((x) => x);

    let out = normalizeLegacyMacros(s);
    try {
        out = expandRegisteredCustomMacros(out, env);
    } catch (_e) { /* out 保持原值 */ }

    try {
        if (typeof window !== 'undefined' && window.RikkaBridge && typeof window.RikkaBridge.substituteParams === 'function') {
            if (out.includes('{{') || out.includes('\\{') || out.includes('\\}')) {
                out = String(window.RikkaBridge.substituteParams(out, serializeBridgeEnv(env)) ?? out);
            }
        } else {
            const c = st();
            if (c && typeof c.substituteParams === 'function') {
                out = String(c.substituteParams(out) ?? out);
            } else if (typeof globalThis !== 'undefined' && typeof globalThis.__rikkaPureJsMacroEval === 'function') {
                if (out.includes('{{') || out.includes('\\{') || out.includes('\\}')) {
                    out = String(globalThis.__rikkaPureJsMacroEval(out, env) ?? out);
                }
            } else if (out.includes('{{')) {
                const userVal = env?.user ?? env?.name1 ?? env?.names?.user ?? c?.name1;
                const charVal = env?.char ?? env?.name2 ?? env?.names?.char ?? c?.name2;
                const groupVal = env?.group ?? env?.names?.group;
                if (userVal !== undefined) out = out.replace(/\{\{user\}\}/gi, String(userVal));
                if (charVal !== undefined) out = out.replace(/\{\{char\}\}/gi, String(charVal));
                if (groupVal !== undefined) out = out.replace(/\{\{group\}\}/gi, String(groupVal));
                out = out.replace(/\\([{}])/g, '$1');
            }
        }
    } catch (_e) { /* out 保持原值 */ }

    // 关键：替换完再跑后处理（顺序与 ST 一致：先所有宏，最后 postProcessFn）
    try {
        const processed = post(out);
        return processed == null ? out : String(processed);
    } catch (_e) {
        return out;
    }
}
