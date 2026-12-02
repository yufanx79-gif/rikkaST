import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import vm from 'node:vm';

/**
 * 内存模拟标准浏览器 localStorage + IndexedDB（含 databases() / objectStoreNames / openCursor() / keyPath / out-of-line key）。
 */
function createMockBrowserEnv() {
    const lsMap = new Map();
    const localStorage = {
        get length() { return lsMap.size; },
        key(i) { return Array.from(lsMap.keys())[i] ?? null; },
        getItem(k) { return lsMap.has(k) ? lsMap.get(k) : null; },
        setItem(k, v) { lsMap.set(String(k), String(v)); },
        clear() { lsMap.clear(); },
    };

    // dbName -> { version, stores: Map<storeName, { keyPath, autoIncrement, data: Map<key, value> }> }
    const dbRegistry = new Map();

    const indexedDB = {
        async databases() {
            return Array.from(dbRegistry.entries()).map(([name, d]) => ({ name, version: d.version }));
        },
        open(name, version) {
            const req = {};
            queueMicrotask(() => {
                let entry = dbRegistry.get(name);
                const isNew = !entry || (version && version > entry.version);
                if (!entry) {
                    entry = { version: version || 1, stores: new Map() };
                    dbRegistry.set(name, entry);
                } else if (version && version > entry.version) {
                    entry.version = version;
                }
                const dbHandle = {
                    name,
                    version: entry.version,
                    get objectStoreNames() {
                        const arr = Array.from(entry.stores.keys());
                        arr.contains = (s) => entry.stores.has(s);
                        return arr;
                    },
                    createObjectStore(storeName, opts = {}) {
                        const spec = {
                            keyPath: opts.keyPath ?? null,
                            autoIncrement: Boolean(opts.autoIncrement),
                            data: new Map(),
                        };
                        entry.stores.set(storeName, spec);
                        return spec;
                    },
                    transaction(storeNames, _mode) {
                        const tx = {};
                        tx.objectStore = (storeName) => {
                            const spec = entry.stores.get(storeName);
                            return {
                                keyPath: spec.keyPath,
                                autoIncrement: spec.autoIncrement,
                                put(value, explicitKey) {
                                    const k = spec.keyPath != null ? value[spec.keyPath] : explicitKey;
                                    spec.data.set(k, structuredClone(value));
                                },
                                openCursor() {
                                    const cReq = {};
                                    const entries = Array.from(spec.data.entries());
                                    let idx = 0;
                                    const step = () => {
                                        if (idx < entries.length) {
                                            const [key, value] = entries[idx++];
                                            const cursor = {
                                                key,
                                                value: structuredClone(value),
                                                continue() { queueMicrotask(step); },
                                            };
                                            cReq.result = cursor;
                                            cReq.onsuccess && cReq.onsuccess({ target: { result: cursor } });
                                        } else {
                                            cReq.result = null;
                                            cReq.onsuccess && cReq.onsuccess({ target: { result: null } });
                                        }
                                    };
                                    queueMicrotask(step);
                                    return cReq;
                                },
                            };
                        };
                        queueMicrotask(() => { tx.oncomplete && tx.oncomplete(); });
                        return tx;
                    },
                    close() {},
                };
                req.result = dbHandle;
                if (isNew && req.onupgradeneeded) {
                    req.onupgradeneeded({ target: { result: dbHandle } });
                }
                req.onsuccess && req.onsuccess({ target: { result: dbHandle } });
            });
            return req;
        },
        _clearAll() { dbRegistry.clear(); },
    };

    return { localStorage, indexedDB, dbRegistry };
}

test('Unit 4 C3: localStorage + IndexedDB (keyPath & out-of-line) round-trip export -> wipe -> restore', async () => {
    const scriptPath = path.resolve('app/src/main/assets/st-runtime/webview-storage-backup.js');
    const code = fs.readFileSync(scriptPath, 'utf8');

    const env = createMockBrowserEnv();
    const sandbox = {
        localStorage: env.localStorage,
        indexedDB: env.indexedDB,
        structuredClone,
        queueMicrotask,
        Promise,
        Date,
        JSON,
        Object,
        Array,
        Number,
        String,
        Boolean,
        Error,
    };
    sandbox.globalThis = sandbox;
    sandbox.window = sandbox;
    vm.runInNewContext(code, sandbox);

    // 1. 预置模拟 LittleWhiteBox / ST-iPhonie / JS-Slash-Runner 的 localStorage 与 2 个 IndexedDB 库
    env.localStorage.setItem('lwb_theme', 'dark');
    env.localStorage.setItem('js_slash_runner_state', JSON.stringify({ enabled: true, count: 3 }));

    await sandbox.__rikkaImportWebViewStorage({
        version: 1,
        localStorage: {},
        indexedDb: {
            LittleWhiteBoxDexie: {
                version: 2,
                stores: {
                    cards: {
                        keyPath: 'id',
                        autoIncrement: false,
                        records: [
                            { key: 'c1', value: { id: 'c1', title: '世界状态栏', hp: 100 } },
                            { key: 'c2', value: { id: 'c2', title: '好感度面板', affection: 88 } },
                        ],
                    },
                },
            },
            STiPhonieStore: {
                version: 1,
                stores: {
                    kv: {
                        keyPath: null,
                        autoIncrement: false,
                        records: [
                            { key: 'ringtone', value: 'chime.mp3' },
                            { key: 'contacts', value: ['Alice', 'Bob'] },
                        ],
                    },
                },
            },
        },
    });

    // 2. 执行真实导出
    const snapshot = await sandbox.__rikkaExportWebViewStorage();
    assert.equal(snapshot.localStorage.lwb_theme, 'dark');
    assert.equal(snapshot.indexedDb.LittleWhiteBoxDexie.version, 2);
    assert.equal(snapshot.indexedDb.LittleWhiteBoxDexie.stores.cards.records.length, 2);
    assert.equal(snapshot.indexedDb.STiPhonieStore.stores.kv.records.length, 2);

    // 3. 彻底清空存储模拟重装/恢复后空白 WebView
    env.localStorage.clear();
    env.indexedDB._clearAll();
    assert.equal(env.localStorage.length, 0);
    assert.equal((await env.indexedDB.databases()).length, 0);

    // 4. 执行启动前优先回放
    const stats = await sandbox.__rikkaImportWebViewStorage(snapshot);
    assert.equal(stats.localStorageKeys, 2);
    assert.equal(stats.indexedDbRecords, 4);

    // 5. 再次导出校验 100% 还原
    const reExported = await sandbox.__rikkaExportWebViewStorage();
    assert.deepEqual(reExported.localStorage, snapshot.localStorage);
    assert.deepEqual(reExported.indexedDb, snapshot.indexedDb);
});

test('Unit 4 C3: runtime.js awaits __rikkaWebViewStorageRestorePromise before loading third-party extensions', () => {
    const rt = fs.readFileSync(path.resolve('app/src/main/assets/st-runtime/runtime.js'), 'utf8');
    const awaitMatches = rt.match(/await\s+window\.__rikkaWebViewStorageRestorePromise/g) || [];
    assert.ok(awaitMatches.length >= 2, `Expected >=2 awaits before extension boot, got ${awaitMatches.length}`);
    const firstAwait = rt.indexOf('await window.__rikkaWebViewStorageRestorePromise');
    const firstLoad = rt.indexOf('await loadThirdPartyExtensions(false)');
    assert.ok(firstAwait > 0 && firstAwait < firstLoad, 'Must await storage restore before first loadThirdPartyExtensions');
});

test('Unit 4 C3: IndexedDB backup preserves secondary indexes and deletes stale DB before restore', async () => {
    const script = fs.readFileSync(path.resolve('app/src/main/assets/st-runtime/webview-storage-backup.js'), 'utf8');
    const deletedDbs = [];
    const createdIndexes = [];

    const mockStores = new Map();
    const makeStore = (name, keyPath, autoIncrement, initialIndexes = []) => {
        const records = new Map();
        const indexes = new Map();
        for (const ix of initialIndexes) indexes.set(ix.name, ix);
        return {
            name,
            keyPath,
            autoIncrement,
            get indexNames() { return Array.from(indexes.keys()); },
            index(ixName) { return indexes.get(ixName); },
            createIndex(ixName, ixKeyPath, opts = {}) {
                const def = { name: ixName, keyPath: ixKeyPath, unique: Boolean(opts.unique), multiEntry: Boolean(opts.multiEntry) };
                indexes.set(ixName, def);
                createdIndexes.push(def);
                return def;
            },
            put(val, key) {
                const k = keyPath != null ? val[keyPath] : key;
                records.set(k, val);
            },
            openCursor() {
                const req = {};
                const entries = Array.from(records.entries());
                let idx = 0;
                queueMicrotask(() => {
                    const step = () => {
                        if (idx < entries.length) {
                            const [k, v] = entries[idx++];
                            req.onsuccess && req.onsuccess({ target: { result: { key: k, value: v, continue: step } } });
                        } else {
                            req.onsuccess && req.onsuccess({ target: { result: null } });
                        }
                    };
                    step();
                });
                return req;
            },
            _indexes: indexes,
            _records: records,
        };
    };

    const seedStore = makeStore('messages', 'id', false, [
        { name: 'by_chat', keyPath: 'chatId', unique: false, multiEntry: false },
        { name: 'by_tags', keyPath: 'tags', unique: false, multiEntry: true },
    ]);
    seedStore.put({ id: 1, chatId: 'c1', tags: ['a', 'b'] });
    mockStores.set('DexieApp', { version: 3, stores: new Map([['messages', seedStore]]) });

    const makeDbHandle = (dbName) => {
        const entry = mockStores.get(dbName);
        return {
            name: dbName,
            version: entry.version,
            get objectStoreNames() {
                const arr = Array.from(entry.stores.keys());
                arr.contains = (n) => entry.stores.has(n);
                return arr;
            },
            createObjectStore(storeName, opts = {}) {
                const s = makeStore(storeName, opts.keyPath ?? null, Boolean(opts.autoIncrement), []);
                entry.stores.set(storeName, s);
                return s;
            },
            transaction(names, _mode) {
                const tx = {
                    objectStore(n) { return entry.stores.get(n); },
                    oncomplete: null,
                    onerror: null,
                };
                queueMicrotask(() => { tx.oncomplete && tx.oncomplete(); });
                return tx;
            },
            close() {},
        };
    };

    const idb = {
        async databases() {
            return Array.from(mockStores.entries()).map(([name, e]) => ({ name, version: e.version }));
        },
        deleteDatabase(dbName) {
            deletedDbs.push(dbName);
            mockStores.delete(dbName);
            const req = {};
            queueMicrotask(() => { req.onsuccess && req.onsuccess(); });
            return req;
        },
        open(dbName, version) {
            const req = {};
            queueMicrotask(() => {
                let upgraded = false;
                if (!mockStores.has(dbName)) {
                    mockStores.set(dbName, { version: version || 1, stores: new Map() });
                    upgraded = true;
                }
                const db = makeDbHandle(dbName);
                req.result = db;
                if (upgraded && req.onupgradeneeded) {
                    req.onupgradeneeded({ target: { result: db } });
                }
                req.onsuccess && req.onsuccess({ target: { result: db } });
            });
            return req;
        },
    };

    const sandbox = {
        window: null,
        localStorage: { length: 0, key: () => null, getItem: () => null, setItem: () => {} },
        indexedDB: idb,
        Date,
        Promise,
        Object,
        Array,
        JSON,
        Number,
        String,
        Boolean,
    };
    sandbox.window = sandbox;
    vm.runInNewContext(script, sandbox);

    const exported = await sandbox.__rikkaExportWebViewStorage();
    assert.equal(exported.indexedDb.DexieApp.stores.messages.indexes.length, 2);
    assert.equal(exported.indexedDb.DexieApp.stores.messages.indexes[0].name, 'by_chat');
    assert.equal(exported.indexedDb.DexieApp.stores.messages.indexes[1].multiEntry, true);

    await sandbox.__rikkaImportWebViewStorage(exported);
    assert.deepEqual(deletedDbs, ['DexieApp']);
    assert.equal(createdIndexes.length, 2);
    assert.equal(createdIndexes[0].name, 'by_chat');
    assert.equal(createdIndexes[1].name, 'by_tags');
    assert.equal(createdIndexes[1].multiEntry, true);
});

test('Unit 4 C3: two-phase peek -> import -> confirm deletes snapshot only on success and preserves on failure', async () => {
    const scriptPath = path.resolve('app/src/main/assets/st-runtime/webview-storage-backup.js');
    const code = fs.readFileSync(scriptPath, 'utf8');

    // Case 1: Success path -> peek called, import succeeds, confirm called once, consume NOT called
    const envOk = createMockBrowserEnv();
    const okSnapshot = JSON.stringify({
        version: 1,
        localStorage: { restored_key: 'ok_val' },
        indexedDb: {},
    });
    let peekCalls = 0;
    let confirmCalls = 0;
    let consumeCalls = 0;
    const sandboxOk = {
        localStorage: envOk.localStorage,
        indexedDB: envOk.indexedDB,
        RikkaBridge: {
            peekPendingWebViewStorageSnapshot: () => { peekCalls++; return okSnapshot; },
            confirmWebViewStorageSnapshotRestored: () => { confirmCalls++; return true; },
            consumePendingWebViewStorageSnapshot: () => { consumeCalls++; return okSnapshot; },
        },
        structuredClone, queueMicrotask, Promise, Date, JSON, Object, Array, Number, String, Boolean, Error,
    };
    sandboxOk.globalThis = sandboxOk;
    sandboxOk.window = sandboxOk;
    vm.runInNewContext(code, sandboxOk);
    const resOk = await sandboxOk.__rikkaWebViewStorageRestorePromise;

    assert.equal(peekCalls, 1, 'Should use peekPendingWebViewStorageSnapshot when available');
    assert.equal(consumeCalls, 0, 'Should NOT use destructive consume when two-phase bridge exists');
    assert.equal(confirmCalls, 1, 'Should confirm deletion after successful import');
    assert.equal(resOk.localStorageKeys, 1);
    assert.equal(envOk.localStorage.getItem('restored_key'), 'ok_val');

    // Case 2: Failure path (IndexedDB open fails) -> confirm MUST NOT be called so snapshot survives for retry
    let failConfirmCalls = 0;
    const failingIdb = {
        open() {
            const req = {};
            queueMicrotask(() => {
                req.error = new Error('Simulated IDB crash');
                req.onerror && req.onerror();
            });
            return req;
        },
    };
    const failSnapshot = JSON.stringify({
        version: 1,
        localStorage: {},
        indexedDb: {
            BrokenDb: { version: 1, stores: { kv: { keyPath: null, autoIncrement: false, records: [{ key: 'a', value: 1 }] } } },
        },
    });
    const sandboxFail = {
        localStorage: envOk.localStorage,
        indexedDB: failingIdb,
        RikkaBridge: {
            peekPendingWebViewStorageSnapshot: () => failSnapshot,
            confirmWebViewStorageSnapshotRestored: () => { failConfirmCalls++; return true; },
        },
        structuredClone, queueMicrotask, Promise, Date, JSON, Object, Array, Number, String, Boolean, Error,
    };
    sandboxFail.globalThis = sandboxFail;
    sandboxFail.window = sandboxFail;
    vm.runInNewContext(code, sandboxFail);
    const resFail = await sandboxFail.__rikkaWebViewStorageRestorePromise;

    assert.equal(resFail, null);
    assert.equal(failConfirmCalls, 0, 'Must NOT confirm/delete snapshot when IndexedDB restore throws');
});

test('Unit 4 C3: tx.onabort does not hang restore promise and preserves snapshot without confirming deletion', async () => {
    const scriptPath = path.resolve('app/src/main/assets/st-runtime/webview-storage-backup.js');
    const code = fs.readFileSync(scriptPath, 'utf8');

    let confirmCalls = 0;
    const abortingIdb = {
        open(_name, _version) {
            const req = {};
            queueMicrotask(() => {
                const db = {
                    objectStoreNames: Object.assign(['kv'], { contains: (n) => n === 'kv' }),
                    transaction() {
                        const tx = {
                            objectStore: () => ({ put() {} }),
                            oncomplete: null,
                            onerror: null,
                            onabort: null,
                        };
                        queueMicrotask(() => {
                            tx.error = new Error('Simulated QuotaExceeded abort');
                            tx.onabort && tx.onabort();
                        });
                        return tx;
                    },
                    close() {},
                };
                req.result = db;
                req.onsuccess && req.onsuccess({ target: { result: db } });
            });
            return req;
        },
    };
    const snap = JSON.stringify({
        version: 1,
        localStorage: {},
        indexedDb: {
            AbortDb: { version: 1, stores: { kv: { keyPath: null, autoIncrement: false, records: [{ key: 'k', value: 'v' }] } } },
        },
    });
    const sandbox = {
        localStorage: { length: 0, key: () => null, getItem: () => null, setItem: () => {}, clear: () => {} },
        indexedDB: abortingIdb,
        RikkaBridge: {
            peekPendingWebViewStorageSnapshot: () => snap,
            confirmWebViewStorageSnapshotRestored: () => { confirmCalls++; return true; },
        },
        structuredClone, queueMicrotask, Promise, Date, JSON, Object, Array, Number, String, Boolean, Error,
    };
    sandbox.globalThis = sandbox;
    sandbox.window = sandbox;
    vm.runInNewContext(code, sandbox);

    const res = await sandbox.__rikkaWebViewStorageRestorePromise;
    assert.equal(res, null, 'Aborted IDB tx must reject internally and resolve restore promise to null without hanging');
    assert.equal(confirmCalls, 0, 'Must NOT confirm/delete snapshot when IDB transaction aborts');
});

test('Unit 4 C3: total localStorage QuotaExceededError preserves snapshot without confirming deletion', async () => {
    const scriptPath = path.resolve('app/src/main/assets/st-runtime/webview-storage-backup.js');
    const code = fs.readFileSync(scriptPath, 'utf8');

    let confirmCalls = 0;
    const quotaLocalStorage = {
        length: 0,
        key: () => null,
        getItem: () => null,
        clear: () => {},
        setItem() { throw new Error('QuotaExceededError'); },
    };
    const snap = JSON.stringify({
        version: 1,
        localStorage: { k1: 'v1', k2: 'v2' },
        indexedDb: {},
    });
    const sandbox = {
        localStorage: quotaLocalStorage,
        indexedDB: null,
        RikkaBridge: {
            peekPendingWebViewStorageSnapshot: () => snap,
            confirmWebViewStorageSnapshotRestored: () => { confirmCalls++; return true; },
        },
        structuredClone, queueMicrotask, Promise, Date, JSON, Object, Array, Number, String, Boolean, Error,
    };
    sandbox.globalThis = sandbox;
    sandbox.window = sandbox;
    vm.runInNewContext(code, sandbox);

    const res = await sandbox.__rikkaWebViewStorageRestorePromise;
    assert.equal(res, null, 'Total localStorage write failure must abort restore');
    assert.equal(confirmCalls, 0, 'Must NOT confirm/delete snapshot when all localStorage writes fail');
});

test('Unit 4 C3: indexedDB openDb onblocked does not hang restore promise and preserves snapshot', async () => {
    const scriptPath = path.resolve('app/src/main/assets/st-runtime/webview-storage-backup.js');
    const code = fs.readFileSync(scriptPath, 'utf8');

    let confirmCalls = 0;
    const blockedIdb = {
        open(_name, _version) {
            const req = {};
            queueMicrotask(() => {
                req.onblocked && req.onblocked();
            });
            return req;
        },
    };
    const snap = JSON.stringify({
        version: 1,
        localStorage: {},
        indexedDb: {
            BlockedDb: { version: 1, stores: { kv: { keyPath: null, autoIncrement: false, records: [{ key: 'k', value: 'v' }] } } },
        },
    });
    const sandbox = {
        localStorage: { length: 0, key: () => null, getItem: () => null, setItem: () => {}, clear: () => {} },
        indexedDB: blockedIdb,
        RikkaBridge: {
            peekPendingWebViewStorageSnapshot: () => snap,
            confirmWebViewStorageSnapshotRestored: () => { confirmCalls++; return true; },
        },
        structuredClone, queueMicrotask, Promise, Date, JSON, Object, Array, Number, String, Boolean, Error,
    };
    sandbox.globalThis = sandbox;
    sandbox.window = sandbox;
    vm.runInNewContext(code, sandbox);

    const res = await sandbox.__rikkaWebViewStorageRestorePromise;
    assert.equal(res, null, 'Blocked IDB open must reject internally and resolve restore promise to null without hanging');
    assert.equal(confirmCalls, 0, 'Must NOT confirm/delete snapshot when IDB open is blocked');
});
