package me.rerere.rikkahub.data.sync

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.migration.SettingsJsonMigrator
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.AppDatabaseFactory
import me.rerere.rikkahub.data.db.BackupSchemaGuard
import me.rerere.rikkahub.data.db.SQLiteConfiguration
import me.rerere.rikkahub.data.files.FileFolders
import me.rerere.rikkahub.data.files.MediaCreationFiles
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.time.Instant
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/** Shared archive format and restore lifecycle for local, WebDAV and S3 backups. */
class BackupManager(
    private val context: Context,
    private val database: AppDatabase,
    private val settingsStore: SettingsStore,
    private val json: Json,
) {
    private val restoreMutex = Mutex()

    /**
     * rikkaST 原生全量备份（方案 C3）：
     * 支持聊天记录/数据库、附件文件、酒馆扩展数据（变量/素材/WebView逻辑快照）、第三方插件与用户脚本（含外部 skills 归并）。
     */
    suspend fun createBackup(
        includeDatabase: Boolean,
        includeFiles: Boolean,
        includeTavernData: Boolean = true,
        includeTavernExtensions: Boolean = true,
    ): File = withContext(Dispatchers.IO) {
        val timestamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss"))
        val archive = File.createTempFile("backup_${timestamp}_", ".zip", context.cacheDir)
        val staging = Files.createTempDirectory(context.cacheDir.toPath(), "backup-").toFile()
        try {
            val settings = settingsStore.awaitLoaded()
            val seenEntries = mutableSetOf<String>()
            var totalFiles = 0
            var storedFiles = 0
            var excludedFiles = 0
            val pluginDirs = linkedSetOf<String>()
            var hasWebViewSnapshot = false

            ZipOutputStream(FileOutputStream(archive)).use { zip ->
                zip.putNextEntry(ZipEntry("settings.json"))
                val settingsJson = json.encodeSettings(settings, settingsStore.launchCountFlow.first())
                zip.write(settingsJson.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
                seenEntries += "settings.json"

                if (includeDatabase) {
                    val snapshot = File(staging, SQLiteConfiguration.DATABASE_NAME)
                    createDatabaseSnapshot(snapshot)
                    addFile(zip, snapshot, DatabaseBackup.ARCHIVE_DATABASE)
                    seenEntries += DatabaseBackup.ARCHIVE_DATABASE
                    totalFiles++
                }

                if (includeFiles) {
                    for (folder in ATTACHMENT_FOLDERS) {
                        val directory = File(context.filesDir, folder)
                        val files = if (folder in NESTED_ATTACHMENT_FOLDERS) directory.walkTopDown().asSequence()
                        else directory.listFiles().orEmpty().asSequence()
                        for (file in files.filter { it.isFile }) {
                            currentCoroutineContext().ensureActive()
                            if (folder == FileFolders.MEDIA_CREATION &&
                                file.name.endsWith(MediaCreationFiles.PARTIAL_SUFFIX)
                            ) continue
                            val relative = file.relativeTo(directory).invariantSeparatorsPath
                            val entryName = "$folder/$relative"
                            if (TavernBackupSupport.shouldExcludeFromBackup(entryName)) {
                                excludedFiles++
                                continue
                            }
                            if (!seenEntries.add(entryName)) continue
                            PendingRestore.resolveInside(directory, relative)
                            if (TavernBackupSupport.addFileSmart(zip, file, entryName)) storedFiles++
                            totalFiles++
                        }
                    }
                    // 修复 SkillManager 外部 skills 漏备份：同步合并 getExternalFilesDir(null)/skills
                    context.getExternalFilesDir(null)?.let { extRoot ->
                        val extSkills = File(extRoot, FileFolders.SKILLS)
                        if (extSkills.isDirectory) {
                            val stats = TavernBackupSupport.packDirectory(zip, extSkills, FileFolders.SKILLS, seenEntries)
                            totalFiles += stats.addedFiles
                            storedFiles += stats.storedFiles
                            excludedFiles += stats.excludedFiles
                        }
                    }
                }

                if (includeTavernData) {
                    for (folder in TavernBackupSupport.TAVERN_DATA_FOLDERS) {
                        currentCoroutineContext().ensureActive()
                        val dir = File(context.filesDir, folder)
                        val stats = TavernBackupSupport.packDirectory(zip, dir, folder, seenEntries)
                        totalFiles += stats.addedFiles
                        storedFiles += stats.storedFiles
                        excludedFiles += stats.excludedFiles
                    }
                    val snapshotPayload = runCatching {
                        me.rerere.rikkahub.data.st.runtime.TavernRuntimeManager.captureWebViewStorageSnapshotPayload()
                    }.getOrDefault("")
                    if (snapshotPayload.length > 2 && seenEntries.add(TavernBackupSupport.WEBVIEW_STORAGE_SNAPSHOT_ENTRY)) {
                        zip.putNextEntry(ZipEntry(TavernBackupSupport.WEBVIEW_STORAGE_SNAPSHOT_ENTRY))
                        zip.write(snapshotPayload.toByteArray(Charsets.UTF_8))
                        zip.closeEntry()
                        hasWebViewSnapshot = true
                        totalFiles++
                    }
                }

                if (includeTavernExtensions) {
                    for (folder in TavernBackupSupport.TAVERN_EXTENSION_FOLDERS) {
                        currentCoroutineContext().ensureActive()
                        val dir = File(context.filesDir, folder)
                        val stats = TavernBackupSupport.packDirectory(zip, dir, folder, seenEntries)
                        totalFiles += stats.addedFiles
                        storedFiles += stats.storedFiles
                        excludedFiles += stats.excludedFiles
                        pluginDirs.addAll(stats.pluginDirectories)
                    }
                }

                val includedItems = buildList {
                    if (includeDatabase) add("DATABASE")
                    if (includeFiles) add("FILES")
                    if (includeTavernData) add("TAVERN_DATA")
                    if (includeTavernExtensions) add("TAVERN_EXTENSIONS")
                }
                val manifest = TavernBackupSupport.RikkaBackupManifest(
                    formatVersion = 2,
                    appVariant = "rikkaST",
                    exportedAtIso = Instant.now().toString(),
                    includedItems = includedItems,
                    pluginDirectories = pluginDirs.toList().sorted(),
                    totalFiles = totalFiles,
                    storedFiles = storedFiles,
                    excludedFiles = excludedFiles,
                    hasWebViewStorageSnapshot = hasWebViewSnapshot,
                )
                zip.putNextEntry(ZipEntry(TavernBackupSupport.MANIFEST_ENTRY))
                zip.write(
                    TavernBackupSupport.manifestJson
                        .encodeToString(TavernBackupSupport.RikkaBackupManifest.serializer(), manifest)
                        .toByteArray(Charsets.UTF_8)
                )
                zip.closeEntry()
            }
            archive
        } catch (e: Throwable) {
            archive.delete()
            throw e
        } finally {
            staging.deleteRecursively()
        }
    }

    /**
     * 方案 B3：构建导出「可直接导入上游 RikkaHub v3.3.1」备份包前的详细预览快照。
     */
    suspend fun buildUpstreamExportPreview(): UpstreamBackupCompat.UpstreamExportPreview =
        withContext(Dispatchers.IO) {
            val settings = settingsStore.awaitLoaded()
            val rawSettings = json.encodeSettings(settings, settingsStore.launchCountFlow.first())
            val settingsProj = UpstreamBackupCompat.projectSettingsForUpstream(rawSettings, context.packageName)

            val db = database.openHelper.readableDatabase
            val convCount = db.query("SELECT COUNT(*) FROM conversationentity").use {
                if (it.moveToFirst()) it.getInt(0) else 0
            }
            val nodeCount = db.query("SELECT COUNT(*) FROM message_node").use {
                if (it.moveToFirst()) it.getInt(0) else 0
            }
            var strippedAnnotations = 0
            db.query("SELECT messages FROM message_node").use { cursor ->
                while (cursor.moveToNext()) {
                    val raw = cursor.getString(0) ?: continue
                    if (raw.contains("Hidden") || raw.contains("CharacterCardData") ||
                        raw.contains("ExampleMessage") || raw.contains("StCheckpointLink") ||
                        raw.contains("PresetSlot")
                    ) {
                        strippedAnnotations += UpstreamBackupCompat.projectMessagesJsonForUpstream(raw).strippedAnnotationsCount
                    }
                }
            }
            var attachmentCount = 0
            for (folder in ATTACHMENT_FOLDERS) {
                val dir = File(context.filesDir, folder)
                if (!dir.isDirectory) continue
                attachmentCount += dir.walkTopDown().count { it.isFile }
            }

            UpstreamBackupCompat.UpstreamExportPreview(
                conversationCount = convCount,
                messageNodeCount = nodeCount,
                assistantCount = settings.assistants.size,
                attachmentCount = attachmentCount,
                strippedStTables = listOf(
                    "MemoryEntity",
                    "knowledge_sources",
                    "knowledge_chunks",
                    "knowledge_source_assistants",
                ),
                strippedStColumns = listOf("conversationentity.st_parent_conversation_id"),
                strippedStToolsCount = settingsProj.strippedStToolsCount,
                strippedStAnnotationsCount = strippedAnnotations,
                downgradedInjectionsCount = settingsProj.downgradedInjectionsCount,
                fixedScanDepthCount = settingsProj.fixedScanDepthCount,
            )
        }

    /**
     * 方案 B3：生成可直接导入上游 RikkaHub v3.3.1 的干净备份 ZIP（v34 DB 投影 + 清洗后的 settings.json + 标准附件）。
     */
    suspend fun createUpstreamCompatibleBackup(
        includeDatabase: Boolean = true,
        includeFiles: Boolean = true,
    ): File = withContext(Dispatchers.IO) {
        val timestamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss"))
        val archive = File.createTempFile("rikkahub_upstream_${timestamp}_", ".zip", context.cacheDir)
        val staging = Files.createTempDirectory(context.cacheDir.toPath(), "upstream-export-").toFile()
        try {
            val settings = settingsStore.awaitLoaded()
            val rawSettings = json.encodeSettings(settings, settingsStore.launchCountFlow.first())
            val projectedSettings = UpstreamBackupCompat.projectSettingsForUpstream(
                settingsJson = rawSettings,
                currentPackage = context.packageName,
            )

            ZipOutputStream(FileOutputStream(archive)).use { zip ->
                zip.putNextEntry(ZipEntry("settings.json"))
                zip.write(projectedSettings.projectedJson.toByteArray(Charsets.UTF_8))
                zip.closeEntry()

                if (includeDatabase) {
                    val snapshot = File(staging, SQLiteConfiguration.DATABASE_NAME)
                    createDatabaseSnapshot(snapshot)
                    UpstreamBackupCompat.projectDatabaseForUpstream(
                        context = context,
                        stagedCopy = snapshot,
                        currentPackage = context.packageName,
                    )
                    DatabaseBackup.removeSidecars(snapshot)
                    addFile(zip, snapshot, DatabaseBackup.ARCHIVE_DATABASE)
                }

                if (includeFiles) {
                    val seen = mutableSetOf<String>()
                    for (folder in ATTACHMENT_FOLDERS) {
                        val directory = File(context.filesDir, folder)
                        val files = if (folder in NESTED_ATTACHMENT_FOLDERS) directory.walkTopDown().asSequence()
                        else directory.listFiles().orEmpty().asSequence()
                        for (file in files.filter { it.isFile }) {
                            currentCoroutineContext().ensureActive()
                            if (folder == FileFolders.MEDIA_CREATION &&
                                file.name.endsWith(MediaCreationFiles.PARTIAL_SUFFIX)
                            ) continue
                            val relative = file.relativeTo(directory).invariantSeparatorsPath
                            val entryName = "$folder/$relative"
                            if (TavernBackupSupport.shouldExcludeFromBackup(entryName)) continue
                            if (!seen.add(entryName)) continue
                            PendingRestore.resolveInside(directory, relative)
                            TavernBackupSupport.addFileSmart(zip, file, entryName)
                        }
                    }
                }
            }
            archive
        } catch (e: Throwable) {
            archive.delete()
            throw e
        } finally {
            staging.deleteRecursively()
        }
    }

    suspend fun stageRestore(
        archive: File,
        includeDatabase: Boolean,
        includeFiles: Boolean,
        includeTavernData: Boolean = true,
        includeTavernExtensions: Boolean = true,
    ) =
        withContext(Dispatchers.IO) {
            restoreMutex.withLock {
                val restore = pendingRestore(context)
                val staging = restore.createStagingDirectory()
                try {
                    val payload = File(staging, "payload")
                    val stagedDatabase = File(payload, "database/${SQLiteConfiguration.DATABASE_NAME}")
                    val stagedWal = File(stagedDatabase.path + "-wal")
                    val seen = mutableSetOf<String>()
                    var restoredEntries = 0
                    ZipFile(archive).use { zip ->
                        for (entry in zip.entries()) {
                            currentCoroutineContext().ensureActive()
                            if (entry.isDirectory) continue
                            val target = when (entry.name) {
                                "settings.json" -> File(staging, "settings.json")
                                TavernBackupSupport.MANIFEST_ENTRY -> null
                                TavernBackupSupport.WEBVIEW_STORAGE_SNAPSHOT_ENTRY -> if (includeTavernData) {
                                    PendingRestore.resolveInside(
                                        File(payload, "files"),
                                        "st_runtime/webview_storage_snapshot.json",
                                    )
                                } else null
                                DatabaseBackup.ARCHIVE_DATABASE -> if (includeDatabase) stagedDatabase else null
                                DatabaseBackup.WAL -> if (includeDatabase) stagedWal else null
                                DatabaseBackup.SHM -> null // Rebuilt by SQLite; never restore shared-memory state.
                                else -> when {
                                    includeFiles && isAttachment(entry.name) ->
                                        PendingRestore.resolveInside(File(payload, "files"), entry.name)
                                    includeTavernData && isTavernDataEntry(entry.name) ->
                                        PendingRestore.resolveInside(File(payload, "files"), entry.name)
                                    includeTavernExtensions && isTavernExtensionEntry(entry.name) ->
                                        PendingRestore.resolveInside(File(payload, "files"), entry.name)
                                    else -> null
                                }
                            } ?: continue
                            require(seen.add(entry.name)) { "Duplicate backup entry: ${entry.name}" }
                            require(seen.add("target::" + target.canonicalPath)) { "Duplicate backup target: ${entry.name}" }
                            check(target.parentFile!!.isDirectory || target.parentFile!!.mkdirs()) {
                                "Cannot create backup staging directory"
                            }
                            zip.getInputStream(entry).use { input ->
                                FileOutputStream(target).use { output ->
                                    val buf = ByteArray(64 * 1024)
                                    var entryBytes = 0L
                                    while (true) {
                                        val read = input.read(buf)
                                        if (read <= 0) break
                                        entryBytes += read
                                        require(entryBytes <= 256L * 1024L * 1024L) { "Backup entry too large: ${entry.name}" }
                                        output.write(buf, 0, read)
                                    }
                                    output.fd.sync()
                                }
                            }
                            restoredEntries++
                        }
                    }
                    require(restoredEntries > 0) { "No selected data found in the backup" }
                    require(!stagedWal.exists() || stagedDatabase.exists()) { "Backup WAL has no matching database" }
                    if (stagedDatabase.exists()) {
                        DatabaseBackup.normalize(context, stagedDatabase)
                        // 方案 A2：在交给 Room 校验前，自动对上游 RikkaHub v3.3.1 及未来版本的额外列与缺失索引做动态安全投影适配
                        UpstreamBackupCompat.adaptStagedUpstreamDatabase(context, stagedDatabase)
                        BackupSchemaGuard.findUnknownColumns(context, stagedDatabase)?.let { problem ->
                            throw IllegalStateException(problem)
                        }
                        // Reject unsupported schemas before publishing; run supported old migrations on the copy.
                        val room = AppDatabaseFactory.create(context, stagedDatabase.absolutePath)
                        try {
                            DatabaseBackup.checkpoint(room.openHelper.writableDatabase)
                        } finally {
                            room.close()
                        }
                        BackupPathHealer.healDatabase(
                            context = context,
                            databaseFile = stagedDatabase,
                            filesRoot = File(payload, "files"),
                        )
                        DatabaseBackup.removeSidecars(stagedDatabase)
                    }

                    val settingsFile = File(staging, "settings.json")
                    if (settingsFile.exists()) {
                        val migrated = SettingsJsonMigrator.migrate(settingsFile.readText())
                        // 方案 A2：清洗上游 v3.3.1 / 未来版本新增的未知多态子类，避免 SerializationException
                        val sanitized = UpstreamBackupCompat.sanitizeUpstreamSettingsJson(migrated).sanitizedJson
                        val settings = json.decodeFromString<Settings>(sanitized)
                        require(!settings.init) { "Backup contains uninitialized settings" }
                        val stagedFiles = File(payload, "files")
                        val rebased = BackupPathHealer.rewriteText(
                            text = json.encodeSettings(settings, json.launchCountOf(sanitized)),
                            currentPackage = context.packageName,
                            filesDirAbsolute = context.filesDir.absolutePath,
                        ) { relative -> File(stagedFiles, relative).exists() }
                        PendingRestore.writeDurably(settingsFile, rebased)
                    }
                    currentCoroutineContext().ensureActive()
                    restore.publish(staging)
                } finally {
                    staging.deleteRecursively()
                }
            }
        }

    private fun createDatabaseSnapshot(destination: File) {
        try {
            DatabaseBackup.createSnapshot(database.openHelper.writableDatabase, destination)
        } catch (e: Exception) {
            // 迁移失败、降级安装时 Room 打不开库，应用一碰数据库就崩，只能进安全模式导出。
            // 迁移在事务里，失败会回滚，盘上还是迁移前的完整数据，直接从文件拍快照
            Log.w(TAG, "Room snapshot failed, falling back to the database file", e)
            check(!destination.exists() || destination.delete()) { "Cannot remove partial snapshot" }
            try {
                DatabaseBackup.createFileSnapshot(
                    context,
                    context.getDatabasePath(SQLiteConfiguration.DATABASE_NAME),
                    destination
                )
            } catch (fallback: Exception) {
                e.addSuppressed(fallback)
                throw e
            }
        }
    }

    private fun isAttachment(name: String): Boolean {
        val folder = name.substringBefore('/')
        if (folder !in ATTACHMENT_FOLDERS || '/' !in name) return false
        val relative = name.substringAfter('/')
        require(relative.isNotBlank()) { "Invalid backup attachment: $name" }
        require(folder in NESTED_ATTACHMENT_FOLDERS || '/' !in relative) { "Invalid backup attachment: $name" }
        return true
    }

    private fun isTavernDataEntry(name: String): Boolean {
        if ('/' !in name) return false
        val folder = name.substringBefore('/')
        return folder in TavernBackupSupport.TAVERN_DATA_FOLDERS && name.substringAfter('/').isNotBlank()
    }

    private fun isTavernExtensionEntry(name: String): Boolean {
        if ('/' !in name) return false
        val folder = name.substringBefore('/')
        return folder in TavernBackupSupport.TAVERN_EXTENSION_FOLDERS && name.substringAfter('/').isNotBlank()
    }

    private fun addFile(zip: ZipOutputStream, file: File, name: String) {
        zip.putNextEntry(ZipEntry(name))
        file.inputStream().use { it.copyTo(zip) }
        zip.closeEntry()
    }

    companion object {
        private const val TAG = "BackupManager"

        private val ATTACHMENT_FOLDERS =
            listOf(FileFolders.UPLOAD, FileFolders.SKILLS, FileFolders.FONTS, FileFolders.MEDIA_CREATION)

        /** Backed up with their subdirectories; the other folders only contain top-level files. */
        private val NESTED_ATTACHMENT_FOLDERS = setOf(FileFolders.SKILLS, FileFolders.MEDIA_CREATION)

        private const val LAUNCH_COUNT_KEY = "launchCount"

        private fun Json.encodeSettings(settings: Settings, launchCount: Int): String {
            val fields = encodeToJsonElement(settings).jsonObject + (LAUNCH_COUNT_KEY to JsonPrimitive(launchCount))
            return encodeToString(JsonObject(fields))
        }

        private fun Json.launchCountOf(settingsJson: String): Int =
            parseToJsonElement(settingsJson).jsonObject[LAUNCH_COUNT_KEY]?.jsonPrimitive?.intOrNull ?: 0

        private fun pendingRestore(context: Context) = PendingRestore(
            root = File(context.noBackupFilesDir, "backup-restore"),
            databaseFile = context.getDatabasePath(SQLiteConfiguration.DATABASE_NAME),
            filesDir = context.filesDir,
            externalSkillsDir = context.getExternalFilesDir(null)?.resolve("skills"),
        )

        /** Must finish before Koin, Room, SettingsStore or any background consumers are initialized. */
        suspend fun applyPendingRestore(context: Context, json: Json): Boolean = withContext(Dispatchers.IO) {
            pendingRestore(context).apply { settingsJson ->
                SettingsStore.restoreBeforeInitialization(
                    context = context,
                    settings = json.decodeFromString<Settings>(settingsJson),
                    launchCount = json.launchCountOf(settingsJson),
                )
            }
        }
    }
}
