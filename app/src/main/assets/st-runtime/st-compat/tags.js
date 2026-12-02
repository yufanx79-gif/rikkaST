/**
 * rikkaST st-compat: tags.js
 * ============================================================
 * 对齐 SillyTavern `public/scripts/tags.js`，从当前角色卡与上下文构建标签映射并提供纯只读/数据操作。
 */

const st = () => (typeof window !== 'undefined' && window.SillyTavern && window.SillyTavern.getContext
    ? window.SillyTavern.getContext()
    : (typeof globalThis !== 'undefined' && globalThis.SillyTavern && globalThis.SillyTavern.getContext
        ? globalThis.SillyTavern.getContext()
        : {}));

export const tag_map = {};
export const tags = [];

export const TAG_FOLDER_DEFAULT_TYPE = 'NONE';
export const TAG_FOLDER_TYPES = {
    OPEN: { icon: '✔', class: 'folder_open', fa_icon: 'fa-folder-open', tooltip: 'Open Folder', color: 'green', size: '1' },
    CLOSED: { icon: '👁', class: 'folder_closed', fa_icon: 'fa-eye-slash', tooltip: 'Closed Folder', color: 'lightgoldenrodyellow', size: '0.7' },
    NONE: { icon: '✕', class: 'no_folder', tooltip: 'No Folder', color: 'red', size: '1' },
};
export const tag_filter_type = { character: 0, group_member: 1, group_candidates_list: 1, group_members_list: 2 };
export const tag_import_setting = { ASK: 1, NONE: 2, ALL: 3, ONLY_EXISTING: 4 };
export const tag_sort_mode = { MANUAL: 'manual', ALPHABETICAL: 'alphabetical', BY_ENTRIES: 'by_entries' };

function saveSettingsSafe() {
    try {
        const ctx = st();
        if (ctx && typeof ctx.saveSettingsDebounced === 'function') ctx.saveSettingsDebounced();
    } catch (_e) { /* noop */ }
}

export function getTagKeyForEntity(entityId) {
    if (entityId != null && String(entityId) !== '') return String(entityId);
    const ctx = st();
    return String((ctx && (ctx.characterId ?? ctx.name2)) || 'default');
}

export function getTagMap() {
    try {
        const ctx = st();
        if (ctx && Array.isArray(ctx.characters)) {
            ctx.characters.forEach((ch, idx) => {
                if (ch && Array.isArray(ch.tags)) {
                    const key = ch.avatar || ch.name || String(idx);
                    if (!Array.isArray(tag_map[key])) {
                        tag_map[key] = ch.tags.slice();
                    }
                }
            });
        }
    } catch (_e) { /* noop */ }
    return tag_map;
}

export function getTagsList(entityId) {
    const map = getTagMap();
    const key = getTagKeyForEntity(entityId);
    return Array.isArray(map[key]) ? map[key] : [];
}

/** 上游 tags.js:447 */
export function isBogusFolder(tag) {
    return Boolean(tag && tag.folder_type !== undefined && tag.folder_type !== TAG_FOLDER_DEFAULT_TYPE);
}

/** 上游 tags.js:467 */
export function isBogusFolderOpen(tagList = null) {
    const list = Array.isArray(tagList) ? tagList : tags;
    return list.some((t) => t && t.folder_type === 'OPEN');
}

/** 上游 tags.js:1783 */
export function compareTagsForSort(a, b, counts = null) {
    const aName = String(a?.name ?? '').toLowerCase();
    const bName = String(b?.name ?? '').toLowerCase();
    const defaultSort = aName.localeCompare(bName);

    const ctx = st();
    const sortMode = ctx?.powerUserSettings?.tag_sort_mode || tag_sort_mode.MANUAL;

    if (sortMode === tag_sort_mode.BY_ENTRIES) {
        const aCount = counts instanceof Map ? (counts.get(a?.id) || 0) : 0;
        const bCount = counts instanceof Map ? (counts.get(b?.id) || 0) : 0;
        return (bCount - aCount) || defaultSort;
    }

    if (sortMode === tag_sort_mode.ALPHABETICAL) {
        return defaultSort;
    }

    // MANUAL sort
    if (a?.sort_order !== undefined && b?.sort_order !== undefined) {
        return a.sort_order - b.sort_order;
    }
    if (a?.sort_order !== undefined) return -1;
    if (b?.sort_order !== undefined) return 1;
    return defaultSort;
}

/** 上游 tags.js:1771 */
export function sortTags(tagList, counts = null) {
    if (!Array.isArray(tagList)) return [];
    return tagList.slice().sort((a, b) => compareTagsForSort(a, b, counts));
}

/** 上游 tags.js:619 */
export function renameTagKey(oldKey, newKey) {
    const value = tag_map[oldKey];
    tag_map[newKey] = Array.isArray(value) ? value.slice() : [];
    delete tag_map[oldKey];
    saveSettingsSafe();
}

/** 上游 tags.js:877 */
export function removeTagFromMap(tagId, characterId = null) {
    const key = characterId !== null && characterId !== undefined
        ? getTagKeyForEntity(characterId)
        : getTagKeyForEntity();
    if (!key) return false;
    if (!Array.isArray(tag_map[key])) {
        tag_map[key] = [];
        return false;
    }
    const idx = tag_map[key].indexOf(tagId);
    if (idx === -1) return false;
    tag_map[key].splice(idx, 1);
    return true;
}

export function addTagsToEntity(entityId, tagIds) {
    const key = getTagKeyForEntity(entityId);
    if (!Array.isArray(tag_map[key])) tag_map[key] = [];
    const list = Array.isArray(tagIds) ? tagIds : [tagIds];
    let added = false;
    for (const id of list) {
        if (id != null && !tag_map[key].includes(id)) {
            tag_map[key].push(id);
            added = true;
        }
    }
    if (added) saveSettingsSafe();
    return tag_map[key];
}

export function removeTagFromEntity(entityId, tagId) {
    const removed = removeTagFromMap(tagId, entityId);
    if (removed) saveSettingsSafe();
    return removed;
}

export function createTagMapFromList(listOrElement, key) {
    if (!key) return [];
    let tagIds = [];
    if (Array.isArray(listOrElement)) {
        tagIds = listOrElement.map((t) => (typeof t === 'string' ? t : t?.id)).filter(Boolean);
    } else if (listOrElement && typeof listOrElement.querySelectorAll === 'function') {
        tagIds = [...listOrElement.querySelectorAll('.tag')].map((el) => el.getAttribute('id')).filter(Boolean);
    }
    tag_map[key] = tagIds;
    saveSettingsSafe();
    return tagIds;
}

export function filterByTagState(entities, { selected = [], excluded = [], filterHidden = true } = {}) {
    if (!Array.isArray(entities)) return [];
    const sel = new Set(selected);
    const exc = new Set(excluded);
    return entities.filter((entity) => {
        if (!entity) return false;
        if (entity.type === 'tag') {
            if (sel.has(entity.id) || exc.has(entity.id)) return false;
            return true;
        }
        const entityTags = Array.isArray(entity.tags) ? entity.tags : getTagsList(entity.id || entity.avatar || entity.name);
        if (exc.size > 0 && entityTags.some((t) => exc.has(t))) return false;
        if (sel.size > 0 && ![...sel].every((t) => entityTags.includes(t))) return false;
        if (filterHidden && entity.hidden) return false;
        return true;
    });
}

// DOM-only UI helpers (no desktop DOM in mobile Compose host)
export function appendTagToList(..._args) { return null; }
export function applyCharacterTagsToMessageDivs(..._args) { return null; }
export function applyTagsOnCharacterSelect(..._args) { return null; }
export function applyTagsOnGroupSelect(..._args) { return null; }
export function chooseBogusFolder(..._args) { return null; }
export function createTagInput(..._args) { return null; }
export function getTagBlock(..._args) { return null; }
export function getTagKeyForEntityElement(..._args) { return null; }
export async function importTags(..._args) { return null; }
export function initTags(..._args) { return null; }
export function loadTagsSettings(..._args) { return null; }
export function printTagFilters(..._args) { return null; }
export function printTagList(..._args) { return null; }
export function searchCharByName(..._args) { return null; }
