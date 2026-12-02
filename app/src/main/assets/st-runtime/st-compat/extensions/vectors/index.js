/**
 * rikkaST st-compat: extensions/vectors/index.js
 * ============================================================
 * 对齐 SillyTavern 1.19.0 `public/scripts/extensions/vectors/index.js`（2358 行）。
 *
 * 优先走非阻塞异步桥 `RikkaBridge.vectorOpAsync(reqId, op, payloadJson)` +
 * `window.__rikkaVectorCallback(reqId, resultJson)`，避免长时间阻塞 WebView JavaBridge 线程；
 * 仅在旧宿主缺少 `vectorOpAsync` 时回退到同步 `RikkaBridge.vectorOp`。
 */

export const MODULE_NAME = 'vectors';
export const EXTENSION_PROMPT_TAG = '3_vectors';
export const EXTENSION_PROMPT_TAG_DB = '4_vectors_data_bank';

const pendingVectorCalls = new Map();
let vectorReqSeq = 0;

function ensureVectorCallbackInstalled() {
    try {
        if (typeof window === 'undefined') return;
        if (typeof window.__rikkaVectorCallback !== 'function') {
            window.__rikkaVectorCallback = function (reqId, rawResult) {
                const entry = pendingVectorCalls.get(reqId);
                if (!entry) return;
                pendingVectorCalls.delete(reqId);
                clearTimeout(entry.timer);
                entry.resolve(rawResult);
            };
        }
    } catch (_e) { /* noop */ }
}

/** 取桥；不存在时返回 null。 */
function bridge() {
    try {
        const b = (typeof window !== 'undefined') ? window.RikkaBridge : null;
        return (b && (typeof b.vectorOpAsync === 'function' || typeof b.vectorOp === 'function')) ? b : null;
    } catch (_e) {
        return null;
    }
}

function parseVectorResponse(raw) {
    if (typeof raw !== 'string' || !raw) return null;
    try {
        const parsed = JSON.parse(raw);
        if (parsed && parsed.ok === false) return null;
        return parsed && Object.prototype.hasOwnProperty.call(parsed, 'data') ? parsed.data : parsed;
    } catch (_e) {
        return null;
    }
}

/**
 * 统一的异步向量操作入口（非阻塞优先）。
 * @param {string} op list | insert | delete | query | query-multi | purge
 * @param {object} payload
 * @returns {Promise<any>} 解析后的结果；失败返回 null
 */
async function vectorCall(op, payload) {
    const b = bridge();
    if (!b) return null;
    const body = JSON.stringify(payload || {});

    if (typeof b.vectorOpAsync === 'function') {
        ensureVectorCallbackInstalled();
        const reqId = `vec_${Date.now()}_${++vectorReqSeq}`;
        try {
            const raw = await new Promise((resolve) => {
                const timer = setTimeout(() => {
                    pendingVectorCalls.delete(reqId);
                    resolve(null);
                }, 60000);
                pendingVectorCalls.set(reqId, { resolve, timer });
                try {
                    const accepted = b.vectorOpAsync(reqId, op, body);
                    if (accepted === false) {
                        clearTimeout(timer);
                        pendingVectorCalls.delete(reqId);
                        resolve(null);
                    }
                } catch (_err) {
                    clearTimeout(timer);
                    pendingVectorCalls.delete(reqId);
                    resolve(null);
                }
            });
            return parseVectorResponse(raw);
        } catch (_e) {
            return null;
        }
    }

    if (typeof b.vectorOp === 'function') {
        try {
            return parseVectorResponse(b.vectorOp(op, body));
        } catch (_e) {
            return null;
        }
    }
    return null;
}

/**
 * ST `index.js:556 getStringHash`（cyrb53 变体）。
 */
export function getStringHash(str, seed = 0) {
    if (typeof str !== 'string') str = String(str ?? '');
    let h1 = 0xdeadbeef ^ seed;
    let h2 = 0x41c6ce57 ^ seed;
    for (let i = 0; i < str.length; i++) {
        const ch = str.charCodeAt(i);
        h1 = Math.imul(h1 ^ ch, 2654435761);
        h2 = Math.imul(h2 ^ ch, 1597334677);
    }
    h1 = Math.imul(h1 ^ (h1 >>> 16), 2246822507) ^ Math.imul(h2 ^ (h2 >>> 13), 3266489909);
    h2 = Math.imul(h2 ^ (h2 >>> 16), 2246822507) ^ Math.imul(h1 ^ (h1 >>> 13), 3266489909);
    return 4294967296 * (2097151 & h2) + (h1 >>> 0);
}

export async function getSavedHashes(collectionId) {
    const data = await vectorCall('list', { collectionId });
    return Array.isArray(data) ? data : [];
}

export async function insertVectorItems(collectionId, items) {
    if (!collectionId || !Array.isArray(items) || items.length === 0) return false;
    return (await vectorCall('insert', { collectionId, items })) !== null;
}

export async function deleteVectorItems(collectionId, hashes) {
    if (!collectionId || !Array.isArray(hashes) || hashes.length === 0) return false;
    return (await vectorCall('delete', { collectionId, hashes })) !== null;
}

export async function queryCollection(collectionId, searchText, topK) {
    const empty = { hashes: [], metadata: [] };
    if (!collectionId || !searchText) return empty;
    const data = await vectorCall('query', {
        collectionId,
        searchText,
        topK: Number(topK) || 5,
    });
    if (!data || typeof data !== 'object') return empty;
    return {
        hashes: Array.isArray(data.hashes) ? data.hashes : [],
        metadata: Array.isArray(data.metadata) ? data.metadata : [],
    };
}

export async function queryMultipleCollections(collectionIds, searchText, topK, threshold) {
    const out = {};
    if (!Array.isArray(collectionIds) || collectionIds.length === 0 || !searchText) return out;
    const data = await vectorCall('query-multi', {
        collectionIds,
        searchText,
        topK: Number(topK) || 5,
        threshold: (typeof threshold === 'number') ? threshold : undefined,
    });
    if (!data || typeof data !== 'object') return out;
    for (const id of collectionIds) {
        const one = data[id];
        out[id] = {
            hashes: Array.isArray(one?.hashes) ? one.hashes : [],
            metadata: Array.isArray(one?.metadata) ? one.metadata : [],
        };
    }
    return out;
}

export async function purgeVectorIndex(collectionId) {
    if (!collectionId) return false;
    return (await vectorCall('purge', { collectionId })) !== null;
}

export async function activateWorldInfo(chat) {
    void chat;
    const b = bridge();
    if (!b) return { activated: 0, reason: 'bridge_unavailable' };
    return { activated: 0, reason: 'handled_by_host' };
}

export async function init() {
    try {
        const g = (typeof globalThis !== 'undefined') ? globalThis : null;
        const es = g ? g.extension_settings : null;
        if (es && typeof es === 'object') {
            if (!es.vectors || typeof es.vectors !== 'object') es.vectors = {};
            const defaults = {
                source: 'transformers',
                enabled_chats: false,
                enabled_files: false,
                enabled_world_info: false,
                enabled_for_all: false,
                max_entries: 5,
                score_threshold: 0.25,
                chunk_size: 400,
                overlap_percent: 0,
                retrieve_context_percent: 100,
                force_chunk_delimiter: false,
            };
            for (const [k, v] of Object.entries(defaults)) {
                if (es.vectors[k] === undefined) es.vectors[k] = v;
            }
        }
    } catch (_e) { /* noop */ }
    return true;
}
