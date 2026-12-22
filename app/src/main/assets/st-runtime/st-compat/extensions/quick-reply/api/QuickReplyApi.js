/**
 * rikkaST st-compat: extensions/quick-reply/api/QuickReplyApi.js
 * SillyTavern 1.19.0 QuickReplyApi parity (sets, quick replies CRUD, context menu, automationIds & execution).
 */

function getStContext() {
    return (typeof globalThis !== 'undefined' && globalThis.SillyTavern && typeof globalThis.SillyTavern.getContext === 'function')
        ? globalThis.SillyTavern.getContext()
        : {};
}

export class QuickReplyApi {
    constructor(settings = null) {
        this._injectedSettings = settings;
        this._fallbackStore = {
            isEnabled: true,
            sets: {},
            globalSets: [],
            chatSets: [],
        };
    }

    _store() {
        if (this._injectedSettings) return this._injectedSettings;
        const ctx = getStContext();
        const ext = ctx.extensionSettings || ctx.extension_settings || null;
        if (ext) {
            if (!ext.quickReplyV2 || typeof ext.quickReplyV2 !== 'object') {
                ext.quickReplyV2 = { isEnabled: true, config: { setList: [] }, sets: {}, globalSets: [], chatSets: [] };
            }
            const qr = ext.quickReplyV2;
            if (!qr.config || typeof qr.config !== 'object') qr.config = { setList: [] };
            if (!Array.isArray(qr.config.setList)) qr.config.setList = [];
            if (!qr.sets || typeof qr.sets !== 'object') qr.sets = {};
            if (!Array.isArray(qr.globalSets)) qr.globalSets = [];
            if (!Array.isArray(qr.chatSets)) qr.chatSets = [];
            return qr;
        }
        return this._fallbackStore;
    }

    _save() {
        const ctx = getStContext();
        if (typeof ctx.saveSettingsDebounced === 'function') {
            try { ctx.saveSettingsDebounced(); } catch (_e) {}
        }
    }

    get isEnabled() {
        return this._store().isEnabled !== false;
    }

    listSets() {
        return Object.keys(this._store().sets);
    }

    listGlobalSets() {
        return [...this._store().globalSets];
    }

    listChatSets() {
        return [...this._store().chatSets];
    }

    getSetByName(name) {
        if (!name) return null;
        return this._store().sets[String(name)] || null;
    }

    /** 上游 QuickReplyApi.js:23 */
    getSetByQr(qr) {
        if (!qr) return undefined;
        const sets = Object.values(this._store().sets);
        return sets.find((set) => set && Array.isArray(set.qrList) && set.qrList.includes(qr));
    }

    async createSet(name, props = {}) {
        const key = String(name ?? '').trim();
        if (!key) throw new Error('QuickReply set name is required');
        const store = this._store();
        if (!store.sets[key]) {
            store.sets[key] = {
                version: 2,
                name: key,
                disableSend: Boolean(props.disableSend),
                placeBeforeInput: Boolean(props.placeBeforeInput),
                injectInput: Boolean(props.injectInput),
                color: props.color || 'rgba(0, 0, 0, 0)',
                onlyBorderColor: Boolean(props.onlyBorderColor),
                qrList: Array.isArray(props.qrList) ? [...props.qrList] : [],
            };
            this._save();
        }
        return store.sets[key];
    }

    async updateSet(name, props = {}) {
        const set = this.getSetByName(name);
        if (!set) throw new Error(`QuickReply set not found: ${name}`);
        Object.assign(set, props, { name: set.name });
        this._save();
        return set;
    }

    async deleteSet(name) {
        const key = String(name ?? '');
        const store = this._store();
        if (!(key in store.sets)) return false;
        delete store.sets[key];
        store.globalSets = store.globalSets.filter((s) => s !== key);
        store.chatSets = store.chatSets.filter((s) => s !== key);
        this._save();
        return true;
    }

    /** 上游 QuickReplyApi.js:93 */
    toggleGlobalSet(name, _isVisible = true) {
        const key = String(name ?? '');
        const set = this.getSetByName(key);
        if (!set) {
            throw new Error(`No quick reply set with name "${key}" found.`);
        }
        const store = this._store();
        if (store.globalSets.includes(key)) {
            store.globalSets = store.globalSets.filter((s) => s !== key);
        } else {
            store.globalSets.push(key);
        }
        this._save();
    }

    async addGlobalSet(name, _isVisible = true) {
        const key = String(name ?? '');
        const store = this._store();
        if (!store.globalSets.includes(key)) {
            store.globalSets.push(key);
            this._save();
        }
    }

    async removeGlobalSet(name) {
        const key = String(name ?? '');
        const store = this._store();
        store.globalSets = store.globalSets.filter((s) => s !== key);
        this._save();
    }

    /** 上游 QuickReplyApi.js:139 */
    toggleChatSet(name, _isVisible = true) {
        const key = String(name ?? '');
        const set = this.getSetByName(key);
        if (!set) {
            throw new Error(`No quick reply set with name "${key}" found.`);
        }
        const store = this._store();
        if (store.chatSets.includes(key)) {
            store.chatSets = store.chatSets.filter((s) => s !== key);
        } else {
            store.chatSets.push(key);
        }
        this._save();
    }

    async addChatSet(name, _isVisible = true) {
        const key = String(name ?? '');
        const store = this._store();
        if (!store.chatSets.includes(key)) {
            store.chatSets.push(key);
            this._save();
        }
    }

    async removeChatSet(name) {
        const key = String(name ?? '');
        const store = this._store();
        store.chatSets = store.chatSets.filter((s) => s !== key);
        this._save();
    }

    listQuickReplies(setName) {
        const set = this.getSetByName(setName);
        if (!set || !Array.isArray(set.qrList)) return [];
        return set.qrList.map((qr) => qr.label);
    }

    getQrByLabel(setName, label) {
        const set = this.getSetByName(setName);
        if (!set || !Array.isArray(set.qrList)) return null;
        return set.qrList.find((qr) => qr && qr.label === label) || null;
    }

    getQrByIndex(setName, index) {
        const set = this.getSetByName(setName);
        if (!set || !Array.isArray(set.qrList)) return null;
        return set.qrList[Number(index)] || null;
    }

    createQuickReply(setName, label, props = {}) {
        const set = this.getSetByName(setName);
        if (!set) throw new Error(`QuickReply set not found: ${setName}`);
        const nextId = set.qrList.reduce((m, q) => Math.max(m, Number(q?.id) || 0), 0) + 1;
        const qr = {
            id: nextId,
            label: String(label ?? ''),
            icon: props.icon || '',
            title: props.title || '',
            message: String(props.message ?? ''),
            isHidden: Boolean(props.isHidden),
            executeOnStartup: Boolean(props.executeOnStartup),
            executeOnUser: Boolean(props.executeOnUser),
            executeOnAi: Boolean(props.executeOnAi),
            executeOnChatChange: Boolean(props.executeOnChatChange),
            executeOnGroupMemberDraft: Boolean(props.executeOnGroupMemberDraft),
            executeOnNewChat: Boolean(props.executeOnNewChat),
            automationId: props.automationId || '',
            contextList: Array.isArray(props.contextList) ? [...props.contextList] : [],
            preventAutoExecute: props.preventAutoExecute !== false,
        };
        set.qrList.push(qr);
        this._save();
        return qr;
    }

    updateQuickReply(setName, label, props = {}) {
        const qr = this.getQrByLabel(setName, label);
        if (!qr) throw new Error(`QuickReply not found: ${setName}/${label}`);
        Object.assign(qr, props);
        this._save();
        return qr;
    }

    deleteQuickReply(setName, label) {
        const set = this.getSetByName(setName);
        if (!set || !Array.isArray(set.qrList)) return false;
        const before = set.qrList.length;
        set.qrList = set.qrList.filter((q) => q && q.label !== label);
        if (set.qrList.length !== before) {
            this._save();
            return true;
        }
        return false;
    }

    /** 上游 QuickReplyApi.js:324 */
    createContextItem(setName, label, contextSetName, isChained = false) {
        const qr = this.getQrByLabel(setName, label);
        const set = this.getSetByName(contextSetName);
        if (!qr) {
            throw new Error(`No quick reply with label "${label}" in set "${setName}" found.`);
        }
        if (!set) {
            throw new Error(`No quick reply set with name "${contextSetName}" found.`);
        }
        if (!Array.isArray(qr.contextList)) qr.contextList = [];
        const existing = qr.contextList.find((c) => c && c.set === set.name);
        if (existing) {
            existing.isChained = Boolean(isChained);
        } else {
            qr.contextList.push({ set: set.name, isChained: Boolean(isChained) });
        }
        this._save();
    }

    /** 上游 QuickReplyApi.js:346 */
    deleteContextItem(setName, label, contextSetName) {
        const qr = this.getQrByLabel(setName, label);
        const set = this.getSetByName(contextSetName);
        if (!qr) {
            throw new Error(`No quick reply with label "${label}" in set "${setName}" found.`);
        }
        if (!set) {
            throw new Error(`No quick reply set with name "${contextSetName}" found.`);
        }
        if (Array.isArray(qr.contextList)) {
            qr.contextList = qr.contextList.filter((c) => c && c.set !== set.name);
            this._save();
        }
    }

    /** 上游 QuickReplyApi.js:364 */
    clearContextMenu(setName, label) {
        const qr = this.getQrByLabel(setName, label);
        if (!qr) {
            throw new Error(`No quick reply with label "${label}" in set "${setName}" found.`);
        }
        qr.contextList = [];
        this._save();
    }

    /** 上游 QuickReplyApi.js:495 */
    listAutomationIds() {
        const seen = new Set();
        const result = [];
        for (const setName of this.listSets()) {
            const set = this.getSetByName(setName);
            if (!set || !Array.isArray(set.qrList)) continue;
            for (const qr of set.qrList) {
                const raw = qr && qr.automationId;
                if (raw) {
                    const id = String(raw);
                    if (!seen.has(id)) {
                        seen.add(id);
                        result.push(id);
                    }
                }
            }
        }
        return result;
    }

    async executeQuickReply(setName, label, options = {}) {
        const qr = this.getQrByLabel(setName, label);
        if (!qr) throw new Error(`QuickReply not found: ${setName}/${label}`);
        return await this._executeQrObject(qr, options);
    }

    async executeQuickReplyByIndex(setName, index, options = {}) {
        const qr = this.getQrByIndex(setName, index);
        if (!qr) throw new Error(`QuickReply not found at index ${index} in ${setName}`);
        return await this._executeQrObject(qr, options);
    }

    async _executeQrObject(qr, options = {}) {
        const ctx = getStContext();
        const cmd = String(qr.message ?? '');
        if (typeof ctx.executeSlashCommandsWithOptions === 'function') {
            return await ctx.executeSlashCommandsWithOptions(cmd, options);
        }
        if (typeof ctx.executeSlashCommands === 'function') {
            return await ctx.executeSlashCommands(cmd);
        }
        return { pipe: cmd };
    }
}

export default QuickReplyApi;
