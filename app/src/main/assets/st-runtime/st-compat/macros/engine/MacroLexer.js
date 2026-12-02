/**
 * rikkaST st-compat: macros/engine/MacroLexer.js
 * Nested {{...}} macro tokenizer aligned with SillyTavern 1.19 MacroLexer.
 */
export const MACRO_IDENTIFIER_PATTERN = /^[a-zA-Z][\w-_]*$/;
export const MACRO_VARIABLE_SHORTHAND_PATTERN = /[a-zA-Z](?:[\w\-_]*[\w])?/;

export const MacroLexer = {
    tokenize(input) {
        const src = String(input ?? '');
        const tokens = [];
        const errors = [];
        let i = 0;
        let textStart = 0;

        const flushText = (end) => {
            if (end > textStart) {
                tokens.push({
                    type: 'TEXT',
                    image: src.slice(textStart, end),
                    startOffset: textStart,
                    endOffset: end - 1,
                });
            }
        };

        while (i < src.length) {
            if (src[i] === '\\' && (src[i + 1] === '\\' || src[i + 1] === '{' || src[i + 1] === '}')) {
                i += 2;
                continue;
            }
            if (src[i] === '{' && src[i + 1] === '{') {
                if (src[i + 2] === '{') {
                    i++;
                    continue;
                }
                flushText(i);
                tokens.push({ type: 'MACRO_OPEN', image: '{{', startOffset: i, endOffset: i + 1 });
                i += 2;
                textStart = i;
                continue;
            }
            if (src[i] === '}' && src[i + 1] === '}') {
                flushText(i);
                tokens.push({ type: 'MACRO_CLOSE', image: '}}', startOffset: i, endOffset: i + 1 });
                i += 2;
                textStart = i;
                continue;
            }
            i++;
        }
        flushText(src.length);

        return { tokens, groups: {}, errors, input: src };
    },
};

export default MacroLexer;
