/**
 * rikkaST st-compat: variables.js
 * ============================================================
 * 对齐 SillyTavern 1.19.0 `public/scripts/variables.js` 的局部（chat）与全局（global）变量读写及全部 19+ 导出面。
 * 注意：setLocalVariable / setGlobalVariable 在原变量表上增量合并，严禁整表覆写抹除既有键！
 */

function getCtx() {
    try {
        return (window.SillyTavern && typeof window.SillyTavern.getContext === 'function')
            ? window.SillyTavern.getContext()
            : null;
    } catch (_e) {
        return null;
    }
}

function getLocalMap() {
    const ctx = getCtx();
    if (ctx && ctx.chatMetadata && typeof ctx.chatMetadata === 'object') {
        if (!ctx.chatMetadata.variables || typeof ctx.chatMetadata.variables !== 'object' || Array.isArray(ctx.chatMetadata.variables)) {
            ctx.chatMetadata.variables = {};
        }
        return ctx.chatMetadata.variables;
    }
    return null;
}

function getGlobalMap() {
    const ctx = getCtx();
    if (ctx && ctx.extensionSettings && typeof ctx.extensionSettings === 'object') {
        if (!ctx.extensionSettings.variables || typeof ctx.extensionSettings.variables !== 'object') {
            ctx.extensionSettings.variables = { global: {} };
        }
        if (!ctx.extensionSettings.variables.global || typeof ctx.extensionSettings.variables.global !== 'object') {
            ctx.extensionSettings.variables.global = {};
        }
        return ctx.extensionSettings.variables.global;
    }
    return null;
}

function saveLocal() {
    const ctx = getCtx();
    if (!ctx) return;
    if (typeof ctx.saveMetadataDebounced === 'function') ctx.saveMetadataDebounced();
    else if (typeof ctx.saveMetadata === 'function') ctx.saveMetadata();
}

function saveGlobal() {
    const ctx = getCtx();
    if (!ctx) return;
    if (typeof ctx.saveSettingsDebounced === 'function') ctx.saveSettingsDebounced();
}

function convertValueType(value, type) {
    if (!type) return value;
    switch (String(type).toLowerCase()) {
        case 'number': {
            const n = Number(value);
            return Number.isNaN(n) ? value : n;
        }
        case 'string':
            return String(value ?? '');
        case 'boolean': {
            if (typeof value === 'boolean') return value;
            const s = String(value ?? '').trim().toLowerCase();
            if (s === 'true' || s === 'yes' || s === '1' || s === 'on') return true;
            if (s === 'false' || s === 'no' || s === '0' || s === 'off' || s === '') return false;
            return Boolean(value);
        }
        case 'json':
            if (typeof value === 'string') {
                try { return JSON.parse(value); } catch (_e) { return value; }
            }
            return value;
        default:
            return value;
    }
}

// Prototype-pollution & strict scalar coercion guards aligned with Luker (a2261b1, AGPL-3.0).
const FORBIDDEN_VARIABLE_KEYS = new Set(['__proto__', 'constructor', 'prototype']);
const STRICT_JSON_NUMBER_RE = /^[+-]?(?:0|[1-9]\d*)(?:\.\d+)?(?:[eE][+-]?\d+)?$/;
function isForbiddenVariableKey(key) {
    return FORBIDDEN_VARIABLE_KEYS.has(String(key));
}

function normalizeGetVariableValue(val) {
    if (val === undefined || val === null) return '';
    if (typeof val === 'boolean' || typeof val === 'object') return val;
    if (typeof val === 'number') return Number.isFinite(val) ? val : '';
    if (typeof val === 'string') {
        if (val === '' || val.trim() !== val) return val;
        if (!STRICT_JSON_NUMBER_RE.test(val)) return val;
        const n = Number(val);
        if (!Number.isFinite(n)) return val;
        if (!/[.eE]/.test(val) && !Number.isSafeInteger(n)) return val;
        return n;
    }
    return val;
}

function getRawLocalVariable(targetKey) {
    const m = getLocalMap();
    if (m) {
        return Object.prototype.hasOwnProperty.call(m, targetKey) ? m[targetKey] : undefined;
    }
    const ctx = getCtx();
    if (ctx && ctx.variables && ctx.variables.local && typeof ctx.variables.local.get === 'function') {
        return ctx.variables.local.get(targetKey);
    }
    const raw = (window.RikkaBridge && typeof window.RikkaBridge.getLocalVariableJson === 'function')
        ? window.RikkaBridge.getLocalVariableJson()
        : '{}';
    const obj = JSON.parse(raw || '{}');
    return (obj && typeof obj === 'object' && Object.prototype.hasOwnProperty.call(obj, targetKey))
        ? obj[targetKey]
        : undefined;
}

function getRawGlobalVariable(targetKey) {
    const m = getGlobalMap();
    if (m) {
        return Object.prototype.hasOwnProperty.call(m, targetKey) ? m[targetKey] : undefined;
    }
    const ctx = getCtx();
    if (ctx && ctx.variables && ctx.variables.global && typeof ctx.variables.global.get === 'function') {
        return ctx.variables.global.get(targetKey);
    }
    const raw = (window.RikkaBridge && typeof window.RikkaBridge.getGlobalVariableJson === 'function')
        ? window.RikkaBridge.getGlobalVariableJson()
        : '{}';
    const obj = JSON.parse(raw || '{}');
    return (obj && typeof obj === 'object' && Object.prototype.hasOwnProperty.call(obj, targetKey))
        ? obj[targetKey]
        : undefined;
}

function computeVariableAdd(cur, value) {
    if (Array.isArray(cur)) {
        const nextArr = cur.slice();
        nextArr.push(value);
        return { stored: nextArr, returned: nextArr };
    }
    if (typeof cur === 'string' && cur.trim().startsWith('[') && cur.trim().endsWith(']')) {
        try {
            const parsed = JSON.parse(cur);
            if (Array.isArray(parsed)) {
                parsed.push(value);
                return { stored: JSON.stringify(parsed), returned: parsed };
            }
        } catch (_e) { /* fallthrough */ }
    }
    const effectiveCur = (cur === undefined || cur === null || (typeof cur === 'string' && cur.trim() === ''))
        ? 0
        : cur;
    const nCur = Number(effectiveCur);
    const nVal = Number(value);
    if (!Number.isNaN(nCur) && !Number.isNaN(nVal) && String(value ?? '').trim() !== '') {
        const sum = nCur + nVal;
        return { stored: sum, returned: sum };
    }
    const base = (effectiveCur === 0 || effectiveCur === '0' || effectiveCur === '') ? '' : String(effectiveCur);
    const str = base + String(value ?? '');
    return { stored: str, returned: str };
}

function readIndexedValue(val, index) {
    try {
        if (isForbiddenVariableKey(index)) return undefined;
        const parsed = typeof val === 'string' ? JSON.parse(val) : val;
        if (parsed && typeof parsed === 'object') {
            const numIndex = Number(index);
            const key = Number.isNaN(numIndex) ? String(index) : numIndex;
            if (!Object.prototype.hasOwnProperty.call(parsed, key)) return undefined;
            const sub = parsed[key];
            return typeof sub === 'object' ? JSON.stringify(sub) : sub;
        }
    } catch (_e) {
        return val;
    }
    return val;
}

function writeIndexedValue(cur, value, args) {
    let container = null;
    if (cur !== undefined && cur !== null) {
        if (typeof cur === 'string') {
            try {
                container = JSON.parse(cur);
            } catch (_e) {
                return { ok: false, stored: cur };
            }
            if (container !== null && typeof container !== 'object') {
                return { ok: false, stored: cur };
            }
        } else if (typeof cur === 'object') {
            container = Array.isArray(cur) ? cur.slice() : Object.assign({}, cur);
        } else {
            return { ok: false, stored: cur };
        }
    }
    if (isForbiddenVariableKey(args.index)) {
        return { ok: false, stored: cur };
    }
    const numIndex = Number(args.index);
    const typedValue = convertValueType(value, args.as);
    if (Number.isNaN(numIndex)) {
        if (container === null) container = {};
        container[args.index] = typedValue;
    } else {
        if (container === null) container = [];
        container[numIndex] = typedValue;
    }
    return { ok: true, stored: JSON.stringify(container) };
}

export function getLocalVariable(key, args = {}) {
    try {
        const targetKey = String((args && args.key !== undefined && args.key !== null) ? args.key : key);
        let val = getRawLocalVariable(targetKey);
        if (args && args.index !== undefined && args.index !== null && val !== undefined) {
            val = readIndexedValue(val, args.index);
        }
        return normalizeGetVariableValue(val);
    } catch (_e) {
        return '';
    }
}

export function setLocalVariable(key, value, args = {}) {
    if (!key) {
        throw new Error('Variable name cannot be empty or undefined.');
    }
    if (isForbiddenVariableKey(key)) return value;
    try {
        const hasIndex = Boolean(args && args.index !== undefined && args.index !== null);
        let finalValue = value;
        if (hasIndex) {
            const cur = getRawLocalVariable(String(key));
            const res = writeIndexedValue(cur, value, args);
            if (!res.ok) {
                saveLocal();
                return value;
            }
            finalValue = res.stored;
        } else if (args && args.as) {
            finalValue = convertValueType(value, args.as);
        }
        const m = getLocalMap();
        if (m) {
            m[String(key)] = finalValue;
            saveLocal();
            return hasIndex ? value : finalValue;
        }
        const ctx = getCtx();
        if (ctx && ctx.variables && ctx.variables.local && typeof ctx.variables.local.set === 'function') {
            ctx.variables.local.set(String(key), finalValue);
        }
        return hasIndex ? value : finalValue;
    } catch (_e) {
        return value;
    }
}

export function deleteLocalVariable(key) {
    try {
        const m = getLocalMap();
        if (m) {
            delete m[String(key)];
            saveLocal();
            return '';
        }
        const ctx = getCtx();
        if (ctx && ctx.variables && ctx.variables.local && typeof ctx.variables.local.del === 'function') {
            ctx.variables.local.del(String(key));
        }
    } catch (_e) { /* noop */ }
    return '';
}

export function existsLocalVariable(key) {
    try {
        return getRawLocalVariable(String(key)) !== undefined;
    } catch (_e) {
        return false;
    }
}

export function addLocalVariable(key, value) {
    try {
        const cur = getLocalVariable(key);
        const { stored, returned } = computeVariableAdd(cur, value);
        setLocalVariable(key, stored);
        return returned;
    } catch (_e) {
        return undefined;
    }
}

export function incrementLocalVariable(key) {
    return addLocalVariable(key, 1);
}

export function decrementLocalVariable(key) {
    return addLocalVariable(key, -1);
}

export function getGlobalVariable(key, args = {}) {
    try {
        const targetKey = String((args && args.key !== undefined && args.key !== null) ? args.key : key);
        let val = getRawGlobalVariable(targetKey);
        if (args && args.index !== undefined && args.index !== null && val !== undefined) {
            val = readIndexedValue(val, args.index);
        }
        return normalizeGetVariableValue(val);
    } catch (_e) {
        return '';
    }
}

export function setGlobalVariable(key, value, args = {}) {
    if (!key) {
        throw new Error('Variable name cannot be empty or undefined.');
    }
    if (isForbiddenVariableKey(key)) return value;
    try {
        const hasIndex = Boolean(args && args.index !== undefined && args.index !== null);
        let finalValue = value;
        if (hasIndex) {
            const cur = getRawGlobalVariable(String(key));
            const res = writeIndexedValue(cur, value, args);
            if (!res.ok) {
                saveGlobal();
                return value;
            }
            finalValue = res.stored;
        } else if (args && args.as) {
            finalValue = convertValueType(value, args.as);
        }
        const m = getGlobalMap();
        if (m) {
            m[String(key)] = finalValue;
            saveGlobal();
            return hasIndex ? value : finalValue;
        }
        const ctx = getCtx();
        if (ctx && ctx.variables && ctx.variables.global && typeof ctx.variables.global.set === 'function') {
            ctx.variables.global.set(String(key), finalValue);
        }
        return hasIndex ? value : finalValue;
    } catch (_e) {
        return value;
    }
}

export function deleteGlobalVariable(key) {
    try {
        const m = getGlobalMap();
        if (m) {
            delete m[String(key)];
            saveGlobal();
            return '';
        }
        const ctx = getCtx();
        if (ctx && ctx.variables && ctx.variables.global && typeof ctx.variables.global.del === 'function') {
            ctx.variables.global.del(String(key));
        }
    } catch (_e) { /* noop */ }
    return '';
}

export function existsGlobalVariable(key) {
    try {
        return getRawGlobalVariable(String(key)) !== undefined;
    } catch (_e) {
        return false;
    }
}

export function addGlobalVariable(key, value) {
    try {
        const cur = getGlobalVariable(key);
        const { stored, returned } = computeVariableAdd(cur, value);
        setGlobalVariable(key, stored);
        return returned;
    } catch (_e) {
        return undefined;
    }
}

export function incrementGlobalVariable(key) {
    return addGlobalVariable(key, 1);
}

export function decrementGlobalVariable(key) {
    return addGlobalVariable(key, -1);
}

export function resolveVariable(name, scope = null) {
    const k = String(name ?? '').trim();
    if (!k) return '';
    if (scope && typeof scope === 'object') {
        if (typeof scope.existsVariable === 'function' && scope.existsVariable(k)) {
            return scope.getVariable(k);
        }
        if (typeof scope.getVariable === 'function') {
            const sv = scope.getVariable(k);
            if (sv !== undefined) return sv;
        }
    }
    if (existsLocalVariable(k)) return getLocalVariable(k);
    if (existsGlobalVariable(k)) return getGlobalVariable(k);
    return name;
}

/**
 * 解析布尔比较操作数（对齐 ST `public/scripts/variables.js:440-484`）。
 * 解析顺序：数字字面量 -> `_scope` 作用域变量 -> local 变量 -> global 变量 -> 字符串字面量。
 */
export function parseBooleanOperands(args = {}) {
    function normalizeVarOperand(val) {
        if (val === undefined || val === null) return '';
        if (typeof val === 'string' && val.trim().length) {
            const n = Number(val);
            if (!Number.isNaN(n)) return n;
        }
        return val;
    }

    function getOperand(operand) {
        if (operand === undefined) {
            return undefined;
        }
        if (operand === '') {
            return '';
        }
        if (typeof operand === 'number' && !Number.isNaN(operand)) {
            return operand;
        }
        const operandNumber = typeof operand === 'string' && operand.trim().length ? Number(operand) : NaN;
        if (!Number.isNaN(operandNumber)) {
            return operandNumber;
        }
        if (args._scope && typeof args._scope.existsVariable === 'function' && args._scope.existsVariable(operand)) {
            return normalizeVarOperand(args._scope.getVariable(operand));
        }
        if (existsLocalVariable(operand)) {
            return normalizeVarOperand(getLocalVariable(operand));
        }
        if (existsGlobalVariable(operand)) {
            return normalizeVarOperand(getGlobalVariable(operand));
        }
        const stringLiteral = String(operand);
        return stringLiteral || '';
    }

    const left = getOperand(args.a ?? args.left ?? args.first ?? args.x);
    const right = getOperand(args.b ?? args.right ?? args.second ?? args.y);
    const rule = args.rule !== undefined ? args.rule : args.op;
    return { a: left, b: right, rule };
}

/**
 * 布尔比较（对齐 ST `public/scripts/variables.js:494-561` 语义）。
 *
 * - 支持 ST 位置参数 `evalBoolean(rule, a, b)` 与向后兼容的对象形式 `evalBoolean({ rule, a, b })`；
 * - 双数字比较支持 `gt/gte/lt/lte/eq/neq`（`in/nin` 回落字符串子串包含）；
 * - 字符串比较为大小写不敏感，`in`/`nin` 检查左操作数是否包含右操作数子串（`aString.includes(bString)`）。
 */
export function evalBoolean(rule, a, b) {
    // 旧对象形式：evalBoolean({rule, a, b})
    if (rule && typeof rule === 'object' && !Array.isArray(rule)) {
        const o = rule;
        return evalBoolean(o.rule, o.a, o.b);
    }
    // 旧双参形式：evalBoolean(expressionString, scope)
    if (typeof rule === 'string' && a !== undefined && b === undefined && /[<>=!]/.test(rule)) {
        try {
            const m = rule.match(/^\s*(.+?)\s*(>=|<=|!=|==|>|<)\s*(.+?)\s*$/);
            if (m) {
                const coerce = (tok) => {
                    const n = Number(tok);
                    return (tok.trim() !== '' && !Number.isNaN(n)) ? n : tok;
                };
                return evalBoolean(
                    { '>': 'gt', '<': 'lt', '>=': 'gte', '<=': 'lte', '!=': 'neq', '==': 'eq' }[m[2]],
                    coerce(m[1]), coerce(m[3]),
                );
            }
        } catch (_e) { /* fallthrough */ }
    }

    const isTrue = (v) => {
        const t = String(v ?? '').trim().toLowerCase();
        return t === 'true' || t === 'yes' || t === '1' || t === 'on';
    };
    const isFalse = (v) => {
        const t = String(v ?? '').trim().toLowerCase();
        return t === 'false' || t === 'no' || t === '0' || t === 'off' || t === '';
    };

    // ST :495-512 —— 只给一个操作数时做真值判定
    if (a === undefined) {
        throw new Error('Left operand is not provided');
    }
    if (b === undefined) {
        if (rule === undefined || rule === null || rule === '' || rule === 'not') {
            const wantTruthy = rule !== 'not';
            if (isTrue(a)) return wantTruthy;
            if (isFalse(a)) return !wantTruthy;
            return wantTruthy ? !!a : !a;
        }
        throw new Error(`Unknown boolean comparison rule for truthy check. If right operand is not provided, the rule must not provided or be 'not'. Provided: ${rule}`);
    }

    // ST :515 —— 没给规则时默认 eq
    const r = (rule === undefined || rule === null || rule === '') ? 'eq' : String(rule);
    const na = Number(a), nb = Number(b);
    const bothNum = typeof a === 'number' && typeof b === 'number' && !Number.isNaN(na) && !Number.isNaN(nb);

    if (bothNum) {
        switch (r) {
            case 'gt': return na > nb;
            case 'gte': return na >= nb;
            case 'lt': return na < nb;
            case 'lte': return na <= nb;
            case 'eq': case '==': return na === nb;
            case 'neq': case '!=': return na !== nb;
            case 'in': case 'nin': break; // ST :535-539 fall through to string comparison
            default:
                throw new Error(`Unknown boolean comparison rule for type number. Accepted: gt, gte, lt, lte, eq, neq. Provided: ${rule}`);
        }
    }

    // ST :546-560 —— 大小写不敏感字符串比较，非字符串 JSON.stringify；仅允许 in / nin / eq / neq
    const aString = (typeof a === 'string' ? a : JSON.stringify(a)).toLowerCase();
    const bString = (typeof b === 'string' ? b : JSON.stringify(b)).toLowerCase();
    switch (r) {
        case 'in': return aString.includes(bString);
        case 'nin': return !aString.includes(bString);
        case 'eq': case '==': return aString === bString;
        case 'neq': case '!=': return aString !== bString;
        default:
            throw new Error(`Unknown boolean comparison rule for type string. Accepted: in, nin, eq, neq. Provided: ${rule}`);
    }
}

export function listVariables({ scope = 'local' } = {}) {
    if (scope === 'global') {
        return Object.assign({}, getGlobalMap() || {});
    }
    return Object.assign({}, getLocalMap() || {});
}

export function flushVariables({ scope = 'local' } = {}) {
    if (scope === 'global') {
        const m = getGlobalMap();
        if (m) {
            for (const k of Object.keys(m)) delete m[k];
            saveGlobal();
        }
        return;
    }
    const m = getLocalMap();
    if (m) {
        for (const k of Object.keys(m)) delete m[k];
        saveLocal();
    }
}

export function getVariableMacros() {
    return [
        { regex: /{{setvar::([^:]+)::([^}]*)}}/gi, replace: (_, name, value) => { setLocalVariable(name.trim(), value); return ''; } },
        { regex: /{{addvar::([^:]+)::([^}]+)}}/gi, replace: (_, name, value) => { addLocalVariable(name.trim(), value); return ''; } },
        { regex: /{{incvar::([^}]+)}}/gi, replace: (_, name) => incrementLocalVariable(name.trim()) },
        { regex: /{{decvar::([^}]+)}}/gi, replace: (_, name) => decrementLocalVariable(name.trim()) },
        { regex: /{{getvar::([^}]+)}}/gi, replace: (_, name) => getLocalVariable(name.trim()) },
        { regex: /{{setglobalvar::([^:]+)::([^}]*)}}/gi, replace: (_, name, value) => { setGlobalVariable(name.trim(), value); return ''; } },
        { regex: /{{addglobalvar::([^:]+)::([^}]+)}}/gi, replace: (_, name, value) => { addGlobalVariable(name.trim(), value); return ''; } },
        { regex: /{{incglobalvar::([^}]+)}}/gi, replace: (_, name) => incrementGlobalVariable(name.trim()) },
        { regex: /{{decglobalvar::([^}]+)}}/gi, replace: (_, name) => decrementGlobalVariable(name.trim()) },
        { regex: /{{getglobalvar::([^}]+)}}/gi, replace: (_, name) => getGlobalVariable(name.trim()) },
    ];
}

export function registerVariableCommands() {}

export const localVariable = {
    get: getLocalVariable,
    set: setLocalVariable,
    add: addLocalVariable,
    del: deleteLocalVariable,
    exists: existsLocalVariable,
    inc: incrementLocalVariable,
    dec: decrementLocalVariable,
};
