import test from 'node:test';
import assert from 'node:assert/strict';
import path from 'node:path';
import { pathToFileURL } from 'node:url';

const COMPAT_ROOT = path.resolve('app/src/main/assets/st-runtime/st-compat');

async function importCompat(rel) {
    const url = pathToFileURL(path.join(COMPAT_ROOT, rel)).href;
    return import(url);
}

test('1. MacroRegistry registers all 97 primary macros (incl. 15 instruct*) and is case-insensitive', async () => {
    const { MacroRegistry } = await importCompat('macros/engine/MacroRegistry.js');
    const allPrimary = MacroRegistry.getAllMacros({ excludeAliases: true });
    assert.ok(allPrimary.length >= 96, `Expected >= 96 primary macros, got ${allPrimary.length}`);

    const requiredInstruct = [
        'instructStoryStringPrefix',
        'instructStoryStringSuffix',
        'instructUserPrefix',
        'instructInput',
        'instructUserSuffix',
        'instructAssistantPrefix',
        'instructOutput',
        'instructAssistantSuffix',
        'instructSeparator',
        'instructSystemPrefix',
        'instructSystemSuffix',
        'instructFirstAssistantPrefix',
        'instructFirstOutputPrefix',
        'instructLastAssistantPrefix',
        'instructLastOutputPrefix',
        'instructStop',
        'instructUserFiller',
        'instructSystemInstructionPrefix',
        'instructFirstUserPrefix',
        'instructFirstInput',
        'instructLastUserPrefix',
        'instructLastInput',
        'defaultSystemPrompt',
        'instructSystem',
        'instructSystemPrompt',
    ];
    for (const name of requiredInstruct) {
        assert.ok(MacroRegistry.hasMacro(name), `Missing macro/alias in JS MacroRegistry: ${name}`);
        assert.ok(MacroRegistry.hasMacro(name.toUpperCase()), `Case-insensitive hasMacro failed for: ${name}`);
        assert.ok(MacroRegistry.getMacro(name.toLowerCase()), `Case-insensitive getMacro failed for: ${name}`);
    }
});

test('2. MacroEngine with RikkaBridge delegates built-in {{if}}/{{else}}/vars/time without corruption and resolves custom JS macros first', async () => {
    const calls = [];
    globalThis.window = {
        SillyTavern: {
            getContext: () => ({ name1: 'CtxUser', name2: 'CtxChar' }),
        },
        RikkaBridge: {
            substituteParams(text, ctxJson) {
                calls.push({ text, ctx: JSON.parse(ctxJson) });
                return text
                    .replace('{{if 1}}YES{{else}}NO{{/if}}', 'YES')
                    .replace('{{setvar::hp::99}}{{getvar::hp}}', '99')
                    .replace('{{user}}', JSON.parse(ctxJson).name1 || 'FallbackUser')
                    .replace('{{char}}', JSON.parse(ctxJson).name2 || 'FallbackChar');
            },
        },
    };

    try {
        const { MacroEngine } = await importCompat('macros/engine/MacroEngine.js');
        MacroEngine.registerMacro('triple', ({ unnamedArgs }) => String((Number(unnamedArgs[0]) || 0) * 3));

        const out = MacroEngine.evaluate(
            '{{triple::7}} {{if 1}}YES{{else}}NO{{/if}} {{setvar::hp::99}}{{getvar::hp}} <USER> <CHAR>',
            { user: 'ExplicitUser', names: { char: 'ExplicitChar' } },
        );

        assert.equal(out, '21 YES 99 ExplicitUser ExplicitChar');
        assert.equal(calls.length, 1, 'Should delegate once to RikkaBridge.substituteParams');
        assert.ok(calls[0].text.includes('{{if 1}}YES{{else}}NO{{/if}}'), `Bridge must receive intact {{if}}/{{else}}, got: ${calls[0].text}`);
        assert.equal(calls[0].ctx.name1, 'ExplicitUser');
        assert.equal(calls[0].ctx.name2, 'ExplicitChar');

        MacroEngine.unregisterMacro('triple');
    } finally {
        delete globalThis.window;
    }
});

test('3. evaluateMacros handles circular env safely, maps nested env.names, normalizes <GROUP>, and runs postProcessFn', async () => {
    const calls = [];
    globalThis.window = {
        SillyTavern: {
            getContext: () => ({ name1: 'DefaultUser', name2: 'DefaultChar' }),
        },
        RikkaBridge: {
            substituteParams(text, ctxJson) {
                const ctx = JSON.parse(ctxJson);
                calls.push({ text, ctx });
                return text
                    .replace(/\{\{user\}\}/gi, ctx.name1 || '')
                    .replace(/\{\{group\}\}/gi, ctx.group || '')
                    .replace(/\{\{charIfNotGroup\}\}/gi, ctx.group || ctx.name2 || '');
            },
        },
    };

    try {
        const { evaluateMacros } = await importCompat('macros.js');
        const circularEnv = {
            names: { user: 'Alice', char: 'Bob', group: 'PartyA' },
        };
        circularEnv.self = circularEnv; // circular reference must not crash JSON.stringify

        const out = evaluateMacros('Hi {{user}} in <GROUP> / <CHARIFNOTGROUP>', circularEnv, (s) => `[${s}]`);
        assert.equal(out, '[Hi Alice in PartyA / PartyA]');
        assert.equal(calls.length, 1);
        assert.equal(calls[0].ctx.name1, 'Alice');
        assert.equal(calls[0].ctx.name2, 'Bob');
        assert.equal(calls[0].ctx.group, 'PartyA');
    } finally {
        delete globalThis.window;
    }
});

test('4. Pure JS fallback (no RikkaBridge) supports scoped {{if}}/{{else}}, {{trim}} scoped, local isotime HH:mm, legacy <USER>, and \\{\\{ unescape', async () => {
    delete globalThis.window;
    const { MacroEngine } = await importCompat('macros/engine/MacroEngine.js');
    const env = { user: 'Lana', char: 'Bot', variables: {}, globalVariables: {} };

    assert.equal(MacroEngine.evaluate('{{if 1}}YES{{else}}NO{{/if}}', env), 'YES');
    assert.equal(MacroEngine.evaluate('{{if false}}YES{{else}}NO{{/if}}', env), 'NO');
    assert.equal(MacroEngine.evaluate('{{if !0}}NEG{{/if}}', env), 'NEG');
    assert.equal(MacroEngine.evaluate('{{trim}}  hello  {{/trim}}', env), 'hello');
    assert.equal(MacroEngine.evaluate('Hello <USER> & <BOT>', env), 'Hello Lana & Bot');
    assert.equal(MacroEngine.evaluate('\\{\\{user\\}\\}', env), '{{user}}');
    assert.equal(MacroEngine.evaluate('{{{user}}}', env), '{Lana}');
    assert.equal(MacroEngine.evaluate('\\{{user}}', env), '{{user}}');

    const isoTime = MacroEngine.evaluate('{{isotime}}', env);
    assert.match(isoTime, /^\d{2}:\d{2}$/, `isotime must be HH:mm, got: ${isoTime}`);
    const isoDate = MacroEngine.evaluate('{{isodate}}', env);
    assert.match(isoDate, /^\d{4}-\d{2}-\d{2}$/, `isodate must be YYYY-MM-DD, got: ${isoDate}`);
});


test('5. Audit-9 regressions: custom macro aliases expand under RikkaBridge and case-insensitive unregisterMacro leaves no zombie', async () => {
    globalThis.window = {
        SillyTavern: { getContext: () => ({}) },
        RikkaBridge: {
            substituteParams(text) {
                return text;
            },
        },
    };

    try {
        const { MacroEngine } = await importCompat('macros/engine/MacroEngine.js');
        const { MacroRegistry } = await importCompat('macros/engine/MacroRegistry.js');
        const { MacrosParser } = await importCompat('macros.js');

        // 5a. Aliases passed via registerMacro options & registerMacroAlias both expand under RikkaBridge
        MacroEngine.registerMacro('MyCustom', ({ unnamedArgs }) => `EXP:${unnamedArgs[0] ?? ''}`, {
            aliases: [{ alias: 'mc' }],
        });
        MacroRegistry.registerMacroAlias('mc2', 'MyCustom');

        assert.equal(MacroEngine.evaluate('{{MyCustom::1}} {{mc::2}} {{MC2::3}}'), 'EXP:1 EXP:2 EXP:3');

        // 5b. Case-insensitive unregisterMacro cleans primary, aliases, and MacrosParser.macros completely
        MacroEngine.unregisterMacro('mycustom');
        assert.equal(MacrosParser.macros.has('MyCustom'), false, 'MacrosParser.macros must not retain zombie entry');
        assert.equal(MacroRegistry.hasMacro('MyCustom'), false);
        assert.equal(MacroRegistry.hasMacro('mc'), false);
        assert.equal(MacroRegistry.hasMacro('mc2'), false);
        assert.equal(MacroEngine.evaluate('{{mycustom}} {{mc}} {{mc2}}'), '{{mycustom}} {{mc}} {{mc2}}');
    } finally {
        delete globalThis.window;
    }
});


test('6. RedTeam-12 regression: evaluateMacros expands MacrosParser custom macros and custom env keys while respecting escapes', async () => {
    globalThis.window = {
        SillyTavern: { getContext: () => ({ name1: 'DefaultUser', name2: 'DefaultChar' }) },
        RikkaBridge: {
            substituteParams(text, ctxJson) {
                const ctx = JSON.parse(ctxJson);
                return text
                    .replace(/\{\{char\}\}/gi, ctx.name2 || '')
                    .replace(/\\([{}])/g, '$1');
            },
        },
    };

    try {
        const { evaluateMacros, MacrosParser } = await importCompat('macros.js');
        MacrosParser.registerMacro('jsr_custom', () => 'JSR_OK');
        MacrosParser.registerMacro('jsr_str', 'STR_OK');

        // Custom JS function & string macros registered via MacrosParser
        assert.equal(
            evaluateMacros('Hi {{char}}, {{jsr_custom}} / {{jsr_str}}!', { name2: 'Alice' }),
            'Hi Alice, JSR_OK / STR_OK!',
        );

        // Custom scalar & function keys in env (plus circular ref safety)
        const env = { customKey: 'Knight', fnKey: () => 'FUNC_VAL' };
        env.self = env;
        assert.equal(
            evaluateMacros('Title: {{customKey}} ({{fnKey}}) \\{\\{customKey\\}\\}', env),
            'Title: Knight (FUNC_VAL) {{customKey}}',
        );

        MacrosParser.unregisterMacro('jsr_custom');
        MacrosParser.unregisterMacro('jsr_str');
    } finally {
        delete globalThis.window;
    }
});


test('7. Arch-10 / Audit-9 round-2 regressions: newline::0/space::0, built-in alias under RikkaBridge, and comment macro side-effect isolation', async () => {
    // 7a. Pure JS fallback: {{newline::0}} and {{space::0}} return empty string, not 1
    delete globalThis.window;
    const { MacroEngine } = await importCompat('macros/engine/MacroEngine.js');
    const { MacroRegistry } = await importCompat('macros/engine/MacroRegistry.js');
    assert.equal(MacroEngine.evaluate('A{{newline::0}}B'), 'AB');
    assert.equal(MacroEngine.evaluate('A{{space::0}}B'), 'AB');
    assert.equal(MacroEngine.evaluate('A{{newline::2}}B'), 'A\n\nB');
    assert.equal(MacroEngine.evaluate('A{{space::3}}B'), 'A   B');

    // 7b & 7c under RikkaBridge
    globalThis.window = {
        SillyTavern: { getContext: () => ({ name1: 'BridgeUser' }) },
        RikkaBridge: {
            substituteParams(text, ctxJson) {
                const ctx = JSON.parse(ctxJson);
                return text
                    .replace(/\{\{\/\/\}\}[\s\S]*?\{\{\/{3,}\}\}/g, '')
                    .replace(/\{\{\/\/(?:\{\{[^}]*\}\}|[^}])*\}\}/g, '')
                    .replace(/\{\{user\}\}/gi, ctx.name1 || '');
            },
        },
    };
    try {
        // 7b. Built-in macro alias registered via registerMacroAlias works under RikkaBridge
        MacroRegistry.registerMacroAlias('u_alias', 'user');
        assert.equal(MacroEngine.evaluate('Hi {{u_alias}}!', { user: 'ExplicitAlice' }), 'Hi ExplicitAlice!');
        MacroRegistry.unregisterMacro('u_alias');
        assert.equal(MacroRegistry.hasMacro('user'), true, 'Unregistering alias must not delete built-in target');

        // 7c. Comment macro {{// ...}} and scoped {{//}}...{{///}} must NOT trigger custom macro side effects
        let sideEffects = 0;
        MacroEngine.registerMacro('sideFx', () => { sideEffects++; return 'BOOM'; });
        assert.equal(MacroEngine.evaluate('X{{// {{sideFx}}}}Y'), 'XY');
        assert.equal(MacroEngine.evaluate('X{{//}}hello {{sideFx}} world{{///}}Y'), 'XY');
        assert.equal(sideEffects, 0, 'Custom macro inside comment must never execute');
        MacroEngine.unregisterMacro('sideFx');
    } finally {
        delete globalThis.window;
    }
});


test('8. Audit-11 regressions: evaluateMacros scoped comment isolation, registered custom/builtin aliases, and legacy MacrosParser string nonce contract', async () => {
    globalThis.window = {
        SillyTavern: { getContext: () => ({ name1: 'BridgeUser' }) },
        RikkaBridge: {
            substituteParams(text, ctxJson) {
                const ctx = JSON.parse(ctxJson);
                return text
                    .replace(/\{\{\/\/\}\}[\s\S]*?\{\{\/{3,}\}\}/g, '')
                    .replace(/\{\{comment\}\}[\s\S]*?\{\{\/comment\}\}/gi, '')
                    .replace(/\{\{user\}\}/gi, ctx.name1 || '');
            },
        },
    };

    try {
        const { evaluateMacros, MacrosParser } = await importCompat('macros.js');
        const { MacroEngine } = await importCompat('macros/engine/MacroEngine.js');
        const { MacroRegistry } = await importCompat('macros/engine/MacroRegistry.js');

        // 8a. evaluateMacros scoped comment blocks {{//}}...{{///}} and {{comment}}...{{/comment}} trigger ZERO side effects
        let calls1 = 0;
        let calls2 = 0;
        MacrosParser.registerMacro('sideFx1', () => { calls1++; return 'BOOM1'; });
        MacrosParser.registerMacro('sideFx2', () => { calls2++; return 'BOOM2'; });
        assert.equal(evaluateMacros('X{{//}}hello {{sideFx1}} world{{///}}Y'), 'XY');
        assert.equal(evaluateMacros('X{{comment}}hello {{sideFx2}} world{{/comment}}Y'), 'XY');
        assert.equal(calls1, 0, 'sideFx1 inside {{//}}...{{///}} must not execute');
        assert.equal(calls2, 0, 'sideFx2 inside {{comment}}...{{/comment}} must not execute');
        MacrosParser.unregisterMacro('sideFx1');
        MacrosParser.unregisterMacro('sideFx2');

        // 8b. evaluateMacros expands custom macro aliases & runtime built-in aliases registered via MacroEngine/MacroRegistry
        MacroEngine.registerMacro('MyCustom2', ({ unnamedArgs }) => `OK:${unnamedArgs[0] ?? ''}`, {
            aliases: [{ alias: 'mc_alias' }],
        });
        MacroRegistry.registerMacroAlias('u_alias2', 'user');
        assert.equal(evaluateMacros('{{mc_alias::42}}'), 'OK:42');
        assert.equal(evaluateMacros('Hi {{u_alias2}}!', { user: 'ExplicitUser' }), 'Hi ExplicitUser!');
        MacroEngine.unregisterMacro('MyCustom2');
        MacroRegistry.unregisterMacro('u_alias2');

        // 8c. Legacy MacrosParser.registerMacro(key, (nonce) => ...) receives a non-empty string nonce in both evaluateMacros & MacroEngine.evaluate
        const seenNonces = [];
        MacrosParser.registerMacro('nonce_macro', (nonce) => {
            seenNonces.push(nonce);
            return typeof nonce === 'string' && nonce.length > 0 ? 'NONCE_STR' : 'NOT_STR';
        });
        assert.equal(evaluateMacros('{{nonce_macro}}'), 'NONCE_STR');
        assert.equal(MacroEngine.evaluate('{{nonce_macro}}'), 'NONCE_STR');
        assert.equal(seenNonces.length, 2);
        assert.ok(seenNonces.every((n) => typeof n === 'string' && n.length > 0));
        MacrosParser.unregisterMacro('nonce_macro');
    } finally {
        delete globalThis.window;
    }
});


test('9. Audit-11 edge guards: MacrosParser legacy override precedence & pure-JS fallback comment/nonce parity', async () => {
    // 9a. With RikkaBridge: legacy MacrosParser.registerMacro overriding a MacroEngine macro must receive string nonce
    globalThis.window = {
        SillyTavern: { getContext: () => ({ name1: 'BridgeUser' }) },
        RikkaBridge: {
            substituteParams(text) { return text; },
        },
    };
    try {
        const { evaluateMacros, MacrosParser } = await importCompat('macros.js');
        const { MacroEngine } = await importCompat('macros/engine/MacroEngine.js');

        MacroEngine.registerMacro('override_me', () => 'NEW_CTX');
        MacrosParser.registerMacro('override_me', (nonce) => (typeof nonce === 'string' && nonce.length > 0 ? 'LEGACY_OVERRIDE_OK' : 'BAD_CTX'));
        assert.equal(evaluateMacros('{{override_me}}'), 'LEGACY_OVERRIDE_OK');
        assert.equal(MacroEngine.evaluate('{{override_me}}'), 'LEGACY_OVERRIDE_OK');
        MacroEngine.unregisterMacro('override_me');
        MacrosParser.unregisterMacro('override_me');
    } finally {
        delete globalThis.window;
    }

    // 9b. Pure-JS fallback (no RikkaBridge): scoped/inline comments have zero side effects & legacy MacrosParser receives string nonce
    const { MacrosParser } = await importCompat('macros.js');
    const { MacroEngine } = await importCompat('macros/engine/MacroEngine.js');

    let pureCalls = 0;
    MacroEngine.registerMacro('pureSideFx', () => { pureCalls++; return 'BOOM'; });
    assert.equal(MacroEngine.evaluate('X{{//}}hello {{pureSideFx}} world{{///}}Y'), 'XY');
    assert.equal(MacroEngine.evaluate('X{{comment}}hello {{pureSideFx}} world{{/comment}}Y'), 'XY');
    assert.equal(MacroEngine.evaluate('X{{// {{pureSideFx}}}}Y'), 'XY');
    assert.equal(pureCalls, 0, 'Pure-JS fallback must not execute custom macros inside inline or scoped comments');
    MacroEngine.unregisterMacro('pureSideFx');

    MacrosParser.registerMacro('pure_js_nonce', (nonce) => (typeof nonce === 'string' && nonce.length > 0 ? 'PURE_NONCE_OK' : 'BAD'));
    assert.equal(MacroEngine.evaluate('{{pure_js_nonce}}'), 'PURE_NONCE_OK');
    MacrosParser.unregisterMacro('pure_js_nonce');
});


test('10. Audit-11 follow-up: runtime built-in macro aliases work without RikkaBridge and avoid double IPC with RikkaBridge', async () => {
    const { evaluateMacros } = await importCompat('macros.js');
    const { MacroEngine } = await importCompat('macros/engine/MacroEngine.js');
    const { MacroRegistry } = await importCompat('macros/engine/MacroRegistry.js');

    // 10a. Pure-JS (no RikkaBridge): built-in alias for {{user}} and parameterized {{newline::2}}
    delete globalThis.window;
    MacroRegistry.registerMacroAlias('u_alias_nobridge', 'user');
    MacroRegistry.registerMacroAlias('nl_alias_nobridge', 'newline');
    try {
        assert.equal(evaluateMacros('Hi {{u_alias_nobridge}}!', { user: 'Alice' }), 'Hi Alice!');
        assert.equal(MacroEngine.evaluate('Hi {{u_alias_nobridge}}!', { user: 'Alice' }), 'Hi Alice!');
        assert.equal(MacroEngine.evaluate('A{{nl_alias_nobridge::2}}B', {}), 'A\n\nB');
    } finally {
        MacroRegistry.unregisterMacro('u_alias_nobridge');
        MacroRegistry.unregisterMacro('nl_alias_nobridge');
    }

    // 10b. With RikkaBridge: single substituteParams IPC call (no inner evalViaBridge double IPC)
    const seenCalls = [];
    globalThis.window = {
        SillyTavern: { getContext: () => ({ name1: 'BridgeUser' }) },
        RikkaBridge: {
            substituteParams(text) {
                seenCalls.push(text);
                return text.replace(/\{\{newline::(\d+)\}\}/gi, (_m, n) => '\n'.repeat(Number(n)));
            },
        },
    };
    MacroRegistry.registerMacroAlias('nl_alias_bridge', 'newline');
    try {
        seenCalls.length = 0;
        assert.equal(evaluateMacros('A{{nl_alias_bridge::2}}B', {}), 'A\n\nB');
        assert.equal(seenCalls.length, 1, 'evaluateMacros must only call RikkaBridge.substituteParams once');
        assert.equal(seenCalls[0], 'A{{newline::2}}B');

        seenCalls.length = 0;
        assert.equal(MacroEngine.evaluate('A{{nl_alias_bridge::2}}B', {}), 'A\n\nB');
        assert.equal(seenCalls.length, 1, 'MacroEngine.evaluate must only call RikkaBridge.substituteParams once');
        assert.equal(seenCalls[0], 'A{{newline::2}}B');
    } finally {
        MacroRegistry.unregisterMacro('nl_alias_bridge');
        delete globalThis.window;
    }
});
