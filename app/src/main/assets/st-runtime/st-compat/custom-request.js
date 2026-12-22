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

    static async sendRequest(payload = {}, extractData = true, signal = null) {
        return ChatCompletionService.processRequest(payload, {}, extractData, signal);
    }

    static async processRequest(payload = {}, options = {}, extractData = true, signal = null) {
        const isStream = Boolean(payload && payload.stream);
        const extractFromOpenAi = (data) => {
            if (!data || typeof data !== 'object') return { content: '', reasoning: '' };
            if (typeof data.content === 'string') {
                return { content: data.content, reasoning: typeof data.reasoning === 'string' ? data.reasoning : '' };
            }
            const choice = Array.isArray(data.choices) ? data.choices[0] : null;
            const msg = choice && choice.message ? choice.message : null;
            const content = msg && typeof msg.content === 'string'
                ? msg.content
                : (choice && typeof choice.text === 'string' ? choice.text : '');
            const reasoning = (msg && typeof msg.reasoning_content === 'string' ? msg.reasoning_content : '')
                || (msg && typeof msg.reasoning === 'string' ? msg.reasoning : '');
            return { content, reasoning };
        };
        try {
            if (typeof window !== 'undefined' && typeof window.fetch === 'function') {
                let gotHttpResponse = false;
                try {
                    const resp = await window.fetch('/api/backends/chat-completions/generate', {
                        method: 'POST',
                        headers: { 'Content-Type': 'application/json', ...(options && options.headers ? options.headers : {}) },
                        body: JSON.stringify(payload || {}),
                        signal: signal || undefined,
                    });
                    gotHttpResponse = Boolean(resp);
                    if (resp && resp.ok) {
                        const ct = (resp.headers && resp.headers.get && resp.headers.get('content-type')) || '';
                        if (isStream || ct.includes('text/event-stream')) {
                            const parseSseLine = (line, acc) => {
                                const trimmed = line.trim();
                                if (!trimmed.startsWith('data:')) return null;
                                const dataStr = trimmed.slice(5).trim();
                                if (!dataStr || dataStr === '[DONE]') return null;
                                try {
                                    const obj = JSON.parse(dataStr);
                                    const deltaObj = obj?.choices?.[0]?.delta || obj?.choices?.[0]?.message || {};
                                    const delta = deltaObj.content ?? '';
                                    const rDelta = deltaObj.reasoning_content ?? deltaObj.reasoning ?? '';
                                    if (delta) acc.full += delta;
                                    if (rDelta) acc.fullReasoning += rDelta;
                                    return { text: acc.full, delta, reasoning: acc.fullReasoning, state: { reasoning: acc.fullReasoning }, raw: obj };
                                } catch (_je) {
                                    return null;
                                }
                            };
                            if (!extractData || isStream) {
                                if (resp.body && typeof resp.body.getReader === 'function') {
                                    return async function* () {
                                        const reader = resp.body.getReader();
                                        const decoder = new TextDecoder();
                                        let buf = '';
                                        const acc = { full: '', fullReasoning: '' };
                                        try {
                                            while (true) {
                                                const { done, value } = await reader.read();
                                                if (done) break;
                                                buf += decoder.decode(value, { stream: true });
                                                const lines = buf.split(/\r?\n/);
                                                buf = lines.pop() ?? '';
                                                for (const line of lines) {
                                                    const chunk = parseSseLine(line, acc);
                                                    if (chunk) yield chunk;
                                                }
                                            }
                                            buf += decoder.decode();
                                            if (buf.trim()) {
                                                const tail = parseSseLine(buf, acc);
                                                if (tail) yield tail;
                                            }
                                        } finally {
                                            try { reader.releaseLock(); } catch (_rl) { /* noop */ }
                                        }
                                    };
                                }
                            }
                            const rawText = await resp.text();
                            const chunks = [];
                            const acc = { full: '', fullReasoning: '' };
                            for (const line of rawText.split(/\r?\n/)) {
                                const chunk = parseSseLine(line, acc);
                                if (chunk) chunks.push(chunk);
                            }
                            if (!extractData || isStream) {
                                return async function* () {
                                    for (const c of chunks) yield c;
                                };
                            }
                            return { content: acc.full, reasoning: acc.fullReasoning };
                        }
                        const data = await resp.json();
                        return extractData ? extractFromOpenAi(data) : data;
                    }
                    if (gotHttpResponse && resp && !resp.ok) {
                        const errText = await resp.text().catch(() => '');
                        throw new Error(`HTTP ${resp.status}: ${errText || resp.statusText || 'request failed'}`);
                    }
                } catch (_fetchErr) {
                    if ((signal && signal.aborted) || (_fetchErr && _fetchErr.name === 'AbortError')) throw _fetchErr;
                    if (gotHttpResponse) throw _fetchErr;
                    // Fallback to ctx.generateRaw only when fetch itself is unavailable/failed before HTTP response
                }
            }
            const ctx = st();
            if (ctx && typeof ctx.generateRaw === 'function') {
                const messages = Array.isArray(payload.messages) ? payload.messages : [];
                const text = String(await ctx.generateRaw({ prompt: messages }) || '');
                if (isStream) {
                    return async function* () {
                        yield { text, delta: text, reasoning: '', state: { reasoning: '' } };
                    };
                }
                return extractData
                    ? { content: text, reasoning: '' }
                    : { choices: [{ message: { role: 'assistant', content: text } }] };
            }
        } catch (_e) {
            if ((signal && signal.aborted) || (_e && _e.name === 'AbortError')) throw _e;
        }
        if (isStream) {
            return async function* () {};
        }
        return extractData
            ? { content: '', reasoning: '' }
            : { choices: [{ message: { role: 'assistant', content: '' } }] };
    }
}

// ---- [ST 1.19.0 Full Export Parity] ----
export class TextCompletionService { constructor(...args) { this._args = args; } }
