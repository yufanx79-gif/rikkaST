/**
 * rikkaST st-compat: group-chats.js
 * ============================================================
 * 模拟 SillyTavern `public/scripts/group-chats.js` 的导出面，
 * 并通过 `RikkaBridge.groupChatOp` 将写操作持久化回 Kotlin SettingsStore / ConversationRepository。
 */

const st = () => (typeof globalThis !== 'undefined' && globalThis.SillyTavern && globalThis.SillyTavern.getContext ? globalThis.SillyTavern.getContext() : {});

import { FilterHelper } from './filters.js';

export let selected_group = null;
export let groups = [];
export let is_group_generating = false;

function getGroupBridge() {
    if (typeof globalThis !== 'undefined' && globalThis.RikkaBridge && typeof globalThis.RikkaBridge.groupChatOp === 'function') {
        return globalThis.RikkaBridge.groupChatOp.bind(globalThis.RikkaBridge);
    }
    return null;
}

function invokeGroupBridge(op, payload) {
    const fn = getGroupBridge();
    if (!fn) return null;
    try {
        const raw = fn(String(op), JSON.stringify(payload ?? {}));
        if (typeof raw !== 'string' || !raw.trim()) return { ok: false, error: 'empty bridge response' };
        return JSON.parse(raw);
    } catch (err) {
        console.warn(`[group-chats.js] groupChatOp(${op}) failed:`, err);
        return { ok: false, error: String(err?.message || err) };
    }
}

function replaceArrayInPlace(target, nextItems) {
    if (!Array.isArray(target) || !Array.isArray(nextItems)) return;
    target.splice(0, target.length, ...nextItems);
}

function syncGroupsFromBridge() {
    const resp = invokeGroupBridge('list', {});
    if (resp && resp.ok === true && Array.isArray(resp.groups)) {
        const c = st();
        if (Array.isArray(c.groups)) {
            replaceArrayInPlace(c.groups, resp.groups);
            groups = c.groups;
        } else {
            replaceArrayInPlace(groups, resp.groups);
        }
    }
}

try {
    window.addEventListener('rikka-st-refresh', () => {
        try {
            const c = st();
            if (Array.isArray(c.groups)) groups = c.groups;
            if (c.selected_group !== undefined) selected_group = c.selected_group;
            if (typeof c.is_group_generating === 'boolean') is_group_generating = c.is_group_generating;
            syncGroupsFromBridge();
        } catch (_e) { /* noop */ }
    });
} catch (_e) { /* noop */ }

export function getGroups() {
    const c = st();
    if (Array.isArray(c.groups) && c.groups !== groups) {
        groups = c.groups;
    }
    return groups || [];
}

// ── [v202] getGroupMembers 必须【同步】返回数组 ──────────────
// 真机实证：ST-Prompt-Template dist/index.js 里是
//     for (const e of (0, v.getGroupMembers)()) { ... }
// 旧实现写成 `async`，调用得到 Promise → `Promise is not iterable`
// → `TypeError: (0 , v.getGroupMembers) is not a function or its return value is not iterable`
// （后者是 webpack 对迭代失败统一包装后的文案，极具误导性）。
// ST 原版就是同步返回数组，这里必须对齐。
export function getGroupMembers(groupId) {
    try {
        const c = st();
        const hasExplicitId = arguments.length > 0 && groupId !== undefined;
        const targetId = hasExplicitId ? groupId : (selected_group ?? c.selected_group ?? null);
        if (targetId !== null && targetId !== undefined) {
            const list = getGroups();
            const group = list.find((g) => g && String(g.id) === String(targetId));
            if (group && Array.isArray(group.members)) {
                const chars = Array.isArray(c.characters) ? c.characters : [];
                if (chars.length > 0) {
                    return group.members
                        .map((member) => chars.find((ch) => ch && (ch.avatar === member || String(ch.id) === String(member))))
                        .filter(Boolean);
                }
            }
            if (hasExplicitId) {
                return [];
            }
        }
        if (typeof c.getGroupMembers === 'function') {
            const r = c.getGroupMembers(targetId);
            if (Array.isArray(r)) return r;
        }
        if (Array.isArray(c.groupMembers)) return c.groupMembers;
    } catch (_e) { /* noop */ }
    return [];
}

async function emitGroupEvent(eventKey, fallbackName, payload) {
    const c = st();
    if (c.eventSource && typeof c.eventSource.emit === 'function') {
        const ev = (c.event_types && c.event_types[eventKey]) || fallbackName;
        if (payload !== undefined) {
            await c.eventSource.emit(ev, payload);
        } else {
            await c.eventSource.emit(ev);
        }
    }
}

export async function generateGroupWrapper(dryRun = false, type = 'normal', params = {}) {
    const c = st();
    const activeGroupId = selected_group ?? c.selected_group ?? null;
    let output = '';
    is_group_generating = true;
    try {
        await emitGroupEvent('GROUP_WRAPPER_STARTED', 'group_wrapper_started', {
            selected_group: activeGroupId,
            type,
        });
        if (typeof c.generateRaw === 'function') {
            output = String(await c.generateRaw({ prompt: String(params?.prompt ?? ''), ...(params || {}), dryRun, type }) ?? '');
        } else if (typeof globalThis !== 'undefined' && globalThis.RikkaBridge && typeof globalThis.RikkaBridge.generateQuiet === 'function') {
            output = String(globalThis.RikkaBridge.generateQuiet(String(params?.prompt ?? ''), Boolean(params?.raw), String(params?.systemPrompt ?? '')) ?? '');
        }
        return output;
    } finally {
        is_group_generating = false;
        await emitGroupEvent('GROUP_WRAPPER_FINISHED', 'group_wrapper_finished', {
            selected_group: activeGroupId,
            groupId: activeGroupId,
            output,
            dryRun,
            type,
        });
    }
}

// ── [batch16] saveGroupChat ─────────────────────────────────
// 依据：refdeps\st-memory-enhancement\core\manager.js:41-50 用 try/catch 包着调它；
// 但 import 期的缺名错误 try/catch 救不了 → 整条 ESM 图失败。
export async function saveGroupChat(groupId, shouldSave = true) {
    try {
        const c = (window.SillyTavern && window.SillyTavern.getContext) ? window.SillyTavern.getContext() : {};
        if (shouldSave && typeof c.saveChat === 'function') return await c.saveChat();
    } catch (err) {
        console.warn('[group-chats.js] saveGroupChat failed:', err);
    }
    return undefined;
}

// ── [v213] getGroupNames（ST group-chats.js:337）──────────
// JSR createGenerationParametersCompat.ts:74 动态 import 具名读取（fallback 路径）。
export function getGroupNames() {
    try {
        const src = st().groups;
        const list = Array.isArray(src) ? src : groups;
        const names = list
            .filter((g) => g && typeof g === "object" && g.name)
            .map((g) => String(g.name));
        return names;
    } catch (_e) { return []; }
}

function buildGroupPatchFromObject(groupObj) {
    const patch = {};
    if (!groupObj || typeof groupObj !== 'object') return patch;
    if (Object.prototype.hasOwnProperty.call(groupObj, 'name') && groupObj.name !== undefined) {
        patch.name = groupObj.name;
    }
    const pairs = [
        ['members', 'memberIds'],
        ['disabled_members', 'disabledMemberIds'],
        ['activation_strategy', 'activationStrategy'],
        ['generation_mode', 'generationMode'],
        ['allow_self_responses', 'allowSelfResponses'],
        ['auto_mode_delay', 'autoModeDelay'],
        ['auto_chat_rounds', 'autoChatRounds'],
    ];
    for (const [canonical, alias] of pairs) {
        if (Object.prototype.hasOwnProperty.call(groupObj, canonical) && groupObj[canonical] !== undefined) {
            patch[canonical] = groupObj[canonical];
        } else if (Object.prototype.hasOwnProperty.call(groupObj, alias) && groupObj[alias] !== undefined) {
            patch[canonical] = groupObj[alias];
        }
    }
    return patch;
}

// ---- [ST 1.19.0 Full Export Parity] ----
export const DEFAULT_AUTO_MODE_DELAY = 5;

export async function createNewGroupChat(groupId) {
    const list = getGroups();
    const found = list.find((g) => g && String(g.id) === String(groupId));
    const bridgeResp = invokeGroupBridge('createChat', { groupId: String(groupId ?? '') });
    if (bridgeResp !== null) {
        if (!bridgeResp.ok || !bridgeResp.chatId) return null;
        const chatId = String(bridgeResp.chatId);
        if (found) {
            if (bridgeResp.group && typeof bridgeResp.group === 'object') {
                Object.assign(found, bridgeResp.group);
            } else {
                if (!Array.isArray(found.chats)) found.chats = [];
                if (!found.chats.includes(chatId)) found.chats.push(chatId);
                found.chat_id = chatId;
            }
        } else if (bridgeResp.group && typeof bridgeResp.group === 'object') {
            list.push(bridgeResp.group);
        }
        await emitGroupEvent('GROUP_CHAT_CREATED', 'group_chat_created');
        return chatId;
    }
    if (!found) return null;
    const chatId = `group_${found.id}_${Date.now()}`;
    if (!Array.isArray(found.chats)) found.chats = [];
    found.chats.push(chatId);
    found.chat_id = chatId;
    await emitGroupEvent('GROUP_CHAT_CREATED', 'group_chat_created');
    return chatId;
}

export async function deleteGroup(groupId) {
    const list = getGroups();
    const idx = list.findIndex((g) => g && String(g.id) === String(groupId));
    const found = idx >= 0 ? list[idx] : null;
    const prevChats = found && Array.isArray(found.chats) ? [...found.chats] : [];
    const bridgeResp = invokeGroupBridge('delete', { groupId: String(groupId ?? '') });
    if (bridgeResp !== null) {
        if (!bridgeResp.ok) return false;
        if (idx >= 0) list.splice(idx, 1);
        const c = st();
        if (String(selected_group) === String(groupId)) selected_group = null;
        if (c && typeof c === 'object' && String(c.selected_group) === String(groupId)) c.selected_group = null;
        const chatIdsToEmit = Array.isArray(bridgeResp.deletedChatIds) ? bridgeResp.deletedChatIds : prevChats;
        if (c.eventSource && typeof c.eventSource.emit === 'function') {
            const ev = (c.event_types && c.event_types.GROUP_CHAT_DELETED) || 'group_chat_deleted';
            for (const cid of chatIdsToEmit) {
                await c.eventSource.emit(ev, cid);
            }
        }
        return true;
    }
    if (idx < 0) return false;
    list.splice(idx, 1);
    const c = st();
    if (String(selected_group) === String(groupId)) selected_group = null;
    if (c && typeof c === 'object' && String(c.selected_group) === String(groupId)) c.selected_group = null;
    if (c.eventSource && typeof c.eventSource.emit === 'function') {
        const ev = (c.event_types && c.event_types.GROUP_CHAT_DELETED) || 'group_chat_deleted';
        for (const cid of prevChats) {
            await c.eventSource.emit(ev, cid);
        }
    }
    return true;
}

export async function deleteGroupChat(..._args) { return null; }
export async function deleteGroupChatByName(..._args) { return null; }

export async function editGroup(groupId, propsOrImmediately, _reload = true) {
    const list = getGroups();
    const found = list.find((g) => g && String(g.id) === String(groupId));
    const isPatchObject = propsOrImmediately !== null && typeof propsOrImmediately === 'object' && !Array.isArray(propsOrImmediately);
    const patch = isPatchObject
        ? { ...propsOrImmediately }
        : (found ? buildGroupPatchFromObject(found) : null);
    if (!patch) return null;

    const bridgeResp = invokeGroupBridge('edit', { groupId: String(groupId ?? ''), patch });
    if (bridgeResp !== null) {
        if (!bridgeResp.ok) return null;
        if (found) {
            if (bridgeResp.group && typeof bridgeResp.group === 'object') {
                Object.assign(found, bridgeResp.group);
            } else {
                Object.assign(found, patch);
            }
            await emitGroupEvent('GROUP_UPDATED', 'group_updated');
            return found;
        }
        if (bridgeResp.group && typeof bridgeResp.group === 'object') {
            list.push(bridgeResp.group);
            await emitGroupEvent('GROUP_UPDATED', 'group_updated');
            return bridgeResp.group;
        }
        return null;
    }

    if (!found) return null;
    Object.assign(found, patch);
    await emitGroupEvent('GROUP_UPDATED', 'group_updated');
    return found;
}

export function findGroupMemberId(arg, full = false) {
    const query = arg?.toString()?.trim();
    if (!query) return undefined;
    const c = st();
    const activeGroupId = selected_group ?? c.selected_group ?? null;
    const group = getGroups().find((x) => x && String(x.id) === String(activeGroupId));
    if (!group || !Array.isArray(group.members)) return undefined;
    const chars = Array.isArray(c.characters) ? c.characters : [];
    const parsedIndex = Number.parseInt(query, 10);
    const isNumeric = !Number.isNaN(parsedIndex) && String(parsedIndex) === query;

    if (isNumeric) {
        if (parsedIndex < 0 || parsedIndex >= group.members.length) return undefined;
        const memberRef = group.members[parsedIndex];
        const chid = chars.findIndex((ch) => ch && (ch.avatar === memberRef || String(ch.id) === String(memberRef)));
        if (chid === -1) return undefined;
        const ch = chars[chid];
        return full ? { id: chid, index: parsedIndex, avatar: ch.avatar ?? memberRef, name: ch.name } : chid;
    }

    const qLower = query.toLowerCase();
    const candidates = group.members.map((memberRef) => {
        const chid = chars.findIndex((ch) => ch && (ch.avatar === memberRef || String(ch.id) === String(memberRef)));
        const ch = chid >= 0 ? chars[chid] : null;
        return { avatar: ch?.avatar ?? memberRef, name: ch?.name ?? '', index: chid };
    }).filter((item) => item.index >= 0);

    const exact = candidates.find(
        (item) => item.name.toLowerCase() === qLower || String(item.avatar).toLowerCase() === qLower,
    );
    const matched = exact || candidates.find(
        (item) => item.name.toLowerCase().includes(qLower) || String(item.avatar).toLowerCase().includes(qLower),
    );
    if (!matched) return undefined;
    return full ? { id: matched.index, ...matched } : matched.index;
}
export function getGroupAvatar(..._args) { return null; }
export function getGroupBlock(..._args) { return null; }
export function getGroupCharacterCards(..._args) { return null; }
export function getGroupCharacterCardsLazy(..._args) { return null; }
export async function getGroupChat(..._args) { return null; }
export function getGroupChatNames(..._args) { return null; }
export function getGroupDepthPrompts(..._args) { return null; }
export async function getGroupPastChats(groupId) {
    const c = st();
    const targetId = (arguments.length > 0 && groupId !== undefined) ? groupId : (selected_group ?? c.selected_group ?? null);
    const group = getGroups().find((x) => x && String(x.id) === String(targetId));
    return group && Array.isArray(group.chats) ? [...group.chats] : [];
}
export const groupCandidatesFilter = new FilterHelper(() => { /* 列表变化由宿主刷新 */ });
export const groupMembersFilter = new FilterHelper(() => { /* 列表变化由宿主刷新 */ });
export const group_activation_strategy = { NATURAL: 0, LIST: 1, MANUAL: 2, POOLED: 3 };
export let group_generation_id = null;
export const group_generation_mode = { SWAP: 0, APPEND: 1, APPEND_DISABLED: 2 };
export let hideMutedSprites = false;
export async function importGroupChat(..._args) { return null; }
export let is_group_automode_enabled = false;
export async function openGroupById(..._args) { return null; }
export async function openGroupChat(..._args) { return null; }
export let openGroupId = null;
export async function regenerateGroup(..._args) { return null; }
export async function renameGroupChat(..._args) { return null; }
export async function renameGroupMember(..._args) { return null; }
export function resetSelectedGroup() {
    selected_group = null;
    is_group_generating = false;
    try {
        const c = st();
        if (c && typeof c === 'object') {
            c.selected_group = null;
            c.is_group_generating = false;
        }
    } catch (_e) { /* noop */ }
}
export async function saveGroupBookmarkChat(..._args) { return null; }
export function select_group_chats(..._args) { return null; }
export async function unshallowGroupMembers(..._args) { return null; }
