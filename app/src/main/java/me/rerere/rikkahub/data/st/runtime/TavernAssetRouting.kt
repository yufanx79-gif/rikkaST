package me.rerere.rikkahub.data.st.runtime

import java.util.Locale

/**
 * Stateless CDN localization, MIME detection, and ST-compat path routing rules
 * extracted from [TavernRuntimeManager] so they can be verified directly on the JVM.
 */
internal object TavernAssetRouting {

    /** 需要本地化的 jsDelivr / CDN 镜像域名（卡脚本与第三方扩展裸 import 的落点）。 */
    val CDN_HOSTS: Set<String> = setOf(
        "cdn.jsdelivr.net",
        "testingcf.jsdelivr.net",
        "fastly.jsdelivr.net",
        "gcore.jsdelivr.net",
        "cdnjs.cloudflare.com",
        "unpkg.com",
        "esm.sh",
        "cdn.bootcdn.net",
        "s4.zstatic.net",
    )

    val OFFLINE_FONT_AND_STYLE_HOSTS: Set<String> = setOf(
        "fonts.googleapis.com",
        "fonts.gstatic.com",
        "use.fontawesome.com",
        "kit.fontawesome.com",
        "at.alicdn.com",
        "ka-f.fontawesome.com",
    )

    private val NPM_DEVERSION_RE = Regex("^/npm/((?:@[^/]+/)?[^/@]+)@[^/]+(.*)$")
    private val JQUERY_CORE_JS_RE = Regex("^jquery(?:-\\d+(?:\\.\\d+)*)?(?:\\.min)?\\.js$")
    private val LODASH_CORE_JS_RE = Regex("^lodash(?:-\\d+(?:\\.\\d+)*)?(?:\\.min)?\\.js$")

    sealed interface CdnFallback {
        data class LocalAsset(val assetPath: String) : CdnFallback
        data class EmptyOfflineStyleOrFont(val lowerPath: String) : CdnFallback
    }

    /** /npm/name@1.2.3/rest → /npm/name/rest（兼容 scoped 包名 @scope/name@1.2.3）。 */
    fun deversionNpm(path: String): String? {
        if (!path.startsWith("/npm/")) return null
        val m = NPM_DEVERSION_RE.find(path) ?: return null
        return "/npm/${m.groupValues[1]}${m.groupValues[2]}"
    }

    /**
     * 将常见 CDN 脚本/样式文件名精确映射到内置 `st-runtime/vendor/` 资产或离线空样式/字体响应。
     * 注意：仅对核心库文件名做精确匹配，避免把 `jquery-ui.min.js`、`vue-demi.js` 等扩展包误替换为核心库。
     */
    fun resolveCdnFallback(rawPath: String): CdnFallback? {
        val lowerPath = rawPath.substringBefore('?').substringBefore('#').lowercase(Locale.ROOT)
        val fileName = lowerPath.substringAfterLast('/')
        if (fileName.isEmpty()) return null
        return when {
            JQUERY_CORE_JS_RE.matches(fileName) ->
                CdnFallback.LocalAsset("st-runtime/vendor/lib/jquery-3.5.1.min.js")
            fileName == "vue-router.global.prod.min.js" || fileName == "vue-router.global.prod.js" ->
                CdnFallback.LocalAsset("st-runtime/vendor/lib/vue-router.global.prod.js")
            fileName == "vue.runtime.global.prod.min.js" || fileName == "vue.runtime.global.prod.js" ->
                CdnFallback.LocalAsset("st-runtime/vendor/lib/vue.runtime.global.prod.js")
            LODASH_CORE_JS_RE.matches(fileName) ->
                CdnFallback.LocalAsset("st-runtime/vendor/lib/lodash.min.js")
            fileName.startsWith("toastr") && fileName.endsWith(".js") ->
                CdnFallback.LocalAsset("st-runtime/vendor/lib/toastr.min.js")
            fileName.startsWith("select2") && fileName.endsWith(".js") ->
                CdnFallback.LocalAsset("st-runtime/vendor/lib/select2.min.js")
            fileName.startsWith("select2") && fileName.endsWith(".css") ->
                CdnFallback.LocalAsset("st-runtime/vendor/lib/select2.min.css")
            fileName.startsWith("katex") && fileName.endsWith(".js") ->
                CdnFallback.LocalAsset("st-runtime/vendor/katex/katex.min.js")
            fileName.startsWith("katex") && fileName.endsWith(".css") ->
                CdnFallback.LocalAsset("st-runtime/vendor/katex/katex.min.css")
            fileName.contains("font-awesome") || fileName.contains("fontawesome") ||
                fileName.endsWith(".css") || fileName.endsWith(".woff2") ||
                fileName.endsWith(".woff") || fileName.endsWith(".ttf") ->
                CdnFallback.EmptyOfflineStyleOrFont(lowerPath)
            else -> null
        }
    }

    fun mimeOf(path: String): String {
        val clean = path.substringBefore('?').substringBefore('#').trim().lowercase(Locale.ROOT)
        return when {
            clean.endsWith(".html") || clean.endsWith(".htm") -> "text/html"
            clean.endsWith(".js") || clean.endsWith(".mjs") || clean.endsWith("+esm") -> "application/javascript"
            clean.endsWith(".css") -> "text/css"
            clean.endsWith(".json") || clean.endsWith(".map") -> "application/json"
            clean.endsWith(".wasm") -> "application/wasm"
            clean.endsWith(".png") -> "image/png"
            clean.endsWith(".jpg") || clean.endsWith(".jpeg") -> "image/jpeg"
            clean.endsWith(".webp") -> "image/webp"
            clean.endsWith(".gif") -> "image/gif"
            clean.endsWith(".svg") -> "image/svg+xml"
            clean.endsWith(".avif") -> "image/avif"
            clean.endsWith(".bmp") -> "image/bmp"
            clean.endsWith(".ico") -> "image/x-icon"
            clean.endsWith(".woff2") -> "font/woff2"
            clean.endsWith(".woff") -> "font/woff"
            clean.endsWith(".ttf") -> "font/ttf"
            clean.endsWith(".otf") -> "font/otf"
            clean.endsWith(".mp3") -> "audio/mpeg"
            clean.endsWith(".wav") -> "audio/wav"
            clean.endsWith(".ogg") -> "audio/ogg"
            clean.endsWith(".mp4") -> "video/mp4"
            clean.endsWith(".webm") -> "video/webm"
            clean.endsWith(".xml") -> "application/xml"
            clean.endsWith(".txt") -> "text/plain"
            else -> "application/octet-stream"
        }
    }
}

/**
 * 纯函数版 ST 兼容模块路径解析（无 Android 依赖，供单测直接驱动）。
 *
 * 第三方插件位于 `/scripts/extensions/third-party/<folder>/`，入口可能在子目录
 * （`index.js` vs `dist/index.js`），因此同一个相对导入会归一化成不同 URL：
 *
 * | 插件入口 | 写法 | 归一化 URL |
 * |---|---|---|
 * | `index.js` | `../../../script.js` | `/scripts/script.js` |
 * | `dist/index.js` | `../../../script.js` | `/script.js` |
 * | `index.js` | `../../../lib/yaml.esm.js` | `/scripts/lib/yaml.esm.js` |
 * | `dist/index.js` | `../../../../lib/x.js` | `/scripts/extensions/lib/x.js` |
 *
 * 实测（dev-scripts/plugin_compat_lab.mjs，38 个真实社区插件）：
 * 不做归一化时有 7 个插件因落错层级而整模块加载失败；归一化后全部通过。
 */
internal fun resolveStCompatShimPathPure(
    path: String,
    exists: (String) -> Boolean = { false },
): String? {
    // 根级文件名特判。
    //
    // `script.js` / `lib.js` 在 ST 里位于 public/ 根。插件上溯层数随入口深度变化，
    // 同一个文件会得到 /script.js、/scripts/script.js、/scripts/extensions/script.js
    // 等多种形态，全部映射回根级 shim（保持同一模块实例）。
    //
    // 注意：不能把「折叠 extensions/」当成通用规则——`/scripts/extensions/regex/engine.js`
    // 是 ST 的真实路径（public/scripts/extensions/regex/engine.js），折叠会破坏它。
    // 这里只对这两个根级文件名做后缀匹配。
    if (path == "/script.js" || path.endsWith("/script.js") && path.startsWith("/scripts/")) {
        return "st-runtime/st-compat/script.js"
    }
    if (path == "/lib.js" || path.endsWith("/lib.js") && path.startsWith("/scripts/")) {
        return "st-runtime/st-compat/lib.js"
    }
    val collapsed = path

    // public/lib 运行时库（yaml / zod / dompurify / eventemitter / dialog-polyfill …）
    //
    // 插件上溯层数不同会得到多种形态，全部要命中 vendor/lib：
    //   /lib/yaml.esm.js
    //   /scripts/lib/yaml.esm.js
    //   /scripts/extensions/lib/yaml.esm.js
    //   /scripts/extensions/third-party/x/lib/yaml.esm.js
    Regex("^/(?:[A-Za-z0-9_.-]+/)*lib/([A-Za-z0-9_.-]+)$").find(collapsed)?.let { m ->
        val rel = m.groupValues[1]
        if (!isPlausibleStModulePathPure(rel)) return null
        return "st-runtime/vendor/lib/$rel"
    }

    // 顶层 scripts 模块。
    //
    // 上溯过深时会多出一层 `extensions/`（如 /scripts/extensions/extensions.js）。
    // 判断依据是「去掉这层之后是否对应一个真实存在的 st-compat 模块」——
    // 这样既不会破坏 /scripts/extensions/regex/engine.js 这类真实子目录，
    // 也不需要维护一份永远会漏的目录白名单。
    if (collapsed.startsWith("/scripts/extensions/")) {
        val inner = collapsed.removePrefix("/scripts/extensions/")
        if (isPlausibleStModulePathPure(inner) && exists(inner)) {
            return "st-runtime/st-compat/$inner"
        }
        val withoutExt = collapsed.removePrefix("/scripts/")
        if (!isPlausibleStModulePathPure(withoutExt)) return null
        return "st-runtime/st-compat/$withoutExt"
    }
    return when {
        collapsed == "/scripts/events.js" -> "st-runtime/vendor/st/events.js"
        collapsed == "/scripts/eventemitter.js" -> "st-runtime/vendor/st/eventemitter.js"
        collapsed.startsWith("/shims/") -> {
            val rel = collapsed.removePrefix("/shims/")
            if (!isPlausibleStModulePathPure(rel)) return null
            "st-runtime/shims/$rel"
        }
        collapsed.startsWith("/vendor/") -> {
            val rel = collapsed.removePrefix("/vendor/")
            if (!isPlausibleStModulePathPure(rel)) return null
            "st-runtime/vendor/$rel"
        }
        collapsed.startsWith("/st-compat/") -> {
            val rel = collapsed.removePrefix("/st-compat/")
            if (!isPlausibleStModulePathPure(rel)) return null
            "st-runtime/st-compat/$rel"
        }
        collapsed.startsWith("/scripts/") -> {
            val rel = collapsed.removePrefix("/scripts/")
            if (!isPlausibleStModulePathPure(rel)) return null
            "st-runtime/st-compat/$rel"
        }
        // Root sibling imports resolved from /script.js or /lib.js (e.g. /message-formatter.js)
        collapsed.startsWith("/") && collapsed.indexOf('/', 1) < 0 -> {
            val rel = collapsed.removePrefix("/")
            if (!isPlausibleStModulePathPure(rel) || !exists(rel)) return null
            "st-runtime/st-compat/$rel"
        }
        else -> null
    }
}

/** 兼容层路径形态校验：`xxx.js` 或 `a/b.js`（段字符白名单，防目录穿越）。 */
internal fun isPlausibleStModulePathPure(rel: String): Boolean {
    if (!(rel.endsWith(".js") || rel.endsWith(".mjs"))) return false
    val segs = rel.split('/')
    if (segs.isEmpty()) return false
    return segs.all { seg ->
        seg.isNotEmpty() && seg != "." && seg != ".." && seg.none { c ->
            !(c.isLetterOrDigit() || c == '_' || c == '-' || c == '.')
        }
    }
}
