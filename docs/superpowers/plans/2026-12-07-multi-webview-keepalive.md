# rikkaST 多独立 WebView 面板全保活与全交互实施计划

> **Architecture:** 方案 1（默认启用底座：最近 ≤5 条助手消息 ∩ 按物理内存分级全局上限 K 的统一保活体系 + 槽位解耦/快照淡出掩蔽 + 历史点击唤醒 + 稳定性加固）+ 方案 2（设置开关控制的实验模块：纯净 `WarmWebViewPool` 预热温池 + Android 17 `MemoryLimiter:AnonSwap` 冷启动自适应降档）。

## Global Constraints
- 主力目录：`/working_dir/shared-env/projects/rikkaST/rikkaST-main`（严禁推送或回退 GitHub 远端）。
- 红线：不套壳、不合并多面板为单大 WebView、不破坏流式防爆与抗截断 200 JSON 兼容、坚守 `MAX_PANEL_TEXTURE_PX = 2048` 纹理安全上限。
- 兼容性：不引入新第三方依赖（不强引 `androidx.webkit`），保留现有 `RikkaPanel`/`RikkaBridge`、`PanelScrollBridge`、`PanelSnapshotStore`、`PanelFrozenStateStore` 与既有回归测试契约。

## Tasks

### Task 1: 纯逻辑核心模块 `PanelKeepAlivePolicy.kt`（TDD）
- **Create:** `app/src/main/java/me/rerere/rikkahub/ui/components/message/PanelKeepAlivePolicy.kt`
- **Test:** `app/src/test/java/me/rerere/rikkahub/ui/components/message/PanelKeepAlivePolicyTest.kt`
- **Scope:**
  - `KEEP_ALIVE_ASSISTANT_WINDOW = 5` 与 `computeAssistantRecencyRanks(roles)` / `isWithinAssistantKeepAliveWindow(rank)`。
  - `PanelCrashQuarantine`（60 秒窗口 ≥2 次真实崩溃自动熔断隔离，支持手动重置）。
  - `RenderProcessEpochDeduplicator`（500ms 突发去重，单波 Renderer 死亡只记一次低内存降档）。
  - `Android17MemoryGuard`（`REASON_LOW_MEMORY` 与 `REASON_OTHER + MemoryLimiter:AnonSwap` 审计判定与 30% 预算降档计算）。

### Task 2: 方案 2 设置开关与纯净预热温池 `WarmWebViewPool.kt`（TDD）
- **Modify:** `PreferencesStore.kt`（新增 `DisplaySetting.enableWebViewWarmPool: Boolean = false`）
- **Modify:** `WebViewPerfReductionCard.kt`（新增「WebView 温池预热与 A17 内存护栏（实验）」开关）
- **Create:** `app/src/main/java/me/rerere/rikkahub/ui/components/message/WarmWebViewPool.kt`
- **Scope:**
  - 纯净预创建 `WebView(MutableContextWrapper(appContext))`，100% 绑定 `onRenderProcessGone -> true` 与 `RENDERER_PRIORITY_WAIVED`。
  - 开关关闭或 `onTrimMemory` 时立即 `drain()`，零常驻底噪。

### Task 3: 双池合一、槽位解耦、0 闪白重挂与 5 条助手窗口接线
- **Modify:** `ChatList.kt`、`ChatMessage.kt`、`GroupChatPage.kt`（传递基于 `MessageRole.ASSISTANT` 的 `isHistoricalFloor`）
- **Modify:** `MessageHtmlBlock.kt`：
  - `ActivePanelWebViewPool` 支持 `staticYield` 优先级让位与临时低内存缩放系数，离屏不再由 `DisposableEffect` 误 `release()`。
  - `DetachedPanelWebViewCache` 统一使用 `MutableContextWrapper`（离屏复归 `appContext`，回屏切当前 Activity），配对 `setRendererPriorityPolicy(BOUND / WAIVED, true)`。
  - `AndroidView` 消除 `0.dp` 初始高度、补齐 `onReset`、`Modifier.clip(RectangleShape)` 与回屏瞬时快照遮罩（`OnDrawListener` + 80ms 超时兜底淡出）。
  - 接入 `PanelCrashQuarantine` 与 `RenderProcessEpochDeduplicator`。
- **Modify:** `RikkaHubApp.kt`：
  - `onTrimMemory` / `onLowMemory` 联动清理 `PanelSnapshotStore`、`WarmWebViewPool` 与非可见 `DetachedPanelWebViewCache`。
  - 启动时在开关开启条件下执行 `Android17MemoryGuard.auditExitReasons(this)`。

### Task 4: 全量单元回归测试与增量验证
- 运行 `./gradlew :app:testDebugUnitTest`（带内存安全参数）验证所有新增与既有测试 100% 通过。
- 同步更新长期记忆 `topics/rikkast_native_rendering`。
