package me.rerere.rikkahub.data.st.runtime

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import kotlin.uuid.Uuid

/**
 * 对齐 SillyTavern `WorldInfoTimedEffects`（world-info.js:604-611）的消息高度区间记录：
 * - [start]：效果创建时的非系统消息数（chat.length）
 * - [end]：效果到期时的非系统消息数（start + duration）
 * - [protected]：是否受保护（sticky 到期自动转入 cooldown 时为 true，避免当轮被 `chatLength <= start` 误清）
 */
@Serializable
data class TimedEffectRecord(
    val start: Int,
    val end: Int,
    val protected: Boolean = false,
)

@Serializable
data class WorldInfoTimedEffectsSnapshot(
    val sticky: Map<String, Int> = emptyMap(),
    val cooldown: Map<String, Int> = emptyMap(),
    val delay: Map<String, Int> = emptyMap(),
    val stickyRecords: Map<String, TimedEffectRecord> = emptyMap(),
    val cooldownRecords: Map<String, TimedEffectRecord> = emptyMap(),
)

data class WorldInfoTimedEffectsData(
    val sticky: MutableMap<Uuid, Int> = mutableMapOf(),
    val cooldown: MutableMap<Uuid, Int> = mutableMapOf(),
    val delay: MutableMap<Uuid, Int> = mutableMapOf(),
    val stickyRecords: MutableMap<Uuid, TimedEffectRecord> = mutableMapOf(),
    val cooldownRecords: MutableMap<Uuid, TimedEffectRecord> = mutableMapOf(),
) {
    fun isEmpty(): Boolean =
        sticky.isEmpty() && cooldown.isEmpty() && delay.isEmpty() &&
            stickyRecords.isEmpty() && cooldownRecords.isEmpty()
}

/**
 * 持久化世界书 timedEffects（sticky / cooldown / delay），对齐 SillyTavern 按对话保存在 chat_metadata 的语义，
 * 避免 App 重启或切换对话重载后粘性/冷却/延迟状态丢失；支持消息高度区间模型 [TimedEffectRecord] 并无损兼容旧版快照。
 */
class WorldInfoTimedEffectsStore(
    private val baseDir: File,
) {
    companion object {
        // 进程级全局 IO 锁：RikkaHubApp / TavernRuntimeManager / ChatService 会各自 new 实例，
        // 必须共享同一把锁以避免多调用点并发读写/重命名同一 .json / .json.tmp 发生竞态覆盖。
        private val ioLock = Any()
    }

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private fun dir(): File = File(baseDir, "st_runtime/wi_timed_effects").apply { mkdirs() }

    private fun fileFor(scopeKey: String): File {
        val safe = scopeKey.replace(Regex("[^a-zA-Z0-9._-]"), "_")
        return File(dir(), "$safe.json")
    }

    fun loadFull(scopeKey: String): WorldInfoTimedEffectsData = synchronized(ioLock) {
        val f = fileFor(scopeKey)
        if (!f.exists() || !f.isFile) {
            return WorldInfoTimedEffectsData()
        }
        return runCatching {
            val snap = json.decodeFromString(WorldInfoTimedEffectsSnapshot.serializer(), f.readText())
            fun parseIntMap(src: Map<String, Int>): MutableMap<Uuid, Int> {
                val out = mutableMapOf<Uuid, Int>()
                for ((k, v) in src) {
                    if (v > 0) runCatching { Uuid.parse(k) }.getOrNull()?.let { out[it] = v }
                }
                return out
            }
            fun parseRecordMap(src: Map<String, TimedEffectRecord>): MutableMap<Uuid, TimedEffectRecord> {
                val out = mutableMapOf<Uuid, TimedEffectRecord>()
                for ((k, rec) in src) {
                    if (rec.end > rec.start) {
                        runCatching { Uuid.parse(k) }.getOrNull()?.let { out[it] = rec }
                    }
                }
                return out
            }
            WorldInfoTimedEffectsData(
                sticky = parseIntMap(snap.sticky),
                cooldown = parseIntMap(snap.cooldown),
                delay = parseIntMap(snap.delay),
                stickyRecords = parseRecordMap(snap.stickyRecords),
                cooldownRecords = parseRecordMap(snap.cooldownRecords),
            )
        }.getOrElse {
            WorldInfoTimedEffectsData()
        }
    }

    fun load(scopeKey: String): Triple<MutableMap<Uuid, Int>, MutableMap<Uuid, Int>, MutableMap<Uuid, Int>> {
        val full = loadFull(scopeKey)
        // 向后兼容：若仅存在新版 record 而无 legacy int，同步派生剩余时长供旧调用方读取
        for ((id, rec) in full.stickyRecords) {
            if (id !in full.sticky) full.sticky[id] = (rec.end - rec.start).coerceAtLeast(1)
        }
        for ((id, rec) in full.cooldownRecords) {
            if (id !in full.cooldown) full.cooldown[id] = (rec.end - rec.start).coerceAtLeast(1)
        }
        return Triple(full.sticky, full.cooldown, full.delay)
    }

    fun saveFull(
        scopeKey: String,
        sticky: Map<Uuid, Int>,
        cooldown: Map<Uuid, Int>,
        delay: Map<Uuid, Int>,
        stickyRecords: Map<Uuid, TimedEffectRecord> = emptyMap(),
        cooldownRecords: Map<Uuid, TimedEffectRecord> = emptyMap(),
    ) = synchronized(ioLock) {
        runCatching {
            val f = fileFor(scopeKey)
            val sMap = sticky.filterValues { it > 0 }.mapKeys { it.key.toString() }
            val cMap = cooldown.filterValues { it > 0 }.mapKeys { it.key.toString() }
            val dMap = delay.filterValues { it > 0 }.mapKeys { it.key.toString() }
            val sRecMap = stickyRecords.filterValues { it.end > it.start }.mapKeys { it.key.toString() }
            val cRecMap = cooldownRecords.filterValues { it.end > it.start }.mapKeys { it.key.toString() }
            if (sMap.isEmpty() && cMap.isEmpty() && dMap.isEmpty() && sRecMap.isEmpty() && cRecMap.isEmpty()) {
                if (f.exists()) f.delete()
                return@runCatching
            }
            val payload = json.encodeToString(
                WorldInfoTimedEffectsSnapshot.serializer(),
                WorldInfoTimedEffectsSnapshot(
                    sticky = sMap,
                    cooldown = cMap,
                    delay = dMap,
                    stickyRecords = sRecMap,
                    cooldownRecords = cRecMap,
                ),
            )
            val tmp = File(f.parentFile, "${f.name}.tmp")
            tmp.writeText(payload)
            if (!tmp.renameTo(f)) {
                f.writeText(payload)
                tmp.delete()
            }
        }
    }

    fun save(
        scopeKey: String,
        sticky: Map<Uuid, Int>,
        cooldown: Map<Uuid, Int>,
        delay: Map<Uuid, Int>,
    ) {
        saveFull(
            scopeKey = scopeKey,
            sticky = sticky,
            cooldown = cooldown,
            delay = delay,
            stickyRecords = emptyMap(),
            cooldownRecords = emptyMap(),
        )
    }

    /**
     * 克隆会话 timedEffects（供 Fork / Checkpoint 复用）。
     * 若提供 [maxChatLength]，自动剔除 `start >= maxChatLength && !protected` 的未来楼层记录，
     * 避免从历史楼层分支后携带未来楼层的幽灵粘性或冷却。
     */
    fun cloneScope(
        sourceScopeKey: String,
        targetScopeKey: String,
        maxChatLength: Int? = null,
    ) = synchronized(ioLock) {
        if (sourceScopeKey == targetScopeKey) return@synchronized
        val full = loadFull(sourceScopeKey)
        if (full.isEmpty()) return@synchronized

        val clonedStickyRecords = if (maxChatLength != null) {
            full.stickyRecords.filterValues { rec -> rec.protected || rec.start < maxChatLength }
        } else {
            full.stickyRecords
        }
        val clonedCooldownRecords = if (maxChatLength != null) {
            full.cooldownRecords.filterValues { rec -> rec.protected || rec.start < maxChatLength }
        } else {
            full.cooldownRecords
        }
        val prunedStickyIds = full.stickyRecords.keys - clonedStickyRecords.keys
        val prunedCooldownIds = full.cooldownRecords.keys - clonedCooldownRecords.keys
        val clonedSticky = full.sticky.filterKeys { it !in prunedStickyIds }
        val clonedCooldown = full.cooldown.filterKeys { it !in prunedCooldownIds }

        saveFull(
            scopeKey = targetScopeKey,
            sticky = clonedSticky,
            cooldown = clonedCooldown,
            delay = full.delay,
            stickyRecords = clonedStickyRecords,
            cooldownRecords = clonedCooldownRecords,
        )
    }

    fun clear(scopeKey: String) = synchronized(ioLock) {
        runCatching { fileFor(scopeKey).delete() }
    }
}
