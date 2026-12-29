package me.rerere.rikkahub.data.st.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class TavernAssetRoutingTest {

    @Test
    fun `maps bundled vue runtime and vue-router CDN requests locally`() {
        assertEquals(
            TavernAssetRouting.CdnFallback.LocalAsset("st-runtime/vendor/lib/vue.runtime.global.prod.js"),
            TavernAssetRouting.resolveCdnFallback("/npm/vue/dist/vue.runtime.global.prod.min.js"),
        )
        assertEquals(
            TavernAssetRouting.CdnFallback.LocalAsset("st-runtime/vendor/lib/vue.runtime.global.prod.js"),
            TavernAssetRouting.resolveCdnFallback("/npm/vue@3.5.13/dist/vue.runtime.global.prod.js?foo=1"),
        )
        assertEquals(
            TavernAssetRouting.CdnFallback.LocalAsset("st-runtime/vendor/lib/vue-router.global.prod.js"),
            TavernAssetRouting.resolveCdnFallback("/npm/vue-router/dist/vue-router.global.prod.min.js"),
        )
        // Non-runtime compiler build or companion packages must NOT be silently replaced.
        assertNull(TavernAssetRouting.resolveCdnFallback("/npm/vue/dist/vue.global.prod.min.js"))
        assertNull(TavernAssetRouting.resolveCdnFallback("/npm/vue-demi/lib/index.iife.js"))
        assertNull(TavernAssetRouting.resolveCdnFallback("/npm/vuetify/dist/vuetify.min.js"))
    }

    @Test
    fun `maps core jquery and lodash without hijacking jquery-ui or plugins`() {
        assertEquals(
            TavernAssetRouting.CdnFallback.LocalAsset("st-runtime/vendor/lib/jquery-3.5.1.min.js"),
            TavernAssetRouting.resolveCdnFallback("/npm/jquery/dist/jquery.min.js"),
        )
        assertEquals(
            TavernAssetRouting.CdnFallback.LocalAsset("st-runtime/vendor/lib/jquery-3.5.1.min.js"),
            TavernAssetRouting.resolveCdnFallback("/ajax/libs/jquery/3.7.1/jquery-3.7.1.min.js"),
        )
        assertNull(TavernAssetRouting.resolveCdnFallback("/npm/jquery-ui/dist/jquery-ui.min.js"))
        assertNull(TavernAssetRouting.resolveCdnFallback("/npm/jquery-ui-touch-punch/jquery.ui.touch-punch.min.js"))

        assertEquals(
            TavernAssetRouting.CdnFallback.LocalAsset("st-runtime/vendor/lib/lodash.min.js"),
            TavernAssetRouting.resolveCdnFallback("/npm/lodash/lodash.min.js"),
        )
        assertNull(TavernAssetRouting.resolveCdnFallback("/npm/lodash-es/debounce.js"))
    }

    @Test
    fun `offline font and stylesheet requests return empty shim`() {
        val fa = TavernAssetRouting.resolveCdnFallback("/npm/@fortawesome/fontawesome-free/css/all.min.css")
        assertTrue(fa is TavernAssetRouting.CdnFallback.EmptyOfflineStyleOrFont)
        val woff = TavernAssetRouting.resolveCdnFallback("/npm/some-font/regular.woff2?v=1")
        assertTrue(woff is TavernAssetRouting.CdnFallback.EmptyOfflineStyleOrFont)
        assertTrue("testingcf.jsdelivr.net" in TavernAssetRouting.CDN_HOSTS)
        assertTrue("fonts.googleapis.com" in TavernAssetRouting.OFFLINE_FONT_AND_STYLE_HOSTS)
    }

    @Test
    fun `deversionNpm handles scoped and unscoped npm paths`() {
        assertEquals("/npm/json5/+esm", TavernAssetRouting.deversionNpm("/npm/json5@2.2.3/+esm"))
        assertEquals(
            "/npm/@google/genai/+esm",
            TavernAssetRouting.deversionNpm("/npm/@google/genai@2.21.0/+esm"),
        )
        assertNull(TavernAssetRouting.deversionNpm("/gh/user/repo@1.0/index.js"))
        assertNull(TavernAssetRouting.deversionNpm("/npm/klona/+esm"))
    }

    @Test
    fun `all referenced local vendor fallback assets exist on disk`() {
        val candidates = listOf(
            File("src/main/assets"),
            File("app/src/main/assets"),
        )
        val assetsRoot = candidates.firstOrNull { it.isDirectory }
            ?: error("Could not locate app/src/main/assets")
        val paths = listOf(
            "/npm/jquery/dist/jquery.min.js",
            "/npm/vue/dist/vue.runtime.global.prod.min.js",
            "/npm/vue-router/dist/vue-router.global.prod.min.js",
            "/npm/lodash/lodash.min.js",
            "/npm/toastr/build/toastr.min.js",
            "/npm/select2/dist/js/select2.min.js",
            "/npm/select2/dist/css/select2.min.css",
            "/npm/katex/dist/katex.min.js",
            "/npm/katex/dist/katex.min.css",
        )
        for (p in paths) {
            val res = TavernAssetRouting.resolveCdnFallback(p) as TavernAssetRouting.CdnFallback.LocalAsset
            assertTrue("Missing asset for $p -> ${res.assetPath}", File(assetsRoot, res.assetPath).isFile)
        }
    }

    @Test
    fun `mimeOf handles esm query and modern media types`() {
        assertEquals("application/javascript", TavernAssetRouting.mimeOf("/npm/klona@2.0.6/+esm?foo=1"))
        assertEquals("image/avif", TavernAssetRouting.mimeOf("charx_assets/bg.AVIF#top"))
        assertEquals("application/wasm", TavernAssetRouting.mimeOf("tiktoken.wasm"))
        assertEquals("application/octet-stream", TavernAssetRouting.mimeOf("blob.unknown"))
    }
}
