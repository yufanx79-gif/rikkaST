/**
 * rikkaST st-compat: extensions/connection-manager/index.js
 * SillyTavern 1.19.0 Connection Manager & ConnectionManagerRequestService parity (with real SSE streaming).
 */

function getStContext() {
    return (typeof globalThis !== 'undefined' && globalThis.SillyTavern && typeof globalThis.SillyTavern.getContext === 'function')
        ? globalThis.SillyTavern.getContext()
        : {};
}

function getConnectionManagerSettings() {
    const ctx = getStContext();
    const ext = ctx.extensionSettings || ctx.extension_settings || (typeof globalThis !== 'undefined' ? globalThis.extension_settings : null) || {};
    if (!ext.connectionManager) {
        ext.connectionManager = { selectedProfile: '', profiles: [] };
    }
    if (!Array.isArray(ext.connectionManager.profiles)) {
        ext.connectionManager.profiles = [];
    }
    return ext.connectionManager;
}

/**
 * Parse SSE ReadableStream from /api/backends/chat-completions/generate into ST streamData() async generator.
 * Yields `{ text, content, swipes, state: { reasoning, images, signature, toolSignatures }, reasoning }`.
 */
function createSseStreamGenerator(resp, signal) {
    return async function* streamData() {
        let text = '';
        const swipes = [];
        const state = { reasoning: '', images: [], signature: '', toolSignatures: {} };

        if (!resp.body || typeof resp.body.getReader !== 'function') {
            const raw = await resp.text();
            try {
                const parsed = JSON.parse(raw);
                const c = parsed?.choices?.[0]?.message?.content ?? parsed?.content ?? '';
                const r = parsed?.choices?.[0]?.message?.reasoning_content ?? parsed?.reasoning ?? '';
                text = String(c);
                state.reasoning = String(r);
                yield { text, content: text, swipes, state, reasoning: state.reasoning };
            } catch (_e) {
                text = String(raw || '');
                yield { text, content: text, swipes, state, reasoning: state.reasoning };
            }
            return;
        }

        const reader = resp.body.getReader();
        const decoder = new TextDecoder();
        let buffer = '';

        const processLine = (line) => {
            const trimmed = line.trim();
            if (!trimmed || !trimmed.startsWith('data:')) return null;
            const dataStr = trimmed.slice(5).trim();
            if (dataStr === '[DONE]') return 'DONE';
            let parsed;
            try { parsed = JSON.parse(dataStr); } catch (_e) { return null; }
            if (parsed?.error) {
                throw new Error(String(parsed.error?.message || parsed.error));
            }
            const choice = Array.isArray(parsed?.choices) ? parsed.choices[0] : null;
            const delta = choice?.delta || choice?.message || {};
            const deltaReasoning = typeof delta.reasoning_content === 'string'
                ? delta.reasoning_content
                : (typeof delta.reasoning === 'string' ? delta.reasoning : '');
            const deltaContent = typeof delta.content === 'string'
                ? delta.content
                : (typeof choice?.text === 'string' ? choice.text : '');

            if (deltaReasoning) state.reasoning += deltaReasoning;
            if (choice && typeof choice.index === 'number' && choice.index > 0) {
                const swipeIdx = choice.index - 1;
                swipes[swipeIdx] = (swipes[swipeIdx] || '') + deltaContent;
            } else if (deltaContent) {
                text += deltaContent;
            }
            if (!deltaReasoning && !deltaContent) return null;
            return { text, content: text, swipes: swipes.slice(), state: { ...state }, reasoning: state.reasoning };
        };

        try {
            while (true) {
                if (signal && signal.aborted) {
                    try { await reader.cancel(); } catch (_e) {}
                    return;
                }
                const { done, value } = await reader.read();
                if (done) break;
                buffer += decoder.decode(value, { stream: true });
                const lines = buffer.split(/\r?\n/);
                buffer = lines.pop() || '';
                for (const line of lines) {
                    const res = processLine(line);
                    if (res === 'DONE') return;
                    if (res) yield res;
                }
            }
            if (buffer.trim()) {
                const res = processLine(buffer);
                if (res && res !== 'DONE') yield res;
            }
        } finally {
            try { reader.releaseLock(); } catch (_e) {}
        }
    };
}

export function getProfiles() {
    return getConnectionManagerSettings().profiles;
}

export function getProfile(profileId) {
    if (!profileId) return null;
    return getProfiles().find((p) => p && (p.id === profileId || p.name === profileId)) || null;
}

export function getSelectedProfile() {
    const cm = getConnectionManagerSettings();
    return getProfile(cm.selectedProfile) || getProfiles()[0] || null;
}

export class ConnectionManagerRequestService {
    static _delegate() {
        const ctx = getStContext();
        const d = ctx.ConnectionManagerRequestService;
        return (d && d !== ConnectionManagerRequestService) ? d : null;
    }

    static getSupportedProfiles() {
        const d = this._delegate();
        if (d && typeof d.getSupportedProfiles === 'function') {
            try { return d.getSupportedProfiles(); } catch (_e) {}
        }
        return getProfiles().filter((p) => p && p.id && p.api);
    }

    static isProfileSupported(profileId) {
        const d = this._delegate();
        if (d && typeof d.isProfileSupported === 'function') {
            try { return Boolean(d.isProfileSupported(profileId)); } catch (_e) {}
        }
        const p = getProfile(profileId);
        return Boolean(p && p.api);
    }

    static validateProfile(profile) {
        const d = this._delegate();
        if (d && typeof d.validateProfile === 'function') {
            try { return d.validateProfile(profile); } catch (_e) {}
        }
        if (!profile || typeof profile !== 'object') {
            return { valid: false, error: 'Profile is required' };
        }
        if (!profile.id || !profile.api) {
            return { valid: false, error: 'Profile requires id and api' };
        }
        return { valid: true };
    }

    static handleDropdown(selector, initialProfileId, onChange, onCreate, onUpdate, onDelete) {
        const d = this._delegate();
        if (d && typeof d.handleDropdown === 'function') {
            return d.handleDropdown(selector, initialProfileId, onChange, onCreate, onUpdate, onDelete);
        }
        ConnectionManagerRequestService.__dropdownCallbacks = {
            selector, initialProfileId, onChange, onCreate, onUpdate, onDelete,
        };
        if (typeof onChange === 'function' && initialProfileId) {
            const profile = getProfile(initialProfileId);
            if (profile) {
                try { onChange(profile); } catch (_e) {}
            }
        }
    }

    static async sendRequest(profileId, prompt, maxTokens, custom = {}, overridePayload = {}) {
        const d = this._delegate();
        if (d && typeof d.sendRequest === 'function') {
            return await d.sendRequest(profileId, prompt, maxTokens, custom, overridePayload);
        }
        const profile = getProfile(profileId) || getSelectedProfile();
        if (!profile) {
            throw new Error(`Connection profile not found: ${profileId}`);
        }
        const ctx = getStContext();
        const messages = Array.isArray(prompt)
            ? prompt
            : [{ role: 'user', content: String(prompt ?? '') }];
        const isStream = Boolean(custom && custom.stream);
        const signal = custom && custom.signal ? custom.signal : undefined;

        // When streaming is requested, prefer fetch SSE channel so chunks stream incrementally;
        // if relative-URL fetch is unavailable (e.g., pure Node unit test with ctx.generateRaw), fall back cleanly.
        if (isStream && typeof fetch === 'function') {
            const headers = typeof ctx.getRequestHeaders === 'function'
                ? ctx.getRequestHeaders()
                : { 'Content-Type': 'application/json' };
            const body = {
                messages,
                max_tokens: Number(maxTokens) || 512,
                stream: true,
                model: profile.model || undefined,
                ...overridePayload,
            };
            let resp = null;
            let fetchUrlErr = null;
            try {
                resp = await fetch('/api/backends/chat-completions/generate', {
                    method: 'POST',
                    headers,
                    body: JSON.stringify(body),
                    signal,
                });
            } catch (err) {
                if ((signal && signal.aborted) || (err && err.name === 'AbortError')) {
                    throw err;
                }
                if (typeof ctx.generateRaw === 'function') {
                    fetchUrlErr = err;
                } else {
                    throw err;
                }
            }
            if (!fetchUrlErr && resp) {
                if (!resp.ok) {
                    throw new Error(`ConnectionManagerRequestService HTTP ${resp.status}`);
                }
                return createSseStreamGenerator(resp, signal);
            }
        }

        if (typeof ctx.generateRaw === 'function') {
            const flatPrompt = messages.map((m) => (typeof m === 'string' ? m : String(m?.content ?? ''))).join('\n');
            const text = await ctx.generateRaw({
                prompt: flatPrompt,
                maxContext: maxTokens,
                ...overridePayload,
            });
            if (isStream) {
                return async function* () {
                    const s = String(text ?? '');
                    yield { text: s, content: s, swipes: [], state: { reasoning: '', images: [], signature: '', toolSignatures: {} }, reasoning: '' };
                };
            }
            return { content: String(text ?? ''), reasoning: '' };
        }

        if (typeof fetch === 'function') {
            const headers = typeof ctx.getRequestHeaders === 'function'
                ? ctx.getRequestHeaders()
                : { 'Content-Type': 'application/json' };
            const body = {
                messages,
                max_tokens: Number(maxTokens) || 512,
                stream: false,
                model: profile.model || undefined,
                ...overridePayload,
            };
            const resp = await fetch('/api/backends/chat-completions/generate', {
                method: 'POST',
                headers,
                body: JSON.stringify(body),
                signal,
            });
            if (!resp.ok) {
                throw new Error(`ConnectionManagerRequestService HTTP ${resp.status}`);
            }
            const data = await resp.json();
            const content = data?.choices?.[0]?.message?.content ?? data?.content ?? '';
            const reasoning = data?.choices?.[0]?.message?.reasoning_content ?? data?.reasoning ?? '';
            return { content: String(content), reasoning: String(reasoning) };
        }
        throw new Error('No transport available for ConnectionManagerRequestService.sendRequest');
    }
}

export async function init() {
    const cm = getConnectionManagerSettings();
    return cm;
}

export default {
    init,
    getProfiles,
    getProfile,
    getSelectedProfile,
    ConnectionManagerRequestService,
};
