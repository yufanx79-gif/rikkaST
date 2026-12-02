/**
 * rikkaST st-compat: bookmarks.js
 * ============================================================
 * 对齐 SillyTavern 1.19.0 `public/scripts/bookmarks.js`（740 行）。
 *
 * 真源契约（bookmarks.js:452-472, 187-301）：
 *  - `branchChat(mesId, {swipeId})` —— 从指定楼层创建分支会话并打开
 *  - `createBranch(mesId, {swipeId})` —— 只创建分支会话，返回新会话 id，并同步 extra.branches
 *  - `createNewBookmark(mesId, {forceName, title, swipeId})` —— 书签（检查点），优先走 createCheckpoint 并同步 extra.bookmark_link
 *  - `convertSoloToGroupChat()` —— 预留宿主桥接钩子（未接线时安全提示返回 null）
 *  - `updateBookmarkDisplay()` / `showBookmarksButtons()` / `initBookmarks()` —— UI no-op
 */

const st = () => (typeof window !== 'undefined' && window.SillyTavern && window.SillyTavern.getContext
    ? window.SillyTavern.getContext() : {});
const bridge = () => (typeof window !== 'undefined' ? window.RikkaBridge : null);

function callBridge(name, ...args) {
    try {
        const b = bridge();
        if (!b || typeof b[name] !== 'function') return undefined;
        return b[name](...args);
    } catch (_e) {
        return undefined;
    }
}

function parseBridgeId(raw) {
    if (typeof raw !== 'string') return null;
    const trimmed = raw.trim();
    if (!trimmed) return null;
    if (trimmed.startsWith('{') || trimmed.startsWith('[')) {
        try {
            const parsed = JSON.parse(trimmed);
            if (parsed && typeof parsed === 'object') {
                return parsed.ok && parsed.id ? String(parsed.id) : null;
            }
            return null;
        } catch (_e) {
            return null;
        }
    }
    return trimmed;
}

function toast(level, msg) {
    try {
        if (typeof window !== 'undefined' && window.toastr && typeof window.toastr[level] === 'function') {
            window.toastr[level](msg);
        }
    } catch (_e) { /* noop */ }
}

/**
 * 创建分支会话（ST `createBranch` 语义：只创建、不切换）。
 *
 * @param {number} mesId 楼层号
 * @param {{swipeId?: number|null}} [options]
 * @returns {Promise<string|null>} 新会话 id（对应 ST 的 fileName）
 */
function resolveValidatedSwipeId(swipeId, targetMsg) {
    if (swipeId === null || swipeId === undefined) return { ok: true, value: -1 };
    const parsedSwipe = Number(swipeId);
    const maxSwipes = Array.isArray(targetMsg?.swipes) ? targetMsg.swipes.length : null;
    if (!Number.isInteger(parsedSwipe) || parsedSwipe < 0 || (maxSwipes !== null && parsedSwipe >= maxSwipes)) {
        return { ok: false, value: -1 };
    }
    return { ok: true, value: parsedSwipe };
}

export async function createBranch(mesId, { swipeId = null } = {}) {
    const id = Number(mesId);
    const ctx = st();
    const hasChat = Array.isArray(ctx.chat) && ctx.chat.length > 0;
    if (!Number.isInteger(id) || id < 0 || (hasChat && id >= ctx.chat.length)) {
        toast('warning', '创建分支失败：楼层号无效');
        return null;
    }
    const targetMsg = hasChat ? ctx.chat[id] : null;
    const swipeCheck = resolveValidatedSwipeId(swipeId, targetMsg);
    if (!swipeCheck.ok) {
        toast('warning', '创建分支失败：Swipe 下标无效');
        return null;
    }
    const raw = callBridge('branchConversation', id, swipeCheck.value, '');
    const branchId = parseBridgeId(raw);
    if (!branchId) return null;

    try {
        const ctx = st();
        const msg = Array.isArray(ctx.chat) ? ctx.chat[id] : null;
        if (msg && typeof msg === 'object') {
            if (!msg.extra || typeof msg.extra !== 'object') msg.extra = {};
            if (!Array.isArray(msg.extra.branches)) msg.extra.branches = [];
            if (!msg.extra.branches.includes(branchId)) {
                msg.extra.branches.push(branchId);
            }
        }
    } catch (_e) { /* noop */ }

    return branchId;
}

/**
 * 从某楼层分叉并**切换过去**（ST `branchChat` 语义）。
 *
 * @param {number} mesId
 * @param {{swipeId?: number|null}} [options]
 * @returns {Promise<string|null>}
 */
export async function branchChat(mesId, { swipeId = null } = {}) {
    const newId = await createBranch(mesId, { swipeId });
    if (!newId) return null;
    // 切换会话：宿主侧负责导航（ST 是 openCharacterChat(fileName)）
    const ok = callBridge('openConversation', newId);
    if (ok === false) {
        toast('warning', '分支已创建，但切换失败');
    }
    return newId;
}

/**
 * 创建书签/检查点（对齐 ST `createNewBookmark(mesId, { forceName })`）。
 * 优先走宿主 `createCheckpoint(mesId, title)` 保留父子链接；未接线时回落 `branchConversation`。
 *
 * @param {number} mesId
 * @param {{swipeId?: number|null, forceName?: string|null, title?: string}} [options]
 * @returns {Promise<string|null>}
 */
export async function createNewBookmark(mesId, { swipeId = null, forceName = null, title = '' } = {}) {
    const id = Number(mesId);
    const ctx = st();
    const hasChat = Array.isArray(ctx.chat) && ctx.chat.length > 0;
    if (!Number.isInteger(id) || id < 0 || (hasChat && id >= ctx.chat.length)) return null;
    const targetMsg = hasChat ? ctx.chat[id] : null;
    const swipeCheck = resolveValidatedSwipeId(swipeId, targetMsg);
    if (!swipeCheck.ok) return null;
    const effectiveTitle = String(forceName != null ? forceName : (title || ''));
    let raw = callBridge('createCheckpoint', id, effectiveTitle);
    if (raw === undefined) {
        raw = callBridge('branchConversation', id, swipeCheck.value, effectiveTitle);
    }
    const checkpointId = parseBridgeId(raw);
    if (!checkpointId) return null;

    try {
        const ctx = st();
        const msg = Array.isArray(ctx.chat) ? ctx.chat[id] : null;
        if (msg && typeof msg === 'object') {
            if (!msg.extra || typeof msg.extra !== 'object') msg.extra = {};
            msg.extra.bookmark_link = checkpointId;
        }
    } catch (_e) { /* noop */ }

    return checkpointId;
}

/**
 * ST `updateBookmarkDisplay()`：刷新楼层上的书签按钮（宿主 Compose 渲染，no-op）。
 */
export function updateBookmarkDisplay() {
    // no-op by design
}

/**
 * ST `showBookmarksButtons()`：显示书签栏（宿主 Compose 渲染，no-op）。
 */
export function showBookmarksButtons() {
    // no-op by design
}

/**
 * ST `initBookmarks()`：初始化（斜杠命令由 Kotlin StSlashExecutor 注册，no-op）。
 */
export function initBookmarks() {
    // no-op by design
}

/**
 * ST `convertSoloToGroupChat()`：把单聊转成群聊。
 * 预留宿主可选桥接钩子 `RikkaBridge.convertSoloToGroupChat`；未接线时安全提示返回 null。
 */
export async function convertSoloToGroupChat(..._args) {
    const raw = callBridge('convertSoloToGroupChat');
    if (raw !== undefined) {
        return parseBridgeId(raw);
    }
    toast('info', '当前版本暂不支持把单聊转为群聊');
    return null;
}
