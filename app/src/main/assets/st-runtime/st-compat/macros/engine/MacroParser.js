/**
 * rikkaST st-compat: macros/engine/MacroParser.js
 * Recursive-descent nested {{...}} CST parser aligned with SillyTavern 1.19 MacroParser.
 */
import { MacroLexer } from './MacroLexer.js';

function buildNodes(tokens, startIdx = 0, insideMacro = false) {
    const nodes = [];
    let i = startIdx;
    while (i < tokens.length) {
        const tok = tokens[i];
        if (tok.type === 'MACRO_OPEN') {
            const sub = buildNodes(tokens, i + 1, true);
            if (sub.closed) {
                nodes.push({
                    type: 'MACRO',
                    children: sub.nodes,
                    startOffset: tok.startOffset,
                    endOffset: sub.closeEndOffset,
                });
                i = sub.nextIdx;
            } else {
                // Unclosed {{ — treat literally as text + its children
                nodes.push({ type: 'TEXT', value: '{{', startOffset: tok.startOffset, endOffset: tok.endOffset });
                nodes.push(...sub.nodes);
                i = sub.nextIdx;
            }
        } else if (tok.type === 'MACRO_CLOSE') {
            if (insideMacro) {
                return { nodes, nextIdx: i + 1, closed: true, closeEndOffset: tok.endOffset };
            }
            nodes.push({ type: 'TEXT', value: '}}', startOffset: tok.startOffset, endOffset: tok.endOffset });
            i++;
        } else {
            nodes.push({ type: 'TEXT', value: tok.image, startOffset: tok.startOffset, endOffset: tok.endOffset });
            i++;
        }
    }
    return { nodes, nextIdx: i, closed: false, closeEndOffset: -1 };
}

export const MacroParser = {
    parse(input) {
        const src = String(input ?? '');
        const lex = MacroLexer.tokenize(src);
        const parsed = buildNodes(lex.tokens, 0, false);
        return {
            cst: { name: 'document', children: parsed.nodes },
            lexErrors: lex.errors,
            parseErrors: [],
            input: src,
        };
    },
    parseDocument(input) {
        const res = this.parse(input);
        return { cst: res.cst, errors: [...res.lexErrors, ...res.parseErrors], input: res.input };
    },
};

export default MacroParser;
