/**
 * rikkaST st-compat: extensions/shared.js
 * SillyTavern 1.19.0 full module & export parity shim.
 */
class _FallbackConnectionManagerRequestService { constructor(...args) { this._args = args; } }
function _liveCmrs() {
    try {
        const ctx = typeof globalThis !== 'undefined' &&
            globalThis.SillyTavern &&
            typeof globalThis.SillyTavern.getContext === 'function'
            ? globalThis.SillyTavern.getContext()
            : null;
        return (ctx && ctx.ConnectionManagerRequestService) || null;
    } catch (_e) {
        return null;
    }
}
export const ConnectionManagerRequestService = new Proxy(_FallbackConnectionManagerRequestService, {
    get(target, prop, receiver) {
        const live = _liveCmrs();
        if (live && prop in live) {
            const val = live[prop];
            return typeof val === 'function' ? val.bind(live) : val;
        }
        return Reflect.get(target, prop, receiver);
    },
    has(target, prop) {
        const live = _liveCmrs();
        return Boolean((live && prop in live) || prop in target);
    },
    construct(target, args, newTarget) {
        const live = _liveCmrs();
        return live ? Reflect.construct(live, args) : Reflect.construct(target, args, newTarget);
    },
});
export async function countWebLlmTokens(..._args) { return null; }
export async function generateWebLlmChatPrompt(..._args) { return null; }
export async function getMultimodalCaption(..._args) { return null; }
export async function getWebLlmContextSize(..._args) { return null; }
export function isWebLlmSupported(..._args) { return null; }
