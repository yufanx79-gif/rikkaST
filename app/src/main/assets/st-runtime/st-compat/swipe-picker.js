/**
 * rikkaST st-compat: swipe-picker.js
 * SillyTavern 1.19.0 swipe picker & jump-to-swipe parity.
 */

function getStContext() {
    return (typeof globalThis !== 'undefined' && globalThis.SillyTavern && typeof globalThis.SillyTavern.getContext === 'function')
        ? globalThis.SillyTavern.getContext()
        : {};
}

function getBridge() {
    if (typeof globalThis !== 'undefined') {
        if (globalThis.window && globalThis.window.RikkaBridge) return globalThis.window.RikkaBridge;
        if (globalThis.RikkaBridge) return globalThis.RikkaBridge;
    }
    return null;
}

export function canOpenSwipePickerForMessage(mesId) {
    const ctx = getStContext();
    const msg = Array.isArray(ctx.chat) ? ctx.chat[Number(mesId)] : null;
    if (!msg || !Array.isArray(msg.swipes)) return false;
    return Boolean(
        msg.swipes.length > 1 &&
        !msg.is_user &&
        !(msg.extra && msg.extra.isSmallSys) &&
        !(msg.extra && msg.extra.swipeable === false),
    );
}

export function canJumpToSwipeForMessage(mesId) {
    const ctx = getStContext();
    const idx = Number(mesId);
    if (!Number.isInteger(idx) || !canOpenSwipePickerForMessage(idx)) return false;
    if (typeof ctx.isSwipingAllowed === 'function' && !ctx.isSwipingAllowed()) return false;
    const msg = Array.isArray(ctx.chat) ? ctx.chat[idx] : null;
    if (typeof ctx.isMessageSwipeable === 'function') {
        return Boolean(ctx.isMessageSwipeable(idx, msg));
    }
    // 对齐 ST public/script.js:9196 isMessageSwipeable：仅最后一条消息可原地跳转 swipe，历史消息仅可打开选择器查看/分支
    return Array.isArray(ctx.chat) && idx === ctx.chat.length - 1;
}

export async function jumpToSwipe(mesId, swipeId) {
    const ctx = getStContext();
    const idx = Number(mesId);
    const target = Number(swipeId);
    if (!Number.isInteger(idx) || !Number.isInteger(target)) return false;
    const msg = Array.isArray(ctx.chat) ? ctx.chat[idx] : null;
    if (!msg || !Array.isArray(msg.swipes)) return false;
    if (target < 0 || target >= msg.swipes.length) return false;

    const bridge = getBridge();
    if (bridge && typeof bridge.selectMessageSwipe === 'function') {
        let accepted = false;
        try {
            accepted = Boolean(bridge.selectMessageSwipe(idx, target));
        } catch (_e) {
            accepted = false;
        }
        if (!accepted) return false;
        // 宿主已持久化并广播 MESSAGE_SWIPED：JS 侧仅同步本地快照，严禁二次 emit 造成双发
        msg.swipe_id = target;
        msg.mes = msg.swipes[target];
        return true;
    }

    // 无直连桥接时的纯 JS/Node 回落路径
    msg.swipe_id = target;
    msg.mes = msg.swipes[target];
    if (ctx.eventSource && typeof ctx.eventSource.emit === 'function') {
        const ev = (ctx.event_types && ctx.event_types.MESSAGE_SWIPED) || 'message_swiped';
        await ctx.eventSource.emit(ev, idx);
    }
    if (typeof ctx.saveChatConditional === 'function') {
        await ctx.saveChatConditional();
    } else if (typeof ctx.saveChat === 'function') {
        await ctx.saveChat();
    }
    return true;
}

export async function showSwipePicker(mesId) {
    if (!canOpenSwipePickerForMessage(mesId)) return null;
    const ctx = getStContext();
    const msg = ctx.chat[Number(mesId)];
    return {
        mesId: Number(mesId),
        currentSwipeId: Number(msg.swipe_id ?? 0),
        swipes: [...msg.swipes],
    };
}

export function initSwipePicker() {
    return true;
}
