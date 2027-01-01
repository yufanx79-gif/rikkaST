/**
 * rikkaST st-compat: macros/engine/MacroCstWalker.js
 * Bottom-up CST walker that evaluates nested SillyTavern macros (inner-to-outer)
 * for pure-JS fallback environments (when RikkaBridge is unavailable).
 */
import { MacroParser } from './MacroParser.js';
import { MacroRegistry } from './MacroRegistry.js';

const FALSE_BOOLEANS = new Set(['off', 'false', '0']);

function isFalseBoolean(val) {
    return FALSE_BOOLEANS.has(String(val ?? '').trim().toLowerCase());
}

function getVarStores(env) {
    const local = (env && env.variables && typeof env.variables === 'object')
        ? env.variables
        : ((typeof globalThis !== 'undefined' && globalThis.__rikkaMacroLocalVars) || (globalThis.__rikkaMacroLocalVars = {}));
    const global = (env && env.globalVariables && typeof env.globalVariables === 'object')
        ? env.globalVariables
        : ((typeof globalThis !== 'undefined' && globalThis.__rikkaMacroGlobalVars) || (globalThis.__rikkaMacroGlobalVars = {}));
    return { local, global };
}

function rollDice(expr) {
    const raw = String(expr ?? '').trim();
    const formula = /^\d+$/.test(raw) ? `1d${raw}` : raw;
    const m = /^([1-9]\d*)?\s*d\s*([1-9]\d*)\s*([+-]\s*\d+)?$/i.exec(formula);
    if (!m) return '';
    const count = Math.min(Math.max(parseInt(m[1] || '1', 10) || 1, 1), 1000);
    const sides = Math.max(parseInt(m[2], 10) || 6, 1);
    const mod = m[3] ? parseInt(m[3].replace(/\s+/g, ''), 10) : 0;
    let total = mod;
    for (let i = 0; i < count; i++) {
        total += Math.floor(Math.random() * sides) + 1;
    }
    return String(total);
}

function formatLocalIsoDate(d) {
    const y = d.getFullYear();
    const m = String(d.getMonth() + 1).padStart(2, '0');
    const day = String(d.getDate()).padStart(2, '0');
    return `${y}-${m}-${day}`;
}

function formatLocalIsoTime(d) {
    const h = String(d.getHours()).padStart(2, '0');
    const m = String(d.getMinutes()).padStart(2, '0');
    return `${h}:${m}`;
}

function formatLocalTimeLT(d) {
    const h = d.getHours();
    const m = String(d.getMinutes()).padStart(2, '0');
    const h12 = h % 12 === 0 ? 12 : h % 12;
    const suffix = h < 12 ? 'AM' : 'PM';
    return `${h12}:${m} ${suffix}`;
}

function extractNodeRaw(node) {
    if (node.type === 'TEXT') return node.value;
    if (node.type === 'MACRO') {
        return `{{${(node.children || []).map(extractNodeRaw).join('')}}}`;
    }
    return '';
}

function parseMacroHead(rawInner) {
    const trimmed = rawInner.trim();
    let p = 0;
    let isClosing = false;
    let preserveWhitespace = false;
    while (p < trimmed.length) {
        const ch = trimmed[p];
        if (ch === '/' && trimmed[p + 1] === '/') break;
        if (/\s/.test(ch)) { p++; continue; }
        if (ch === '/') { isClosing = true; p++; continue; }
        if (ch === '#') { preserveWhitespace = true; p++; continue; }
        if ('!?~>'.includes(ch)) { p++; continue; }
        break;
    }
    const rest = trimmed.slice(p).trim();
    if (rest.startsWith('//')) return { name: '//', isClosing, preserveWhitespace, rest: rest.slice(2) };
    const m = /^([a-zA-Z][\w-]*)(.*)$/s.exec(rest);
    if (!m) return null;
    return { name: m[1], isClosing, preserveWhitespace, rest: m[2] };
}

function generateFallbackNonce() {
    try {
        if (typeof globalThis !== 'undefined' && globalThis.crypto && typeof globalThis.crypto.randomUUID === 'function') {
            return globalThis.crypto.randomUUID();
        }
    } catch (_e) { /* fallback */ }
    return `nonce-${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 10)}`;
}

function isWalkerCommentOpen(rawInner) {
    const t = rawInner.trim();
    return t === '//' || /^comment$/i.test(t);
}

function isWalkerCommentClose(rawInner) {
    const t = rawInner.trim();
    return /^\/{3,}$/.test(t) || /^\/\s*comment$/i.test(t);
}

function isWalkerAnyComment(rawInner) {
    const t = rawInner.trim();
    return t.startsWith('//') || /^comment(?:\s|:|$)/i.test(t);
}

function splitScopedNodes(nodes, env, nonce) {
    let out = '';
    let i = 0;
    while (i < nodes.length) {
        const node = nodes[i];
        if (node.type === 'TEXT') {
            out += node.value;
            i++;
            continue;
        }
        if (node.type === 'MACRO') {
            const rawInner = (node.children || []).map(extractNodeRaw).join('');
            // Scoped comment block {{//}}...{{///}} or {{comment}}...{{/comment}}: zero side effects
            if (isWalkerCommentOpen(rawInner)) {
                let depth = 1;
                let closeIdx = -1;
                for (let j = i + 1; j < nodes.length; j++) {
                    if (nodes[j].type !== 'MACRO') continue;
                    const rj = (nodes[j].children || []).map(extractNodeRaw).join('');
                    if (isWalkerCommentClose(rj)) {
                        depth--;
                        if (depth === 0) { closeIdx = j; break; }
                    } else if (isWalkerCommentOpen(rj)) {
                        depth++;
                    }
                }
                if (closeIdx !== -1) {
                    i = closeIdx + 1;
                    continue;
                }
            }
            // Inline comment macro {{// ...}} or {{comment::...}}: zero side effects
            if (isWalkerAnyComment(rawInner)) {
                i++;
                continue;
            }
            const head = parseMacroHead(rawInner);
            if (head && !head.isClosing) {
                const lower = head.name.toLowerCase();
                if (lower === 'if' || lower === 'trim') {
                    // Find matching closing {{/if}} or {{/trim}}
                    let depth = 1;
                    let closeIdx = -1;
                    for (let j = i + 1; j < nodes.length; j++) {
                        if (nodes[j].type !== 'MACRO') continue;
                        const h2 = parseMacroHead((nodes[j].children || []).map(extractNodeRaw).join(''));
                        if (!h2 || h2.name.toLowerCase() !== lower) continue;
                        if (h2.isClosing) {
                            depth--;
                            if (depth === 0) { closeIdx = j; break; }
                        } else {
                            depth++;
                        }
                    }
                    if (closeIdx !== -1) {
                        const innerNodes = nodes.slice(i + 1, closeIdx);
                        if (lower === 'trim') {
                            const content = splitScopedNodes(innerNodes, env, nonce);
                            out += head.preserveWhitespace ? content : content.trim();
                        } else if (lower === 'if') {
                            out += evalScopedIf(head.rest, innerNodes, head.preserveWhitespace, env, nonce);
                        }
                        i = closeIdx + 1;
                        continue;
                    }
                }
            }
            const inner = splitScopedNodes(node.children || [], env, nonce);
            out += evalSingleMacro(inner, env, nonce);
            i++;
            continue;
        }
        i++;
    }
    return out;
}

function evalScopedIf(rawCondPart, innerNodes, preserveWhitespace, env, nonce) {
    let condRaw = rawCondPart.trim();
    if (condRaw.startsWith('::')) condRaw = condRaw.slice(2).trim();
    else if (condRaw.startsWith(':')) condRaw = condRaw.slice(1).trim();

    let inverted = false;
    if (/^\s*!/.test(condRaw)) {
        inverted = true;
        condRaw = condRaw.replace(/^\s*!\s*/, '');
    }

    // Resolve nested macros in condition
    let condVal = condRaw.includes('{{')
        ? splitScopedNodes(MacroParser.parse(condRaw).cst.children, env, nonce)
        : condRaw;

    // Resolve variable shorthand (.var / $var) in condition
    const varMatch = /^([.$])([a-zA-Z](?:[\w\-_]*[\w])?)$/.exec(condVal);
    if (varMatch) {
        const { local, global } = getVarStores(env);
        condVal = String((varMatch[1] === '.' ? local : global)[varMatch[2]] ?? '');
    }

    let isFalsy = condVal === '' || isFalseBoolean(condVal);
    if (inverted) isFalsy = !isFalsy;

    // Split innerNodes on top-level {{else}}
    let depth = 0;
    let elseIdx = -1;
    for (let k = 0; k < innerNodes.length; k++) {
        if (innerNodes[k].type !== 'MACRO') continue;
        const h = parseMacroHead((innerNodes[k].children || []).map(extractNodeRaw).join(''));
        if (!h) continue;
        const n = h.name.toLowerCase();
        if (n === 'if' && !h.isClosing) depth++;
        else if (n === 'if' && h.isClosing) depth--;
        else if (n === 'else' && depth === 0) { elseIdx = k; break; }
    }

    const chosenNodes = !isFalsy
        ? (elseIdx >= 0 ? innerNodes.slice(0, elseIdx) : innerNodes)
        : (elseIdx >= 0 ? innerNodes.slice(elseIdx + 1) : null);

    if (!chosenNodes) return '';
    const evaluated = splitScopedNodes(chosenNodes, env, nonce);
    return preserveWhitespace ? evaluated : evaluated.trim();
}

function evalSingleMacro(innerRaw, env, nonce) {
    const trimmed = innerRaw.trim();
    if (!trimmed) return '';
    // Comment macro: {{// ...}}
    if (trimmed.startsWith('//')) return '';

    // Split on '::' first; also support single-colon shorthand like {{roll:2d6}} or {{setvar:k:v}}
    let name = '';
    let args = [];
    if (trimmed.includes('::')) {
        const parts = trimmed.split('::');
        name = parts[0].trim();
        args = parts.slice(1);
    } else if (/^(roll|random|pick|getvar|setvar|addvar|incvar|decvar|getglobalvar|setglobalvar|addglobalvar|incglobalvar|decglobalvar|reverse|upper|lower)\s*:/i.test(trimmed)) {
        const colonIdx = trimmed.indexOf(':');
        name = trimmed.slice(0, colonIdx).trim();
        args = trimmed.slice(colonIdx + 1).split(':');
    } else {
        name = trimmed;
    }

    let lower = name.toLowerCase();
    const { local, global } = getVarStores(env);

    // 1a. Legacy MacrosParser.registerMacro (passes string nonce unless tagged as __rikkaMacroCtxHandler)
    const legacyMap = (typeof globalThis !== 'undefined' && globalThis.__rikkaLegacyMacrosMap) || null;
    if (legacyMap && legacyMap.size > 0) {
        let legacyVal;
        let found = false;
        if (legacyMap.has(name)) {
            legacyVal = legacyMap.get(name);
            found = true;
        } else {
            for (const [k, v] of legacyMap.entries()) {
                if (String(k).toLowerCase() === lower) {
                    legacyVal = v;
                    found = true;
                    break;
                }
            }
        }
        if (found && legacyVal !== undefined && legacyVal !== null) {
            if (typeof legacyVal === 'function') {
                return legacyVal.__rikkaMacroCtxHandler
                    ? String(legacyVal({ name, unnamedArgs: args, list: args, env, raw: innerRaw }) ?? '')
                    : String(legacyVal(nonce) ?? '');
            }
            if (args.length === 0) return String(legacyVal);
        }
    }

    // 1b. Explicitly registered MacroRegistry custom macros & runtime aliases take precedence over built-ins
    const customSet = (typeof globalThis !== 'undefined' && globalThis.__rikkaCustomRegisteredMacros) || null;
    if (customSet && (customSet.has(name) || customSet.has(lower))) {
        const custom = MacroRegistry.getMacro(name) || MacroRegistry.getMacro(lower);
        if (custom && !custom.__isCustom && custom.name) {
            // 运行期注册的内置宏别名：直接重定向到目标内置宏走下方纯 JS 内置分支（保留 args）
            lower = custom.name.toLowerCase();
        } else if (custom && typeof custom.handler === 'function') {
            return String(custom.handler({ name, unnamedArgs: args, list: args, env, raw: innerRaw }) ?? '');
        }
    }

    // 2. Built-in SillyTavern macros
    switch (lower) {
        case 'noop':
        case 'blank':
            return '';
        case 'newline': {
            const count = args[0] === undefined ? 1 : Number(String(args[0]).trim());
            if (!Number.isInteger(count) || count < 0) return `{{${innerRaw}}}`;
            return '\n'.repeat(count);
        }
        case 'space': {
            const count = args[0] === undefined ? 1 : Number(String(args[0]).trim());
            if (!Number.isInteger(count) || count < 0) return `{{${innerRaw}}}`;
            return ' '.repeat(count);
        }
        case 'trim':
            return '__RIKKA_TRIM_SENTINEL__';
        case 'user':
            return String(env?.user ?? env?.name1 ?? env?.names?.user ?? 'User');
        case 'char':
            return String(env?.char ?? env?.name2 ?? env?.names?.char ?? 'Character');
        case 'group':
        case 'charifnotgroup':
            return String(env?.group ?? env?.names?.group ?? env?.char ?? env?.name2 ?? env?.names?.char ?? '');
        case 'input':
            return String(env?.input ?? '');
        case 'model':
            return String(env?.model ?? '');
        case 'maxprompt':
        case 'maxprompttokens':
            return String(env?.maxPrompt ?? env?.maxContext ?? '');
        case 'lastmessage':
        case 'lastchatmessage':
            return String(env?.lastMessage ?? '');
        case 'lastusermessage':
            return String(env?.lastUserMessage ?? '');
        case 'lastcharmessage':
            return String(env?.lastCharMessage ?? '');
        case 'lastmessageid':
            return String(env?.lastMessageId ?? '');
        case 'isodate':
            return formatLocalIsoDate(new Date());
        case 'isotime':
            return formatLocalIsoTime(new Date());
        case 'time':
            return formatLocalTimeLT(new Date());
        case 'date':
            return new Date().toLocaleDateString('en-US', { year: 'numeric', month: 'long', day: 'numeric' });
        case 'weekday':
            return ['Sunday', 'Monday', 'Tuesday', 'Wednesday', 'Thursday', 'Friday', 'Saturday'][new Date().getDay()];
        case 'getvar':
            if (args[0] === '__proto__' || args[0] === 'constructor' || args[0] === 'prototype') return '';
            return Object.prototype.hasOwnProperty.call(local, args[0]) ? String(local[args[0]] ?? '') : '';
        case 'setvar':
            if (args[0] !== undefined && args[0] !== '__proto__' && args[0] !== 'constructor' && args[0] !== 'prototype') {
                local[args[0]] = String(args[1] ?? '');
            }
            return '';
        case 'hasvar':
        case 'varexists':
            return Object.prototype.hasOwnProperty.call(local, args[0]) ? 'true' : 'false';
        case 'deletevar':
        case 'flushvar':
            if (args[0] !== undefined) delete local[args[0]];
            return '';
        case 'addvar': {
            const k = args[0];
            if (k !== undefined && k !== '__proto__' && k !== 'constructor' && k !== 'prototype') {
                const cur = local[k];
                const add = args[1] ?? '';
                const n1 = Number(cur ?? 0);
                const n2 = Number(add);
                local[k] = (!Number.isNaN(n1) && !Number.isNaN(n2) && String(add).trim() !== '')
                    ? String(n1 + n2)
                    : String(cur ?? '') + String(add);
            }
            return '';
        }
        case 'incvar': {
            const k = args[0];
            if (k !== undefined && k !== '__proto__' && k !== 'constructor' && k !== 'prototype') {
                const next = (Number(local[k]) || 0) + 1;
                local[k] = String(next);
                return String(next);
            }
            return '';
        }
        case 'decvar': {
            const k = args[0];
            if (k !== undefined && k !== '__proto__' && k !== 'constructor' && k !== 'prototype') {
                const next = (Number(local[k]) || 0) - 1;
                local[k] = String(next);
                return String(next);
            }
            return '';
        }
        case 'getglobalvar':
            if (args[0] === '__proto__' || args[0] === 'constructor' || args[0] === 'prototype') return '';
            return Object.prototype.hasOwnProperty.call(global, args[0]) ? String(global[args[0]] ?? '') : '';
        case 'setglobalvar':
            if (args[0] !== undefined && args[0] !== '__proto__' && args[0] !== 'constructor' && args[0] !== 'prototype') {
                global[args[0]] = String(args[1] ?? '');
            }
            return '';
        case 'hasglobalvar':
        case 'globalvarexists':
            return Object.prototype.hasOwnProperty.call(global, args[0]) ? 'true' : 'false';
        case 'deleteglobalvar':
        case 'flushglobalvar':
            if (args[0] !== undefined) delete global[args[0]];
            return '';
        case 'addglobalvar': {
            const k = args[0];
            if (k !== undefined && k !== '__proto__' && k !== 'constructor' && k !== 'prototype') {
                const cur = global[k];
                const add = args[1] ?? '';
                const n1 = Number(cur ?? 0);
                const n2 = Number(add);
                global[k] = (!Number.isNaN(n1) && !Number.isNaN(n2) && String(add).trim() !== '')
                    ? String(n1 + n2)
                    : String(cur ?? '') + String(add);
            }
            return '';
        }
        case 'incglobalvar': {
            const k = args[0];
            if (k !== undefined) {
                const next = (Number(global[k]) || 0) + 1;
                global[k] = String(next);
                return String(next);
            }
            return '';
        }
        case 'decglobalvar': {
            const k = args[0];
            if (k !== undefined) {
                const next = (Number(global[k]) || 0) - 1;
                global[k] = String(next);
                return String(next);
            }
            return '';
        }
        case 'roll':
            return rollDice(args.join(':'));
        case 'random':
        case 'pick': {
            const pool = args.length === 1 && args[0].includes(',') ? args[0].split(',') : args;
            if (!pool.length) return '';
            const idx = Math.floor(Math.random() * pool.length);
            return String(pool[idx]).trim();
        }
        case 'reverse':
            return Array.from(String(args.join('::'))).reverse().join('');
        case 'upper':
            return String(args.join('::')).toUpperCase();
        case 'lower':
            return String(args.join('::')).toLowerCase();
        default: {
            const reg = MacroRegistry.getMacro(name) || MacroRegistry.getMacro(lower);
            if (reg && typeof reg.handler === 'function') {
                return String(reg.handler({ name, unnamedArgs: args, list: args, env, raw: innerRaw }) ?? '');
            }
            return `{{${innerRaw}}}`;
        }
    }
}

export const MacroCstWalker = {
    walk(cst, env = {}) {
        let tree = cst;
        if (!tree || !Array.isArray(tree.children)) {
            const raw = String((env && env.content) ?? '');
            tree = MacroParser.parse(raw).cst;
        }
        const nonce = generateFallbackNonce();
        let result = splitScopedNodes(tree.children, env, nonce);
        if (result.includes('__RIKKA_TRIM_SENTINEL__')) {
            result = result.replace(/[ \t\r\n]*__RIKKA_TRIM_SENTINEL__[ \t\r\n]*/g, '');
        }
        return result;
    },
};

if (typeof globalThis !== 'undefined') {
    globalThis.__rikkaPureJsMacroEval = (text, env = {}) => {
        const s = String(text ?? '');
        if (!s) return '';
        let out = s.includes('{{') ? MacroCstWalker.walk(MacroParser.parse(s).cst, env) : s;
        return out.replace(/\\([{}])/g, '$1');
    };
}

export default MacroCstWalker;
