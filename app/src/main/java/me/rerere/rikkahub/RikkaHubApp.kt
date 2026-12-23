package me.rerere.rikkahub

import android.app.Application
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import android.widget.Toast
import androidx.compose.foundation.ComposeFoundationFlags
import androidx.compose.runtime.Composer
import androidx.compose.runtime.tooling.ComposeStackTraceMode
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.Lifecycle
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import me.rerere.rikkahub.data.ai.MemoryConsolidationScheduler
import me.rerere.rikkahub.data.files.FileFolders
import me.rerere.rikkahub.data.skills.SkillManager
import java.io.File
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import me.rerere.common.android.appTempFolder
import com.whl.quickjs.android.QuickJSLoader
import me.rerere.rikkahub.data.st.runtime.TavernVariableStore
import me.rerere.rikkahub.data.st.tokenizer.TikToken
import me.rerere.rikkahub.di.appModule
import me.rerere.rikkahub.di.dataSourceModule
import me.rerere.rikkahub.di.repositoryModule
import me.rerere.rikkahub.di.viewModelModule
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.sync.BackupManager
import me.rerere.rikkahub.data.sync.RestoreFailedException
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.service.MediaCreationService
import me.rerere.rikkahub.service.WebServerService
import me.rerere.rikkahub.utils.CrashHandler
import me.rerere.rikkahub.utils.DatabaseUtil
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.workspace.WorkspaceManager
import me.rerere.rikkahub.data.remote.ModelsDevUpdater
import org.koin.android.ext.android.get
import org.koin.android.ext.koin.androidContext
import org.koin.android.ext.koin.androidLogger
import org.koin.androidx.workmanager.koin.workManagerFactory
import org.koin.core.context.startKoin

private const val TAG = "RikkaHubApp"

const val CHAT_COMPLETED_NOTIFICATION_CHANNEL_ID = "chat_completed"
const val CHAT_LIVE_UPDATE_NOTIFICATION_CHANNEL_ID = "chat_live_update"
const val CHAT_GENERATION_FOREGROUND_CHANNEL_ID = "chat_generation_foreground"
const val WEB_SERVER_NOTIFICATION_CHANNEL_ID = "web_server"
const val MEDIA_CREATION_NOTIFICATION_CHANNEL_ID = "media_creation"
const val MEMORY_DREAM_NOTIFICATION_CHANNEL_ID = "memory_dream"

class RikkaHubApp : Application() {
    private fun updateModelsDev() {
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO).launch {
            runCatching { get<ModelsDevUpdater>().start() }
        }
    }

    override fun onCreate() {
        super.onCreate()
        me.rerere.rikkahub.data.ai.transformers.PromptInjectionTransformer.attachTimedEffectsStore(
            me.rerere.rikkahub.data.st.runtime.WorldInfoTimedEffectsStore(filesDir)
        )
        // Restore files and settings before eager Koin singletons or workers can access them.
        try {
            val restored = runBlocking(Dispatchers.IO) {
                BackupManager.applyPendingRestore(this@RikkaHubApp, JsonInstant)
            }
            if (restored) {
                Toast.makeText(this, R.string.backup_page_restore_success, Toast.LENGTH_LONG).show()
            }
        } catch (e: RestoreFailedException) {
            Log.e(TAG, "Backup restore rolled back", e)
            Toast.makeText(this, "备份恢复失败，已保留原数据。请重新导入备份。", Toast.LENGTH_LONG).show()
        }
        startKoin {
            androidLogger()
            androidContext(this@RikkaHubApp)
            workManagerFactory()
            modules(appModule, viewModelModule, dataSourceModule, repositoryModule)
        }
        updateModelsDev()
        this.createNotificationChannel()
        // [v246] 酒馆音频桥：JS 侧 playAudio/pauseAudio 需要宿主 ExoPlayer 才能真发声。
        // 必须在 Koin 启动后初始化（播放器要 Context，且按会话隔离实例）。
        runCatching {
            me.rerere.rikkahub.data.st.audio.TavernAudioBridge.init(this)
        }.onFailure { Log.w(TAG, "TavernAudioBridge init failed", it) }
        // [v246] 文件桥：JSR getTavernFile/uploadTavernFile 的沙箱根目录（filesDir/st-user-files/）
        runCatching {
            me.rerere.rikkahub.data.st.runtime.TavernFileBridge.init(filesDir)
        }.onFailure { Log.w(TAG, "TavernFileBridge init failed", it) }

        // set cursor window size to 32MB
        DatabaseUtil.setCursorWindowSize(32 * 1024 * 1024)

        // install crash handler
        CrashHandler.install(this)

        // Init QuickJS native library
        QuickJSLoader.init()

        // Attach TikToken asset loader
        TikToken.attach { path ->
            runCatching { assets.open(path).buffered() }.getOrNull()
        }

        // delete temp files
        deleteTempFiles()

        // cleanup stale tool output files
        cleanupToolOutputs()

        // cleanup workspace temp dirs (proot + rootfs /tmp)
        cleanupWorkspaceTempDirs()

        // check workspace integrity (mark workspaces with missing files as broken after backup restore)
        checkWorkspaceIntegrity()

        // sync upload files to DB
        syncManagedFiles()

        // 清理回不去的新会话留下的输入草稿
        pruneChatDrafts()

        // 修复「指向别的包名」的绝对路径（旧版本恢复官方备份后头像/背景/附件会全部空白）。
        // 幂等：路径已是本机包名、或目标文件不存在时都不动。
        healBackupPaths()

        // Extract builtin skills from assets after install/update
        extractBuiltinSkills()

        // Start WebServer if enabled in settings
        startWebServerIfEnabled()

        // Resume media generations interrupted by the last process death
        resumeMediaCreations()
        resumeMemoryConsolidation()

        // Increment launch count
        incrementLaunchCount()
        // Init tavern runtime variables (ST/JSR/MVU)
        initTavernRuntime()
        // 方案二（开关开启时）：冷启动审计 Android 17 MemoryLimiter:AnonSwap / LMK 退出指纹
        get<AppScope>().launch(Dispatchers.IO) {
            runCatching {
                val ds = get<SettingsStore>().settingsFlowRaw.first().displaySetting
                me.rerere.rikkahub.ui.components.message.WarmWebViewPool.enabled = ds.enableWebViewWarmPool
                if (ds.enableWebViewWarmPool) {
                    me.rerere.rikkahub.ui.components.message.Android17MemoryGuard.auditExitReasons(this@RikkaHubApp)
                }
            }
        }

        // Composer.setDiagnosticStackTraceMode(ComposeStackTraceMode.Auto)
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= TRIM_MEMORY_RUNNING_MODERATE) {
            me.rerere.rikkahub.ui.components.message.PanelSnapshotStore.clearMemory()
            me.rerere.rikkahub.ui.components.message.WarmWebViewPool.drain()
        }
        if (level >= TRIM_MEMORY_RUNNING_LOW || level == TRIM_MEMORY_UI_HIDDEN) {
            me.rerere.rikkahub.ui.components.message.StRegexTextCache.clear()
            me.rerere.rikkahub.ui.components.richtext.clearMarkdownParseCache()
            me.rerere.rikkahub.ui.components.richtext.clearJsoupDocumentCache()
            me.rerere.rikkahub.ui.components.message.DetachedPanelWebViewCache.clearAll()
        }
    }

    override fun onLowMemory() {
        super.onLowMemory()
        me.rerere.rikkahub.ui.components.message.PanelSnapshotStore.clearMemory()
        me.rerere.rikkahub.ui.components.message.WarmWebViewPool.drain()
        me.rerere.rikkahub.ui.components.message.DetachedPanelWebViewCache.clearAll()
        me.rerere.rikkahub.ui.components.message.StRegexTextCache.clear()
        me.rerere.rikkahub.ui.components.richtext.clearMarkdownParseCache()
        me.rerere.rikkahub.ui.components.richtext.clearJsoupDocumentCache()
    }

    private fun resumeMediaCreations() {
        get<AppScope>().launch(Dispatchers.IO) {
            runCatching {
                get<MediaCreationService>().resumePending()
            }.onFailure {
                Log.e(TAG, "resumeMediaCreations failed", it)
            }
        }
    }

    private fun resumeMemoryConsolidation() {
        // 应用被切走后进程随时可能被冻结，等不到空闲计时结束，这时直接开始整理
        ProcessLifecycleOwner.get().lifecycle.addObserver(
            LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_STOP) get<MemoryConsolidationScheduler>().onAppHidden()
            }
        )
        get<AppScope>().launch(Dispatchers.IO) {
            runCatching {
                get<MemoryConsolidationScheduler>().resumePending()
            }.onFailure {
                Log.e(TAG, "resumeMemoryConsolidation failed", it)
            }
        }
    }


    private fun initTavernRuntime() {
        get<AppScope>().launch(Dispatchers.IO) {
            runCatching {
                TavernVariableStore.ensureInitialized(this@RikkaHubApp)
                if (!TavernVariableStore.isLegacyImported()) {
                    val store = get<SettingsStore>()
                    val settings = store.settingsFlowRaw.first()
                    TavernVariableStore.importLegacy(
                        legacyGlobal = settings.macroGlobalVariables,
                        legacyChats = settings.macroChatVariables,
                    )
                }
            }.onFailure {
                Log.e(TAG, "initTavernRuntime failed", it)
            }
        }
    }

    private fun incrementLaunchCount() {
        get<AppScope>().launch {
            runCatching {
                val count = get<SettingsStore>().incrementLaunchCount()
                Log.i(TAG, "incrementLaunchCount: $count")
            }.onFailure {
                Log.e(TAG, "incrementLaunchCount failed", it)
            }
        }
    }

    private fun cleanupWorkspaceTempDirs() {
        get<AppScope>().launch(Dispatchers.IO) {
            runCatching {
                get<WorkspaceManager>().cleanupAllTempDirs()
            }.onFailure {
                Log.e(TAG, "cleanupWorkspaceTempDirs failed", it)
            }
        }
    }

    private fun checkWorkspaceIntegrity() {
        get<AppScope>().launch(Dispatchers.IO) {
            runCatching {
                get<WorkspaceRepository>().checkIntegrity()
            }.onFailure {
                Log.e(TAG, "checkWorkspaceIntegrity failed", it)
            }
        }
    }

    private fun deleteTempFiles() {
        get<AppScope>().launch(Dispatchers.IO) {
            val dir = appTempFolder
            if (dir.exists()) {
                dir.deleteRecursively()
            }
        }
    }

    private fun cleanupToolOutputs() {
        get<AppScope>().launch(Dispatchers.IO) {
            runCatching {
                val dir = File(filesDir, FileFolders.TOOL_OUTPUTS)
                if (dir.exists()) {
                    dir.deleteRecursively()
                }
            }
        }
    }

    private fun extractBuiltinSkills() {
        get<AppScope>().launch(Dispatchers.IO) {
            get<SkillManager>().ensureBuiltinSkillsExtracted()
        }
    }

    private fun syncManagedFiles() {
        get<AppScope>().launch(Dispatchers.IO) {
            runCatching {
                get<FilesManager>().syncFolder()
            }.onFailure {
                Log.e(TAG, "syncManagedFiles failed", it)
            }
        }
    }

    private fun pruneChatDrafts() {
        get<AppScope>().launch(Dispatchers.IO) {
            runCatching {
                val conversationRepo = get<me.rerere.rikkahub.data.repository.ConversationRepository>()
                get<me.rerere.rikkahub.data.files.ChatDraftStore>().pruneUnsaved {
                    conversationRepo.existsConversationById(it)
                }
            }.onFailure {
                Log.e(TAG, "pruneChatDrafts failed", it)
            }
        }
    }

    /**
     * 修复旧版本从官方 RikkaHub 备份恢复后留下的错误路径。
     *
     * 备份里的文件引用是绝对路径，含**导出时那个安装的包名**；
     * 本应用是独立包名（me.rerere.rikkahub.st），目录不同，
     * 不改写的话头像、聊天背景、消息附件都加载不出来。
     *
     * 2.5.15 起恢复时会直接改写，这里兜底处理「已经用旧版本恢复过」的用户，
     * 让他们升级后无需重新恢复即可自愈。
     */
    private fun healBackupPaths() {
        get<AppScope>().launch(Dispatchers.IO) {
            runCatching {
                val settingsStore = get<me.rerere.rikkahub.data.datastore.SettingsStore>()
                settingsStore.awaitLoaded()
                val settingsFixed = me.rerere.rikkahub.data.sync.BackupPathHealer
                    .healSettings(applicationContext, settingsStore)
                val databaseFile = getDatabasePath(me.rerere.rikkahub.data.db.SQLiteConfiguration.DATABASE_NAME)
                val rowsFixed = me.rerere.rikkahub.data.sync.BackupPathHealer
                    .healDatabase(applicationContext, databaseFile)
                if (settingsFixed > 0 || rowsFixed > 0) {
                    Log.i(TAG, "healBackupPaths: fixed settings=$settingsFixed rows=$rowsFixed")
                }
            }.onFailure {
                Log.e(TAG, "healBackupPaths failed", it)
            }
        }
    }

    private fun startWebServerIfEnabled() {
        get<AppScope>().launch {
            runCatching {
                delay(500)
                val settings = get<SettingsStore>().awaitLoaded()
                if (settings.webServerEnabled) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                        ContextCompat.checkSelfPermission(
                            this@RikkaHubApp,
                            android.Manifest.permission.POST_NOTIFICATIONS
                        ) != PackageManager.PERMISSION_GRANTED
                    ) {
                        Log.w(TAG, "startWebServerIfEnabled: notification permission not granted, skipping")
                        return@launch
                    }
                    if (Build.VERSION.SDK_INT >= 37 &&
                        !settings.webServerLocalhostOnly &&
                        ContextCompat.checkSelfPermission(
                            this@RikkaHubApp,
                            android.Manifest.permission.ACCESS_LOCAL_NETWORK
                        ) != PackageManager.PERMISSION_GRANTED
                    ) {
                        Log.w(TAG, "startWebServerIfEnabled: local network permission not granted, skipping")
                        return@launch
                    }
                    val intent = Intent(this@RikkaHubApp, WebServerService::class.java).apply {
                        action = WebServerService.ACTION_START
                        putExtra(WebServerService.EXTRA_PORT, settings.webServerPort)
                        putExtra(WebServerService.EXTRA_LOCALHOST_ONLY, settings.webServerLocalhostOnly)
                    }
                    startForegroundService(intent)
                }
            }.onFailure {
                Log.e(TAG, "startWebServerIfEnabled failed", it)
            }
        }
    }

    private fun createNotificationChannel() {
        val notificationManager = NotificationManagerCompat.from(this)
        val chatCompletedChannel = NotificationChannelCompat
            .Builder(
                CHAT_COMPLETED_NOTIFICATION_CHANNEL_ID,
                NotificationManagerCompat.IMPORTANCE_HIGH
            )
            .setName(getString(R.string.notification_channel_chat_completed))
            .setVibrationEnabled(true)
            .build()
        notificationManager.createNotificationChannel(chatCompletedChannel)

        val chatLiveUpdateChannel = NotificationChannelCompat
            .Builder(
                CHAT_LIVE_UPDATE_NOTIFICATION_CHANNEL_ID,
                NotificationManagerCompat.IMPORTANCE_LOW
            )
            .setName(getString(R.string.notification_channel_chat_live_update))
            .setVibrationEnabled(false)
            .build()
        notificationManager.createNotificationChannel(chatLiveUpdateChannel)

        val webServerChannel = NotificationChannelCompat
            .Builder(WEB_SERVER_NOTIFICATION_CHANNEL_ID, NotificationManagerCompat.IMPORTANCE_LOW)
            .setName(getString(R.string.notification_channel_web_server))
            .setVibrationEnabled(false)
            .setShowBadge(false)
            .build()
        notificationManager.createNotificationChannel(webServerChannel)

        val mediaCreationChannel = NotificationChannelCompat
            .Builder(MEDIA_CREATION_NOTIFICATION_CHANNEL_ID, NotificationManagerCompat.IMPORTANCE_DEFAULT)
            .setName(getString(R.string.media_creation_title))
            .build()
        notificationManager.createNotificationChannel(mediaCreationChannel)

        val memoryDreamChannel = NotificationChannelCompat
            .Builder(MEMORY_DREAM_NOTIFICATION_CHANNEL_ID, NotificationManagerCompat.IMPORTANCE_LOW)
            .setName(getString(R.string.memory_dream_title))
            .setVibrationEnabled(false)
            .setShowBadge(false)
            .build()
        notificationManager.createNotificationChannel(memoryDreamChannel)

        val generationForegroundChannel = NotificationChannelCompat
            .Builder(CHAT_GENERATION_FOREGROUND_CHANNEL_ID, NotificationManagerCompat.IMPORTANCE_LOW)
            .setName(getString(R.string.notification_channel_generation_foreground))
            .setVibrationEnabled(false)
            .setShowBadge(false)
            .build()
        notificationManager.createNotificationChannel(generationForegroundChannel)
    }

    override fun onTerminate() {
        super.onTerminate()
        get<AppScope>().cancel()
        stopService(Intent(this, WebServerService::class.java))
    }
}

class AppScope : CoroutineScope by CoroutineScope(
    SupervisorJob()
        + Dispatchers.Main
        + CoroutineName("AppScope")
        + CoroutineExceptionHandler { _, e ->
        Log.e(TAG, "AppScope exception", e)
    }
)
