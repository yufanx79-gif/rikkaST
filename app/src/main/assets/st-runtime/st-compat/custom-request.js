/**
 * rikkaST st-compat: custom-request.js
 * ============================================================
 * 对齐 SillyTavern `public/scripts/custom-request.js`，通过宿主 Chat Completions 桥接发送请求。
 */

const st = () => (typeof window !== 'undefined' && window.SillyTavern && window.SillyTavern.getContext ? window.SillyTavern.getContext() : {});

export class ChatCompletionService {
    static async presetToGeneratePayload(preset = {}, customParams = {}, overrides = {}) {
        const merged = Object.assign({}, preset, customParams, overrides);
        return {
            messages: Array.isArray(merged.messages) ? merged.messages : [],
            model: merged.model || 'unknown',
            temperature: Number(merged.temperature ?? merged.temp_openai ?? 1.0),
            frequency_penalty: Number(merged.frequency_penalty ?? merged.freq_pen_openai ?? 0.0),
            presence_penalty: Number(merged.presence_penalty ?? merged.pres_pen_openai ?? 0.0),
            top_p: Number(merged.top_p ?? merged.top_p_openai ?? 1.0),
            max_tokens: Number(merged.max_tokens ?? merged.openai_max_tokens ?? 1024),
            stream: Boolean(merged.stream ?? merged.stream_openai ?? false),
            chat_completion_source: merged.chat_completion_source || 'openai',
            ...customParams,
            ...overrides,
        };
    }

    static async sendRequest(payload = {}) {
        return ChatCompletionService.processRequest(payload);
    }

    static async processRequest(payload = {}, options = {}, extractData = true, signal = null) {
        const isStream = Boolean(payload && payload.stream);
        try {
            if (typeof window !== 'undefined' && typeof window.fetch === 'function') {
                try {
                    const resp = await window.fetch('/api/backends/chat-completions/generate', {
                        method: 'POST',
                        headers: { 'Content-Type': 'application/json', ...(options && options.headers ? options.headers : {}) },
                        body: JSON.stringify(payload || {}),
                        signal: signal || undefined,
                    });
                    if (resp && resp.ok) {
                        const ct = (resp.headers && resp.headers.get && resp.headers.get('content-type')) || '';
                        if (isStream || ct.includes('text/event-stream')) {
                            const rawText = await resp.text();
                            const chunks = [];
                            let full = '';
                            for (const line of rawText.split(/\r?\n/)) {
                                const trimmed = line.trim();
                                if (!trimmed.startsWith('data:')) continue;
                                const dataStr = trimmed.slice(5).trim();
                                if (!dataStr || dataStr === '[DONE]') continue;
                                try {
                                    const obj = JSON.parse(dataStr);
                                    const delta = obj?.choices?.[0]?.delta?.content ?? obj?.choices?.[0]?.message?.content ?? '';
                                    if (delta) full += delta;
                                    chunks.push({ text: full, delta, raw: obj });
                                } catch (_je) { /* skip malformed SSE line */ }
                            }
                            if (!extractData) {
                                return async function* () {
                                    for (const c of chunks) yield c;
                                };
                            }
                            return { choices: [{ message: { role: 'assistant', content: full } }] };
                        }
                        return await resp.json();
                    }
                } catch (_fetchErr) {
                    // Fallback to ctx.generateRaw below
                }
            }
            const ctx = st();
            if (ctx && typeof ctx.generateRaw === 'function') {
                const messages = Array.isArray(payload.messages) ? payload.messages : [];
                const prompt = messages.map((m) => (m && m.content) || '').join('\n');
                const text = String(await ctx.generateRaw({ prompt }) || '');
                if (isStream && !extractData) {
                    return async function* () {
                        yield { text, delta: text };
                    };
                }
                return { choices: [{ message: { role: 'assistant', content: text } }] };
            }
        } catch (_e) { /* noop */ }
        if (isStream && !extractData) {
            return async function* () {};
        }
        return { choices: [{ message: { role: 'assistant', content: '' } }] };
    }
}

// ---- [ST 1.19.0 Full Export Parity] ----
export class TextCompletionService { constructor(...args) { this._args = args; } }
