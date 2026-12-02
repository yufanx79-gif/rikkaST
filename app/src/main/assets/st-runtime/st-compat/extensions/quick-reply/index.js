/**
 * rikkaST st-compat: extensions/quick-reply/index.js
 * SillyTavern 1.19.0 full module & export parity.
 */
import { QuickReplyApi } from './api/QuickReplyApi.js';

export function debounceAsync(fn, delay = 0) {
    let timer = null;
    let pending = [];
    const wrapped = (...args) => new Promise((resolve, reject) => {
        pending.push({ resolve, reject });
        if (timer) clearTimeout(timer);
        timer = setTimeout(async () => {
            const batch = pending;
            pending = [];
            timer = null;
            try {
                const r = await fn(...args);
                for (const b of batch) b.resolve(r);
            } catch (e) {
                for (const b of batch) b.reject(e);
            }
        }, delay);
    });
    wrapped.cancel = () => { if (timer) clearTimeout(timer); timer = null; pending = []; };
    return wrapped;
}

const _QR_VERBOSE = false;
export const debug = (...msg) => { if (_QR_VERBOSE) try { console.debug('[QR2]', ...msg); } catch (_e) {} return null; };
export const log = (...msg) => { if (_QR_VERBOSE) try { console.log('[QR2]', ...msg); } catch (_e) {} return null; };
export const warn = (...msg) => { if (_QR_VERBOSE) try { console.warn('[QR2]', ...msg); } catch (_e) {} return null; };

export const quickReplyApi = new QuickReplyApi();
if (typeof globalThis !== 'undefined') {
    globalThis.__rikkaQuickReplyApi = quickReplyApi;
    globalThis.__rikkaQuickReplyApiClass = QuickReplyApi;
}

export async function init() {
    return quickReplyApi;
}

export { QuickReplyApi };
