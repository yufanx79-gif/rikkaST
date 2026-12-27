package me.rerere.rikkahub.data.ai.transformers

import android.content.Context
import android.os.BatteryManager
import android.os.Build
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import me.rerere.ai.provider.Model
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.getCurrentAssistant
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.GenerationType
import me.rerere.rikkahub.data.model.SwipeMeta
import me.rerere.rikkahub.data.st.macro.MacroVarKeyOps
import me.rerere.rikkahub.data.st.runtime.TavernVariableStore
import org.koin.core.component.KoinComponent
import org.koin.core.component.get
import java.time.LocalDate
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.time.temporal.Temporal
import java.util.Locale
import java.util.TimeZone
import kotlinx.datetime.TimeZone as KtzTimeZone
import kotlinx.datetime.toInstant
import kotlin.random.Random
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.uuid.Uuid

data class PlaceholderCtx(
    val context: Context,
    val settingsStore: SettingsStore,
    val settings: Settings = Settings(),
    val model: Model,
    val assistant: Assistant,
    val messages: List<UIMessage> = emptyList(),
    val conversationId: Uuid? = null,
    val generationType: GenerationType? = null,
    /** messageId → swipe 元数据（宏 `{{currentSwipeId}}` / `{{lastSwipeId}}` 数据源；缺省空表） */
    val swipeMeta: Map<Uuid, SwipeMeta> = emptyMap(),
    /** 当前会话额外绑定的 modeInjectionIds（确保宏引擎解析启用预设组与 PromptInjectionTransformer 一致） */
    val conversationModeInjectionIds: Set<Uuid> = emptySet(),
)

interface PlaceholderProvider {
    val placeholders: Map<String, PlaceholderInfo>
}

data class PlaceholderInfo(
    val displayName: @Composable () -> Unit,
    val resolver: (PlaceholderCtx) -> String
)

class PlaceholderBuilder {
    private val placeholders = mutableMapOf<String, PlaceholderInfo>()

    fun placeholder(
        key: String,
        displayName: @Composable () -> Unit,
        resolver: (PlaceholderCtx) -> String
    ) {
        placeholders[key] = PlaceholderInfo(displayName, resolver)
    }

    fun build(): Map<String, PlaceholderInfo> = placeholders.toMap()
}

fun buildPlaceholders(block: PlaceholderBuilder.() -> Unit): Map<String, PlaceholderInfo> {
    return PlaceholderBuilder().apply(block).build()
}

object DefaultPlaceholderProvider : PlaceholderProvider {
    override val placeholders: Map<String, PlaceholderInfo> = buildPlaceholders {
        placeholder("cur_date", { Text(stringResource(R.string.placeholder_current_date)) }) {
            LocalDate.now().toDateString()
        }

        placeholder("model_id", { Text(stringResource(R.string.placeholder_model_id)) }) {
            it.model.modelId
        }

        placeholder("model_name", { Text(stringResource(R.string.placeholder_model_name)) }) {
            it.model.displayName
        }

        placeholder("locale", { Text(stringResource(R.string.placeholder_locale)) }) {
            Locale.getDefault().displayName
        }

        placeholder("timezone", { Text(stringResource(R.string.placeholder_timezone)) }) {
            TimeZone.getDefault().displayName
        }

        placeholder("system_version", { Text(stringResource(R.string.placeholder_system_version)) }) {
            "Android SDK v${Build.VERSION.SDK_INT} (${Build.VERSION.RELEASE})"
        }

        placeholder("device_info", { Text(stringResource(R.string.placeholder_device_info)) }) {
            "${Build.BRAND} ${Build.MODEL}"
        }

        placeholder("battery_level", { Text(stringResource(R.string.placeholder_battery_level)) }) {
            it.context.batteryLevel().toString()
        }

        placeholder("nickname", { Text(stringResource(R.string.placeholder_nickname)) }) {
            it.settingsStore.settingsFlow.value.displaySetting.userNickname.ifBlank { "user" }
        }

        placeholder("char", { Text(stringResource(R.string.placeholder_char)) }) {
            it.assistant.name.ifBlank { "assistant" }
        }

        placeholder("user", { Text(stringResource(R.string.placeholder_user)) }) {
            it.settingsStore.settingsFlow.value.displaySetting.userNickname.ifBlank { "user" }
        }

        // 角色卡字段（用于世界书注入内容）
        placeholder("description", { Text("角色描述") }) {
            it.assistant.tavernData?.description ?: ""
        }
        placeholder("personality", { Text("角色性格") }) {
            it.assistant.tavernData?.personality ?: ""
        }
        placeholder("scenario", { Text("角色场景") }) {
            it.assistant.tavernData?.scenario ?: ""
        }

        // 对齐酒馆核心宏
        placeholder("time", { Text(stringResource(R.string.placeholder_time)) }) {
            LocalTime.now().format(
                DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT)
                    .withLocale(Locale.getDefault())
            )
        }
        placeholder("random", { Text(stringResource(R.string.placeholder_random)) }) {
            Random.nextInt(1, 101).toString()
        }
        placeholder("input", { Text(stringResource(R.string.placeholder_input)) }) {
            it.lastRealMessage(MessageRole.USER)?.let(::textOf) ?: ""
        }
        placeholder("lastMessage", { Text(stringResource(R.string.placeholder_last_message)) }) {
            it.messages.lastOrNull { msg ->
                !msg.isSynthetic && !msg.isInjectedBlock() && msg.annotations.none { a ->
                    a is UIMessageAnnotation.ExampleMessage || a is UIMessageAnnotation.CharacterCardData
                }
            }?.let(::textOf) ?: ""
        }
        placeholder("firstMessage", { Text(stringResource(R.string.placeholder_first_message)) }) {
            it.assistant.tavernData?.firstMessage ?: ""
        }
        placeholder("creatorNotes", { Text(stringResource(R.string.placeholder_creator_notes)) }) {
            it.assistant.tavernData?.creatorNotes ?: ""
        }
        placeholder("charVersion", { Text(stringResource(R.string.placeholder_char_version)) }) {
            it.assistant.tavernData?.characterVersion ?: ""
        }
        // 官方宏名 {{version}}
        placeholder("version", { Text(stringResource(R.string.placeholder_char_version)) }) {
            it.assistant.tavernData?.characterVersion ?: ""
        }
        placeholder("group", { Text(stringResource(R.string.placeholder_group)) }) {
            it.groupMembers()
        }
        // 官方 macro-env-macros.js：charIfNotGroup 是 group 的别名（单聊=角色名，群聊=成员列表）
        placeholder("charIfNotGroup", { Text("角色名或群成员(官方别名)") }) {
            it.groupMembers()
        }

        // ── 对齐酒馆官方实用宏（第二批）──
        placeholder("persona", { Text(stringResource(R.string.placeholder_persona)) }) {
            val s = it.settingsStore.settingsFlow.value
            s.personas.firstOrNull { p -> p.id == s.activePersonaId && p.enabled }?.description ?: ""
        }

        placeholder("date", { Text(stringResource(R.string.placeholder_date)) }) {
            LocalDate.now().toDateString()
        }

        placeholder("lastUserMessage", { Text(stringResource(R.string.placeholder_last_user_message)) }) {
            it.lastRealMessage(MessageRole.USER)?.let(::textOf) ?: ""
        }

        placeholder("lastCharMessage", { Text(stringResource(R.string.placeholder_last_char_message)) }) {
            it.lastRealMessage(MessageRole.ASSISTANT)?.let(::textOf) ?: ""
        }

        placeholder("idleDuration", { Text(stringResource(R.string.placeholder_idle_duration)) }) {
            val lastUser = it.lastRealMessage(MessageRole.USER) ?: return@placeholder ""
            val instant = lastUser.createdAt.toInstant(KtzTimeZone.currentSystemDefault())
            val diff = Clock.System.now() - instant
            when {
                diff < 1.minutes -> "刚刚"
                diff < 60.minutes -> "${diff.inWholeMinutes} 分钟前"
                diff < 24.hours -> "${diff.inWholeHours} 小时前"
                else -> "${diff.inWholeDays} 天前"
            }
        }

        placeholder("mesExamples", { Text(stringResource(R.string.placeholder_mes_examples)) }) {
            it.assistant.tavernData?.mesExample ?: ""
        }

        placeholder("creator", { Text(stringResource(R.string.placeholder_creator)) }) {
            it.assistant.tavernData?.creator ?: ""
        }

        placeholder("charPrompt", { Text(stringResource(R.string.placeholder_char_prompt)) }) {
            it.assistant.tavernData?.systemPrompt ?: ""
        }

        placeholder("charInstruction", { Text(stringResource(R.string.placeholder_char_instruction)) }) {
            it.assistant.tavernData?.postHistoryInstructions ?: ""
        }
        // 官方新宏名（别名，与上面旧名同值，不替换现有宏）
        placeholder("charDescription", { Text("角色描述(官方别名)") }) {
            it.assistant.tavernData?.description ?: ""
        }
        placeholder("charPersonality", { Text("角色性格(官方别名)") }) {
            it.assistant.tavernData?.personality ?: ""
        }
        placeholder("charScenario", { Text("角色场景(官方别名)") }) {
            it.assistant.tavernData?.scenario ?: ""
        }
        placeholder("charFirstMessage", { Text("开场白(官方别名)") }) {
            it.assistant.tavernData?.firstMessage ?: ""
        }
        placeholder("charCreatorNotes", { Text("作者备注(官方别名)") }) {
            it.assistant.tavernData?.creatorNotes ?: ""
        }
        placeholder("systemPrompt", { Text("系统提示词(官方别名)") }) {
            it.assistant.tavernData?.systemPrompt ?: ""
        }
        placeholder("jailbreak", { Text("历史后指令(官方别名)") }) {
            it.assistant.tavernData?.postHistoryInstructions ?: ""
        }
        placeholder("charDepthPrompt", { Text("角色深度提示") }) {
            it.assistant.tavernData?.depthPrompt ?: ""
        }
        placeholder("mesExamplesRaw", { Text("示例对话原文") }) {
            it.assistant.tavernData?.mesExample ?: ""
        }
        placeholder("model", { Text("当前模型") }) {
            it.model.displayName
        }
        placeholder("weekday", { Text("星期几") }) {
            // 官方 macro-time-macros.js：{{weekday}} = moment 'dddd'，跟随应用语言
            DateTimeFormatter.ofPattern("EEEE").withLocale(Locale.getDefault()).format(LocalDate.now())
        }
        placeholder("isodate", { Text("ISO日期") }) {
            LocalDate.now().toString()
        }
        placeholder("isotime", { Text("ISO时间") }) {
            // 官方 macro-time-macros.js：{{isotime}} = HH:mm
            LocalTime.now().format(DateTimeFormatter.ofPattern("HH:mm"))
        }

        placeholder("original", { Text(stringResource(R.string.placeholder_original)) }) {
            // 官方 macro-env-macros.js：{{original}} = 当前消息的原文（供角色提示词覆盖里引用，避免替换循环）
            it.lastRealMessage(MessageRole.USER)?.let(::textOf) ?: ""
        }

        placeholder("authorNote", { Text(stringResource(R.string.placeholder_author_note)) }) {
            it.settingsStore.settingsFlow.value.authorNote
        }

        placeholder("summary", { Text("对话总结") }) {
            val ck = it.conversationId?.toString()
            if (ck.isNullOrBlank()) "" else TavernVariableStore.macroGet(ck, "summary").orEmpty()
        }

        // 注意：{{newline}} 由 MacroEngine 处理（支持 {{newline::N}} 重复 N 次）；
        // 这里不再注册旧占位符，避免遮蔽参数语义。

        placeholder("trim", { Text(stringResource(R.string.placeholder_trim)) }) {
            ""
        }
    }

    private fun PlaceholderCtx.groupMembers(): String {
        val groups = settingsStore.settingsFlow.value.groupChats
        val group = groups.firstOrNull { g -> assistant.id in g.memberIds }
        val members = group?.memberIds?.mapNotNull { memberId ->
            settingsStore.settingsFlow.value.assistants
                .firstOrNull { a -> a.id == memberId }?.name
        }?.joinToString(", ")
        // 官方：单聊时 {{group}} / {{charIfNotGroup}} 返回角色名本身
        return members?.takeIf { it.isNotBlank() } ?: assistant.name.ifBlank { "assistant" }
    }

    /** 从消息列表末尾找真正的用户/角色消息，跳过合成消息、注入块、示例与角色卡 */
    private fun PlaceholderCtx.lastRealMessage(role: MessageRole): UIMessage? =
        messages.lastOrNull { m ->
            if (m.role != role) return@lastOrNull false
            !m.isSynthetic &&
                !m.isInjectedBlock() &&
                m.annotations.none { a ->
                    a is UIMessageAnnotation.ExampleMessage || a is UIMessageAnnotation.CharacterCardData
                }
        }

    /** 骰子表达式：支持 NdM±K，例如 1d20 / 2d6+3 / 3d6+1d4-2 */
    internal fun rollDice(expr: String): String? {
        val text = expr.trim().replace(" ", "")
        if (text.isEmpty()) return null
        val tokens = Regex("([+-]?\\d*d\\d+|[+-]?\\d+)", RegexOption.IGNORE_CASE).findAll(text).toList()
        if (tokens.isEmpty() || tokens.joinToString("") { it.value } != text) return null

        var total = 0
        for (token in tokens) {
            val raw = token.value
            val sign = if (raw.startsWith("-")) -1 else 1
            val body = raw.drop(1).takeIf { raw.startsWith("+") || raw.startsWith("-") } ?: raw
            if ('d' in body.lowercase()) {
                val parts = body.split(Regex("[dD]"))
                val count = parts.getOrNull(0)?.toIntOrNull() ?: 1
                val sides = parts.getOrNull(1)?.toIntOrNull() ?: return null
                if (count <= 0 || sides <= 0 || count > 1000 || sides > 100000) return null
                repeat(count) { total += sign * (Random.nextInt(sides) + 1) }
            } else {
                val num = body.toIntOrNull() ?: return null
                total += sign * num
            }
        }
        return total.toString()
    }

    private fun Temporal.toDateString() = DateTimeFormatter
        .ofLocalizedDate(FormatStyle.MEDIUM)
        .withLocale(Locale.getDefault())
        .format(this)

    private fun Context.batteryLevel(): Int {
        val batteryManager = getSystemService(Context.BATTERY_SERVICE) as BatteryManager
        return batteryManager.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
    }

    private fun textOf(message: UIMessage): String =
        message.parts.filterIsInstance<UIMessagePart.Text>().joinToString("") { it.text }
}

/** 注入块使用内部标记避免被当作真实消息，发给模型前移除标记（顶层函数，供两个对象共用） */
private fun stripInjectedMarker(text: String): String =
    text.removePrefix("[Author's Note]\n").removePrefix("[User Persona]\n")

object PlaceholderTransformer : InputMessageTransformer, KoinComponent {
    private val defaultProvider = DefaultPlaceholderProvider

    private val trimRegex = Regex("""(?:\r?\n)*\{\{trim\}\}(?:\r?\n)*""", RegexOption.IGNORE_CASE)
    /** 供其他转换器复用：创建带 DataStore 持久化的宏变量层（如 ST 正则替换串的宏展开）。 */
    internal fun createVars(settingsStore: SettingsStore, settings: Settings): SettingsMacroVars =
        SettingsMacroVars(settingsStore, settings)

    override suspend fun transform(
        ctx: TransformerContext,
        messages: List<UIMessage>,
    ): List<UIMessage> {
        val settingsStore = get<SettingsStore>()
        val vars = SettingsMacroVars(settingsStore, ctx.settings)
        // [P3 性能] 与消息内容无关的前置计算只做一次。
        // 旧实现把这段放进 replacePlaceholders()，导致每条消息都重新解析
        // 整个预设 JSON（Meowssiah = 543 KB）；8 条消息 ≈ 748ms。
        val pass = buildMacroPassContext(ctx, settingsStore, messages)
        val preparedEnv by lazy {
            StMacroSupport.prepare(pass.placeholderCtx, vars, defaultProvider)
        }
        // 宏替换由高保真 ST 宏引擎执行（StMacroSupport → data.st.macro），旧引擎不再参与管线
        val result = messages.map {
            it.copy(
                parts = it.parts.map { part ->
                    if (part is UIMessagePart.Text) {
                        part.copy(
                            text = stripInjectedMarker(
                                replacePlaceholders(
                                    text = part.text,
                                    vars = vars,
                                    pass = pass,
                                    defaultProvider = defaultProvider,
                                    envProvider = { preparedEnv },
                                )
                            )
                        )
                    } else {
                        part
                    }
                }
            )
        }
        vars.flush()
        return result
    }

    /** 构造一次 transform() 内可复用的宏上下文（预设解析 + PlaceholderCtx）。 */
    private fun buildMacroPassContext(
        ctx: TransformerContext,
        settingsStore: SettingsStore,
        messages: List<UIMessage>,
    ): MacroPassContext {
        val placeholderCtx = PlaceholderCtx(
            context = ctx.context,
            settingsStore = settingsStore,
            settings = ctx.settings,
            model = ctx.model,
            assistant = ctx.assistant,
            messages = messages,
            conversationId = ctx.conversationId,
            generationType = ctx.generationType,
            swipeMeta = ctx.swipeMeta,
            conversationModeInjectionIds = ctx.conversationModeInjectionIds,
        )
        val activePresetCfg = me.rerere.rikkahub.data.export.parseActiveStPresetConfig(
            ctx.settings.tavernPresets,
            me.rerere.rikkahub.data.st.runtime.enabledPresetGroups(
                ctx.assistant,
                ctx.settings,
                ctx.conversationModeInjectionIds,
            ),
        )
        return MacroPassContext(
            placeholderCtx = placeholderCtx,
            nestPasses = activePresetCfg.spresetMacroNestDepth.coerceIn(1, 5),
        )
    }

    private fun replacePlaceholders(
        text: String,
        vars: MacroVars,
        pass: MacroPassContext,
        defaultProvider: PlaceholderProvider,
        envProvider: (() -> me.rerere.rikkahub.data.st.macro.MacroEnv)? = null,
    ): String {
        if (text.indexOf("{") < 0) return text
        var result = text
        val placeholderCtx = pass.placeholderCtx
        val nestPasses = pass.nestPasses
        if (result.contains("{{")) {
            val env = envProvider?.invoke()
            for (macroPass in 0 until nestPasses) {
                val next = if (env != null) {
                    StMacroSupport.substitute(result, env)
                } else {
                    StMacroSupport.substitute(result, placeholderCtx, vars, defaultProvider)
                }
                result = next
                if (!result.contains("{{")) break
            }
        }
        if (result.indexOf("{") < 0) return result

        // 非作用域 {{trim}} 后处理：去除周围的换行（对齐酒馆格式宏）
        if (result.contains("trim", ignoreCase = true)) {
            result = result.replace(trimRegex) { "" }
        }
        if (result.indexOf("{") < 0) return result

        // 旧单花括号兼容：{cur_date} {char} 等（仅当文本真实包含该键名时才求值，避免对长文空扫 60 次）
        defaultProvider.placeholders.forEach { (key, placeholderInfo) ->
            val singleToken = "{$key}"
            if (!result.contains(singleToken, ignoreCase = true)) return@forEach
            val value = try {
                placeholderInfo.resolver(placeholderCtx)
            } catch (_: Exception) {
                ""
            }
            result = result
                .replace(oldValue = "{{$key}}", newValue = value, ignoreCase = true)
                .replace(oldValue = singleToken, newValue = value, ignoreCase = true)
        }

        return result
    }

    /**
     * 变量存储：会话变量（chatKey=conversationId）与全局变量，写入 DataStore 持久化。
     * 所有修改先落在内存 dirty 表，flush() 时一次性合并写回，避免频繁磁盘写入。
     */
    internal class SettingsMacroVars(
        private val settingsStore: SettingsStore? = null,
        private val snapshot: Settings,
    ) : MacroVars {
        companion object {
            fun get(settings: Settings, chatKey: String, name: String): String =
                SettingsMacroVars(null, settings).get(chatKey, name).orEmpty()

            fun getGlobal(settings: Settings, name: String): String =
                SettingsMacroVars(null, settings).get(null, name).orEmpty()
        }

        private val globalDirty = mutableMapOf<String, String>()
        private val chatDirty = mutableMapOf<String, MutableMap<String, String>>()
        private val globalDeleted = mutableSetOf<String>()
        private val chatDeleted = mutableMapOf<String, MutableSet<String>>()

        override fun get(chatKey: String?, name: String): String? {
            if (chatKey == null) {
                if (name in globalDeleted || TavernVariableStore.isDeleted(null, name)) return null
                return globalDirty[name]
                    ?: TavernVariableStore.macroGet(null, name)
                    ?: if (TavernVariableStore.isGlobalInitialized()) null else snapshot.macroGlobalVariables[name]
            }
            if ((chatKey in chatDeleted && name in chatDeleted.getValue(chatKey)) || TavernVariableStore.isDeleted(chatKey, name)) {
                return null
            }
            return chatDirty[chatKey]?.get(name)
                ?: TavernVariableStore.macroGet(chatKey, name)
                ?: if (TavernVariableStore.isChatInitialized(chatKey)) null else snapshot.macroChatVariables[chatKey]?.get(name)
        }

        override fun set(chatKey: String?, name: String, value: String) {
            if (chatKey == null) {
                globalDirty[name] = value
                globalDeleted.remove(name)
            } else {
                chatDirty.getOrPut(chatKey) { mutableMapOf() }[name] = value
                chatDeleted[chatKey]?.remove(name)
            }
        }

        override fun inc(chatKey: String?, name: String): String {
            val current = get(chatKey, name)?.toLongOrNull() ?: 0L
            val next = current + 1
            set(chatKey, name, next.toString())
            return next.toString()
        }

        override fun dec(chatKey: String?, name: String): String {
            val current = get(chatKey, name)?.toLongOrNull() ?: 0L
            val next = current - 1
            set(chatKey, name, next.toString())
            return next.toString()
        }

        override fun add(chatKey: String?, name: String, value: String) {
            val current = get(chatKey, name)
            val left = current?.toLongOrNull()
            val right = value.toLongOrNull()
            val next = when {
                left != null && right != null -> (left + right).toString()
                current == null -> value
                else -> current + value
            }
            set(chatKey, name, next)
        }

        override fun has(chatKey: String?, name: String): Boolean = get(chatKey, name) != null

        override fun delete(chatKey: String?, name: String) {
            if (chatKey == null) {
                globalDirty.remove(name)
                globalDeleted.add(name)
            } else {
                chatDirty[chatKey]?.remove(name)
                chatDeleted.getOrPut(chatKey) { mutableSetOf() }.add(name)
            }
        }

        override fun getAtKey(chatKey: String?, name: String, key: String): String? =
            MacroVarKeyOps.getAtKey(get(chatKey, name), key)

        override fun setAtKey(chatKey: String?, name: String, key: String, value: String) {
            set(chatKey, name, MacroVarKeyOps.setAtKey(get(chatKey, name), key, value))
        }

        suspend fun flush() {
            if (globalDirty.isEmpty() && chatDirty.isEmpty() && globalDeleted.isEmpty() && chatDeleted.isEmpty()) {
                return
            }
            // 同步写回 TavernVariableStore，保证 JS TavernHelper / MVU 与提示词宏零延迟互通
            runCatching {
                globalDeleted.forEach { TavernVariableStore.macroDelete(null, it) }
                globalDirty.forEach { (k, v) -> TavernVariableStore.macroSet(null, k, v) }
                chatDeleted.forEach { (chat, names) ->
                    names.forEach { TavernVariableStore.macroDelete(chat, it) }
                }
                chatDirty.forEach { (chat, map) ->
                    map.forEach { (k, v) -> TavernVariableStore.macroSet(chat, k, v) }
                }
            }
            settingsStore?.update { latest ->
                val newGlobal = latest.macroGlobalVariables.toMutableMap()
                globalDeleted.forEach { newGlobal.remove(it) }
                newGlobal.putAll(globalDirty)

                val newChat = latest.macroChatVariables.toMutableMap()
                chatDeleted.forEach { (chat, names) ->
                    val m = newChat[chat]?.toMutableMap() ?: mutableMapOf()
                    names.forEach { m.remove(it) }
                    newChat[chat] = m
                }
                chatDirty.forEach { (chat, map) ->
                    val m = newChat[chat]?.toMutableMap() ?: mutableMapOf()
                    m.putAll(map)
                    newChat[chat] = m
                }
                latest.copy(
                    macroGlobalVariables = newGlobal,
                    macroChatVariables = newChat,
                )
            }
        }
    }
}
