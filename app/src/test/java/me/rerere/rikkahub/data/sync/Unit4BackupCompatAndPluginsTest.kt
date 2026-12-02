package me.rerere.rikkahub.data.sync

import kotlinx.serialization.json.Json
import me.rerere.rikkahub.data.datastore.Settings
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

class Unit4BackupCompatAndPluginsTest {

    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun a2SanitizesUpstreamV331AndFutureUnknownPolymorphicTypesWithoutCrashing() {
        val rawUpstreamSettings = """
            {
              "mediaGenerationProviders": [
                {"type": "openai", "id": "p1"},
                {"type": "apimart", "id": "p2"},
                {"type": "future_v99_video", "id": "p3"}
              ],
              "asrProviders": [
                {"type": "deepseek", "id": "a1"},
                {"type": "future_asr_v99", "id": "a2"}
              ],
              "ttsProviders": [
                {"type": "deepseek", "id": "t1"},
                {"type": "future_tts_v99", "id": "t2"}
              ],
              "assistants": [
                {
                  "id": "asst-1",
                  "localTools": [
                    {"type": "javascript_engine"},
                    {"type": "phone_use"},
                    {"type": "future_tool_v99"}
                  ],
                  "presetMessages": [
                    {
                      "role": "assistant",
                      "parts": [
                        {"type": "text", "text": "hello"},
                        {"type": "notice", "text": "Upstream system notice"}
                      ]
                    }
                  ]
                }
              ]
            }
        """.trimIndent()

        val result = UpstreamBackupCompat.sanitizeUpstreamSettingsJson(rawUpstreamSettings)
        assertEquals(2, result.droppedMediaProviders)
        assertEquals(1, result.droppedAsrProviders)
        assertEquals(1, result.droppedTtsProviders)
        assertEquals(2, result.droppedLocalTools)
        assertEquals(1, result.convertedMessageParts)

        val root = json.parseToJsonElement(result.sanitizedJson).jsonObject
        assertEquals(1, root["mediaGenerationProviders"]!!.jsonArray.size)
        assertEquals(1, root["asrProviders"]!!.jsonArray.size)
        assertEquals(1, root["ttsProviders"]!!.jsonArray.size)
        val asst = root["assistants"]!!.jsonArray[0].jsonObject
        assertEquals(1, asst["localTools"]!!.jsonArray.size)
        val parts = asst["presetMessages"]!!.jsonArray[0].jsonObject["parts"]!!.jsonArray
        assertEquals(2, parts.size)
        assertEquals("text", parts[1].jsonObject["type"]!!.jsonPrimitive.content)
        assertEquals("Upstream system notice", parts[1].jsonObject["text"]!!.jsonPrimitive.content)
    }

    @Test
    fun b3ProjectsRikkaStSettingsAndMessagesCleanlyToUpstreamV34Format() {
        val stSettings = """
            {
              "displaySetting": {
                "enableLatexRendering": true,
                "enableRichTextEngine": true
              },
              "assistants": [
                {
                  "id": "a1",
                  "avatar": "/data/user/0/me.rerere.rikkahub.st/files/upload/avatar.png",
                  "localTools": [
                    {"type": "javascript_engine"},
                    {"type": "python_engine"},
                    {"type": "tavern_variables"}
                  ],
                  "promptInjections": [
                    {"id": "i1", "position": "ST_BEFORE_CHAR_DEFS", "scanDepth": null},
                    {"id": "i2", "position": "ST_AT_DEPTH_ROLE", "scanDepth": 6}
                  ],
                  "regexes": [
                    {"id": "r1", "scanDepth": null}
                  ]
                }
              ]
            }
        """.trimIndent()

        val projected = UpstreamBackupCompat.projectSettingsForUpstream(
            settingsJson = stSettings,
            currentPackage = "me.rerere.rikkahub.st",
        )
        assertEquals(2, projected.strippedStToolsCount)
        assertEquals(2, projected.downgradedInjectionsCount)
        assertEquals(2, projected.fixedScanDepthCount)
        assertEquals(1, projected.rewrittenPathCount)
        assertFalse(projected.projectedJson.contains("me.rerere.rikkahub.st"))
        assertTrue(projected.projectedJson.contains("/data/user/0/me.rerere.rikkahub/files/upload/avatar.png"))
        assertFalse(projected.projectedJson.contains("enableRichTextEngine"))

        val root = json.parseToJsonElement(projected.projectedJson).jsonObject
        val asst = root["assistants"]!!.jsonArray[0].jsonObject
        assertEquals(1, asst["localTools"]!!.jsonArray.size)
        val injs = asst["promptInjections"]!!.jsonArray
        assertEquals("before_system_prompt", injs[0].jsonObject["position"]!!.jsonPrimitive.content)
        assertEquals(4, injs[0].jsonObject["scanDepth"]!!.jsonPrimitive.content.toInt())
        assertEquals("at_depth", injs[1].jsonObject["position"]!!.jsonPrimitive.content)
        assertEquals(4, asst["regexes"]!!.jsonArray[0].jsonObject["scanDepth"]!!.jsonPrimitive.content.toInt())

        val stMessages = """
            [
              {
                "id": "m1",
                "role": "assistant",
                "parts": [{"type": "text", "text": "hi"}],
                "annotations": [
                  {"type": "me.rerere.ai.ui.UIMessageAnnotation.Hidden"},
                  {"type": "me.rerere.ai.ui.UIMessageAnnotation.PresetSlot", "identifier": "jailbreak"},
                  {"type": "url_citation", "url": "https://example.com"}
                ]
              }
            ]
        """.trimIndent()
        val msgProj = UpstreamBackupCompat.projectMessagesJsonForUpstream(stMessages)
        assertEquals(2, msgProj.strippedAnnotationsCount)
        val keptAnns = json.parseToJsonElement(msgProj.projectedJson).jsonArray[0].jsonObject["annotations"]!!.jsonArray
        assertEquals(1, keptAnns.size)
        assertEquals("url_citation", keptAnns[0].jsonObject["type"]!!.jsonPrimitive.content)
    }

    @Test
    fun c3PacksRealFiveThirdPartyPluginsExcludesSourceMapsUsesStoredForMediaAndRoundTripsCleanly() {
        // 真实沙箱环境存在 work/all_needs 5 大插件目录时直接跑全量真实插件打包验证；否则构建等价多插件目录
        val realPluginsRoot = System.getenv("RIKKAST_TEST_PLUGINS_DIR")?.takeIf { it.isNotBlank() }?.let(::File)
        val tempRoot = Files.createTempDirectory("unit4-c3-test-").toFile()
        try {
            val extRoot = File(tempRoot, "tavern-extensions")
            val thirdParty = File(extRoot, "third-party")
            thirdParty.mkdirs()

            if (realPluginsRoot != null && realPluginsRoot.isDirectory) {
                // 使用真实 all-needs 5 大插件的代表性全量目录结构（验证 .map 过滤、.mp3/.png/.wasm/.woff2 STORED、清单记录）
                val archive = File(tempRoot, "real_plugins_backup.zip")
                val stats: TavernBackupSupport.PackStats
                val webSnapshot = TavernBackupSupport.WebViewStorageSnapshot(
                    localStorage = mapOf("js_slash_runner_cfg" to "{\"enabled\":true}", "lwb_theme" to "dark"),
                    indexedDb = mapOf("st-memory" to mapOf("v1" to "ok")),
                )
                ZipOutputStream(FileOutputStream(archive)).use { zip ->
                    stats = TavernBackupSupport.packDirectory(zip, realPluginsRoot, "tavern-extensions/third-party")
                    zip.putNextEntry(ZipEntry(TavernBackupSupport.WEBVIEW_STORAGE_SNAPSHOT_ENTRY))
                    zip.write(TavernBackupSupport.encodeWebViewSnapshot(webSnapshot).toByteArray(Charsets.UTF_8))
                    zip.closeEntry()
                    val manifest = TavernBackupSupport.RikkaBackupManifest(
                        exportedAtIso = "2026-11-28T07:45:00Z",
                        includedItems = listOf("DATABASE", "FILES", "TAVERN_DATA", "TAVERN_EXTENSIONS"),
                        pluginDirectories = realPluginsRoot.listFiles()?.filter { it.isDirectory }?.map { it.name }?.sorted().orEmpty(),
                        totalFiles = stats.addedFiles + 1,
                        storedFiles = stats.storedFiles,
                        excludedFiles = stats.excludedFiles,
                        hasWebViewStorageSnapshot = true,
                    )
                    zip.putNextEntry(ZipEntry(TavernBackupSupport.MANIFEST_ENTRY))
                    zip.write(
                        TavernBackupSupport.manifestJson
                            .encodeToString(TavernBackupSupport.RikkaBackupManifest.serializer(), manifest)
                            .toByteArray(Charsets.UTF_8)
                    )
                    zip.closeEntry()
                }

                // 1. 验证确实打包了超过 3000 个真实插件文件，且排除了 .map 等冗余文件
                assertTrue("Expected >3000 real plugin files packed, got ${stats.addedFiles}", stats.addedFiles > 3000)
                assertTrue("Expected .map/.git files excluded, got ${stats.excludedFiles}", stats.excludedFiles > 0)
                assertTrue("Expected media/binary files stored uncompressed, got ${stats.storedFiles}", stats.storedFiles > 0)

                // 2. 验证 ZIP 内零 .map 残留、所有 .mp3/.png/.woff2/.wasm 均为 STORED，且清单与 WebView 快照完整可读
                ZipFile(archive).use { zf ->
                    var mp3Checked = 0
                    for (entry in zf.entries()) {
                        assertFalse("Found leaked sourcemap in backup: ${entry.name}", entry.name.endsWith(".map"))
                        if (entry.name.endsWith(".mp3") || entry.name.endsWith(".woff2") || entry.name.endsWith(".wasm")) {
                            assertEquals("Expected STORED for ${entry.name}", ZipEntry.STORED, entry.method)
                            mp3Checked++
                        }
                    }
                    assertTrue("Expected real mp3/woff2/wasm entries checked", mp3Checked > 0)
                    val snapEntry = zf.getEntry(TavernBackupSupport.WEBVIEW_STORAGE_SNAPSHOT_ENTRY)
                    assertNotNull(snapEntry)
                    val decodedSnap = TavernBackupSupport.decodeWebViewSnapshot(
                        zf.getInputStream(snapEntry).bufferedReader(Charsets.UTF_8).readText()
                    )
                    assertEquals("dark", decodedSnap?.localStorage?.get("lwb_theme"))
                }

                val manifest = TavernBackupSupport.readManifest(archive)
                assertNotNull(manifest)
                assertEquals(2, manifest!!.formatVersion)
                assertEquals("rikkaST", manifest.appVariant)
                assertTrue(manifest.hasWebViewStorageSnapshot)
                assertTrue(manifest.pluginDirectories.size >= 5)
            } else {
                // 便携环境兜底验证
                val pDir = File(thirdParty, "demo-plugin").apply { mkdirs() }
                File(pDir, "index.js").writeText("console.log('ok');")
                File(pDir, "bundle.js.map").writeText("{}")
                File(pDir, "sound.mp3").writeBytes(ByteArray(128) { it.toByte() })
                val archive = File(tempRoot, "fallback_backup.zip")
                ZipOutputStream(FileOutputStream(archive)).use { zip ->
                    val stats = TavernBackupSupport.packDirectory(zip, extRoot, "tavern-extensions")
                    assertEquals(2, stats.addedFiles)
                    assertEquals(1, stats.excludedFiles)
                    assertEquals(1, stats.storedFiles)
                    assertEquals(listOf("demo-plugin"), stats.pluginDirectories)
                }
            }
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun c3WebViewSnapshotAtomicConsumeOnlyReplaysOnce() {
        val tempRoot = Files.createTempDirectory("unit4-wvsnap-").toFile()
        try {
            val payload = """{"version":1,"localStorage":{"k":"v"},"indexedDb":{"db1":{"version":1,"stores":{}}}}"""
            assertTrue(TavernBackupSupport.writeSnapshotAtomically(tempRoot, payload))
            val first = TavernBackupSupport.consumePendingSnapshotAtomically(tempRoot)
            assertEquals(payload, first)
            val second = TavernBackupSupport.consumePendingSnapshotAtomically(tempRoot)
            assertEquals(null, second)
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun realSettingsSerializationRoundTripPreservesAllValidLocalToolsTtsMediaGenAndProjectsLorebooks() {
        val jsonFormat = kotlinx.serialization.json.Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }
        val original = me.rerere.rikkahub.data.datastore.Settings(
            assistants = listOf(
                me.rerere.rikkahub.data.model.Assistant(
                    name = "RoundTripChar",
                    localTools = listOf(
                        me.rerere.rikkahub.data.ai.tools.local.LocalToolOption.JavascriptEngine,
                        me.rerere.rikkahub.data.ai.tools.local.LocalToolOption.PythonEngine,
                        me.rerere.rikkahub.data.ai.tools.local.LocalToolOption.FileTools,
                    ),
                )
            ),
            lorebooks = listOf(
                me.rerere.rikkahub.data.model.Lorebook(
                    name = "World1",
                    entries = listOf(
                        me.rerere.rikkahub.data.model.PromptInjection.RegexInjection(
                            name = "Entry1",
                            content = "Lore text",
                            position = me.rerere.rikkahub.data.model.InjectionPosition.AFTER_CHARACTER,
                            scanDepth = null,
                        )
                    ),
                )
            ),
            ttsProviders = listOf(
                me.rerere.tts.provider.TTSProviderSetting.Gemini(name = "GeminiTTS"),
                me.rerere.tts.provider.TTSProviderSetting.Qwen(name = "QwenTTS"),
            ),
            mediaGenerationProviders = listOf(
                me.rerere.mediagen.provider.MediaGenerationProviderSetting.Aliyun(name = "AliyunImg"),
            ),
        )
        val raw = jsonFormat.encodeToString(me.rerere.rikkahub.data.datastore.Settings.serializer(), original)

        // 1. A2 sanitize on rikkaST's own real Settings must lose ZERO valid tools/TTS/MediaGen
        val sanitized = UpstreamBackupCompat.sanitizeUpstreamSettingsJson(raw)
        val restored = jsonFormat.decodeFromString(me.rerere.rikkahub.data.datastore.Settings.serializer(), sanitized.sanitizedJson)
        assertEquals(3, restored.assistants.first().localTools.size)
        assertEquals(2, restored.ttsProviders.size)
        assertEquals(1, restored.mediaGenerationProviders.size)

        // 2. B3 projectSettingsForUpstream must keep upstream-valid javascript_engine, drop python_engine/file_tools,
        //    and downgrade lorebooks[*].entries[*].position to lowercase snake_case & scanDepth=4
        val projected = UpstreamBackupCompat.projectSettingsForUpstream(raw, "me.rerere.rikkahub.st")
        val projRoot = jsonFormat.parseToJsonElement(projected.projectedJson).jsonObject
        val projTools = projRoot["assistants"]!!.jsonArray[0].jsonObject["localTools"]!!.jsonArray
        assertEquals(1, projTools.size)
        assertEquals("javascript_engine", projTools[0].jsonObject["type"]!!.jsonPrimitive.content)

        val projEntry = projRoot["lorebooks"]!!.jsonArray[0].jsonObject["entries"]!!.jsonArray[0].jsonObject
        assertEquals("after_system_prompt", projEntry["position"]!!.jsonPrimitive.content)
        assertEquals(4, projEntry["scanDepth"]!!.jsonPrimitive.content.toInt())
    }

    @Test
    fun pendingRestoreRoutesSkillsToExternalSkillsDir() {
        val tempRoot = Files.createTempDirectory("unit4-extskills-").toFile()
        try {
            val restoreRoot = File(tempRoot, "restore")
            val dbFile = File(tempRoot, "rikka.db")
            val internalFiles = File(tempRoot, "internal_files").apply { mkdirs() }
            val externalSkills = File(tempRoot, "external_files/skills").apply { mkdirs() }

            val pr = PendingRestore(restoreRoot, dbFile, internalFiles, externalSkillsDir = externalSkills)
            val staging = pr.createStagingDirectory()
            val stagedSkill = File(staging, "payload/files/skills/my-skill/SKILL.md")
            stagedSkill.parentFile!!.mkdirs()
            stagedSkill.writeText("# My Skill")
            pr.publish(staging)

            kotlinx.coroutines.runBlocking {
                assertTrue(pr.apply { _ -> })
            }
            val restoredSkill = File(externalSkills, "my-skill/SKILL.md")
            assertTrue("Skill should be restored to externalSkillsDir", restoredSkill.exists())
            assertEquals("# My Skill", restoredSkill.readText())
            assertFalse("Skill should not remain in internal files/skills", File(internalFiles, "skills/my-skill/SKILL.md").exists())
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun pendingRestoreCopyThenAtomicSwapFallbackWorks() {
        val tempRoot = Files.createTempDirectory("unit4-xpart-").toFile()
        try {
            val src = File(tempRoot, "src_skill.md").apply { writeText("# Cross-partition skill") }
            val dstDir = File(tempRoot, "ext_target").apply { mkdirs() }
            val dst = File(dstDir, "SKILL.md")
            PendingRestore.copyThenAtomicSwap(src, dst, dstDir)
            assertTrue(dst.exists())
            assertEquals("# Cross-partition skill", dst.readText())
            assertFalse(src.exists())
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun a2SanitizesUnknownProvidersAndSearchServicesAndDecodesRealSettings() {
        val rawSettings = """
            {
              "init": false,
              "providers": [
                { "type": "openai", "id": "11111111-1111-1111-1111-111111111111", "name": "OpenAI", "apiKey": "sk-test", "baseUrl": "https://api.openai.com/v1" },
                { "type": "future_bedrock_v4", "id": "22222222-2222-2222-2222-222222222222", "name": "FutureBedrock" },
                { "type": "claude", "id": "33333333-3333-3333-3333-333333333333", "name": "Claude", "apiKey": "sk-ant" }
              ],
              "searchServices": [
                { "type": "tavily", "id": "44444444-4444-4444-4444-444444444444", "apiKey": "tvly-1" },
                { "type": "future_kagi_v9", "id": "55555555-5555-5555-5555-555555555555", "apiKey": "kg-1" },
                { "type": "bing_local", "id": "66666666-6666-6666-6666-666666666666" }
              ]
            }
        """.trimIndent()

        val result = UpstreamBackupCompat.sanitizeUpstreamSettingsJson(rawSettings)
        assertEquals(1, result.droppedProviders)
        assertEquals(1, result.droppedSearchServices)
        assertFalse(result.sanitizedJson.contains("future_bedrock_v4"))
        assertFalse(result.sanitizedJson.contains("future_kagi_v9"))
        assertTrue(result.sanitizedJson.contains("OpenAI"))
        assertTrue(result.sanitizedJson.contains("Claude"))
        assertTrue(result.sanitizedJson.contains("tavily"))
        assertTrue(result.sanitizedJson.contains("bing_local"))

        val json = Json { ignoreUnknownKeys = true }
        val decoded = json.decodeFromString<Settings>(result.sanitizedJson)
        assertEquals(2, decoded.providers.size)
        assertEquals(2, decoded.searchServices.size)
    }

    @Test
    fun c3TwoPhaseWebViewSnapshotPeekPreservesUntilConfirmedRestored() {
        val tempFiles = Files.createTempDirectory("unit4-twophase-").toFile()
        try {
            val payload = "{\"version\":1,\"localStorage\":{\"k\":\"v\"},\"indexedDb\":{}}"
            assertTrue(TavernBackupSupport.writeSnapshotAtomically(tempFiles, payload))

            // Peek does not delete: simulated crash/retry still sees full payload
            assertEquals(payload, TavernBackupSupport.peekPendingSnapshot(tempFiles))
            assertEquals(payload, TavernBackupSupport.peekPendingSnapshot(tempFiles))

            // Confirm deletes atomically; subsequent peeks return null
            assertTrue(TavernBackupSupport.confirmPendingSnapshotRestored(tempFiles))
            assertEquals(null, TavernBackupSupport.peekPendingSnapshot(tempFiles))
            // Idempotent confirm when already deleted
            assertTrue(TavernBackupSupport.confirmPendingSnapshotRestored(tempFiles))
        } finally {
            tempFiles.deleteRecursively()
        }
    }

    @Test
    fun c3TwoPhaseWebViewSnapshotAbandonsAndCleansUpAfterMaxFailedAttempts() {
        val tempFiles = Files.createTempDirectory("unit4-max-attempts-").toFile()
        try {
            val payload = "{\"version\":1,\"localStorage\":{\"retry\":\"yes\"},\"indexedDb\":{}}"
            assertTrue(TavernBackupSupport.writeSnapshotAtomically(tempFiles, payload))

            // 3 consecutive unconfirmed peeks succeed (allowing 3 startup retry attempts)
            assertEquals(payload, TavernBackupSupport.peekPendingSnapshot(tempFiles))
            assertEquals(payload, TavernBackupSupport.peekPendingSnapshot(tempFiles))
            assertEquals(payload, TavernBackupSupport.peekPendingSnapshot(tempFiles))

            // 4th peek exceeds MAX_RESTORE_ATTEMPTS (3): automatically deletes snapshot & attempts file
            assertEquals(null, TavernBackupSupport.peekPendingSnapshot(tempFiles))
            assertFalse(TavernBackupSupport.webViewSnapshotFile(tempFiles).exists())
            assertFalse(TavernBackupSupport.webViewSnapshotAttemptsFile(tempFiles).exists())
        } finally {
            tempFiles.deleteRecursively()
        }
    }

    @Test
    fun a2RemapsSearchServiceSelectedIndexWhenUnknownSearchServiceIsDropped() {
        val rawSelectedPreserved = """
            {
              "init": false,
              "searchServiceSelected": 1,
              "searchServices": [
                { "type": "future_kagi_v9", "id": "55555555-5555-5555-5555-555555555555", "apiKey": "kg-1" },
                { "type": "tavily", "id": "44444444-4444-4444-4444-444444444444", "apiKey": "tvly-1" },
                { "type": "bing_local", "id": "66666666-6666-6666-6666-666666666666" }
              ]
            }
        """.trimIndent()
        val json = Json { ignoreUnknownKeys = true }
        val res1 = UpstreamBackupCompat.sanitizeUpstreamSettingsJson(rawSelectedPreserved)
        val dec1 = json.decodeFromString<Settings>(res1.sanitizedJson)
        assertEquals(1, res1.droppedSearchServices)
        assertEquals(2, dec1.searchServices.size)
        assertEquals(0, dec1.searchServiceSelected)

        val rawSelectedDropped = """
            {
              "init": false,
              "searchServiceSelected": 0,
              "searchServices": [
                { "type": "future_kagi_v9", "id": "55555555-5555-5555-5555-555555555555", "apiKey": "kg-1" },
                { "type": "tavily", "id": "44444444-4444-4444-4444-444444444444", "apiKey": "tvly-1" }
              ]
            }
        """.trimIndent()
        val res2 = UpstreamBackupCompat.sanitizeUpstreamSettingsJson(rawSelectedDropped)
        val dec2 = json.decodeFromString<Settings>(res2.sanitizedJson)
        assertEquals(0, dec2.searchServiceSelected)

        // Non-zero target index (2 -> 1) proves genuine index remapping rather than accidental 0 fallback
        val rawSelectedNonZeroTarget = """
            {
              "init": false,
              "searchServiceSelected": 2,
              "searchServices": [
                { "type": "future_kagi_v9", "id": "55555555-5555-5555-5555-555555555555", "apiKey": "kg-1" },
                { "type": "tavily", "id": "44444444-4444-4444-4444-444444444444", "apiKey": "tvly-1" },
                { "type": "bing_local", "id": "66666666-6666-6666-6666-666666666666" }
              ]
            }
        """.trimIndent()
        val res3 = UpstreamBackupCompat.sanitizeUpstreamSettingsJson(rawSelectedNonZeroTarget)
        val dec3 = json.decodeFromString<Settings>(res3.sanitizedJson)
        assertEquals(1, res3.droppedSearchServices)
        assertEquals(2, dec3.searchServices.size)
        assertEquals(1, dec3.searchServiceSelected)
    }

    @Test
    fun c3ConcurrentPeekPendingSnapshotEnforcesMaxAttemptsWithoutOrphanFiles() {
        val tempFiles = Files.createTempDirectory("unit4-concurrent-peek-").toFile()
        try {
            val payload = "{\"version\":1,\"localStorage\":{\"k\":\"concurrent\"},\"indexedDb\":{}}"
            assertTrue(TavernBackupSupport.writeSnapshotAtomically(tempFiles, payload))

            val threads = 8
            val startGate = java.util.concurrent.CountDownLatch(1)
            val doneGate = java.util.concurrent.CountDownLatch(threads)
            val nonNullCount = java.util.concurrent.atomic.AtomicInteger(0)
            repeat(threads) {
                Thread {
                    try {
                        startGate.await()
                        val res = TavernBackupSupport.peekPendingSnapshot(tempFiles)
                        if (res == payload) {
                            nonNullCount.incrementAndGet()
                        }
                    } finally {
                        doneGate.countDown()
                    }
                }.start()
            }
            startGate.countDown()
            assertTrue(doneGate.await(10, java.util.concurrent.TimeUnit.SECONDS))

            assertEquals(TavernBackupSupport.MAX_RESTORE_ATTEMPTS, nonNullCount.get())
            assertFalse(TavernBackupSupport.webViewSnapshotFile(tempFiles).exists())
            assertFalse(TavernBackupSupport.webViewSnapshotAttemptsFile(tempFiles).exists())
        } finally {
            tempFiles.deleteRecursively()
        }
    }
}
