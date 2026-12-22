/**
 * Unit 4 (C3): WebView localStorage + IndexedDB 逻辑快照导出与启动前优先回放模块。
 *
 * - 绝不复制底层 LevelDB 锁文件，而是通过标准 Web Storage API 与 indexedDB.databases() +
 *   objectStoreNames + openCursor() 做完整逻辑级序列化与恢复；
 * - 同时兼容浏览器/Android WebView 与 Node.js ESM/CJS 闭环单元测试。
 */
(function (root) {
    function openDb(name, version, onUpgrade) {
        return new Promise((resolve, reject) => {
            const idb = root.indexedDB;
            if (!idb) return resolve(null);
            const req = version ? idb.open(name, version) : idb.open(name);
            if (onUpgrade) {
                req.onupgradeneeded = (ev) => {
                    try { onUpgrade(req.result, ev); } catch (e) { reject(e); }
                };
            }
            req.onsuccess = () => resolve(req.result);
            req.onerror = () => reject(req.error || new Error('indexedDB open failed: ' + name));
            req.onblocked = () => reject(new Error('indexedDB open blocked: ' + name));
        });
    }

    function dumpStore(db, storeName) {
        return new Promise((resolve, reject) => {
            const tx = db.transaction([storeName], 'readonly');
            const store = tx.objectStore(storeName);
            const records = [];
            const req = store.openCursor();
            req.onsuccess = (ev) => {
                const cursor = ev.target ? ev.target.result : req.result;
                if (cursor) {
                    records.push({ key: cursor.key, value: cursor.value });
                    cursor.continue();
                } else {
                    const indexes = [];
                    try {
                        for (const idxName of Array.from(store.indexNames || [])) {
                            const idx = store.index(idxName);
                            indexes.push({
                                name: idx.name,
                                keyPath: idx.keyPath,
                                unique: Boolean(idx.unique),
                                multiEntry: Boolean(idx.multiEntry),
                            });
                        }
                    } catch (_) {}
                    resolve({
                        keyPath: store.keyPath ?? null,
                        autoIncrement: Boolean(store.autoIncrement),
                        indexes,
                        records,
                    });
                }
            };
            req.onerror = () => reject(req.error || new Error('openCursor failed: ' + storeName));
        });
    }

    async function exportWebViewStorage() {
        const ls = {};
        try {
            const storage = root.localStorage;
            if (storage) {
                for (let i = 0; i < storage.length; i++) {
                    const k = storage.key(i);
                    if (k != null) ls[k] = storage.getItem(k) ?? '';
                }
            }
        } catch (_) {}

        const indexedDb = {};
        try {
            const idb = root.indexedDB;
            if (idb && typeof idb.databases === 'function') {
                const dbs = await idb.databases();
                for (const info of dbs || []) {
                    if (!info || !info.name) continue;
                    const db = await openDb(info.name, undefined, null);
                    if (!db) continue;
                    try {
                        const stores = {};
                        const names = Array.from(db.objectStoreNames || []);
                        for (const storeName of names) {
                            stores[storeName] = await dumpStore(db, storeName);
                        }
                        indexedDb[info.name] = {
                            version: db.version || info.version || 1,
                            stores,
                        };
                    } finally {
                        try { db.close(); } catch (_) {}
                    }
                }
            }
        } catch (_) {}

        return {
            version: 1,
            capturedAtEpochMs: Date.now(),
            localStorage: ls,
            indexedDb,
        };
    }

    async function importWebViewStorage(snapshot) {
        if (!snapshot || typeof snapshot !== 'object') return { localStorageKeys: 0, indexedDbRecords: 0 };
        let lsCount = 0;
        let idbCount = 0;

        if (snapshot.localStorage && root.localStorage) {
            const entries = Object.entries(snapshot.localStorage);
            if (entries.length > 0) {
                try { root.localStorage.clear(); } catch (_eClear) {}
            }
            let firstLsError = null;
            for (const [k, v] of entries) {
                try {
                    root.localStorage.setItem(k, String(v ?? ''));
                    lsCount++;
                } catch (e) {
                    if (!firstLsError) firstLsError = e;
                }
            }
            if (entries.length > 0 && lsCount === 0 && firstLsError) {
                throw firstLsError;
            }
        }

        const idbMap = snapshot.indexedDb;
        if (idbMap && typeof idbMap === 'object' && root.indexedDB) {
            for (const [dbName, dbSpec] of Object.entries(idbMap)) {
                if (!dbSpec || typeof dbSpec !== 'object' || !dbSpec.stores) continue;
                const version = Number(dbSpec.version) || 1;
                const stores = dbSpec.stores;
                if (typeof root.indexedDB.deleteDatabase === 'function') {
                    await new Promise((resolve) => {
                        try {
                            const delReq = root.indexedDB.deleteDatabase(dbName);
                            delReq.onsuccess = () => resolve();
                            delReq.onerror = () => resolve();
                            delReq.onblocked = () => resolve();
                        } catch (_) {
                            resolve();
                        }
                    });
                }
                const db = await openDb(dbName, version, (upgradeDb) => {
                    for (const [storeName, storeSpec] of Object.entries(stores)) {
                        let objStore = null;
                        if (!upgradeDb.objectStoreNames.contains(storeName)) {
                            const opts = {};
                            if (storeSpec.keyPath != null) opts.keyPath = storeSpec.keyPath;
                            if (storeSpec.autoIncrement) opts.autoIncrement = true;
                            objStore = upgradeDb.createObjectStore(storeName, opts);
                        } else if (upgradeDb.transaction) {
                            objStore = upgradeDb.transaction.objectStore(storeName);
                        }
                        if (objStore && Array.isArray(storeSpec.indexes)) {
                            for (const idxDef of storeSpec.indexes) {
                                if (idxDef && idxDef.name && (!objStore.indexNames || !Array.from(objStore.indexNames).includes(idxDef.name))) {
                                    try {
                                        objStore.createIndex(idxDef.name, idxDef.keyPath, {
                                            unique: Boolean(idxDef.unique),
                                            multiEntry: Boolean(idxDef.multiEntry),
                                        });
                                    } catch (_) {}
                                }
                            }
                        }
                    }
                });
                if (!db) continue;
                try {
                    const storeNames = Object.keys(stores).filter((n) => db.objectStoreNames.contains(n));
                    if (storeNames.length > 0) {
                        await new Promise((resolve, reject) => {
                            const tx = db.transaction(storeNames, 'readwrite');
                            for (const storeName of storeNames) {
                                const store = tx.objectStore(storeName);
                                const spec = stores[storeName];
                                for (const rec of (spec.records || [])) {
                                    if (spec.keyPath != null) {
                                        store.put(rec.value);
                                    } else {
                                        store.put(rec.value, rec.key);
                                    }
                                    idbCount++;
                                }
                            }
                            tx.oncomplete = () => resolve();
                            tx.onerror = () => reject(tx.error || new Error('idb restore tx error'));
                            tx.onabort = () => reject(tx.error || new Error('idb restore tx aborted'));
                        });
                    }
                } finally {
                    try { db.close(); } catch (_) {}
                }
            }
        }
        return { localStorageKeys: lsCount, indexedDbRecords: idbCount };
    }

    root.__rikkaExportWebViewStorage = exportWebViewStorage;
    root.__rikkaImportWebViewStorage = importWebViewStorage;

    // 供 Kotlin 侧 BackupManager 发起异步采集并经 @JavascriptInterface 原子回传
    root.__rikkaTriggerWebViewStorageCapture = function (requestId) {
        exportWebViewStorage()
            .then((snap) => {
                const payload = JSON.stringify(snap, (_k, v) => (typeof v === 'bigint' ? v.toString() : v));
                if (root.RikkaBridge && typeof root.RikkaBridge.onWebViewStorageSnapshot === 'function') {
                    root.RikkaBridge.onWebViewStorageSnapshot(String(requestId || ''), payload);
                }
            })
            .catch(() => {
                if (root.RikkaBridge && typeof root.RikkaBridge.onWebViewStorageSnapshot === 'function') {
                    root.RikkaBridge.onWebViewStorageSnapshot(String(requestId || ''), '');
                }
            });
    };

    // 启动前优先回放：两阶段确认删除（peek -> importWebViewStorage -> confirmRestored），
    // 导入中途失败或中断时保留快照供下次重启重试；旧桥环境优雅回退 consumePendingWebViewStorageSnapshot。
    root.__rikkaWebViewStorageRestorePromise = (async function () {
        try {
            if (root.__RIKKA_EXT_SETTINGS_MODE__) return null;
            const bridge = root.RikkaBridge;
            if (!bridge) return null;
            const hasTwoPhase =
                typeof bridge.peekPendingWebViewStorageSnapshot === 'function' &&
                typeof bridge.confirmWebViewStorageSnapshotRestored === 'function';
            const raw = hasTwoPhase
                ? bridge.peekPendingWebViewStorageSnapshot()
                : (typeof bridge.consumePendingWebViewStorageSnapshot === 'function'
                    ? bridge.consumePendingWebViewStorageSnapshot()
                    : '');
            if (raw && raw.length > 2) {
                let parsed;
                try {
                    parsed = JSON.parse(raw);
                } catch (_parseErr) {
                    // 损坏的不可解析 JSON 重试无意义，确认清理防永久残留
                    if (hasTwoPhase) {
                        try { bridge.confirmWebViewStorageSnapshotRestored(); } catch (_) {}
                    }
                    return null;
                }
                const stats = await importWebViewStorage(parsed);
                if (hasTwoPhase) {
                    try { bridge.confirmWebViewStorageSnapshotRestored(); } catch (_) {}
                }
                return stats;
            }
        } catch (_) {}
        return null;
    })();

    if (typeof module !== 'undefined' && module.exports) {
        module.exports = { exportWebViewStorage, importWebViewStorage };
    }
})(typeof globalThis !== 'undefined' ? globalThis : window);
