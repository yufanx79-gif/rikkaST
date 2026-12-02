import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import zlib from 'node:zlib';
import { pathToFileURL } from 'node:url';
import module from 'node:module';

const REPO_ROOT = process.cwd();
const ST_RUNTIME = path.join(REPO_ROOT, 'app/src/main/assets/st-runtime');
const ST_COMPAT = path.join(ST_RUNTIME, 'st-compat');
const VENDOR_LIB = path.join(ST_RUNTIME, 'vendor/lib');
const REFS_ST = path.resolve(REPO_ROOT, '../../refs/sillytavern/public');
const REFS_PLUGINS = process.env.RIKKAST_TEST_PLUGINS_DIR || path.resolve(REPO_ROOT, '../../refs/plugins');


if (typeof module.registerHooks === 'function') {
    module.registerHooks({
        resolve(specifier, context, nextResolve) {
            if (specifier.startsWith('/st-runtime/')) {
                const mapped = path.join(ST_RUNTIME, specifier.slice('/st-runtime/'.length));
                return { url: pathToFileURL(mapped).href, shortCircuit: true };
            }
            if (specifier.startsWith('/lib/')) {
                const mapped = path.join(VENDOR_LIB, specifier.slice('/lib/'.length));
                return { url: pathToFileURL(mapped).href, shortCircuit: true };
            }
            return nextResolve(specifier, context);
        },
    });
}

function importRuntime(relPath) {
    return import(pathToFileURL(path.join(ST_RUNTIME, relPath)).href);
}

function importCompat(relPath) {
    return import(pathToFileURL(path.join(ST_COMPAT, relPath)).href);
}

test('1. QuickReplyApi implements all 7 previously missing public methods with ST semantics', async () => {
    const { QuickReplyApi } = await importCompat('extensions/quick-reply/api/QuickReplyApi.js');
    const store = { isEnabled: true, sets: {}, globalSets: [], chatSets: [] };
    const api = new QuickReplyApi(store);

    const setA = await api.createSet('SetA');
    const setB = await api.createSet('SetB');
    const qr1 = api.createQuickReply('SetA', 'Greet', { message: '/echo hi', automationId: 'auto-1' });
    api.createQuickReply('SetA', 'DupAuto', { message: '/echo hi2', automationId: 'auto-1' });
    api.createQuickReply('SetB', 'Wave', { message: '/echo wave', automationId: 'auto-2' });

    // getSetByQr
    assert.equal(api.getSetByQr(qr1), setA);
    assert.equal(api.getSetByQr({ label: 'ghost' }), undefined);

    // toggleGlobalSet
    api.toggleGlobalSet('SetA', true);
    assert.deepEqual(api.listGlobalSets(), ['SetA']);
    api.toggleGlobalSet('SetA', true);
    assert.deepEqual(api.listGlobalSets(), []);
    assert.throws(() => api.toggleGlobalSet('NoSuchSet'), /No quick reply set/i);

    // toggleChatSet
    api.toggleChatSet('SetB', true);
    assert.deepEqual(api.listChatSets(), ['SetB']);
    api.toggleChatSet('SetB', true);
    assert.deepEqual(api.listChatSets(), []);
    assert.throws(() => api.toggleChatSet('NoSuchSet'), /No quick reply set/i);

    // createContextItem / deleteContextItem / clearContextMenu
    api.createContextItem('SetA', 'Greet', 'SetB', true);
    assert.equal(qr1.contextList.length, 1);
    assert.equal(qr1.contextList[0].set, 'SetB');
    assert.equal(qr1.contextList[0].isChained, true);

    assert.throws(() => api.createContextItem('SetA', 'MissingQR', 'SetB'), /No quick reply/i);
    assert.throws(() => api.createContextItem('SetA', 'Greet', 'MissingSet'), /No quick reply set/i);

    api.deleteContextItem('SetA', 'Greet', 'SetB');
    assert.equal(qr1.contextList.length, 0);

    api.createContextItem('SetA', 'Greet', 'SetB', false);
    api.createContextItem('SetA', 'Greet', 'SetA', true);
    assert.equal(qr1.contextList.length, 2);
    api.clearContextMenu('SetA', 'Greet');
    assert.equal(qr1.contextList.length, 0);

    // listAutomationIds (unique, non-empty strings)
    assert.deepEqual(api.listAutomationIds(), ['auto-1', 'auto-2']);
});

test('2. timestampToMoment parses Date, Unix ms, ISO-8601, ST meridiem strings and rejects invalid input', async () => {
    const { timestampToMoment } = await importCompat('utils.js');
    assert.equal(typeof timestampToMoment, 'function');

    const mIso = timestampToMoment('2026-11-28T14:05:09.000Z');
    assert.ok(mIso, 'timestampToMoment must not return null');
    assert.equal(mIso.isValid(), true);
    assert.equal(mIso.toISOString(), '2026-11-28T14:05:09.000Z');
    assert.equal(typeof mIso.format('YYYY-MM-DD'), 'string');
    assert.match(mIso.format('YYYY-MM-DD'), /^\d{4}-\d{2}-\d{2}$/);
    assert.equal(mIso.valueOf(), Date.parse('2026-11-28T14:05:09.000Z'));

    const mUnix = timestampToMoment(1700000000000);
    assert.equal(mUnix.isValid(), true);
    assert.equal(mUnix.valueOf(), 1700000000000);

    const mDate = timestampToMoment(new Date(2026, 10, 28, 9, 30, 15));
    assert.equal(mDate.isValid(), true);
    assert.equal(mDate.format('YYYY-MM-DD HH:mm:ss'), '2026-11-28 09:30:15');
    assert.equal(mDate.format('MMMM D, YYYY'), 'November 28, 2026');

    const mSt = timestampToMoment('November 28, 2026 3:45pm');
    assert.equal(mSt.isValid(), true);
    assert.equal(mSt.format('YYYY-MM-DD HH:mm'), '2026-11-28 15:45');

    const mInvalid = timestampToMoment('not-a-timestamp-at-all');
    assert.equal(mInvalid.isValid(), false);
    assert.equal(mInvalid.format('YYYY-MM-DD'), 'Invalid date');

    // Cache immutability: mutating locale on one returned wrapper must NOT pollute subsequent callers
    const mIso1 = timestampToMoment('2026-11-28T14:05:09.000Z');
    mIso1.locale('zh-cn');
    assert.equal(mIso1.locale(), 'zh-cn');
    const mIso2 = timestampToMoment('2026-11-28T14:05:09.000Z');
    assert.notEqual(mIso1, mIso2);
    assert.equal(mIso2.locale(), 'en');
});

test('3. st-compat/tags.js implements pure tag sorting, folder detection, and tag_map operations', async () => {
    const tagsMod = await importCompat('tags.js');

    // isBogusFolder
    assert.equal(tagsMod.isBogusFolder({ id: 't1', name: 'Normal', folder_type: 'NONE' }), false);
    assert.equal(tagsMod.isBogusFolder({ id: 't2', name: 'Open', folder_type: 'OPEN' }), true);
    assert.equal(tagsMod.isBogusFolder({ id: 't3', name: 'Closed', folder_type: 'CLOSED' }), true);
    assert.equal(tagsMod.isBogusFolder(null), false);

    // sortTags / compareTagsForSort
    const list = [
        { id: '2', name: 'Zeta', sort_order: 1 },
        { id: '1', name: 'alpha', sort_order: 2 },
        { id: '3', name: 'Beta' },
    ];
    const sortedManual = tagsMod.sortTags(list);
    assert.deepEqual(sortedManual.map((t) => t.name), ['Zeta', 'alpha', 'Beta']);

    // BY_ENTRIES via counts Map when power_user.tag_sort_mode is set
    const origST = globalThis.SillyTavern;
    globalThis.SillyTavern = {
        getContext: () => ({
            powerUserSettings: { tag_sort_mode: tagsMod.tag_sort_mode.BY_ENTRIES },
            characters: [],
        }),
    };
    try {
        const counts = new Map([['3', 10], ['1', 5], ['2', 1]]);
        const sortedEntries = tagsMod.sortTags(list, counts);
        assert.deepEqual(sortedEntries.map((t) => t.name), ['Beta', 'alpha', 'Zeta']);
    } finally {
        globalThis.SillyTavern = origST;
    }

    // renameTagKey & removeTagFromMap
    tagsMod.tag_map['char_old.png'] = ['tagA', 'tagB'];
    tagsMod.renameTagKey('char_old.png', 'char_new.png');
    assert.equal(tagsMod.tag_map['char_old.png'], undefined);
    assert.deepEqual(tagsMod.tag_map['char_new.png'], ['tagA', 'tagB']);

    assert.equal(tagsMod.removeTagFromMap('tagA', 'char_new.png'), true);
    assert.deepEqual(tagsMod.tag_map['char_new.png'], ['tagB']);
    assert.equal(tagsMod.removeTagFromMap('nonexistent', 'char_new.png'), false);
});

test('4. st-compat/extensions.js implements EMPTY_AUTHOR object, findExtension, getAuthorFromUrl, isOfficialExtension', async () => {
    const extMod = await importCompat('extensions.js');

    assert.equal(typeof extMod.EMPTY_AUTHOR, 'object');
    assert.equal(extMod.EMPTY_AUTHOR.name, '');
    assert.equal(extMod.EMPTY_AUTHOR.url, '');
    assert.equal(Object.isFrozen(extMod.EMPTY_AUTHOR), true);

    const ghAuthor = extMod.getAuthorFromUrl('https://github.com/SillyTavern/Extension-Test');
    assert.deepEqual(ghAuthor, { name: 'SillyTavern', url: 'https://github.com/SillyTavern' });

    const invalidAuthor = extMod.getAuthorFromUrl('not a url');
    assert.deepEqual(invalidAuthor, { name: '', url: '' });

    assert.equal(extMod.isOfficialExtension('https://github.com/SillyTavern/Extension-Memory'), true);
    assert.equal(extMod.isOfficialExtension('https://github.com/someone-else/plugin'), false);

    // findExtension
    extMod.extensionNames.splice(0, extMod.extensionNames.length, 'third-party/LittleWhiteBox', 'memory');
    const found = extMod.findExtension('littlewhitebox');
    assert.deepEqual(found, { name: 'third-party/LittleWhiteBox', enabled: true });
    assert.equal(extMod.findExtension('does-not-exist'), null);
});

test('5. ConnectionManagerRequestService supports real SSE streaming & returns AsyncGenerator factory', async () => {
    const { ConnectionManagerRequestService } = await importCompat('extensions/connection-manager/index.js');

    const origST = globalThis.SillyTavern;
    const origFetch = globalThis.fetch;

    const ssePayload = [
        'data: {"choices":[{"index":0,"delta":{"reasoning_content":"Think1 "}}]}\n\n',
        'data: {"choices":[{"index":0,"delta":{"content":"Hello"}}]}\n\n',
        'data: {"choices":[{"index":0,"delta":{"content":" world"}}]}\n\n',
        'data: [DONE]\n\n',
    ];
    const encoder = new TextEncoder();

    globalThis.SillyTavern = {
        getContext: () => ({
            extensionSettings: {
                connectionManager: {
                    selectedProfile: 'p1',
                    profiles: [{ id: 'p1', name: 'TestProfile', api: 'openai', model: 'gpt-4o' }],
                },
            },
            getRequestHeaders: () => ({ 'Content-Type': 'application/json' }),
        }),
    };
    globalThis.fetch = async (url, init) => {
        const body = JSON.parse(init.body);
        assert.equal(url, '/api/backends/chat-completions/generate');
        assert.equal(body.stream, true);
        const stream = new ReadableStream({
            start(controller) {
                for (const chunk of ssePayload) {
                    controller.enqueue(encoder.encode(chunk));
                }
                controller.close();
            },
        });
        return new Response(stream, { status: 200, headers: { 'Content-Type': 'text/event-stream' } });
    };

    try {
        const genFactory = await ConnectionManagerRequestService.sendRequest('p1', 'Hi', 128, { stream: true });
        assert.equal(typeof genFactory, 'function');
        const chunks = [];
        for await (const chunk of genFactory()) {
            chunks.push({ text: chunk.text, content: chunk.content, reasoning: chunk.state?.reasoning ?? chunk.reasoning });
        }
        assert.equal(chunks.length, 3);
        assert.equal(chunks[0].reasoning, 'Think1 ');
        assert.equal(chunks[1].text, 'Hello');
        assert.equal(chunks[2].text, 'Hello world');
        assert.equal(chunks[2].content, 'Hello world');

        // AbortError during streaming fetch must NOT be swallowed or retried via ctx.generateRaw
        let generateRawCalls = 0;
        globalThis.SillyTavern = {
            getContext: () => ({
                extensionSettings: {
                    connectionManager: {
                        selectedProfile: 'p1',
                        profiles: [{ id: 'p1', name: 'TestProfile', api: 'openai', model: 'gpt-4o' }],
                    },
                },
                getRequestHeaders: () => ({ 'Content-Type': 'application/json' }),
                generateRaw: async () => { generateRawCalls++; return 'should-not-run'; },
            }),
        };
        const ac = new AbortController();
        ac.abort();
        globalThis.fetch = async () => {
            const err = new Error('The operation was aborted');
            err.name = 'AbortError';
            throw err;
        };
        await assert.rejects(
            () => ConnectionManagerRequestService.sendRequest('p1', 'Hi', 128, { stream: true, signal: ac.signal }),
            (e) => e && e.name === 'AbortError'
        );
        assert.equal(generateRawCalls, 0, 'AbortError must NOT fall back to ctx.generateRaw');
    } finally {
        globalThis.SillyTavern = origST;
        globalThis.fetch = origFetch;
    }
});

test('6. vendor/lib/pdf.min.mjs extracts uncompressed, UTF-16BE Chinese, and FlateDecode PDFs for ST-iPhonie', async () => {
    const pdfPath = path.join(VENDOR_LIB, 'pdf.min.mjs');
    const workerPath = path.join(VENDOR_LIB, 'pdf.worker.min.mjs');
    assert.ok(fs.existsSync(pdfPath), 'vendor/lib/pdf.min.mjs must exist');
    assert.ok(fs.existsSync(workerPath), 'vendor/lib/pdf.worker.min.mjs must exist');

    const pdfjs = await import(pathToFileURL(pdfPath).href);
    assert.ok(pdfjs.GlobalWorkerOptions, 'GlobalWorkerOptions must be exported');
    assert.equal(typeof pdfjs.getDocument, 'function');

    // Build a real 2-page PDF: Page 1 uncompressed literal + UTF-16BE hex, Page 2 FlateDecode compressed
    const page1Stream = 'BT /F1 12 Tf (Hello \\(PDF\\)) Tj <FEFF4F60597D> Tj ET';
    const page2Raw = Buffer.from('BT /F1 12 Tf [(Compressed ) -10 (Text)] TJ ET', 'latin1');
    const page2Deflated = zlib.deflateSync(page2Raw);

    const pdfParts = [
        Buffer.from('%PDF-1.4\n', 'latin1'),
        Buffer.from(`1 0 obj << /Type /Page /Contents 2 0 R >> endobj\n`, 'latin1'),
        Buffer.from(`2 0 obj << /Length ${page1Stream.length} >>\nstream\n${page1Stream}\nendstream\nendobj\n`, 'latin1'),
        Buffer.from(`3 0 obj << /Type /Page /Contents 4 0 R >> endobj\n`, 'latin1'),
        Buffer.from(`4 0 obj << /Filter /FlateDecode /Length ${page2Deflated.length} >>\nstream\n`, 'latin1'),
        page2Deflated,
        Buffer.from('\nendstream\nendobj\n%%EOF\n', 'latin1'),
    ];
    const pdfBytes = Buffer.concat(pdfParts);

    const doc = await pdfjs.getDocument({ data: new Uint8Array(pdfBytes), isEvalSupported: false }).promise;
    assert.equal(doc.numPages, 2);

    const p1 = await doc.getPage(1);
    const c1 = await p1.getTextContent();
    const t1 = c1.items.map((it) => it.str).join('');
    assert.match(t1, /Hello \(PDF\)/);
    assert.match(t1, /你好/);

    const p2 = await doc.getPage(2);
    const c2 = await p2.getTextContent();
    const t2 = c2.items.map((it) => it.str).join('');
    assert.match(t2, /Compressed Text/);

    // page.cleanup() must exist for ST-iPhonie assistant-files.js:62
    assert.equal(typeof p1.cleanup, 'function');
    p1.cleanup();

    // End-to-end test against REAL ST-iPhonie assistant-files.js pdfText()
    const iphonieFilesPath = path.join(REFS_PLUGINS, 'ST-iPhonie-main/assistant-files.js');
    if (fs.existsSync(iphonieFilesPath)) {
        const { pdfText } = await import(pathToFileURL(iphonieFilesPath).href);
        const extracted = await pdfText(pdfBytes.buffer.slice(pdfBytes.byteOffset, pdfBytes.byteOffset + pdfBytes.byteLength), () => import(pathToFileURL(pdfPath).href));
        assert.match(extracted, /Hello \(PDF\)/);
        assert.match(extracted, /你好/);
        assert.match(extracted, /Compressed Text/);

        // Scanned / image-only PDF (no text operators) must yield clean Chinese error via ST-iPhonie limitText
        const scannedPdf = Buffer.from('%PDF-1.4\n1 0 obj << /Type /Page /Contents 2 0 R >> endobj\n2 0 obj << /Length 4 >>\nstream\nq Q\nendstream\nendobj\n%%EOF\n', 'latin1');
        await assert.rejects(
            () => pdfText(scannedPdf.buffer.slice(scannedPdf.byteOffset, scannedPdf.byteOffset + scannedPdf.byteLength), () => import(pathToFileURL(pdfPath).href)),
            /没有可提取的文字|扫描 PDF/
        );
    }

    // Encrypted PDF must throw clear Chinese error
    const encPdf = Buffer.from('%PDF-1.4\n1 0 obj << /Encrypt 2 0 R >> endobj\n%%EOF\n', 'latin1');
    await assert.rejects(
        () => pdfjs.getDocument({ data: new Uint8Array(encPdf), isEvalSupported: false }).promise,
        /加密/
    );
});

test('7. st-compat/extensions/vectors/index.js prefers non-blocking vectorOpAsync callback over sync vectorOp', async () => {
    const vectorsMod = await importCompat('extensions/vectors/index.js');
    const origWindow = globalThis.window;

    let asyncCalled = false;
    let syncCalled = false;

    globalThis.window = {
        RikkaBridge: {
            vectorOpAsync(reqId, op, payloadJson) {
                asyncCalled = true;
                const payload = JSON.parse(payloadJson);
                assert.equal(op, 'list');
                assert.equal(payload.collectionId, 'col-async');
                queueMicrotask(() => {
                    globalThis.window.__rikkaVectorCallback(reqId, JSON.stringify({ ok: true, data: [101, 202] }));
                });
            },
            vectorOp() {
                syncCalled = true;
                return JSON.stringify({ ok: true, data: [999] });
            },
        },
    };

    try {
        const hashes = await vectorsMod.getSavedHashes('col-async');
        assert.equal(asyncCalled, true, 'must call vectorOpAsync when available');
        assert.equal(syncCalled, false, 'must NOT block on sync vectorOp when vectorOpAsync exists');
        assert.deepEqual(hashes, [101, 202]);

        // When vectorOpAsync rejects (returns false), must fail fast without hanging 60s
        globalThis.window.RikkaBridge.vectorOpAsync = () => false;
        const t0 = Date.now();
        const rejectedHashes = await vectorsMod.getSavedHashes('col-rejected');
        assert.deepEqual(rejectedHashes, []);
        assert.ok(Date.now() - t0 < 500, 'rejected vectorOpAsync must settle immediately');
    } finally {
        globalThis.window = origWindow;
    }
});

test('8. runtime.js static contract: POPUP_RESULT on stCtx, sync renderExtensionTemplate, CMRS stream + handleDropdown fix, and 13 /api/* routes', () => {
    const rtSrc = fs.readFileSync(path.join(ST_RUNTIME, 'runtime.js'), 'utf8');

    // 1. stCtx includes POPUP_RESULT
    const stCtxMatch = rtSrc.match(/const stCtx\s*=\s*\{([\s\S]*?)\n\};/);
    assert.ok(stCtxMatch, 'stCtx object must exist');
    assert.match(stCtxMatch[1], /\bPOPUP_RESULT\b/, 'stCtx must expose POPUP_RESULT');

    // 2. stCtx.renderExtensionTemplate must call sync renderExtensionTemplate, NOT renderExtensionTemplateAsync
    assert.doesNotMatch(
        stCtxMatch[1],
        /renderExtensionTemplate\s*:\s*\([^)]*\)\s*=>\s*renderExtensionTemplateAsync\(/,
        'stCtx.renderExtensionTemplate must NOT delegate to renderExtensionTemplateAsync'
    );

    // 3. runtime.js CMRS sendRequest must NOT throw "stream:true 暂不支持"
    assert.doesNotMatch(rtSrc, /stream:true\s*暂不支持/, 'CMRS sendRequest must support stream:true');

    // 4. runtime.js handleDropdown must NOT call this.getProfile(id) inside DOM event listener
    assert.doesNotMatch(rtSrc, /profile\s*=\s*id\s*\?\s*this\.getProfile\(id\)/, 'handleDropdown must use ConnectionManagerRequestService.getProfile(id), not this.getProfile(id)');

    // 5. 13 high-frequency plugin /api/* routes intercepted
    const requiredApiRoutes = [
        '/api/backends/chat-completions/models',
        '/api/openai/models',
        '/api/chats/get',
        '/api/chats/save',
        '/api/chats/group/get',
        '/api/chats/group/save',
        '/api/groups/all',
        '/api/settings/get',
        '/api/worldinfo/get',
        '/api/extensions/version',
        '/api/users/me',
        '/api/secrets',
        '/api/tokenizers/claude/encode',
        '/api/tokenizers/openai/encode',
    ];
    for (const route of requiredApiRoutes) {
        assert.ok(rtSrc.includes(route), `runtime.js must intercept ${route}`);
    }
});

test('9. Upstream events.js 104 events exact parity & 5 real plugins manifest/lib smoke', async () => {
    const { event_types } = await importCompat('events.js');
    if (fs.existsSync(path.join(REFS_ST, 'scripts/events.js'))) {
        const upEvSrc = fs.readFileSync(path.join(REFS_ST, 'scripts/events.js'), 'utf8');
        const m = upEvSrc.match(/event_types\s*=\s*\{([\s\S]*?)\};/);
        const upMap = {};
        for (const line of m[1].split('\n')) {
            const km = line.match(/^\s*([A-Z0-9_]+)\s*:\s*['"]([^'"]+)['"]/);
            if (km) upMap[km[1]] = km[2];
        }
        assert.equal(Object.keys(upMap).length, 104);
        for (const [k, v] of Object.entries(upMap)) {
            assert.equal(event_types[k], v, `event_types.${k} mismatch`);
        }
    }

    if (fs.existsSync(REFS_PLUGINS)) {
        const plugins = [
            'JS-Slash-Runner-main',
            'LittleWhiteBox-3.1.7',
            'ST-Prompt-Template-1.16',
            'ST-iPhonie-main',
            'st-memory-enhancement-2.2.0',
        ];
        for (const p of plugins) {
            const manifest = JSON.parse(fs.readFileSync(path.join(REFS_PLUGINS, p, 'manifest.json'), 'utf8'));
            assert.ok(manifest.js, `${p} manifest.js required`);
        }
    }
});

test('10. Dynamic runtime.js boot: 146 getContext() keys, sync renderExtensionTemplate, real timestampToMoment, 13 /api/* routes & handleDropdown', async () => {
    const origSetInterval = globalThis.setInterval;
    const origSetTimeout = globalThis.setTimeout;
    const trackedIntervals = [];
    const trackedTimeouts = [];
    globalThis.setInterval = (fn, ms, ...args) => {
        const id = origSetInterval(fn, ms, ...args);
        if (id && typeof id.unref === 'function') id.unref();
        trackedIntervals.push(id);
        return id;
    };
    globalThis.setTimeout = (fn, ms, ...args) => {
        const id = origSetTimeout(fn, ms, ...args);
        if (id && typeof id.unref === 'function') id.unref();
        trackedTimeouts.push(id);
        return id;
    };

    const savedGlobals = {
        window: globalThis.window,
        self: globalThis.self,
        document: globalThis.document,
        localStorage: globalThis.localStorage,
        sessionStorage: globalThis.sessionStorage,
        location: globalThis.location,
        RikkaBridge: globalThis.RikkaBridge,
        fetch: globalThis.fetch,
        XMLHttpRequest: globalThis.XMLHttpRequest,
        MutationObserver: globalThis.MutationObserver,
        ResizeObserver: globalThis.ResizeObserver,
        CustomEvent: globalThis.CustomEvent,
    };

    const listeners = {};
    const makeEl = (tag) => {
        const el = {
            tagName: String(tag || 'DIV').toUpperCase(),
            value: '',
            textContent: '',
            innerHTML: '',
            style: {},
            dataset: {},
            children: [],
            _listeners: {},
            classList: { add() {}, remove() {}, toggle() {}, contains() { return false; } },
            setAttribute() {},
            getAttribute() { return null; },
            appendChild(child) { this.children.push(child); return child; },
            removeChild(child) {
                const idx = this.children.indexOf(child);
                if (idx >= 0) this.children.splice(idx, 1);
            },
            get firstChild() { return this.children[0] || null; },
            remove() {},
            addEventListener(ev, fn) { (this._listeners[ev] ||= []).push(fn); },
            removeEventListener() {},
            dispatchEvent(ev) {
                const list = this._listeners[ev.type] || [];
                for (const fn of list) fn.call(this, ev);
            },
            querySelector() { return null; },
            querySelectorAll() { return []; },
        };
        return el;
    };

    const selectEl = makeEl('select');
    let savedChatCalled = 0;
    const updatedChatPayloads = [];
    const replacedMsgVarsPayloads = [];
    const replacedChatVarsPayloads = [];
    let wiPromptBridgeRaw = JSON.stringify({
        worldInfoString: 'wi-str',
        anBefore: 'an-before-legacy',
        anAfter: '',
        outletEntries: [
            { outletName: 'OutA', content: 'line1' },
            { outletName: 'OutA', content: 'line2' },
            { name: 'OutB', content: 'onlyB' },
        ],
    });

    globalThis.localStorage = { _d: {}, getItem(k) { return this._d[k] ?? null; }, setItem(k, v) { this._d[k] = String(v); }, removeItem(k) { delete this._d[k]; } };
    globalThis.sessionStorage = { _d: {}, getItem(k) { return this._d[k] ?? null; }, setItem(k, v) { this._d[k] = String(v); }, removeItem(k) { delete this._d[k]; } };
    globalThis.location = { href: 'https://st.rikka.local/index.html', origin: 'https://st.rikka.local', pathname: '/index.html', search: '', hash: '' };
    globalThis.MutationObserver = class { observe() {} disconnect() {} };
    globalThis.ResizeObserver = class { observe() {} disconnect() {} };
    globalThis.CustomEvent = class CustomEvent { constructor(type, opts) { this.type = type; this.detail = opts?.detail; } };
    globalThis.XMLHttpRequest = class {
        open(_m, url) { this._url = url; }
        send() {
            this.status = 200;
            this.responseText = '<div>Hello {{user}}</div>';
        }
    };
    globalThis.document = {
        readyState: 'complete',
        head: makeEl('head'),
        body: makeEl('body'),
        documentElement: makeEl('html'),
        createElement: makeEl,
        createTextNode: (t) => ({ nodeType: 3, textContent: String(t) }),
        getElementById: () => null,
        querySelector: (sel) => (sel === '#cm_select' ? selectEl : null),
        querySelectorAll: () => [],
        addEventListener: () => {},
        removeEventListener: () => {},
        dispatchEvent: () => {},
    };
    globalThis.RikkaBridge = new Proxy({}, {
        get(_t, prop) {
            if (prop === 'getChatJson') return () => JSON.stringify([{ name: 'Bot', is_user: false, mes: 'hi' }]);
            if (prop === 'getCharacterJson') return () => JSON.stringify({ name: 'Bot' });
            if (prop === 'getCharactersJson') return () => '[]';
            if (prop === 'getSettingsJson') return () => JSON.stringify({ theme: 'dark' });
            if (prop === 'getChatMetadataJson') return () => '{}';
            if (prop === 'getChatCompletionSettingsJson') return () => '{}';
            if (prop === 'getGlobalVariableJson' || prop === 'getLocalVariableJson' || prop === 'getMessageVariablesJson') return () => '{}';
            if (prop === 'getThirdPartyExtensionsJson' || prop === 'getAllThirdPartyExtensionsJson') return () => '[]';
            if (prop === 'getThirdPartySettingsJson') return () => '{}';
            if (prop === 'getWorldNamesJson' || prop === 'getPersonasJson' || prop === 'getRegexScriptsJson' || prop === 'getTavernScriptsJson' || prop === 'getProxyPresetNamesJson') return () => '[]';
            if (prop === 'getModelListJson') return () => JSON.stringify([{ id: 'gpt-4o', name: 'GPT-4o' }]);
            if (prop === 'getConnectionProfilesJson') return () => JSON.stringify([{ id: 'prof-1', name: 'OpenAI Main', api: 'openai', model: 'gpt-4o' }]);
            if (prop === 'getLorebookJson') return (name) => JSON.stringify({ name, entries: { '0': { uid: 0, content: 'lore' } } });
            if (prop === 'saveChat') return () => { savedChatCalled++; return true; };
            if (prop === 'updateChatMessages') return (json) => { updatedChatPayloads.push(JSON.parse(json)); return true; };
            if (prop === 'replaceMessageVariables') return (json) => { replacedMsgVarsPayloads.push(JSON.parse(json)); return true; };
            if (prop === 'replaceChatVariables') return (json) => { replacedChatVarsPayloads.push(JSON.parse(json)); return true; };
            if (prop === 'getWorldInfoPrompt') return () => wiPromptBridgeRaw;
            if (prop === 'getActiveConversationId') return () => 'conv-dyn';
            if (prop === 'getVersion') return () => '2.5.16';
            if (prop === 'getTavernPresetJson') return () => '{}';
            if (prop === 'substituteParams') return (s) => String(s ?? '');
            return () => '';
        },
    });
    globalThis.window = globalThis;
    globalThis.self = globalThis;
    globalThis.addEventListener = (ev, fn) => { (listeners[ev] ||= []).push(fn); };
    globalThis.removeEventListener = () => {};
    globalThis.dispatchEvent = () => {};
    globalThis.fetch = async () => new Response('{"fallback":true}', { status: 200 });

    try {
        await importRuntime('runtime.js');
        const ctx = globalThis.SillyTavern.getContext();

        // 1. All 146 upstream st-context.js keys present on stCtx
        if (fs.existsSync(path.join(REFS_ST, 'scripts/st-context.js'))) {
            const stCtxSrc = fs.readFileSync(path.join(REFS_ST, 'scripts/st-context.js'), 'utf8');
            const m = stCtxSrc.match(/export function getContext\(\)\s*\{[\s\S]*?return\s*\{([\s\S]*?)\n\s*\};/);
            const bodyLines = m[1].split('\n');
            const indents = bodyLines.filter((l) => l.trim() && !l.trim().startsWith('/') && !l.trim().startsWith('*')).map((l) => l.length - l.trimStart().length);
            const minInd = Math.min(...indents);
            const stKeys = [];
            for (const line of bodyLines) {
                const t = line.trim();
                if (!t || t.startsWith('/') || t.startsWith('*')) continue;
                if (line.length - line.trimStart().length === minInd) {
                    const km = t.match(/^(?:get\s+|set\s+)?([A-Za-z_$][A-Za-z0-9_$]*)\s*[:(,]/);
                    if (km) stKeys.push(km[1]);
                }
            }
            const missing = [...new Set(stKeys)].filter((k) => !(k in ctx));
            assert.deepEqual(missing, [], `Missing st-context.js keys on stCtx: ${missing.join(', ')}`);
        }

        assert.equal(ctx.POPUP_RESULT.AFFIRMATIVE, 1);

        // 2. renderExtensionTemplate is synchronous (returns string, not Promise)
        const rendered = ctx.renderExtensionTemplate('third-party/demo', 'view', { user: 'Alice' });
        assert.equal(typeof rendered, 'string');
        assert.equal(rendered, '<div>Hello Alice</div>');

        // 3. timestampToMoment formats real timestamps
        const mObj = ctx.timestampToMoment('2026-11-28T10:00:00Z');
        assert.equal(mObj.isValid(), true);
        assert.match(mObj.format('YYYY-MM-DD'), /^\d{4}-\d{2}-\d{2}$/);

        // 4. Dynamic fetch interception for newly added /api/* endpoints
        const secResp = await globalThis.window.fetch('/api/secrets');
        assert.equal(secResp.status, 200);
        assert.deepEqual(await secResp.json(), {});

        const modelsResp = await globalThis.window.fetch('/api/backends/chat-completions/models');
        const modelsData = await modelsResp.json();
        assert.equal(modelsData.data[0].id, 'gpt-4o');

        const wiResp = await globalThis.window.fetch('/api/worldinfo/get', { method: 'POST', body: JSON.stringify({ name: 'book1' }) });
        const wiData = await wiResp.json();
        assert.equal(wiData.entries['0'].content, 'lore');

        // P1 #1: /api/chats/save & /api/chats/group/save must flush real push* persistence (not no-op RikkaBridge.saveChat)
        const saveBody = {
            chat: [
                { chat_metadata: { variables: { mood: 'happy' } } },
                { name: 'Bot', is_user: false, mes: 'hi updated by plugin', variables: [{ hp: 99 }] },
            ],
        };
        const saveResp = await globalThis.window.fetch('/api/chats/save', { method: 'POST', body: JSON.stringify(saveBody) });
        assert.equal(saveResp.status, 200);
        assert.deepEqual(await saveResp.json(), { ok: true, result: 'ok' });
        assert.equal(savedChatCalled, 0, '/api/chats/save must NOT rely on no-op RikkaBridge.saveChat()');
        assert.ok(updatedChatPayloads.length >= 1, '/api/chats/save must flush pushChatContent -> updateChatMessages');
        assert.equal(updatedChatPayloads.at(-1)[0].mes, 'hi updated by plugin');
        assert.ok(replacedMsgVarsPayloads.length >= 1, '/api/chats/save must flush pushMessageVars -> replaceMessageVariables');
        assert.equal(replacedMsgVarsPayloads.at(-1)[0][0].hp, 99);
        assert.ok(replacedChatVarsPayloads.length >= 1, '/api/chats/save must flush pushChatVars -> replaceChatVariables');
        assert.equal(replacedChatVarsPayloads.at(-1).mood, 'happy');

        const groupSaveResp = await globalThis.window.fetch('/api/chats/group/save', { method: 'POST', body: '{}' });
        assert.equal(groupSaveResp.status, 200);
        assert.deepEqual(await groupSaveResp.json(), { ok: true, result: 'ok' });

        // P1 #2: stMacroRegistry fallback must pass a non-empty string nonce to function macros
        const seenNonces = [];
        ctx.registerMacro('dim7NonceProbe', (nonce) => {
            seenNonces.push(nonce);
            return typeof nonce === 'string' && nonce.length > 0 ? `ok:${nonce}` : 'missing-nonce';
        });
        const subOut = ctx.substituteParams('A={{dim7NonceProbe}} B={{dim7NonceProbe}}');
        assert.equal(seenNonces.length, 2, 'dim7NonceProbe should be invoked twice');
        assert.equal(typeof seenNonces[0], 'string', 'nonce must be a string');
        assert.ok(seenNonces[0].length > 0, 'nonce must be non-empty');
        assert.equal(seenNonces[0], seenNonces[1], 'nonce must stay consistent within a single substituteParams call');
        assert.ok(!subOut.includes('missing-nonce'), 'substituteParams output must not have missing-nonce');
        ctx.unregisterMacro('dim7NonceProbe');

        // P1 #3: getContext().getWorldInfoPrompt must normalize anBefore/anAfter (arrays) & outletEntries (Record<string, string>)
        const wiPromptRes = await ctx.getWorldInfoPrompt([], 4096, true, {});
        assert.deepEqual(wiPromptRes.anBefore, ['an-before-legacy']);
        assert.deepEqual(wiPromptRes.anAfter, []);
        assert.deepEqual(wiPromptRes.outletEntries, { OutA: 'line1\nline2', OutB: 'onlyB' });
        wiPromptBridgeRaw = '';
        const wiPromptFallback = await ctx.getWorldInfoPrompt([], 4096, true, {});
        assert.deepEqual(wiPromptFallback.anBefore, []);
        assert.deepEqual(wiPromptFallback.anAfter, []);
        assert.deepEqual(wiPromptFallback.outletEntries, {});

        for (const ep of ['/api/tokenizers/claude/encode', '/api/tokenizers/openai/encode?model=gpt-4o-mini']) {
            const tokResp = await globalThis.window.fetch(ep, { method: 'POST', body: JSON.stringify({ text: 'Hello world 你好世界' }) });
            assert.equal(tokResp.status, 200, `${ep} must return 200`);
            const tokData = await tokResp.json();
            assert.ok(Number.isSafeInteger(tokData.count) && tokData.count > 0, `${ep} count must be positive safe integer`);
            assert.ok(Array.isArray(tokData.ids) && tokData.ids.length === tokData.count, `${ep} ids length must equal count`);
            assert.ok(tokData.ids.every((id) => Number.isSafeInteger(id) && id >= 0), `${ep} ids must all be non-negative safe integers`);
        }
        const emptyTokResp = await globalThis.window.fetch('/api/tokenizers/openai/encode', { method: 'POST', body: JSON.stringify({ text: '' }) });
        assert.deepEqual(await emptyTokResp.json(), { ids: [], count: 0 });

        // 4.5. RedTeam-12 runtime reachability: cold-start ctx.quickReplyApi must expose full QuickReplyApi parity (not truncated RikkaBuiltinQuickReplyApi)
        for (const m of ['getSetByQr', 'toggleGlobalSet', 'toggleChatSet', 'createContextItem', 'deleteContextItem', 'clearContextMenu', 'listAutomationIds']) {
            assert.equal(typeof ctx.quickReplyApi[m], 'function', `ctx.quickReplyApi.${m} must be reachable from runtime.js without manual quick-reply import`);
        }

        // 5. ConnectionManagerRequestService.handleDropdown fix: change event passes real profile, NOT undefined
        let changedProfile = null;
        let createdProfile = null;
        ctx.ConnectionManagerRequestService.handleDropdown(
            '#cm_select',
            'prof-1',
            (p) => { changedProfile = p; },
            (p) => { createdProfile = p; },
        );
        selectEl.value = 'prof-1';
        selectEl.dispatchEvent({ type: 'change' });
        assert.ok(changedProfile, 'handleDropdown onChange must receive real profile, not undefined');
        assert.equal(changedProfile.id, 'prof-1');

        await ctx.eventSource.emit(ctx.eventTypes.CONNECTION_PROFILE_CREATED, { id: 'prof-2', name: 'New' });
        assert.equal(createdProfile?.id, 'prof-2');
    } finally {
        for (const id of trackedIntervals) clearInterval(id);
        for (const id of trackedTimeouts) clearTimeout(id);
        globalThis.setInterval = origSetInterval;
        globalThis.setTimeout = origSetTimeout;
        for (const [k, v] of Object.entries(savedGlobals)) {
            if (v === undefined) delete globalThis[k];
            else globalThis[k] = v;
        }
    }
});

test('11. Regression: CMRS stream AbortError does not fall back to generateRaw & timestampToMoment cache is immutable', async () => {
    const { ConnectionManagerRequestService } = await importCompat('extensions/connection-manager/index.js');
    const { timestampToMoment } = await importCompat('utils.js');

    // A. AbortError must NOT be swallowed or re-trigger generateRaw
    const origST = globalThis.SillyTavern;
    const origFetch = globalThis.fetch;
    let generateRawCalled = 0;
    const ac = new AbortController();
    ac.abort();

    globalThis.SillyTavern = {
        getContext: () => ({
            extensionSettings: {
                connectionManager: {
                    selectedProfile: 'p1',
                    profiles: [{ id: 'p1', name: 'TestProfile', api: 'openai', model: 'gpt-4o' }],
                },
            },
            generateRaw: async () => {
                generateRawCalled++;
                return 'should-not-run';
            },
            getRequestHeaders: () => ({ 'Content-Type': 'application/json' }),
        }),
    };
    globalThis.fetch = async () => {
        const err = new Error('The operation was aborted.');
        err.name = 'AbortError';
        throw err;
    };

    try {
        await assert.rejects(
            () => ConnectionManagerRequestService.sendRequest('p1', 'Hi', 64, { stream: true, signal: ac.signal }),
            (err) => err && err.name === 'AbortError'
        );
        assert.equal(generateRawCalled, 0, 'generateRaw must NOT be called when fetch is aborted');
    } finally {
        globalThis.SillyTavern = origST;
        globalThis.fetch = origFetch;
    }

    // B. timestampToMoment must return isolated instances so .locale() mutation does not pollute cache
    const first = timestampToMoment('2026-11-28T14:05:09.000Z');
    first.locale('zh-cn');
    const second = timestampToMoment('2026-11-28T14:05:09.000Z');
    assert.notEqual(first, second, 'timestampToMoment must return a fresh wrapper instance on cache hit');
    assert.equal(first.locale(), 'zh-cn');
    assert.equal(second.locale(), 'en', 'cache hit must not inherit mutated locale from previous caller');
});
