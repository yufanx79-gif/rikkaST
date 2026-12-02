/**
 * rikkaST st-compat: i18n.js
 * SillyTavern 1.19.0 localization parity (addLocaleData, applyLocale, initLocales, t, translate).
 */

let currentLocale = 'zh-cn';
const localeStore = {
    en: {},
    'zh-cn': {},
    'zh-tw': {},
};

export function getCurrentLocale() {
    return currentLocale;
}

export function addLocaleData(locale, data) {
    const key = String(locale || 'en').toLowerCase();
    if (!data || typeof data !== 'object') return false;
    if (!localeStore[key]) localeStore[key] = {};
    Object.assign(localeStore[key], data);
    return true;
}

export function applyLocale(locale) {
    if (locale) currentLocale = String(locale).toLowerCase();
    return currentLocale;
}

export async function initLocales(locale = null) {
    if (locale) currentLocale = String(locale).toLowerCase();
    return currentLocale;
}

export function t(strings, ...values) {
    let key = '';
    if (Array.isArray(strings) && strings.raw) {
        key = strings.reduce((acc, part, i) => acc + part + (i < values.length ? `\${${i}}` : ''), '');
    } else {
        key = String(strings ?? '');
    }
    const dict = localeStore[currentLocale] || {};
    const fallback = localeStore.en || {};
    let resolved = (key in dict) ? String(dict[key]) : ((key in fallback) ? String(fallback[key]) : key);
    if (Array.isArray(strings) && strings.raw) {
        for (let i = 0; i < values.length; i++) {
            resolved = resolved.replaceAll(`\${${i}}`, String(values[i] ?? ''));
        }
    } else if (values.length > 0 && values[0] && typeof values[0] === 'object') {
        for (const [k, v] of Object.entries(values[0])) {
            resolved = resolved.replaceAll(`\${${k}}`, String(v ?? ''));
        }
    }
    return resolved;
}

export function translate(text, key = null) {
    const lookupKey = key || text;
    const translated = t(lookupKey);
    return translated === lookupKey ? String(text ?? '') : translated;
}

export default {
    t,
    translate,
    getCurrentLocale,
    addLocaleData,
    applyLocale,
    initLocales,
};
