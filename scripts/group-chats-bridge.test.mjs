import test from 'node:test';
import assert from 'node:assert/strict';
import path from 'node:path';
import { pathToFileURL } from 'node:url';

const compatPath = path.resolve(
    path.dirname(new URL(import.meta.url).pathname),
    '../app/src/main/assets/st-runtime/st-compat/group-chats.js',
);

function setupMockEnv(initialGroups, bridgeImpl) {
    const events = [];
    const listeners = new Map();
    const sharedGroups = initialGroups.map((g) => ({ ...g, chats: [...(g.chats || [])] }));
    const ctx = {
        groups: sharedGroups,
        selected_group: sharedGroups[0]?.id ?? null,
        is_group_generating: false,
        event_types: {
            GROUP_WRAPPER_FINISHED: 'group_wrapper_finished',
            GROUP_CHAT_DELETED: 'group_chat_deleted',
        },
        eventSource: {
            async emit(event, payload) {
                events.push({ event, payload });
            },
        },
        saveChat: async () => true,
    };

    globalThis.window = {
        SillyTavern: { getContext: () => ctx },
        addEventListener(type, fn) {
            if (!listeners.has(type)) listeners.set(type, []);
            listeners.get(type).push(fn);
        },
        dispatchEvent(type) {
            for (const fn of listeners.get(type) || []) fn();
        },
    };
    globalThis.SillyTavern = globalThis.window.SillyTavern;
    globalThis.RikkaBridge = {
        groupChatOp: bridgeImpl,
    };

    return { ctx, events, sharedGroups, dispatchRefresh: () => globalThis.window.dispatchEvent('rikka-st-refresh') };
}

test('rikka-st-refresh syncs groups list from Kotlin in-place without breaking reference identity', async () => {
    const env = setupMockEnv(
        [],
        (op) => {
            if (op === 'list') {
                return JSON.stringify({
                    ok: true,
                    groups: [{ id: 'g-sync', name: 'Synced Party', members: ['a-1'], chats: ['c-0'], chat_id: 'c-0' }],
                });
            }
            return JSON.stringify({ ok: false, error: 'unexpected op' });
        },
    );

    const mod = await import(`${pathToFileURL(compatPath).href}?t=${Date.now()}_0`);
    env.dispatchRefresh();
    assert.equal(mod.getGroups(), env.sharedGroups);
    assert.equal(env.sharedGroups.length, 1);
    assert.equal(env.sharedGroups[0].id, 'g-sync');
    assert.deepEqual(mod.getGroupNames(), ['Synced Party']);
});

test('createNewGroupChat persists via RikkaBridge.groupChatOp and preserves live groups reference', async () => {
    const writeCalls = [];
    const env = setupMockEnv(
        [{ id: 'g-1', name: 'Tavern Party', members: ['a-1'], chats: ['chat-old'], chat_id: 'chat-old' }],
        (op, payloadJson) => {
            if (op === 'list') {
                return JSON.stringify({ ok: true, groups: env.sharedGroups });
            }
            writeCalls.push({ op, payload: JSON.parse(payloadJson) });
            if (op === 'createChat') {
                return JSON.stringify({
                    ok: true,
                    chatId: 'conv-new-123',
                    group: {
                        id: 'g-1',
                        name: 'Tavern Party',
                        members: ['a-1'],
                        chats: ['chat-old', 'conv-new-123'],
                        chat_id: 'conv-new-123',
                    },
                });
            }
            return JSON.stringify({ ok: false, error: 'unexpected op' });
        },
    );

    const mod = await import(`${pathToFileURL(compatPath).href}?t=${Date.now()}_1`);
    env.dispatchRefresh();
    const groupsRefBefore = mod.getGroups();
    assert.equal(groupsRefBefore, env.sharedGroups, 'groups must keep live reference identity');

    const chatId = await mod.createNewGroupChat('g-1');
    assert.equal(chatId, 'conv-new-123');
    assert.equal(writeCalls.length, 1);
    assert.equal(writeCalls[0].op, 'createChat');
    assert.equal(writeCalls[0].payload.groupId, 'g-1');
    assert.equal(mod.getGroups(), env.sharedGroups, 'groups reference must remain stable after createNewGroupChat');
    assert.equal(env.sharedGroups[0].chat_id, 'conv-new-123');
    assert.ok(env.sharedGroups[0].chats.includes('conv-new-123'));
});

test('createNewGroupChat returns null and does not mutate local state when Kotlin bridge rejects', async () => {
    const env = setupMockEnv(
        [{ id: 'g-1', name: 'Tavern Party', members: ['a-1'], chats: ['chat-old'], chat_id: 'chat-old' }],
        (op) => {
            if (op === 'list') return JSON.stringify({ ok: true, groups: env.sharedGroups });
            return JSON.stringify({ ok: false, error: 'group not found' });
        },
    );

    const mod = await import(`${pathToFileURL(compatPath).href}?t=${Date.now()}_2`);
    env.dispatchRefresh();

    const chatId = await mod.createNewGroupChat('g-1');
    assert.equal(chatId, null);
    assert.equal(env.sharedGroups[0].chat_id, 'chat-old');
    assert.deepEqual(env.sharedGroups[0].chats, ['chat-old']);
});

test('editGroup supports both rikkaST props patch and upstream ST (id, immediately, reload) signature', async () => {
    const writeCalls = [];
    const env = setupMockEnv(
        [{ id: 'g-1', name: 'Old Name', members: ['a-1'], allow_self_responses: false, auto_mode_delay: 5 }],
        (op, payloadJson) => {
            if (op === 'list') return JSON.stringify({ ok: true, groups: env.sharedGroups });
            const payload = JSON.parse(payloadJson);
            writeCalls.push({ op, payload });
            if (op === 'edit') {
                return JSON.stringify({
                    ok: true,
                    group: {
                        id: 'g-1',
                        name: payload.patch.name ?? 'Old Name',
                        members: ['a-1'],
                        allow_self_responses: payload.patch.allow_self_responses ?? false,
                        auto_mode_delay: payload.patch.auto_mode_delay ?? 5,
                    },
                });
            }
            return JSON.stringify({ ok: false, error: 'unexpected op' });
        },
    );

    const mod = await import(`${pathToFileURL(compatPath).href}?t=${Date.now()}_3`);
    env.dispatchRefresh();

    // 1. rikkaST patch object signature
    const updated1 = await mod.editGroup('g-1', { name: 'New Name', auto_mode_delay: 10 });
    assert.equal(updated1?.name, 'New Name');
    assert.equal(writeCalls[0].op, 'edit');
    assert.equal(writeCalls[0].payload.groupId, 'g-1');
    assert.equal(writeCalls[0].payload.patch.name, 'New Name');
    assert.equal(writeCalls[0].payload.patch.auto_mode_delay, 10);

    // 2. Upstream ST signature: mutate group object then editGroup(id, true, false)
    env.sharedGroups[0].name = 'ST Native Name';
    env.sharedGroups[0].allow_self_responses = true;
    const updated2 = await mod.editGroup('g-1', true, false);
    assert.equal(updated2?.name, 'ST Native Name');
    assert.equal(writeCalls.length, 2);
    assert.equal(writeCalls[1].op, 'edit');
    assert.equal(writeCalls[1].payload.patch.name, 'ST Native Name');
    assert.equal(writeCalls[1].payload.patch.allow_self_responses, true);

    // 3. Single-arg ST signature editGroup(id) must read mutated group fields (not empty {})
    env.sharedGroups[0].auto_mode_delay = 15;
    env.sharedGroups[0].autoModeDelay = 5; // stale camelCase alias must not shadow canonical snake_case
    const updated3 = await mod.editGroup('g-1');
    assert.equal(updated3?.auto_mode_delay, 15);
    assert.equal(writeCalls.length, 3);
    assert.equal(writeCalls[2].payload.patch.auto_mode_delay, 15);
    assert.equal(writeCalls[2].payload.patch.autoModeDelay, undefined);
});

test('editGroup returns null and leaves local group intact when Kotlin bridge rejects or throws', async () => {
    const env = setupMockEnv(
        [{ id: 'g-1', name: 'Safe Name', members: ['a-1'], auto_mode_delay: 5 }],
        (op) => {
            if (op === 'list') return JSON.stringify({ ok: true, groups: env.sharedGroups });
            throw new Error('bridge unavailable');
        },
    );

    const mod = await import(`${pathToFileURL(compatPath).href}?t=${Date.now()}_3b`);
    env.dispatchRefresh();

    const updated = await mod.editGroup('g-1', { name: '   ' });
    assert.equal(updated, null);
    assert.equal(env.sharedGroups[0].name, 'Safe Name');
});

test('deleteGroup persists via RikkaBridge.groupChatOp, clears selected_group, and emits GROUP_CHAT_DELETED', async () => {
    const writeCalls = [];
    const env = setupMockEnv(
        [{ id: 'g-1', name: 'To Delete', members: ['a-1'], chats: ['c-1', 'c-2'], chat_id: 'c-2' }],
        (op, payloadJson) => {
            if (op === 'list') return JSON.stringify({ ok: true, groups: env.sharedGroups });
            writeCalls.push({ op, payload: JSON.parse(payloadJson) });
            if (op === 'delete') {
                return JSON.stringify({ ok: true, deletedId: 'g-1', deletedChatIds: ['c-1', 'c-2'] });
            }
            return JSON.stringify({ ok: false, error: 'unexpected op' });
        },
    );

    const mod = await import(`${pathToFileURL(compatPath).href}?t=${Date.now()}_4`);
    env.dispatchRefresh();

    const deleted = await mod.deleteGroup('g-1');
    assert.equal(deleted, true);
    assert.equal(writeCalls.length, 1);
    assert.equal(writeCalls[0].op, 'delete');
    assert.equal(writeCalls[0].payload.groupId, 'g-1');
    assert.equal(env.sharedGroups.length, 0, 'must mutate live groups array in-place');
    assert.equal(mod.selected_group, null);
    assert.deepEqual(
        env.events.filter((e) => e.event === 'group_chat_deleted').map((e) => e.payload),
        ['c-1', 'c-2'],
    );
});

test('deleteGroup returns false without mutating local state or emitting events when Kotlin bridge rejects', async () => {
    const env = setupMockEnv(
        [{ id: 'g-1', name: 'Keep Me', members: ['a-1'], chats: ['c-1'], chat_id: 'c-1' }],
        (op) => {
            if (op === 'list') return JSON.stringify({ ok: true, groups: env.sharedGroups });
            return JSON.stringify({ ok: false, error: 'group not found' });
        },
    );

    const mod = await import(`${pathToFileURL(compatPath).href}?t=${Date.now()}_5`);
    env.dispatchRefresh();

    const deleted = await mod.deleteGroup('g-1');
    assert.equal(deleted, false);
    assert.equal(env.sharedGroups.length, 1);
    assert.equal(mod.selected_group, 'g-1');
    assert.equal(env.events.length, 0);
});

test('generateGroupWrapper emits GROUP_WRAPPER_STARTED and GROUP_WRAPPER_FINISHED with selected_group and type (ST group-chats.js:1049,1088 / LittleWhiteBox)', async () => {
    const env = setupMockEnv(
        [{ id: 'g-wrap', name: 'Wrap Party', members: ['a.png'], chats: ['c-w'] }],
        () => JSON.stringify({ ok: false }),
    );
    env.ctx.event_types.GROUP_WRAPPER_STARTED = 'group_wrapper_started';
    env.ctx.generateRaw = async ({ prompt }) => `reply:${prompt}`;

    const mod = await import(`${pathToFileURL(compatPath).href}?t=${Date.now()}_wrap_ev`);
    env.dispatchRefresh();

    const out = await mod.generateGroupWrapper(false, 'normal', { prompt: 'hello' });
    assert.equal(out, 'reply:hello');
    assert.equal(mod.is_group_generating, false);
    assert.equal(env.events.length, 2);
    assert.equal(env.events[0].event, 'group_wrapper_started');
    assert.equal(env.events[0].payload.selected_group, 'g-wrap');
    assert.equal(env.events[0].payload.type, 'normal');
    assert.equal(env.events[1].event, 'group_wrapper_finished');
    assert.equal(env.events[1].payload.selected_group, 'g-wrap');
    assert.equal(env.events[1].payload.groupId, 'g-wrap');
    assert.equal(env.events[1].payload.type, 'normal');
    assert.equal(env.events[1].payload.output, 'reply:hello');
});

test('createNewGroupChat emits GROUP_CHAT_CREATED and editGroup emits GROUP_UPDATED only on success (fail-closed on bridge error)', async () => {
    let shouldFail = true;
    const env = setupMockEnv(
        [{ id: 'g-ev', name: 'Old', members: ['m1'], chats: [] }],
        (op, payloadJson) => {
            if (shouldFail) return JSON.stringify({ ok: false, error: 'rejected' });
            const parsed = JSON.parse(payloadJson);
            if (op === 'createChat') {
                return JSON.stringify({
                    ok: true,
                    chatId: 'chat-new-1',
                    group: { id: 'g-ev', name: 'Old', members: ['m1'], chat_id: 'chat-new-1', chats: ['chat-new-1'] },
                });
            }
            if (op === 'edit') {
                return JSON.stringify({
                    ok: true,
                    group: { id: 'g-ev', name: parsed.patch.name, members: ['m1'], chat_id: 'chat-new-1', chats: ['chat-new-1'] },
                });
            }
            return JSON.stringify({ ok: false });
        },
    );
    env.ctx.event_types.GROUP_CHAT_CREATED = 'group_chat_created';
    env.ctx.event_types.GROUP_UPDATED = 'group_updated';

    const mod = await import(`${pathToFileURL(compatPath).href}?t=${Date.now()}_create_edit_ev`);
    // Fail-closed: no events emitted on bridge failure
    assert.equal(await mod.createNewGroupChat('g-ev'), null);
    assert.equal(await mod.editGroup('g-ev', { name: 'Bad' }), null);
    assert.equal(env.events.length, 0);

    // Success: emits GROUP_CHAT_CREATED and GROUP_UPDATED
    shouldFail = false;
    assert.equal(await mod.createNewGroupChat('g-ev'), 'chat-new-1');
    const edited = await mod.editGroup('g-ev', { name: 'Updated' });
    assert.equal(edited.name, 'Updated');
    assert.deepEqual(env.events.map((e) => e.event), ['group_chat_created', 'group_updated']);
});

test('getGroupMembers(groupId), findGroupMemberId, getGroupPastChats, and resetSelectedGroup align with upstream ST', async () => {
    const env = setupMockEnv(
        [
            { id: 'g1', name: 'Party 1', members: ['bob.png', 'alice.png'], chats: ['c-1', 'c-2'] },
            { id: 'g2', name: 'Party 2', members: ['charlie.png'], chats: ['c-9'] },
        ],
        () => JSON.stringify({ ok: false }),
    );
    env.ctx.characters = [
        { name: 'Alice', avatar: 'alice.png' },
        { name: 'Bob', avatar: 'bob.png' },
        { name: 'Charlie', avatar: 'charlie.png' },
    ];
    delete globalThis.RikkaBridge;

    const mod = await import(`${pathToFileURL(compatPath).href}?t=${Date.now()}_helpers`);
    env.dispatchRefresh();

    // getGroupMembers defaults to selected_group and supports explicit groupId
    assert.deepEqual(mod.getGroupMembers().map((c) => c.name), ['Bob', 'Alice']);
    assert.deepEqual(mod.getGroupMembers('g2').map((c) => c.name), ['Charlie']);
    assert.deepEqual(mod.getGroupMembers('nonexistent'), []);

    // findGroupMemberId supports 0-based index, name/avatar lookup, and full=true
    assert.equal(mod.findGroupMemberId(0), 1); // bob.png -> characters[1]
    assert.equal(mod.findGroupMemberId('Alice'), 0); // alice.png -> characters[0]
    assert.deepEqual(mod.findGroupMemberId('alice.png', true), {
        id: 0,
        index: 0,
        avatar: 'alice.png',
        name: 'Alice',
    });
    assert.equal(mod.findGroupMemberId('Unknown'), undefined);

    // getGroupPastChats returns copy of group's chats
    const past = await mod.getGroupPastChats('g1');
    assert.deepEqual(past, ['c-1', 'c-2']);
    past.push('mutated');
    assert.deepEqual(env.sharedGroups[0].chats, ['c-1', 'c-2']);

    // resetSelectedGroup clears selected_group
    mod.resetSelectedGroup();
    assert.equal(mod.selected_group, null);
    assert.equal(env.ctx.selected_group, null);
});

test('Audit-9 ST parity: findGroupMemberId(idx, true) preserves member index, resetSelectedGroup clears is_group_generating, and deleteGroup clears ctx.selected_group', async () => {
    const env = setupMockEnv(
        [{ id: 'g1', name: 'Party 1', members: ['bob.png', 'alice.png'], chats: ['c-1'] }],
        (op, payloadJson) => {
            const parsed = JSON.parse(payloadJson);
            if (op === 'delete' && parsed.groupId === 'g1') {
                return JSON.stringify({ ok: true, deletedId: 'g1', deletedChatIds: ['c-1'] });
            }
            return JSON.stringify({ ok: false });
        },
    );
    env.ctx.characters = [
        { name: 'Alice', avatar: 'alice.png' },
        { name: 'Bob', avatar: 'bob.png' },
    ];
    env.ctx.is_group_generating = true;

    const mod = await import(`${pathToFileURL(compatPath).href}?t=${Date.now()}_audit9_parity`);
    env.dispatchRefresh();

    // 1. Upstream group-chats.js:412-417: numeric full lookup returns id=chid(1), index=memberIndex(0)
    assert.deepEqual(mod.findGroupMemberId(0, true), {
        id: 1,
        index: 0,
        avatar: 'bob.png',
        name: 'Bob',
    });

    // 2. Upstream group-chats.js:611-614: resetSelectedGroup resets both selected_group and is_group_generating
    assert.equal(mod.is_group_generating, true);
    mod.resetSelectedGroup();
    assert.equal(mod.selected_group, null);
    assert.equal(env.ctx.selected_group, null);
    assert.equal(mod.is_group_generating, false);
    assert.equal(env.ctx.is_group_generating, false);

    // 3. deleteGroup clears both module selected_group and ctx.selected_group so helpers do not read stale ID
    env.ctx.selected_group = 'g1';
    env.dispatchRefresh();
    const ok = await mod.deleteGroup('g1');
    assert.equal(ok, true);
    assert.equal(mod.selected_group, null);
    assert.equal(env.ctx.selected_group, null);
});
