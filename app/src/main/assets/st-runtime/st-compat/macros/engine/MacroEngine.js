/**
 * rikkaST st-compat: macros/engine/MacroEngine.js
 * 对齐 SillyTavern 1.19.0 MacroEngine，支持嵌套宏 CST 求值、前置/后置处理器与 RikkaBridge/MacroRegistry。
 *
 * 桥接边界策略：
 * - 当 `window.RikkaBridge.substituteParams` 可用时：
 *   1. 复用 `expandRegisteredCustomMacros` 仅对 JS 侧显式注册的自定义宏/运行期别名做定向展开
 *      （尊重转义与行内/作用域注释隔离，区分新引擎 ctx handler 与旧式 `(nonce) => string`）；
 *   2. 将结果与安全序列化的 `serializeBridgeEnv(env)` 交给 Kotlin 真引擎统一求值（单一真源、变量直达 TavernVariableStore）。
 * - 当无 `RikkaBridge`（纯 JS / Node.js 环境）时：
 *   走轻量化 CST 求值器（支持嵌套、scoped {{if}}/{{else}}/{{trim}}、本地时间格式与 \{/\} 反转义）。
 */
import { MacroRegistry } from './MacroRegistry.js';
import { MacroParser } from './MacroParser.js';
import { MacroCstWalker } from './MacroCstWalker.js';
import { serializeBridgeEnv, normalizeLegacyMacros, expandRegisteredCustomMacros } from '../../macros.js';

const preProcessors = [];
const postProcessors = [];

export const MacroEngine = {
    addPreProcessor(handler, { priority = 100, source = 'unknown' } = {}) {
        if (typeof handler !== 'function') return;
        preProcessors.push({ handler, priority: Number(priority) || 100, source });
        preProcessors.sort((a, b) => a.priority - b.priority);
    },
    removePreProcessor(handler) {
        const idx = preProcessors.findIndex((p) => p.handler === handler);
        if (idx >= 0) preProcessors.splice(idx, 1);
    },
    addPostProcessor(handler, { priority = 100, source = 'unknown' } = {}) {
        if (typeof handler !== 'function') return;
        postProcessors.push({ handler, priority: Number(priority) || 100, source });
        postProcessors.sort((a, b) => a.priority - b.priority);
    },
    removePostProcessor(handler) {
        const idx = postProcessors.findIndex((p) => p.handler === handler);
        if (idx >= 0) postProcessors.splice(idx, 1);
    },
    registerMacro(name, handler, meta = {}) {
        if (typeof globalThis !== 'undefined') {
            if (!globalThis.__rikkaCustomRegisteredMacros) globalThis.__rikkaCustomRegisteredMacros = new Set();
            globalThis.__rikkaCustomRegisteredMacros.add(String(name));
            globalThis.__rikkaCustomRegisteredMacros.add(String(name).toLowerCase());
        }
        const def = typeof handler === 'function' ? { ...(meta || {}), handler } : (handler || {});
        return MacroRegistry.registerMacro(name, def);
    },
    unregisterMacro(name) {
        if (typeof globalThis !== 'undefined' && globalThis.__rikkaCustomRegisteredMacros) {
            globalThis.__rikkaCustomRegisteredMacros.delete(String(name));
            globalThis.__rikkaCustomRegisteredMacros.delete(String(name).toLowerCase());
        }
        return MacroRegistry.unregisterMacro(name);
    },
    evaluate(text, env = {}) {
        let out = String(text ?? '');
        if (!out) return '';
        for (const p of preProcessors) {
            try { out = String(p.handler(out, env) ?? out); } catch (_e) { /* noop */ }
        }
        out = normalizeLegacyMacros(out);

        const hasBridge = typeof window !== 'undefined'
            && window.RikkaBridge
            && typeof window.RikkaBridge.substituteParams === 'function';

        try {
            if (hasBridge) {
                // 1. 统一经由 expandRegisteredCustomMacros 展开自定义宏/别名（零注释副作用、区分 ctx vs nonce）
                out = expandRegisteredCustomMacros(out, env);
                // 2. 统一委托 Kotlin MacroEngine 求值（单一真源）
                if (out.includes('{{') || out.includes('\\{') || out.includes('\\}')) {
                    out = String(window.RikkaBridge.substituteParams(out, serializeBridgeEnv(env)) ?? out);
                }
            } else {
                // 纯 JS 兜底路径（无 RikkaBridge 时，如 Node.js 单元测试）
                if (out.includes('{{')) {
                    const parsed = MacroParser.parse(out);
                    out = MacroCstWalker.walk(parsed.cst, env);
                }
                if (out.includes('{{') && typeof window !== 'undefined' && window.SillyTavern && window.SillyTavern.getContext) {
                    const st = window.SillyTavern.getContext();
                    if (st && typeof st.substituteParams === 'function') {
                        out = st.substituteParams(out);
                    }
                }
                // 顶层反转义 \{ / \}
                out = out.replace(/\\([{}])/g, '$1');
            }
        } catch (_e) { /* noop */ }

        for (const p of postProcessors) {
            try { out = String(p.handler(out, env) ?? out); } catch (_e) { /* noop */ }
        }
        return out;
    },
};

export default MacroEngine;
