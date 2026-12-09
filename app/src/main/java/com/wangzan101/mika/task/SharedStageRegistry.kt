package com.wangzan101.mika.task

import android.content.pm.ApplicationInfo
import android.graphics.Bitmap
import android.util.Log
import android.view.MotionEvent
import android.view.accessibility.AccessibilityWindowInfo
import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.cap.phone.PhoneServices
import com.wangzan101.mika.cap.phone.a11y.AppCopyReader
import com.wangzan101.mika.cap.phone.a11y.ScreenAccessibility
import com.wangzan101.mika.cap.phone.a11y.ScreenReader
import com.wangzan101.mika.cap.phone.display.AgentDisplay
import com.wangzan101.mika.cap.phone.display.PipInput
import com.wangzan101.mika.cap.phone.shell.AppAudioKey
import com.wangzan101.mika.cap.phone.shell.ShellBinding
import com.wangzan101.mika.core.device.access.AppAccessPolicy
import com.wangzan101.mika.core.frontdesk.DeskTaskPhase
import com.wangzan101.mika.core.frontdesk.DeskTaskView
import com.wangzan101.mika.core.run.ManualControl
import com.wangzan101.mika.core.screen.uistate.AfterTaskMarks
import com.wangzan101.mika.media.BitmapImageOps
import com.wangzan101.mika.settings.FeatureFlags
import com.wangzan101.mika.shell.IMikaShell
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** 常驻舞台当前展示的介质（PR 1 启用手机虚拟屏，PR 2 无缝扩展网页）。 */
enum class StageKind { Phone, Web }

/** 供实时语音模型看屏工具（`get_current_screen`）使用的当前常驻舞台只读快照。 */
sealed interface StageSnapshot {
    data object NoScreen : StageSnapshot
    data class Restricted(val reason: String) : StageSnapshot
    data class Ready(
        val kind: StageKind,
        val appName: String?,
        val packageName: String?,
        val visibleText: String,
        val taskProgress: List<String>,
        val jpeg: ByteArray?,
        val blackFrame: Boolean = false,
    ) : StageSnapshot
}

/**
 * 暴露给上层入口（如 `voicecall/`）的只读与交互门面，保持 `voicecall/` → `task/` 严格单向依赖。
 */
interface StageHandle {
    val conversationId: String
    val activeKind: StateFlow<StageKind?>
    val frame: StateFlow<Bitmap?>
    val pipInput: StateFlow<PipInput?>
    val runningOnStage: StateFlow<Boolean>
    val soundOn: StateFlow<Boolean>
    /** 画面发生变化（用户手动滑屏防抖后、任务结束、抢占切换）时发射，供上层清除旧截图防幻觉。 */
    val stageChanged: Flow<Unit>
    fun toggleSound()
    suspend fun readSnapshot(tasks: List<DeskTaskView>): StageSnapshot
    fun close()
}

/**
 * 纯逻辑舞台运行协调器（单舞台抢占 + 活跃运行追踪 + 释放等待），独立抽离以便 JVM 单测直接覆盖。
 */
internal class StageRunTracker(
    private val preemptTimeoutMs: Long = PREEMPT_TIMEOUT_MS,
) {
    private val claimLock = Mutex()
    private val stateLock = Any()
    private val _activeRunKey = MutableStateFlow<String?>(null)
    val activeRunKey: StateFlow<String?> = _activeRunKey.asStateFlow()
    private var closed = false

    fun isClosed(): Boolean = synchronized(stateLock) { closed }

    /**
     * 认领舞台控制权：若同槽位已有另一运行在占用，先触发 [cancelPrior] 抢占并等待旧运行释放（带超时兜底）。
     * 槽位已关闭时返回 false。
     */
    suspend fun claim(
        runKey: String,
        cancelPrior: (String) -> Unit,
        awaitUserIdle: suspend () -> Unit = {},
    ): Boolean = claimLock.withLock {
        val prior = synchronized(stateLock) {
            if (closed) return@withLock false
            _activeRunKey.value?.takeIf { it != runKey }
        }
        if (prior != null) {
            cancelPrior(prior)
            withTimeoutOrNull(preemptTimeoutMs) {
                _activeRunKey.first { it != prior }
            }
        }
        awaitUserIdle()
        synchronized(stateLock) {
            if (closed) return@withLock false
            _activeRunKey.value = runKey
            true
        }
    }

    /** 释放 [runKey] 的舞台占用；仅当当前确实由 [runKey] 占用时清零并返回 true。 */
    fun release(runKey: String): Boolean = synchronized(stateLock) {
        if (_activeRunKey.value != runKey) return false
        _activeRunKey.value = null
        true
    }

    data class CloseOutcome(val transitioned: Boolean, val activeRunKey: String?)

    /** 关闭槽位；仅首次关闭返回 transitioned=true 以及当时仍在占用的运行编号。 */
    fun close(): CloseOutcome = synchronized(stateLock) {
        if (closed) return CloseOutcome(false, null)
        closed = true
        CloseOutcome(true, _activeRunKey.value.also { _activeRunKey.value = null })
    }

    companion object {
        const val PREEMPT_TIMEOUT_MS = 5_000L
    }
}

/**
 * 进程级共享舞台注册表（挂在 [MikaApp] 上，不随 `TaskService` 空闲退出而销毁）：
 * - 按前台父会话编号 `parentConversationId` 托管常驻舞台槽 [SharedStageSlot]；
 * - 手机虚拟屏懒创建，单次 `TaskRun` 借用并在结束时保留画面不释放，直到 `closeSlot`（通话挂断）时统一按
 *   [AppsAfterTaskEnd] 规则收尾并释放虚拟屏、静音租约与 `SharedShell`；
 * - `TaskRun` 通过 [slotForChild] 查找所属槽位，零感知语音通话存在。
 */
class SharedStageRegistry(
    private val app: MikaApp,
    private val deskParentOf: (String) -> String? = { app.conversations.deskParent(it) },
    private val cancelTaskRun: (String) -> Unit = { runKey -> TaskService.cancel(app, runKey) },
) {
    private val lock = Any()
    private val slots = LinkedHashMap<String, SharedStageSlot>()

    /** 为 [parentConversationId] 打开一个常驻舞台槽（幂等，若已存在则先关旧槽再开新槽）。 */
    fun openSlot(parentConversationId: String): StageHandle {
        val previous = synchronized(lock) {
            val prev = slots.remove(parentConversationId)
            val created = SharedStageSlot(
                conversationId = parentConversationId,
                app = app,
                cancelRun = cancelTaskRun,
                onClosed = { slot -> synchronized(lock) { if (slots[parentConversationId] === slot) slots.remove(parentConversationId) } },
            )
            slots[parentConversationId] = created
            prev to created
        }
        previous.first?.close()
        return previous.second
    }

    /** 关闭 [parentConversationId] 对应的常驻舞台槽并释放所有托管资源（幂等）。 */
    fun closeSlot(parentConversationId: String) {
        val slot = synchronized(lock) { slots.remove(parentConversationId) } ?: return
        slot.close()
    }

    /** 供 `TaskRun` 查询：如果 [childConversationId] 属于某个活跃常驻舞台槽，返回该槽位。 */
    internal fun slotForChild(childConversationId: String): SharedStageSlot? {
        val parent = deskParentOf(childConversationId) ?: childConversationId
        return synchronized(lock) { slots[parent]?.takeUnless { it.isClosed } }
    }

    internal fun activeSlot(parentConversationId: String): SharedStageSlot? =
        synchronized(lock) { slots[parentConversationId]?.takeUnless { it.isClosed } }
}

/**
 * 单条会话（如一通语音通话）的常驻舞台槽：
 * - 托管懒创建的手机侧资源（`ShellBinding`、`AgentDisplay`、`AudioMute`、`AppMuter`、`AfterTaskMarks`）；
 * - 空闲态直接复用 [PipInputImpl]（绑定常驻 `Manual` 态 [ManualControl]），运行态切换为 `TaskRun` 的 [PipInputImpl]；
 * - 挂断关闭时按原有顺序执行 `AppsAfterTaskEnd.finish` → `AgentDisplay.release` → `AudioMute.restoreAll` → `SharedShell.release`。
 */
internal class SharedStageSlot(
    override val conversationId: String,
    private val app: MikaApp,
    private val cancelRun: (String) -> Unit,
    private val onClosed: (SharedStageSlot) -> Unit,
    private val touchSettleMs: Long = TOUCH_SETTLE_DEBOUNCE_MS,
) : StageHandle {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val tracker = StageRunTracker()
    private val phoneLock = Mutex()
    private val touchLock = Any()

    /** 跨多个子任务累积的去留标记，挂断时交给 [AppsAfterTaskEnd.finish]。 */
    private val accumulatedMarks = AfterTaskMarks()

    /** 挂在 `TaskRecovery` 下的本槽位静音恢复键：若通话中途进程异常退出，下次启动照常还原静音。 */
    private val recoveryKey = "stage:$conversationId"

    @Volatile internal var shellBinding: ShellBinding? = null
        private set
    @Volatile internal var phoneDisplay: AgentDisplay? = null
        private set
    @Volatile internal var audioMute: AudioMute? = null
        private set
    @Volatile internal var appMuter: AppMuter? = null
        private set
    @Volatile private var idlePipInput: PipInputImpl? = null
    @Volatile private var idleControl: ManualControl? = null
    @Volatile private var runPipInput: PipInput? = null
    @Volatile private var runSoundToggle: (() -> Unit)? = null
    @Volatile private var activePackage: String? = null
    @Volatile private var activeUserId: Int = -1
    @Volatile private var frameStreamJob: Job? = null
    @Volatile private var soundStreamJob: Job? = null
    @Volatile private var windowWatchJob: Job? = null
    private var settleJob: Job? = null

    private val idleTouching = MutableStateFlow(false)

    private val _activeKind = MutableStateFlow<StageKind?>(null)
    override val activeKind: StateFlow<StageKind?> = _activeKind.asStateFlow()

    private val _frame = MutableStateFlow<Bitmap?>(null)
    override val frame: StateFlow<Bitmap?> = _frame.asStateFlow()

    private val _pipInput = MutableStateFlow<PipInput?>(null)
    override val pipInput: StateFlow<PipInput?> = _pipInput.asStateFlow()

    private val _runningOnStage = MutableStateFlow(false)
    override val runningOnStage: StateFlow<Boolean> = _runningOnStage.asStateFlow()

    private val _soundOn = MutableStateFlow(false)
    override val soundOn: StateFlow<Boolean> = _soundOn.asStateFlow()

    private val _stageChanged = MutableSharedFlow<Unit>(extraBufferCapacity = 4, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    override val stageChanged: Flow<Unit> = _stageChanged.asSharedFlow()

    val isClosed: Boolean get() = tracker.isClosed()
    val hasPhoneDisplay: Boolean get() = !isClosed && phoneDisplay != null
    val activeRunKey: String? get() = tracker.activeRunKey.value

    /**
     * 新手机任务认领本常驻槽位：
     * - 如有同通话旧舞台任务在跑，先取消旧任务并等其退出；
     * - 如用户正在空闲态手指滑屏，短等手指抬起再让 AI 接手，避免人机同时触控打架；
     * - 取消可能残留的空闲触点。
     */
    suspend fun claimPhoneRun(runKey: String): Boolean {
        val claimed = tracker.claim(
            runKey = runKey,
            cancelPrior = cancelRun,
            awaitUserIdle = {
                if (idleTouching.value) {
                    withTimeoutOrNull(IDLE_TOUCH_WAIT_MS) { idleTouching.first { !it } }
                }
            },
        )
        if (!claimed) return false
        runCatching { idlePipInput?.cancelActiveTouch() }
        _runningOnStage.value = true
        notifyStageChanged()
        return true
    }

    /** 确保槽位已持有 `SharedShell` 绑定与静音租约（首次手机任务进入时懒建）。 */
    suspend fun ensurePhoneFoundation(
        phoneServices: PhoneServices,
        shell: IMikaShell,
        recovery: TaskRecovery,
        createMuter: (IMikaShell, AudioMute) -> AppMuter,
    ): Pair<AudioMute, AppMuter> = phoneLock.withLock {
        val existingMute = audioMute
        val existingMuter = appMuter
        if (existingMute != null && existingMuter != null) return@withLock existingMute to existingMuter
        if (shellBinding == null) {
            shellBinding = phoneServices.sharedShell.acquire()
        }
        recovery.beginRun(shell, recoveryKey)
        val mute = recovery.audioMute(shell, recoveryKey)
        val muter = createMuter(shell, mute)
        audioMute = mute
        appMuter = muter
        watchSoundState(muter)
        mute to muter
    }

    /** 懒建或复用本槽位的 [AgentDisplay]（首次建好后立即建立空闲态 [PipInputImpl] 与隐私守卫帧流）。 */
    suspend fun getOrCreateDisplay(
        shell: IMikaShell,
        create: suspend () -> AgentDisplay,
    ): AgentDisplay = phoneLock.withLock {
        phoneDisplay?.let { return@withLock it }
        if (isClosed) throw CancellationException("shared stage closed")
        val display = create()
        phoneDisplay = display
        val control = ManualControl { idlePipInput?.cancelActiveTouch() }
        // 空闲态常驻处于 Manual 状态，直接复用 PipInputImpl 的坐标换算、流式注入与死区保护，零重复逻辑
        control.begin(session = ManualControl.Session())
        idleControl = control
        val idleInput = PipInputImpl(
            shell = shell,
            display = display,
            manualControl = control,
            beginControlFn = { true },
            endControlFn = { CompletableDeferred(Unit) },
            releaseControlFn = { },
            targetReady = { !isClosed && !_runningOnStage.value && phoneDisplay === display },
            onTouchActivity = ::onIdleTouchActivity,
        )
        idlePipInput = idleInput
        _activeKind.value = StageKind.Phone
        if (runPipInput == null) _pipInput.value = idleInput
        startDisplayStreaming(display, shell)
        notifyStageChanged()
        display
    }

    /** 运行中的任务接管舞台输入与声音按钮。 */
    fun attachRunControls(
        runKey: String,
        pipInput: PipInput,
        toggleSound: () -> Unit,
    ) {
        if (tracker.activeRunKey.value != runKey || isClosed) return
        runPipInput = pipInput
        runSoundToggle = toggleSound
        _pipInput.value = pipInput
        _runningOnStage.value = true
    }

    /** 运行结束时交还舞台：合并 App 去留标记，切回空闲直通触控，保留虚拟屏画面不销毁。 */
    fun detachPhoneRun(runKey: String, marks: AfterTaskMarks?) {
        marks?.all()?.forEach { m -> accumulatedMarks.mark(m.packageName, m.userId, m.keep, m.reason) }
        if (!tracker.release(runKey)) return
        runPipInput = null
        runSoundToggle = null
        _runningOnStage.value = false
        if (!isClosed) {
            _pipInput.value = idlePipInput
            refreshTopAppPackage()
            refreshSoundState()
            notifyStageChanged()
        }
    }

    /** 通知舞台当前展示的包名/用户有变化（供声音开关与看屏摘要及时同步）。 */
    fun noteForegroundApp(packageName: String?, userId: Int = -1) {
        val changed = activePackage != packageName
        activePackage = packageName
        activeUserId = userId
        refreshSoundState()
        if (changed && !isClosed) notifyStageChanged()
    }

    override fun toggleSound() {
        runSoundToggle?.let { it(); return }
        val muter = appMuter ?: return
        val pkg = activePackage ?: refreshTopAppPackage() ?: return
        val user = activeUserId.takeIf { it >= 0 && it != AppCopyReader.myUser }
        val key = AppAudioKey.of(pkg, user)
        scope.launch(Dispatchers.IO) {
            if (key in muter.silenced.value) muter.unmute(pkg, user)
            else muter.muteAgain(pkg, user)
            refreshSoundState()
        }
    }

    override suspend fun readSnapshot(tasks: List<DeskTaskView>): StageSnapshot = withContext(Dispatchers.IO) {
        if (isClosed) return@withContext StageSnapshot.NoScreen
        val display = phoneDisplay ?: return@withContext StageSnapshot.NoScreen
        val shell = shellBinding?.shell?.value
        val a11y = ScreenAccessibility.instance.value
        val windows = a11y?.windowsOn(display.displayId).orEmpty()

        // 1. 隐私门禁：短信登录、敏感 UI 或应用访问黑名单绝不传图、不读文本
        if (app.phone.smsLogin.privateLoginActive || app.appAccess.sensitiveUi) {
            return@withContext StageSnapshot.Restricted("protected_content")
        }
        val windowPackages = windows.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
            .map { it.root?.packageName?.toString() }
        val topPkg = windowPackages.firstOrNull { !it.isNullOrBlank() }
            ?: topPackageOnDisplay(shell, display.displayId)
            ?: activePackage
        val accessState = app.appAccess.current()
        val packagesToCheck = windowPackages.ifEmpty { listOfNotNull(topPkg) }
        if (packagesToCheck.any { accessState.denial(it) != null } ||
            (packagesToCheck.isEmpty() && accessState.blocked.isNotEmpty() && accessState.denial(null) != null)
        ) {
            return@withContext StageSnapshot.Restricted("app_blocked")
        }

        // 2. 零 OCR 轻量无障碍摘要（复用 ScreenReader，自动脱敏密码框）
        val read = if (windows.isNotEmpty()) runCatching { ScreenReader.read(windows, display.width, display.height) }.getOrNull() else null
        if (read?.passwordField == true) {
            return@withContext StageSnapshot.Restricted("password_field")
        }
        val visibleText = summarizeStageTexts(read?.texts.orEmpty())

        // 3. 截最新一帧并按短边 ≤ 540px 压成 JPEG Q70（全黑帧不发送）
        var blackFrame = false
        val jpeg = display.latestFrameBitmap()?.let { bmp ->
            try {
                if (BitmapImageOps.isMostlyBlack(bmp)) {
                    blackFrame = true
                    null
                } else {
                    BitmapImageOps.bitmapToJpeg(bmp, SNAPSHOT_MAX_SHORT_SIDE, SNAPSHOT_JPEG_QUALITY)
                }
            } finally {
                bmp.recycle()
            }
        }

        val resolvedPkg = read?.topPackage ?: topPkg
        val appName = resolvedPkg?.let { appLabel(it) }
        StageSnapshot.Ready(
            kind = StageKind.Phone,
            appName = appName,
            packageName = resolvedPkg,
            visibleText = visibleText,
            taskProgress = latestTaskProgress(tasks),
            jpeg = jpeg,
            blackFrame = blackFrame,
        )
    }

    override fun close() {
        val outcome = tracker.close()
        if (!outcome.transitioned) return
        val activeRun = outcome.activeRunKey
        onClosed(this)
        if (activeRun != null) runCatching { cancelRun(activeRun) }
        synchronized(touchLock) {
            settleJob?.cancel()
            settleJob = null
        }
        idleTouching.value = false
        runPipInput = null
        runSoundToggle = null
        _runningOnStage.value = false
        _pipInput.value = null
        _frame.value = null
        _activeKind.value = null
        _soundOn.value = false
        frameStreamJob?.cancel()
        soundStreamJob?.cancel()
        windowWatchJob?.cancel()

        val display = phoneDisplay.also { phoneDisplay = null }
        val binding = shellBinding.also { shellBinding = null }
        val mute = audioMute.also { audioMute = null }
        appMuter = null
        val idleCtrl = idleControl.also { idleControl = null }
        idlePipInput = null

        app.appScope.launch(Dispatchers.IO + NonCancellable) {
            try {
                runCatching { idleCtrl?.close() }
                val shell = binding?.shell?.value
                if (display != null) {
                    if (shell != null) {
                        runCatching { AppsAfterTaskEnd.finish(shell, display.displayId, accumulatedMarks) }
                            .onFailure { Log.w(TAG, "finishDisplay on stage close failed", it) }
                    }
                    runCatching { display.release() }
                }
                try {
                    mute?.restoreAll()
                } finally {
                    if (mute != null) runCatching { app.taskRecovery.endRun(recoveryKey) }
                }
            } finally {
                if (binding != null) runCatching { app.phone.sharedShell.release() }
                scope.cancel()
            }
        }
    }

    private fun startDisplayStreaming(display: AgentDisplay, shell: IMikaShell) {
        frameStreamJob?.cancel()
        frameStreamJob = scope.launch {
            display.frames.collect { bmp ->
                if (isClosed) return@collect
                val allowed = bmp != null && withContext(Dispatchers.IO) { isPreviewAllowed(display.displayId, shell) }
                _frame.value = if (allowed) bmp else null
            }
        }
        scope.launch {
            app.appAccess.state.collect {
                if (isClosed) return@collect
                if (!withContext(Dispatchers.IO) { isPreviewAllowed(display.displayId, shell) }) {
                    _frame.value = null
                }
            }
        }
        windowWatchJob?.cancel()
        windowWatchJob = scope.launch(Dispatchers.IO) {
            ScreenAccessibility.instance.value?.windowChanges()?.conflate()?.collect {
                if (isClosed) return@collect
                if (!_runningOnStage.value) {
                    refreshTopAppPackage()
                    appMuter?.releaseShownOnMain()
                    refreshSoundState()
                }
                delay(WINDOW_WATCH_GAP_MS)
            }
        }
    }

    private fun watchSoundState(muter: AppMuter) {
        soundStreamJob?.cancel()
        soundStreamJob = scope.launch {
            muter.silenced.collect { refreshSoundState() }
        }
    }

    private fun refreshSoundState() {
        val muter = appMuter ?: run { _soundOn.value = false; return }
        val pkg = activePackage ?: run { _soundOn.value = false; return }
        val user = activeUserId.takeIf { it >= 0 && it != AppCopyReader.myUser }
        _soundOn.value = AppAudioKey.of(pkg, user) !in muter.silenced.value
    }

    private fun refreshTopAppPackage(): String? {
        val display = phoneDisplay ?: return null
        val shell = shellBinding?.shell?.value ?: return null
        val taskId = runCatching { shell.topTaskId(display.displayId) }.getOrDefault(-1)
        if (taskId < 0) return activePackage
        val pkg = runCatching { shell.packageOfTask(taskId) }.getOrNull()?.takeIf { it.isNotBlank() }
        if (pkg != null) {
            activePackage = pkg
            activeUserId = runCatching { shell.userOfTask(taskId) }.getOrDefault(-1)
        }
        return activePackage
    }

    private fun isPreviewAllowed(displayId: Int, shell: IMikaShell): Boolean {
        if (app.phone.smsLogin.privateLoginActive || app.appAccess.sensitiveUi) return false
        val access = app.appAccess.current()
        if (!access.available) return false
        if (access.blocked.isEmpty()) return true
        val windows = ScreenAccessibility.instance.value?.windowsOn(displayId).orEmpty()
        val pkgs = windows.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
            .map { it.root?.packageName?.toString() }
            .ifEmpty { listOfNotNull(topPackageOnDisplay(shell, displayId) ?: activePackage) }
        if (pkgs.isEmpty()) return access.denial(null) == null
        return pkgs.all { access.denial(it) == null }
    }

    private fun topPackageOnDisplay(shell: IMikaShell?, displayId: Int): String? {
        if (shell == null) return null
        val taskId = runCatching { shell.topTaskId(displayId) }.getOrDefault(-1)
        if (taskId < 0) return null
        return runCatching { shell.packageOfTask(taskId) }.getOrNull()?.takeIf { it.isNotBlank() }
    }

    private fun appLabel(pkg: String): String = runCatching {
        val pm = app.packageManager
        pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
    }.getOrDefault(pkg)

    private fun onIdleTouchActivity(maskedAction: Int) {
        if (isClosed) return
        when (maskedAction) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE,
            MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_POINTER_UP,
            -> {
                idleTouching.value = true
                synchronized(touchLock) {
                    settleJob?.cancel()
                    settleJob = null
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                idleTouching.value = false
                synchronized(touchLock) {
                    settleJob?.cancel()
                    settleJob = scope.launch {
                        delay(touchSettleMs)
                        if (!isClosed && !idleTouching.value) {
                            withContext(Dispatchers.IO) { refreshTopAppPackage() }
                            notifyStageChanged()
                        }
                    }
                }
            }
        }
    }

    private fun notifyStageChanged() {
        _stageChanged.tryEmit(Unit)
    }

    companion object {
        private const val TAG = "SharedStage"
        const val TOUCH_SETTLE_DEBOUNCE_MS = 1_200L
        const val IDLE_TOUCH_WAIT_MS = 2_000L
        const val WINDOW_WATCH_GAP_MS = 400L
        const val SNAPSHOT_MAX_SHORT_SIDE = 540
        const val SNAPSHOT_JPEG_QUALITY = 70
        const val SUMMARY_MAX_CHARS = 600
    }
}

/** 轻量无障碍可见文本摘要：去重、控长度，零 OCR，仅作辅助元信息。 */
internal fun summarizeStageTexts(texts: List<String>, maxChars: Int = SharedStageSlot.SUMMARY_MAX_CHARS): String {
    if (texts.isEmpty()) return ""
    val out = StringBuilder()
    val seen = LinkedHashSet<String>()
    for (raw in texts) {
        val clean = raw.replace(WHITESPACE_RE, " ").trim()
        if (clean.isEmpty() || !seen.add(clean)) continue
        val sep = if (out.isEmpty()) "" else " | "
        if (out.length + sep.length + clean.length > maxChars) {
            val room = maxChars - out.length - sep.length
            if (room >= 4) {
                out.append(sep).append(clean.take(room - 1)).append('…')
            }
            break
        }
        out.append(sep).append(clean)
    }
    return out.toString()
}

/** 从前台任务板提取当前/最近任务的最新 2 条步骤摘要，供看屏工具顺带告知进度。 */
internal fun latestTaskProgress(tasks: List<DeskTaskView>, maxSteps: Int = 2): List<String> {
    val focus = tasks.lastOrNull {
        it.state == DeskTaskPhase.Running || it.state == DeskTaskPhase.NeedsYou || it.state == DeskTaskPhase.Queued
    } ?: tasks.lastOrNull() ?: return emptyList()
    val steps = (focus.steps.map { it.text } + focus.recent + listOfNotNull(focus.line))
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .distinct()
        .takeLast(maxSteps)
    val phaseLabel = focus.state.name.lowercase()
    return if (steps.isEmpty()) listOf("${focus.title} ($phaseLabel)")
    else steps.map { "${focus.title} [$phaseLabel]: $it" }
}

private val WHITESPACE_RE = Regex("\\s+")
