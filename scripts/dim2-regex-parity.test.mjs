import test from 'node:test';
import assert from 'node:assert/strict';
import path from 'node:path';
import { pathToFileURL } from 'node:url';

const stCompatRoot = path.resolve(
  process.cwd(),
  'app/src/main/assets/st-runtime/st-compat',
);

// Minimal global stubs so st-compat modules can load cleanly in Node 22
globalThis.window = globalThis.window || globalThis;
globalThis.document = globalThis.document || {
  querySelector: () => null,
  querySelectorAll: () => [],
};

// Provide substituteParamsExtended stub on window so st-compat/script.js fwd() delegates to it
globalThis.window.substituteParamsExtended = (text) => {
  if (typeof text !== 'string') return text;
  return text
    .replace(/\{\{char\}\}|<CHAR>|<BOT>/gi, globalThis.name2 ?? '')
    .replace(/\{\{user\}\}|<USER>/gi, globalThis.name1 ?? '');
};
globalThis.window.substituteParams = globalThis.window.substituteParamsExtended;
globalThis.window.SillyTavern = {
  getContext: () => ({
    substituteParams: globalThis.window.substituteParams,
    substituteParamsExtended: globalThis.window.substituteParamsExtended,
  }),
};

const extensionsMod = await import(
  pathToFileURL(path.join(stCompatRoot, 'extensions.js')).href
);
const extEngineMod = await import(
  pathToFileURL(path.join(stCompatRoot, 'extensions/regex/engine.js')).href
);
const compatEngineMod = await import(
  pathToFileURL(path.join(stCompatRoot, 'regex-engine.js')).href
);

test('st-compat/extensions/regex/engine.js: non-ephemeral script does NOT double-run on isMarkdown or isPrompt', () => {
  const script = {
    id: 'non-ephemeral-1',
    scriptName: 'wrap-once',
    findRegex: '/hello/g',
    replaceString: '[hello]',
    trimStrings: [],
    placement: [extEngineMod.regex_placement.AI_OUTPUT],
    disabled: false,
    markdownOnly: false,
    promptOnly: false,
    runOnEdit: false,
    substituteRegex: 0,
    minDepth: null,
    maxDepth: null,
  };
  extensionsMod.extension_settings.regex = [script];
  extensionsMod.extension_settings.disabledExtensions = [];

  // Persisted pass (isMarkdown=false, isPrompt=false) MUST apply
  assert.equal(
    extEngineMod.getRegexedString('hello', extEngineMod.regex_placement.AI_OUTPUT, {
      isMarkdown: false,
      isPrompt: false,
    }),
    '[hello]',
  );

  // Display pass (isMarkdown=true) MUST NOT re-apply non-ephemeral script
  assert.equal(
    extEngineMod.getRegexedString('hello', extEngineMod.regex_placement.AI_OUTPUT, {
      isMarkdown: true,
      isPrompt: false,
    }),
    'hello',
  );

  // Prompt pass (isPrompt=true) MUST NOT re-apply non-ephemeral script
  assert.equal(
    extEngineMod.getRegexedString('hello', extEngineMod.regex_placement.AI_OUTPUT, {
      isMarkdown: false,
      isPrompt: true,
    }),
    'hello',
  );
});

test('st-compat/regex-engine.js: SubstituteRegex.ESCAPED sanitizes regex metacharacters from macro values', () => {
  globalThis.name2 = 'Dr. (A+B)[1]';
  globalThis.name1 = 'User*Test';

  const script = {
    id: 'escaped-macro-1',
    scriptName: 'escape-char-name',
    findRegex: '/{{char}}/g',
    replaceString: 'MATCHED',
    trimStrings: [],
    placement: [compatEngineMod.regex_placement.AI_OUTPUT],
    disabled: false,
    markdownOnly: true,
    promptOnly: false,
    runOnEdit: false,
    substituteRegex: compatEngineMod.substitute_find_regex.ESCAPED,
    minDepth: null,
    maxDepth: null,
  };

  // Must match literal "Dr. (A+B)[1]"
  assert.equal(
    compatEngineMod.runRegexScript(script, 'Hello Dr. (A+B)[1]!'),
    'Hello MATCHED!',
  );

  // Must NOT treat (A+B)[1] or '.' as unescaped regex metacharacters
  assert.equal(
    compatEngineMod.runRegexScript(script, 'Hello DrX AAAA1!'),
    'Hello DrX AAAA1!',
  );

  // Legacy angle-bracket macro <USER> must also be escaped
  const legacyScript = {
    ...script,
    id: 'escaped-legacy-1',
    findRegex: '/<USER>/g',
    replaceString: 'USER_OK',
  };
  assert.equal(
    compatEngineMod.runRegexScript(legacyScript, 'Hi User*Test!'),
    'Hi USER_OK!',
  );
  assert.equal(
    compatEngineMod.runRegexScript(legacyScript, 'Hi UseTest!'),
    'Hi UseTest!',
  );
});

test('st-compat/regex-engine.js: SubstituteRegex.ESCAPED handles nested {{...{{...}}...}} macros', () => {
  const origSub = globalThis.window.substituteParamsExtended;
  globalThis.window.substituteParamsExtended = (text) => {
    if (text === '{{getvar::{{char}}_hp}}') return '[100+50]';
    return origSub(text);
  };
  try {
    const nestedScript = {
      id: 'escaped-nested-1',
      scriptName: 'escape-nested',
      findRegex: '/{{getvar::{{char}}_hp}}/g',
      replaceString: 'HP_OK',
      trimStrings: [],
      placement: [compatEngineMod.regex_placement.AI_OUTPUT],
      disabled: false,
      markdownOnly: true,
      promptOnly: false,
      runOnEdit: false,
      substituteRegex: compatEngineMod.substitute_find_regex.ESCAPED,
      minDepth: null,
      maxDepth: null,
    };
    assert.equal(
      compatEngineMod.runRegexScript(nestedScript, 'Current [100+50]'),
      'Current HP_OK',
    );
    assert.equal(
      compatEngineMod.runRegexScript(nestedScript, 'Current 1'),
      'Current 1',
    );
  } finally {
    globalThis.window.substituteParamsExtended = origSub;
  }
});

test('st-compat/extensions/regex/engine.js: SubstituteRegex.ESCAPED escapes macro values without corrupting regex syntax or escaped braces', () => {
  const escScript = {
    id: 'ext-escaped-1',
    scriptName: 'ext-escape-macro',
    findRegex: '/^(\\{{{user}}\\}) says (.*)$/i',
    replaceString: 'HIT:$1:$2',
    trimStrings: [],
    placement: [extEngineMod.regex_placement.AI_OUTPUT],
    disabled: false,
    markdownOnly: false,
    promptOnly: false,
    runOnEdit: false,
    substituteRegex: extEngineMod.substitute_find_regex.ESCAPED,
    minDepth: null,
    maxDepth: null,
  };
  assert.equal(
    extEngineMod.runRegexScript(escScript, '{User*Test} says hello'),
    'HIT:{User*Test}:hello',
  );
  // Metacharacter '*' in User*Test must be escaped literally, not treated as quantifier
  assert.equal(
    extEngineMod.runRegexScript(escScript, '{UseTest} says hello'),
    '{UseTest} says hello',
  );
});

test('st-compat regexFromString & regex-engine: invalid/duplicate slash flags (/foo/bar, /abc/gg) fall back to literal regex matching ST utils.js:1393', () => {
  for (const mod of [extEngineMod, compatEngineMod]) {
    const pathScript = {
      id: 'js-invalid-flag-path',
      scriptName: 'path-literal',
      findRegex: '/foo/bar',
      replaceString: '/baz/qux',
      trimStrings: [],
      placement: [mod.regex_placement.AI_OUTPUT],
      disabled: false,
      markdownOnly: false,
      promptOnly: false,
      runOnEdit: false,
      substituteRegex: 0,
      minDepth: null,
      maxDepth: null,
    };
    assert.equal(
      mod.runRegexScript(pathScript, 'visit /foo/bar now'),
      'visit /baz/qux now',
    );
    assert.equal(
      mod.runRegexScript(pathScript, 'bare foo stays untouched'),
      'bare foo stays untouched',
    );

    const dupFlagScript = {
      ...pathScript,
      id: 'js-dup-flag',
      scriptName: 'dup-flag',
      findRegex: '/abc/gg',
      replaceString: 'X',
    };
    assert.equal(
      mod.runRegexScript(dupFlagScript, 'say /abc/gg now'),
      'say X now',
    );
    assert.equal(
      mod.runRegexScript(dupFlagScript, 'bare abc stays'),
      'bare abc stays',
    );
  }
});
