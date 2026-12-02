/**
 * rikkaST lightweight offline PDF text extractor (/lib/pdf.min.mjs)
 * ============================================================
 * Implements the pdfjs-dist ESM subset used by ST-iPhonie (`assistant-files.js`):
 *   - GlobalWorkerOptions.workerSrc
 *   - getDocument({ data, isEvalSupported }) -> { promise: Promise<PDFDocumentProxy>, destroy() }
 *   - doc.numPages, doc.getPage(pageNumber) -> { getTextContent() -> { items: [{ str }] } }
 *
 * Supports uncompressed & FlateDecode streams (DecompressionStream 'deflate' with 'deflate-raw' fallback),
 * PDF literal string escapes, and hex strings (including <FEFF...> UTF-16BE CJK).
 */

export const GlobalWorkerOptions = {
    workerSrc: '/lib/pdf.worker.min.mjs',
};

function bytesToLatin1(bytes) {
    let out = '';
    const chunkSize = 0x8000;
    for (let i = 0; i < bytes.length; i += chunkSize) {
        out += String.fromCharCode.apply(null, bytes.subarray(i, Math.min(i + chunkSize, bytes.length)));
    }
    return out;
}

async function inflateBytes(bytes) {
    if (typeof DecompressionStream !== 'function') {
        throw new Error('当前 WebView 不支持 FlateDecode 流解压，无法提取压缩 PDF 文字');
    }
    const tryMode = async (mode) => {
        const ds = new DecompressionStream(mode);
        const writer = ds.writable.getWriter();
        writer.write(bytes).catch(() => {});
        writer.close().catch(() => {});
        const reader = ds.readable.getReader();
        const chunks = [];
        let total = 0;
        while (true) {
            const { done, value } = await reader.read();
            if (done) break;
            chunks.push(value);
            total += value.byteLength;
        }
        const merged = new Uint8Array(total);
        let offset = 0;
        for (const c of chunks) {
            merged.set(c, offset);
            offset += c.byteLength;
        }
        return merged;
    };
    try {
        return await tryMode('deflate');
    } catch (_e1) {
        return await tryMode('deflate-raw');
    }
}

function decodePdfLiteralString(raw) {
    let out = '';
    for (let i = 0; i < raw.length; i++) {
        const ch = raw[i];
        if (ch !== '\\') {
            out += ch;
            continue;
        }
        i++;
        if (i >= raw.length) break;
        const next = raw[i];
        if (next === 'n') out += '\n';
        else if (next === 'r') out += '\r';
        else if (next === 't') out += '\t';
        else if (next === 'b') out += '\b';
        else if (next === 'f') out += '\f';
        else if (next === '(' || next === ')' || next === '\\') out += next;
        else if (next === '\r') {
            if (raw[i + 1] === '\n') i++;
        } else if (next === '\n') {
            // escaped newline line continuation
        } else if (next >= '0' && next <= '7') {
            let oct = next;
            if (i + 1 < raw.length && raw[i + 1] >= '0' && raw[i + 1] <= '7') {
                oct += raw[++i];
                if (i + 1 < raw.length && raw[i + 1] >= '0' && raw[i + 1] <= '7') {
                    oct += raw[++i];
                }
            }
            out += String.fromCharCode(parseInt(oct, 8));
        } else {
            out += next;
        }
    }
    return out;
}

function decodePdfHexString(hexRaw) {
    const clean = hexRaw.replace(/\s+/g, '');
    if (!clean) return '';
    const padded = clean.length % 2 === 1 ? clean + '0' : clean;
    const bytes = new Uint8Array(padded.length / 2);
    for (let i = 0; i < bytes.length; i++) {
        bytes[i] = parseInt(padded.slice(i * 2, i * 2 + 2), 16) || 0;
    }
    // UTF-16BE BOM <FEFF...>
    if (bytes.length >= 2 && bytes[0] === 0xFE && bytes[1] === 0xFF) {
        let out = '';
        for (let i = 2; i + 1 < bytes.length; i += 2) {
            out += String.fromCharCode((bytes[i] << 8) | bytes[i + 1]);
        }
        return out;
    }
    // UTF-16LE BOM <FFFE...>
    if (bytes.length >= 2 && bytes[0] === 0xFF && bytes[1] === 0xFE) {
        let out = '';
        for (let i = 2; i + 1 < bytes.length; i += 2) {
            out += String.fromCharCode(bytes[i] | (bytes[i + 1] << 8));
        }
        return out;
    }
    try {
        return new TextDecoder('utf-8', { fatal: true }).decode(bytes);
    } catch (_e) {
        return bytesToLatin1(bytes);
    }
}

function readBalancedLiteral(src, startIdx) {
    // startIdx points to '('
    let depth = 1;
    let i = startIdx + 1;
    let buf = '';
    while (i < src.length && depth > 0) {
        const ch = src[i];
        if (ch === '\\' && i + 1 < src.length) {
            buf += ch + src[i + 1];
            i += 2;
            continue;
        }
        if (ch === '(') {
            depth++;
            buf += ch;
        } else if (ch === ')') {
            depth--;
            if (depth > 0) buf += ch;
        } else {
            buf += ch;
        }
        i++;
    }
    return { text: decodePdfLiteralString(buf), nextIdx: i };
}

function extractTextFromContentStream(streamText) {
    const items = [];
    // Extract text inside BT ... ET blocks; if no BT blocks found, scan whole stream
    const blocks = [];
    const btRe = /\bBT\b([\s\S]*?)\bET\b/g;
    let m;
    while ((m = btRe.exec(streamText)) !== null) {
        blocks.push(m[1]);
    }
    const targets = blocks.length > 0 ? blocks : [streamText];

    for (const block of targets) {
        let i = 0;
        let pendingTokens = [];
        while (i < block.length) {
            const ch = block[i];
            if (ch === '(') {
                const { text, nextIdx } = readBalancedLiteral(block, i);
                pendingTokens.push(text);
                i = nextIdx;
                continue;
            }
            if (ch === '<' && block[i + 1] !== '<') {
                const end = block.indexOf('>', i + 1);
                if (end !== -1) {
                    pendingTokens.push(decodePdfHexString(block.slice(i + 1, end)));
                    i = end + 1;
                    continue;
                }
            }
            if (ch === '[') {
                // Array for TJ operator
                const arrTexts = [];
                i++;
                while (i < block.length && block[i] !== ']') {
                    if (block[i] === '(') {
                        const { text, nextIdx } = readBalancedLiteral(block, i);
                        arrTexts.push(text);
                        i = nextIdx;
                    } else if (block[i] === '<' && block[i + 1] !== '<') {
                        const end = block.indexOf('>', i + 1);
                        if (end !== -1) {
                            arrTexts.push(decodePdfHexString(block.slice(i + 1, end)));
                            i = end + 1;
                        } else {
                            i++;
                        }
                    } else {
                        i++;
                    }
                }
                if (i < block.length && block[i] === ']') i++;
                pendingTokens.push(arrTexts.join(''));
                continue;
            }
            // Check text showing operators: Tj, TJ (word-bounded), ', "
            const prevCh = i > 0 ? block[i - 1] : ' ';
            const next2Ch = i + 2 < block.length ? block[i + 2] : ' ';
            const isTjOp = ch === 'T'
                && (block[i + 1] === 'j' || block[i + 1] === 'J')
                && !/[A-Za-z0-9_\/]/.test(prevCh)
                && !/[A-Za-z0-9_]/.test(next2Ch);
            if (isTjOp || ch === "'" || ch === '"') {
                if (pendingTokens.length > 0) {
                    const str = pendingTokens.join('');
                    if (str) items.push({ str });
                    pendingTokens = [];
                }
                i += (ch === 'T') ? 2 : 1;
                continue;
            }
            i++;
        }
    }
    return items;
}

async function parsePdfPages(dataBytes) {
    const raw = bytesToLatin1(dataBytes);
    if (!raw.includes('%PDF-')) {
        throw new Error('无效的 PDF 文件格式');
    }
    if (/\/Encrypt\b/.test(raw)) {
        throw new Error('暂不支持加密 PDF 文件，请先解密后再附加');
    }

    // Parse indirect objects: "N G obj ... endobj"
    const objStreams = new Map();
    const pageContentRefs = [];

    const objRe = /(\d+)\s+\d+\s+obj\b([\s\S]*?)endobj\b/g;
    let match;
    while ((match = objRe.exec(raw)) !== null) {
        const objNum = Number(match[1]);
        const body = match[2];
        const bodyStartInRaw = match.index + match[0].indexOf(body);

        // Check if this object is a Page dictionary
        if (/\/Type\s*\/Page\b/.test(body) && !/\/Type\s*\/Pages\b/.test(body)) {
            const singleRef = body.match(/\/Contents\s+(\d+)\s+\d+\s+R/);
            if (singleRef) {
                pageContentRefs.push([Number(singleRef[1])]);
            } else {
                const arrRef = body.match(/\/Contents\s*\[([\s\S]*?)\]/);
                if (arrRef) {
                    const refs = [...arrRef[1].matchAll(/(\d+)\s+\d+\s+R/g)].map((r) => Number(r[1]));
                    if (refs.length > 0) pageContentRefs.push(refs);
                }
            }
        }

        // Check if this object contains a stream
        const streamKeywordIdx = body.indexOf('stream');
        const endStreamIdx = body.lastIndexOf('endstream');
        if (streamKeywordIdx !== -1 && endStreamIdx > streamKeywordIdx) {
            const dictPart = body.slice(0, streamKeywordIdx);
            let dataStart = streamKeywordIdx + 6;
            if (body[dataStart] === '\r' && body[dataStart + 1] === '\n') dataStart += 2;
            else if (body[dataStart] === '\n' || body[dataStart] === '\r') dataStart += 1;
            let dataEnd = endStreamIdx;
            if (dataEnd > dataStart && body[dataEnd - 1] === '\n') dataEnd -= 1;
            if (dataEnd > dataStart && body[dataEnd - 1] === '\r') dataEnd -= 1;

            const absStart = bodyStartInRaw + dataStart;
            const absEnd = bodyStartInRaw + dataEnd;
            const slice = dataBytes.subarray(absStart, Math.max(absStart, absEnd));
            const isFlate = /\/FlateDecode\b/.test(dictPart);
            objStreams.set(objNum, { bytes: slice, isFlate });
        }
    }

    const decodeStreamObj = async (obj) => {
        if (!obj) return '';
        try {
            const rawBytes = obj.isFlate ? await inflateBytes(obj.bytes) : obj.bytes;
            return bytesToLatin1(rawBytes);
        } catch (_e) {
            return '';
        }
    };

    const pages = [];
    if (pageContentRefs.length > 0) {
        for (const refs of pageContentRefs) {
            const pageItems = [];
            for (const r of refs) {
                const streamObj = objStreams.get(r);
                if (!streamObj) continue;
                const textStr = await decodeStreamObj(streamObj);
                const extracted = extractTextFromContentStream(textStr);
                for (const it of extracted) pageItems.push(it);
            }
            pages.push(pageItems);
        }
    } else if (objStreams.size > 0) {
        // Fallback: extract text from all streams in object order
        for (const streamObj of objStreams.values()) {
            const textStr = await decodeStreamObj(streamObj);
            const extracted = extractTextFromContentStream(textStr);
            if (extracted.length > 0) pages.push(extracted);
        }
    }

    if (pages.length === 0) {
        pages.push([]);
    }
    return pages;
}

export function getDocument(src) {
    const promise = (async () => {
        let bytes;
        if (src instanceof Uint8Array) {
            bytes = src;
        } else if (src && src.data instanceof Uint8Array) {
            bytes = src.data;
        } else if (src && src.data instanceof ArrayBuffer) {
            bytes = new Uint8Array(src.data);
        } else if (src instanceof ArrayBuffer) {
            bytes = new Uint8Array(src);
        } else {
            throw new Error('不支持的 PDF 数据源');
        }

        const pages = await parsePdfPages(bytes);
        return {
            numPages: pages.length,
            async getPage(pageNumber) {
                const idx = Math.max(0, Math.min(pages.length - 1, Number(pageNumber) - 1));
                const items = pages[idx] || [];
                return {
                    pageNumber: idx + 1,
                    async getTextContent() {
                        return { items };
                    },
                    cleanup() {},
                };
            },
            async destroy() {},
        };
    })();

    return {
        promise,
        async destroy() {},
    };
}

export default {
    GlobalWorkerOptions,
    getDocument,
};
