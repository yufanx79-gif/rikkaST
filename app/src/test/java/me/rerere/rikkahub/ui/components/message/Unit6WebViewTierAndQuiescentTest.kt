package me.rerere.rikkahub.ui.components.message

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class Unit6WebViewTierAndQuiescentTest {

    @Test
    fun tier0StaticNativeStrictlyAcceptsPlainMarkupAndProtectsStyledStatusCards() {
        val plain = "<p>第一章：启程</p><br><ul><li>装备：铁剑</li><li>金币：50</li></ul>"
        assertEquals(PanelRenderTier.STATIC_NATIVE, HtmlPanelTierClassifier.classify(plain))
        val extracted = HtmlPanelTierClassifier.extractPlainTextForNativeRender(plain)
        assertTrue(extracted.contains("第一章：启程"))
        assertTrue(extracted.contains("• 装备：铁剑"))

        // Styled status card MUST NOT be downgraded to plain native text
        val styledCard = """<div style="background:linear-gradient(90deg,#222,#444);border-radius:12px;padding:8px">HP: 100/100</div>"""
        assertEquals(PanelRenderTier.PANEL_LITE, HtmlPanelTierClassifier.classify(styledCard))

        val classCard = """<div class="status-bar"><span>MP 80</span></div>"""
        assertEquals(PanelRenderTier.PANEL_LITE, HtmlPanelTierClassifier.classify(classCard))
    }

    @Test
    fun tier1PanelLiteRoutesSelfContainedInteractivePanelsAndTier2ProtectsHeavyRuntimePanels() {
        val liteInteractive = """
            <style>.card{padding:8px;border-radius:8px;}</style>
            <div class="card"><button id="b">切换</button><div id="out">0</div></div>
            <script>document.getElementById('b').onclick = () => { document.getElementById('out').textContent = '1'; };</script>
        """.trimIndent()
        assertEquals(PanelRenderTier.PANEL_LITE, HtmlPanelTierClassifier.classify(liteInteractive))
        assertEquals("panel-lite.html", HtmlPanelTierClassifier.resolveEntryFile(PanelRenderTier.PANEL_LITE))

        val vuePanel = """<div id="app">{{ hp }}</div><script>Vue.createApp({ data: () => ({ hp: 100 }) }).mount('#app');</script>"""
        assertEquals(PanelRenderTier.PANEL_FULL, HtmlPanelTierClassifier.classify(vuePanel))
        assertEquals("panel.html", HtmlPanelTierClassifier.resolveEntryFile(PanelRenderTier.PANEL_FULL))

        val mvuPanel = """<div id="s"></div><script>const v = Mvu.getMvuData();</script>"""
        assertEquals(PanelRenderTier.PANEL_FULL, HtmlPanelTierClassifier.classify(mvuPanel))

        val jqueryPanel = """<div id="s"></div><script>$('#s').text('ready');</script>"""
        assertEquals(PanelRenderTier.PANEL_FULL, HtmlPanelTierClassifier.classify(jqueryPanel))

        val esmPanel = """<script type="module">import { eventSource } from '/scripts/events.js';</script>"""
        assertEquals(PanelRenderTier.PANEL_FULL, HtmlPanelTierClassifier.classify(esmPanel))
    }

    @Test
    fun detachedPanelWebViewCacheSupportsHighMemoryTierUpTo16() {
        val prev = DetachedPanelWebViewCache.dynamicMaxDetached
        try {
            DetachedPanelWebViewCache.dynamicMaxDetached = ActivePanelWebViewPool.MEM_TIER_HIGH_LIMIT
            assertEquals(16, DetachedPanelWebViewCache.effectiveMaxDetached())

            DetachedPanelWebViewCache.dynamicMaxDetached = ActivePanelWebViewPool.MEM_TIER_MID_LIMIT
            assertEquals(8, DetachedPanelWebViewCache.effectiveMaxDetached())

            DetachedPanelWebViewCache.dynamicMaxDetached = ActivePanelWebViewPool.MEM_TIER_LOW_LIMIT
            assertEquals(4, DetachedPanelWebViewCache.effectiveMaxDetached())
        } finally {
            DetachedPanelWebViewCache.dynamicMaxDetached = prev
        }
    }

    @Test
    fun styledRpgCardsLinksAndCaseInsensitiveKatexOrVueDirectivesRouteSafely() {
        // Inline styled RPG card and <a> link MUST NOT be stripped to STATIC_NATIVE
        val rpgCard = """<div style="color:#eee"><b>HP: 100</b></div>"""
        assertEquals(PanelRenderTier.PANEL_LITE, HtmlPanelTierClassifier.classify(rpgCard))

        val linkHtml = """<p>查看 <a href="https://example.com">攻略</a></p>"""
        assertEquals(PanelRenderTier.PANEL_LITE, HtmlPanelTierClassifier.classify(linkHtml))

        // Case-insensitive KaTeX, renderMathInElement, Vue directives -> PANEL_FULL
        val katexPanel = "<div>$$" + "x^2$$</div><script>renderMathInElement(document.body);</script>"
        assertEquals(PanelRenderTier.PANEL_FULL, HtmlPanelTierClassifier.classify(katexPanel))

        val katexUpper = """<div><script>KaTeX.render('a+b', el);</script></div>"""
        assertEquals(PanelRenderTier.PANEL_FULL, HtmlPanelTierClassifier.classify(katexUpper))

        val vueDirectivePanel = """<div v-if="hp > 0">Alive</div>"""
        assertEquals(PanelRenderTier.PANEL_FULL, HtmlPanelTierClassifier.classify(vueDirectivePanel))
    }

    @Test
    fun panelInstanceKeyAndMixedSubKeyDecoupleFromContentHashForStableMessages() {
        val beforeStreamEnd = resolvePanelInstanceKey("msg_42", "<p>hel</p>".hashCode(), 0, "panel-lite.html")
        val afterStreamEnd = resolvePanelInstanceKey("msg_42", "<p>hello world</p>".hashCode(), 0, "panel-lite.html")
        assertEquals(beforeStreamEnd, afterStreamEnd)
        assertEquals("msg_42#0#panel-lite.html", afterStreamEnd)

        // Crash count or tier entry file change still forces a fresh WebView
        val afterCrash = resolvePanelInstanceKey("msg_42", "<p>hello world</p>".hashCode(), 1, "panel-lite.html")
        val afterTierChange = resolvePanelInstanceKey("msg_42", "<p>hello world</p>".hashCode(), 0, "panel.html")
        assertTrue(afterCrash != afterStreamEnd)
        assertTrue(afterTierChange != afterStreamEnd)

        // Anonymous preview (null/blank messageKey) falls back to contentHash to prevent collisions
        val anonA = resolvePanelInstanceKey(null, 111, 0, "panel.html")
        val anonB = resolvePanelInstanceKey(null, 222, 0, "panel.html")
        assertTrue(anonA != anonB)

        // Multi-HTML-block subKey must also stay stable across contentHash changes (10号 audit fix)
        assertEquals("msg_99", resolveMixedPanelSubKey("msg_99", 0, 1, 100))
        val multiBefore = resolveMixedPanelSubKey("msg_99", 1, 2, 100)
        val multiAfter = resolveMixedPanelSubKey("msg_99", 1, 2, 999)
        assertEquals("msg_99#p1", multiBefore)
        assertEquals(multiBefore, multiAfter)
        assertTrue(resolveMixedPanelSubKey(null, 1, 2, 100) != resolveMixedPanelSubKey(null, 1, 2, 999))
    }

    @Test
    fun dehydrateThenReleaseCoordinatorAvoidsRaceAndDestroysOnceOnMainThread() {
        // Case 1: Normal dehydrate callback completes before timeout
        val events = mutableListOf<String>()
        var timeoutCancelled = false
        var destroyCount = 0
        var mainCalls = 0
        var savedPayload: String? = null
        DehydrateThenReleaseCoordinator.execute(
            timeoutMs = 250L,
            evaluateDehydrate = { onResult ->
                events += "eval"
                onResult("{\"state\":{},\"html\":\"<div/>\"}")
            },
            scheduleTimeout = { _, _ -> { timeoutCancelled = true } },
            runOnMain = { block -> mainCalls++; block() },
            onDehydratePayload = { raw -> events += "save"; savedPayload = raw },
            onFinalizeDestroy = { events += "destroy"; destroyCount++ },
        )
        assertEquals(listOf("eval", "save", "destroy"), events)
        assertEquals(1, destroyCount)
        assertEquals(1, mainCalls)
        assertTrue(timeoutCancelled)
        assertTrue(savedPayload!!.contains("state"))

        // Case 2: Timeout fires first, late callback must NOT destroy a second time
        var capturedTimeout: (() -> Unit)? = null
        var capturedEvalCb: ((String?) -> Unit)? = null
        var timeoutDestroyCount = 0
        DehydrateThenReleaseCoordinator.execute(
            timeoutMs = 250L,
            evaluateDehydrate = { onResult -> capturedEvalCb = onResult },
            scheduleTimeout = { _, onTimeout -> capturedTimeout = onTimeout; ({}) },
            runOnMain = { block -> block() },
            onDehydratePayload = { },
            onFinalizeDestroy = { timeoutDestroyCount++ },
        )
        assertEquals(0, timeoutDestroyCount)
        capturedTimeout!!.invoke()
        assertEquals(1, timeoutDestroyCount)
        capturedEvalCb!!.invoke("{\"state\":{},\"html\":\"late\"}")
        assertEquals(1, timeoutDestroyCount)

        // Case 3: evaluateDehydrate throws -> immediately destroys once on main
        var errorDestroyCount = 0
        DehydrateThenReleaseCoordinator.execute(
            timeoutMs = 250L,
            evaluateDehydrate = { throw IllegalStateException("WebView already dead") },
            scheduleTimeout = { _, _ -> ({}) },
            runOnMain = { block -> block() },
            onDehydratePayload = { },
            onFinalizeDestroy = { errorDestroyCount++ },
        )
        assertEquals(1, errorDestroyCount)
    }

    @Test
    fun extractPlainTextForNativeRenderDoesNotDoubleDecodeAmpEntities() {
        val html = "<p>&amp;lt;script&amp;gt;alert(1)&amp;lt;/script&amp;gt;</p>"
        val text = HtmlPanelTierClassifier.extractPlainTextForNativeRender(html)
        assertEquals("&lt;script&gt;alert(1)&lt;/script&gt;", text)
    }

    @Test
    fun singleActivePoolEvictsLatestAndVisibleUnlessPinnedLive() {
        ActivePanelWebViewPool.clearAll()
        try {
            // Unpinned LATEST_FLOOR panel A MUST be evicted when B acquires with forceSingleActiveEvict=true
            ActivePanelWebViewPool.acquire(
                key = "panel-a",
                maxActive = 1,
                priority = PanelPoolPriority.LATEST_FLOOR,
                forceSingleActiveEvict = true,
            )
            assertTrue("panel-a" in ActivePanelWebViewPool.activeKeysFlow.value)

            ActivePanelWebViewPool.acquire(
                key = "panel-b",
                maxActive = 1,
                priority = PanelPoolPriority.VISIBLE,
                forceSingleActiveEvict = true,
            )
            assertEquals(setOf("panel-b"), ActivePanelWebViewPool.activeKeysFlow.value)

            // Pinned panel B (IME focused / media playing) MUST stay protected against single-active eviction
            ActivePanelWebViewPool.setPinnedLive("panel-b", true)
            ActivePanelWebViewPool.acquire(
                key = "panel-c",
                maxActive = 1,
                priority = PanelPoolPriority.INTERACTING,
                forceSingleActiveEvict = true,
            )
            assertTrue("panel-b" in ActivePanelWebViewPool.activeKeysFlow.value)
            assertTrue("panel-c" in ActivePanelWebViewPool.activeKeysFlow.value)

            // Unpinning allows normal single-active eviction again
            ActivePanelWebViewPool.setPinnedLive("panel-b", false)
            ActivePanelWebViewPool.acquire(
                key = "panel-d",
                maxActive = 1,
                priority = PanelPoolPriority.INTERACTING,
                forceSingleActiveEvict = true,
            )
            assertEquals(setOf("panel-d"), ActivePanelWebViewPool.activeKeysFlow.value)
        } finally {
            ActivePanelWebViewPool.clearAll()
        }
    }

    @Test
    fun displaySettingDefaultsEnableRoutesOneAndTwoAndKeepRouteThreeOptIn() {
        val ds = me.rerere.rikkahub.data.datastore.DisplaySetting()
        assertTrue(ds.enableWebViewAntiFlickerSafeMode)
        assertTrue(ds.enableSnapshotFirstSingleWebView)
        assertEquals(false, ds.enableSingleWebViewChatStream)
    }
}
