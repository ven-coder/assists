package com.ven.assists.window

import android.accessibilityservice.AccessibilityService
import android.annotation.SuppressLint
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.graphics.PixelFormat
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.view.isInvisible
import androidx.core.view.isVisible
import androidx.core.view.setPadding
import com.blankj.utilcode.util.LogUtils
import com.blankj.utilcode.util.ScreenUtils
import com.blankj.utilcode.util.SizeUtils
import com.ven.assists.service.AssistsService
import com.ven.assists.utils.CoroutineWrapper
import com.ven.assists.utils.runIO
import com.ven.assists.utils.runMain
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.util.Collections
import java.util.UUID

/**
 * 浮窗管理器
 * 提供全局浮窗的添加、删除、显示、隐藏等管理功能
 */
@SuppressLint("StaticFieldLeak")
object AssistsWindowManager {
    /** 系统窗口管理器 */
    private lateinit var windowManager: WindowManager

    /** 显示度量信息 */
    private lateinit var mDisplayMetrics: DisplayMetrics

    /**
     * 浮窗视图列表，使用线程安全的集合
     */
    val viewList = Collections.synchronizedMap(mutableMapOf<String, ViewWrapper>())

    /** 标记 overlayToast 浮窗，使其不参与批量显示/隐藏与堆叠隐藏 */
    private object OverlayToastViewTag

    private fun View.isOverlayToastWindow(): Boolean = tag === OverlayToastViewTag

    /** 临时隐藏全部浮窗会话中待恢复的窗口 uniqueId；非 null 表示已做过快照且当前处于临时隐藏流程 */
    private var temporaryHideRestoreIds: MutableSet<String>? = null

    /** 临时隐藏全部浮窗的恢复任务，重复调用会取消上一轮未完成的延迟与恢复 */
    private var temporaryHideAllJob: Job? = null

    /**
     * 单次「临时隐藏顶层」会话待恢复的 uniqueId，与 [temporaryHideRestoreIds] 独立。
     */
    private var temporaryHideTopRestoreId: String? = null

    /** 锁屏时显示与解锁恢复策略的全局默认值 */
    @Volatile
    private var defaultShowWhenLocked = true
    @Volatile
    private var defaultRestoreAfterUnlock = true
    @Volatile
    private var defaultRemoveAfterUnlock = false

    /** 当前设备锁屏状态及锁屏时被本策略隐藏的窗口 */
    private var isDeviceLocked = false
    private var lockScreenEventGeneration = 0
    private val lockScreenHiddenWindows = linkedMapOf<String, LockScreenWindowDisposition>()
    private var lockScreenReceiverContext: Context? = null
    private val lockScreenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val generation = ++lockScreenEventGeneration
            when (intent.action) {
                Intent.ACTION_USER_PRESENT -> updateDeviceLockedState(false)
                Intent.ACTION_SCREEN_OFF -> updateDeviceLockedState(true)
                Intent.ACTION_SCREEN_ON -> {
                    CoroutineWrapper.launch {
                        delay(250)
                        if (generation != lockScreenEventGeneration) return@launch
                        val keyguard = context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
                        updateDeviceLockedState(keyguard?.isKeyguardLocked == true)
                    }
                }
            }
        }
    }

    /**
     * 初始化窗口管理器
     * @param accessibilityService 无障碍服务实例
     */
    fun init(accessibilityService: AccessibilityService) {
        lockScreenEventGeneration++
        windowManager = accessibilityService.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        mDisplayMetrics = DisplayMetrics()
        windowManager.defaultDisplay.getMetrics(mDisplayMetrics)
        lockScreenReceiverContext?.let { previous ->
            runCatching { previous.unregisterReceiver(lockScreenReceiver) }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        ContextCompat.registerReceiver(
            accessibilityService,
            lockScreenReceiver,
            filter,
            ContextCompat.RECEIVER_EXPORTED,
        )
        lockScreenReceiverContext = accessibilityService
        val keyguard = accessibilityService.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        updateDeviceLockedState(keyguard?.isKeyguardLocked == true)
    }

    internal fun onServiceUnbound() {
        lockScreenEventGeneration++
        lockScreenReceiverContext?.let { context ->
            runCatching { context.unregisterReceiver(lockScreenReceiver) }
        }
        lockScreenReceiverContext = null
    }

    /**
     * 设置全局锁屏浮窗策略。显式设置到单个 [AssistsWindowWrapper] 的值优先于此默认值。
     * @param showWhenLocked 锁屏时是否显示浮窗，默认 true
     * @param restoreAfterUnlock 锁屏隐藏的浮窗是否在解锁后恢复，默认 true
     * @param removeAfterUnlock 未恢复的浮窗是否在解锁后删除，默认 false
     */
    suspend fun setLockScreenPolicy(
        showWhenLocked: Boolean = true,
        restoreAfterUnlock: Boolean = true,
        removeAfterUnlock: Boolean = false,
    ) {
        defaultShowWhenLocked = showWhenLocked
        defaultRestoreAfterUnlock = restoreAfterUnlock
        defaultRemoveAfterUnlock = removeAfterUnlock
        withContext(Dispatchers.Main) {
            applyLockScreenState(isDeviceLocked)
        }
    }

    private fun updateDeviceLockedState(locked: Boolean) {
        CoroutineWrapper.launch(isMain = true) {
            if (isDeviceLocked == locked) {
                // 策略可能在同一锁屏会话内改变，重新应用到现有浮窗。
                applyLockScreenState(locked)
                return@launch
            }
            isDeviceLocked = locked
            applyLockScreenState(locked)
        }
    }

    private fun ViewWrapper.effectiveShowWhenLocked(): Boolean =
        showWhenLockedOverride ?: defaultShowWhenLocked

    private fun ViewWrapper.effectiveRestoreAfterUnlock(): Boolean =
        restoreAfterUnlockOverride ?: defaultRestoreAfterUnlock

    private fun ViewWrapper.effectiveRemoveAfterUnlock(): Boolean =
        removeAfterUnlockOverride ?: defaultRemoveAfterUnlock

    /** 在主线程按锁屏状态应用策略；只恢复由锁屏策略隐藏且原本可见的浮窗。 */
    private fun applyLockScreenState(locked: Boolean) {
        if (!locked) {
            val hiddenWindows = lockScreenHiddenWindows.toMap()
            lockScreenHiddenWindows.clear()
            hiddenWindows.forEach { (id, disposition) ->
                val wrapper = viewList[id] ?: return@forEach
                when {
                    disposition.restoreAfterUnlock -> wrapper.view.isVisible = true
                    disposition.removeAfterUnlock -> wrapper.assistsWindowWrapper?.close()
                        ?: removeWindow(wrapper.view)
                }
            }
            return
        }

        lockScreenHiddenWindows.keys.retainAll(viewList.keys)
        viewList.values.forEach { wrapper ->
            if (wrapper.view.isOverlayToastWindow()) return@forEach
            if (wrapper.effectiveShowWhenLocked()) {
                if (lockScreenHiddenWindows.remove(wrapper.uniqueId) != null) {
                    wrapper.view.isVisible = true
                }
            } else if (wrapper.view.isVisible) {
                lockScreenHiddenWindows[wrapper.uniqueId] = LockScreenWindowDisposition(
                    restoreAfterUnlock = wrapper.effectiveRestoreAfterUnlock(),
                    removeAfterUnlock = wrapper.effectiveRemoveAfterUnlock(),
                )
                wrapper.view.isInvisible = true
            } else if (lockScreenHiddenWindows.containsKey(wrapper.uniqueId)) {
                lockScreenHiddenWindows[wrapper.uniqueId] = LockScreenWindowDisposition(
                    restoreAfterUnlock = wrapper.effectiveRestoreAfterUnlock(),
                    removeAfterUnlock = wrapper.effectiveRemoveAfterUnlock(),
                )
            }
        }
    }

    /**
     * 获取系统窗口管理器实例
     * @return WindowManager实例，如果未初始化则返回null
     */
    fun getWindowManager(): WindowManager? {
        AssistsService.getOrNull()?.getSystemService(Context.WINDOW_SERVICE)?.let { return (it as WindowManager) }
        return null
    }

    /**
     * 创建默认的浮窗布局参数
     * @return 配置好的WindowManager.LayoutParams实例
     */
    fun createLayoutParams(): WindowManager.LayoutParams {
        val layoutParams = WindowManager.LayoutParams()
        layoutParams.flags = (WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH
                or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN)

        layoutParams.height = ScreenUtils.getScreenHeight()
        layoutParams.width = ScreenUtils.getScreenWidth()
        layoutParams.gravity = Gravity.START or Gravity.TOP
        layoutParams.format = PixelFormat.RGBA_8888
        //此处layoutParams.type不建议使用TYPE_TOAST，因为在一些版本较低的系统中会出现拖动异常的问题，虽然它不需要权限
        layoutParams.type = WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
        //背景明暗度0~1，数值越大背景越暗，只有在flags设置了WindowManager.LayoutParams.FLAG_DIM_BEHIND 这个属性才会生效
        layoutParams.dimAmount = 0.0f
        //透明度0~1，数值越大越不透明
        layoutParams.alpha = 1f
        return layoutParams
    }

    /**
     * 隐藏所有浮窗
     * @param isTouchable 隐藏后是否可触摸，默认为true
     */
    suspend fun hideAll(isTouchable: Boolean = true, filterViews: List<View> = arrayListOf()) {
        withContext(Dispatchers.Main) {
            viewList.values.forEach {
                if (filterViews.contains(it.view) || it.view.isOverlayToastWindow()) {
                    return@forEach
                }
                lockScreenHiddenWindows.remove(it.uniqueId)
                it.view.isInvisible = true
                if (isTouchable) {
                    it.touchableByWrapper()
                } else {
                    it.nonTouchableByWrapper()
                }
            }
        }
    }

    /**
     * 隐藏最顶层浮窗
     * @param isTouchable 隐藏后是否可触摸，默认为true
     */
    suspend fun hideTop(isTouchable: Boolean = true) {
        withContext(Dispatchers.Main) {
            viewList.values.lastOrNull { !it.view.isOverlayToastWindow() }?.let {
                lockScreenHiddenWindows.remove(it.uniqueId)
                it.view.isInvisible = true
                if (isTouchable) {
                    it.touchableByWrapper()
                } else {
                    it.nonTouchableByWrapper()
                }
            }
        }
    }

    suspend fun hide(view: View?, isTouchable: Boolean = true) {
        view ?: return
        withContext(Dispatchers.Main) {
            viewList.values.forEach {
                if (view == it.view) {
                    lockScreenHiddenWindows.remove(it.uniqueId)
                    it.view.isInvisible = true
                    if (isTouchable) {
                        it.touchableByWrapper()
                    } else {
                        it.nonTouchableByWrapper()
                    }
                }
            }
        }
    }

    /**
     * 显示最顶层浮窗
     * @param isTouchable 显示后是否可触摸，默认为true
     */
    suspend fun showTop(isTouchable: Boolean = true) {
        withContext(Dispatchers.Main) {
            viewList.values.lastOrNull { !it.view.isOverlayToastWindow() }?.let {
                it.view.isVisible = true
                if (isTouchable) {
                    it.touchableByWrapper()
                } else {
                    it.nonTouchableByWrapper()
                }
            }
            if (isDeviceLocked) applyLockScreenState(true)
        }
    }

    /**
     * 临时隐藏当前所显示的顶层浮窗（非 overlayToast）。
     * 仅当顶层当前 [View.isVisible] 时记录 [temporaryHideTopRestoreId] 并隐藏。
     * 若尚未 [restoreTemporarilyHiddenTopWindow] 又再次调用本方法，会先恢复上一轮再重新快照，避免快照丢失。
     *
     * @param isTouchable 隐藏后是否可触摸，与 [hideTop] 一致
     */
    suspend fun temporarilyHideDisplayedTopWindow(isTouchable: Boolean = true) {
        withContext(Dispatchers.Main) {
            if (temporaryHideTopRestoreId != null) {
                restoreTemporarilyHiddenTopWindow(isTouchable)
            }
            val top = viewList.values.lastOrNull { !it.view.isOverlayToastWindow() } ?: return@withContext
            if (top.view.isVisible) {
                temporaryHideTopRestoreId = top.uniqueId
                top.view.isInvisible = true
                if (isTouchable) {
                    top.touchableByWrapper()
                } else {
                    top.nonTouchableByWrapper()
                }
            }
        }
    }

    /**
     * 恢复 [temporarilyHideDisplayedTopWindow] 所隐藏的顶层浮窗；若无待恢复 id 则无操作。
     *
     * @param isTouchable 显示后是否可触摸，与 [showTop] 一致
     */
    suspend fun restoreTemporarilyHiddenTopWindow(isTouchable: Boolean = true) {
        withContext(Dispatchers.Main) {
            val id = temporaryHideTopRestoreId ?: return@withContext
            temporaryHideTopRestoreId = null
            viewList[id]?.let { wrapper ->
                val v = wrapper.view
                if (v.isOverlayToastWindow()) {
                    return@let
                }
                v.isVisible = true
                if (isTouchable) {
                    wrapper.touchableByWrapper()
                } else {
                    wrapper.nonTouchableByWrapper()
                }
            }
            if (isDeviceLocked) applyLockScreenState(true)
        }
    }

    /**
     * 显示所有浮窗
     * @param isTouchable 显示后是否可触摸，默认为true
     */
    suspend fun showAll(isTouchable: Boolean = true) {
        withContext(Dispatchers.Main) {
            viewList.values.forEach {
                if (it.view.isOverlayToastWindow()) {
                    return@forEach
                }
                it.view.isVisible = true
                if (isTouchable) {
                    it.touchableByWrapper()
                } else {
                    it.nonTouchableByWrapper()
                }
            }
            if (isDeviceLocked) applyLockScreenState(true)
        }
    }

    /**
     * 临时隐藏所有当前可见浮窗并记录 uniqueId；需配对调用 [restoreTemporaryHideMarkedWindows]。
     * 与 [hideAll] 使用相同的过滤规则（含 overlayToast）。
     * 若上一轮尚未恢复又再次调用，会先恢复再重新快照，避免快照丢失。
     *
     * @param isTouchable 隐藏后是否可触摸，与 [hideAll] 一致
     * @param filterViews 不参与隐藏的视图列表，与 [hideAll] 一致
     */
    suspend fun temporarilyHideAll(
        isTouchable: Boolean = true,
        filterViews: List<View> = emptyList(),
    ) {
        temporaryHideAllJob?.cancel()
        temporaryHideAllJob = null
        withContext(Dispatchers.Main) {
            if (temporaryHideRestoreIds != null) {
                restoreTemporaryHideMarkedWindows(isTouchable)
            }
            beginTemporaryHideAllSession(isTouchable, filterViews)
        }
    }

    /**
     * 临时隐藏所有浮窗，在 [durationMs] 后仅恢复本次隐藏**前处于可见状态**的窗口。
     * 隐藏前会对符合条件的可见窗口记录 uniqueId 标记，恢复时只对这些窗口执行显示（不调用 [showAll]）。
     * 与 [hideAll] 使用相同的过滤规则（含 overlayToast）。
     * 若在延迟结束前再次调用：若当前仍处于同一次临时隐藏会话，则仅重新计时，不重复快照与隐藏。
     *
     * @param durationMs 隐藏持续时长（毫秒），超时后按标记恢复
     * @param isTouchable 隐藏与恢复时的触摸行为，与 [hideAll] 一致
     * @param filterViews 不参与隐藏的视图列表，与 [hideAll] 一致
     */
    fun temporarilyHideAll(
        durationMs: Long,
        isTouchable: Boolean = true,
        filterViews: List<View> = emptyList(),
    ) {
        temporaryHideAllJob?.cancel()
        temporaryHideAllJob = CoroutineWrapper.launch {
            withContext(Dispatchers.Main) {
                if (temporaryHideRestoreIds == null) {
                    beginTemporaryHideAllSession(isTouchable, filterViews)
                }
            }
            delay(durationMs)
            restoreTemporaryHideMarkedWindows(isTouchable)
        }
    }

    /**
     * 记录当前可见浮窗并执行 [hideAll]；调用方需保证当前不在临时隐藏会话中。
     */
    private suspend fun beginTemporaryHideAllSession(
        isTouchable: Boolean,
        filterViews: List<View>,
    ) {
        val ids = mutableSetOf<String>()
        viewList.values.forEach { wrapper ->
            val v = wrapper.view
            if (filterViews.contains(v) || v.isOverlayToastWindow()) {
                return@forEach
            }
            if (v.isVisible) {
                ids.add(wrapper.uniqueId)
            }
        }
        temporaryHideRestoreIds = ids
        hideAll(isTouchable, filterViews)
    }

    /**
     * 按 [temporaryHideRestoreIds] 仅恢复被标记的窗口，并结束本次临时隐藏会话。
     * 与 [temporarilyHideAll] 配对使用。
     *
     * @param isTouchable 显示后是否可触摸，与 [showAll] 一致
     */
    suspend fun restoreTemporaryHideMarkedWindows(isTouchable: Boolean = true) {
        withContext(Dispatchers.Main) {
            val ids = temporaryHideRestoreIds ?: return@withContext
            temporaryHideRestoreIds = null
            ids.forEach { uid ->
                viewList[uid]?.let { wrapper ->
                    val v = wrapper.view
                    if (v.isOverlayToastWindow()) {
                        return@let
                    }
                    v.isVisible = true
                    if (isTouchable) {
                        wrapper.touchableByWrapper()
                    } else {
                        wrapper.nonTouchableByWrapper()
                    }
                }
            }
            if (isDeviceLocked) applyLockScreenState(true)
        }
    }

    /**
     * 添加浮窗包装器
     * @param windowWrapper 浮窗包装器
     * @param isStack 是否堆叠显示，默认为true
     * @param isTouchable 是否可触摸，默认为true
     * @param uniqueId 指定浮窗唯一标识；为空时自动生成（重复返回 null，已存在窗口保持不动）
     */
    fun add(windowWrapper: AssistsWindowWrapper?, isStack: Boolean = true, isTouchable: Boolean = true, viewTag: Any? = null, uniqueId: String? = null): ViewWrapper? {
        windowWrapper ?: return null
        return add(view = windowWrapper.getView(), layoutParams = windowWrapper.wmlp, isStack = isStack, isTouchable = isTouchable, viewTag = viewTag, uniqueId = uniqueId)?.also {
            it.assistsWindowWrapper = windowWrapper
            it.showWhenLockedOverride = windowWrapper.showWhenLockedOverride
            it.restoreAfterUnlockOverride = windowWrapper.restoreAfterUnlockOverride
            it.removeAfterUnlockOverride = windowWrapper.removeAfterUnlockOverride
            if (isDeviceLocked) applyLockScreenState(true)
        }
    }

    /**
     * 添加浮窗视图
     * @param view 要添加的视图
     * @param layoutParams 布局参数
     * @param isStack 是否堆叠显示，默认为true
     * @param isTouchable 是否可触摸，默认为true
     * @param uniqueId 指定浮窗唯一标识；为空时自动生成（重复返回 null，已存在窗口保持不动）
     */
    fun add(
        view: View?,
        layoutParams: WindowManager.LayoutParams = createLayoutParams(),
        isStack: Boolean = true,
        isTouchable: Boolean = true,
        viewTag: Any? = null,
        uniqueId: String? = null
    ): ViewWrapper? {
        view ?: return null
        // 显式传入的 uniqueId 已存在时拒绝添加，保持已有窗口不动
        if (uniqueId != null && viewList.containsKey(uniqueId)) {
            return null
        }
        if (!isStack) {
            viewList.values.lastOrNull { !it.view.isOverlayToastWindow() }?.let { it.view.isInvisible = true }
        }
        view.tag = viewTag

        viewList.values.find {
            return@find view == it.view
        }?.let {
            it.view.isVisible = true
            if (isDeviceLocked) applyLockScreenState(true)
            return it
        }

        windowManager.addView(view, layoutParams)
        if (isTouchable) {
            layoutParams.touchableByLayoutParams()
        } else {
            layoutParams.nonTouchableByLayoutParams()
        }
        val wrapper = ViewWrapper(view, layoutParams, uniqueId ?: UUID.randomUUID().toString())
        viewList[wrapper.uniqueId] = wrapper
        if (isDeviceLocked) applyLockScreenState(true)
        return wrapper
    }

    /**
     * FLAG_NOT_FOCUSABLE
     * 8
     * 0x08
     * 不获取焦点
     * FLAG_NOT_TOUCHABLE
     * 16
     * 0x10
     * 不响应触摸
     * FLAG_NOT_TOUCH_MODAL
     * 32
     * 0x20
     * 不拦截触摸
     * FLAG_WATCH_OUTSIDE_TOUCH
     * 4
     * 0x04
     * 监听窗外点击
     * FLAG_LAYOUT_NO_LIMITS
     * 512
     * 0x200
     * 可绘制超出屏幕
     * FLAG_LAYOUT_IN_SCREEN
     * 256
     * 0x100
     * 屏幕全区域布局
     * FLAG_FULLSCREEN
     * 1024
     * 0x400
     * 全屏显示
     * FLAG_DIM_BEHIND
     * 2
     * 0x02
     * 背景变暗
     * FLAG_SECURE
     * 8192
     * 0x2000
     * 防录屏防截图
     * FLAG_KEEP_SCREEN_ON
     * 128
     * 0x80
     * 保持常亮
     * FLAG_SHOW_WHEN_LOCKED
     * 524288
     * 0x80000
     * 锁屏时可见
     * FLAG_DISMISS_KEYGUARD
     * 4194304
     * 0x400000
     * 解锁屏幕
     * FLAG_TURN_SCREEN_ON
     * 2097152
     * 0x200000
     * 点亮屏幕
     * FLAG_ALLOW_LOCK_WHILE_SCREEN_ON
     * 128
     * 0x80
     * 自动锁屏（不常用）
     * FLAG_SHOW_WALLPAPER
     * 1048576
     * 0x100000
     * 显示墙纸
     * FLAG_HARDWARE_ACCELERATED
     * 16777216
     * 0x1000000
     * 强制硬件加速
     *
     */
    suspend fun setFlags(flag: Int) {
        withContext(Dispatchers.Main) {
            viewList.values.forEach {
                it.layoutParams.flags = flag
                updateViewLayout(it.view, it.layoutParams)
            }
        }
    }

    /**
     * 添加浮窗并隐藏之前的浮窗
     * @param view 要添加的视图
     * @param params 布局参数
     */
    fun push(view: View?, params: WindowManager.LayoutParams = createLayoutParams()): ViewWrapper? {
        return add(view, params, isStack = false)
    }

    /**
     * 移除最顶层浮窗并显示下一个浮窗
     * @param showTop 是否显示下一个浮窗，默认为true
     */
    suspend fun pop(showTop: Boolean = true) {
        viewList.values.lastOrNull()?.let { removeView(it.view) }
        if (showTop) showTop()
    }

    /**
     * 移除指定浮窗
     * @param view 要移除的视图
     */
    @Deprecated("使用removeWindow")
    fun removeView(view: View?) {
        view ?: return
        try {
            windowManager.removeView(view)
            viewList.values.find {
                return@find view == it.view
            }?.let {
                viewList.remove(it.uniqueId)
                lockScreenHiddenWindows.remove(it.uniqueId)
            }

            if (viewList.size == 1 && viewList.values.first().view == WindowMinimizeManager.viewBinding?.root) {
                WindowMinimizeManager.hide()
            }

        } catch (e: Throwable) {
            LogUtils.e(e)
        }
    }

    /**
     * 移除指定浮窗
     * @param view 要移除的视图
     */
    fun removeWindow(view: View?) {
        view ?: return
        try {
            windowManager.removeView(view)
            viewList.values.find {
                return@find view == it.view
            }?.let {
                viewList.remove(it.uniqueId)
                lockScreenHiddenWindows.remove(it.uniqueId)
            }

            if (viewList.size == 1 && viewList.values.first().view == WindowMinimizeManager.viewBinding?.root) {
                WindowMinimizeManager.hide()
            }

        } catch (e: Throwable) {
            LogUtils.e(e)
        }
    }

    fun removeWindow(viewTag: Any?) {
        try {
            viewList.values.find {
                return@find it.view.tag == viewTag
            }?.let {
                windowManager.removeView(it.view)
                viewList.remove(it.uniqueId)
                lockScreenHiddenWindows.remove(it.uniqueId)
            }

            if (viewList.size == 1 && viewList.values.first().view == WindowMinimizeManager.viewBinding?.root) {
                WindowMinimizeManager.hide()
            }

        } catch (e: Throwable) {
            LogUtils.e(e)
        }
    }


    fun removeAllWindow() {
        try {
            viewList.forEach {
                windowManager.removeView(it.value.view)
            }
            viewList.clear()
            lockScreenHiddenWindows.clear()
        } catch (e: Throwable) {
            LogUtils.e(e)
        }
    }

    /**
     * 检查指定视图是否已添加为浮窗
     * @param view 要检查的视图
     * @return 是否存在于浮窗列表中
     */
    fun contains(view: View?): Boolean {
        view ?: return false
        return viewList.values.find {
            return@find view == it.view
        } != null
    }

    fun contains(viewTag: Any?): Boolean {
        return viewList.values.find {
            return@find it.view.tag == viewTag
        } != null
    }

    /**
     * 检查指定浮窗包装器是否已添加
     * @param wrapper 要检查的浮窗包装器
     * @return 是否存在于浮窗列表中
     */
    fun contains(wrapper: AssistsWindowWrapper?): Boolean {
        wrapper ?: return false
        return viewList.values.find {
            return@find wrapper.getView() == it.view
        } != null
    }

    /**
     * 检查指定浮窗是否可见
     * @param view 要检查的视图
     * @return 是否可见
     */
    fun isVisible(view: View): Boolean {
        return viewList.values.find {
            return@find view == it.view
        }?.let {
            return@let it.view.isVisible
        } ?: false
    }

    /**
     * 更新浮窗布局
     * @param view 要更新的视图
     * @param params 新的布局参数
     */
    suspend fun updateViewLayout(view: View?, params: ViewGroup.LayoutParams?) {
        view ?: return
        params ?: return
        runMain { windowManager.updateViewLayout(view, params) }
    }

    /**
     * 设置所有浮窗为可触摸状态
     */
    suspend fun touchableByAll() {
        viewList.values.forEach { it.touchableByWrapper() }
    }

    /**
     * 设置所有浮窗为不可触摸状态
     */
    suspend fun nonTouchableByAll() {
        viewList.values.forEach { it.nonTouchableByWrapper() }
    }

    fun WindowManager.LayoutParams.focusInput() {
        flags = (WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH
                or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN)
    }


    /**
     * 设置布局参数为可触摸状态
     */
    fun WindowManager.LayoutParams.touchableByLayoutParams() {
        flags = (WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH
                or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN)
    }

    /**
     * 设置布局参数为不可触摸状态
     */
    fun WindowManager.LayoutParams.nonTouchableByLayoutParams() {
        flags = (WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN)
    }

    /**
     * 设置浮窗包装器为可触摸状态
     */
    suspend fun ViewWrapper.touchableByWrapper() {
        layoutParams.touchableByLayoutParams()
        updateViewLayout(view, layoutParams)
    }

    /**
     * 设置浮窗包装器为不可触摸状态
     */
    suspend fun ViewWrapper.nonTouchableByWrapper() {
        layoutParams.nonTouchableByLayoutParams()
        updateViewLayout(view, layoutParams)
    }

    /**
     * 显示一个临时的Toast样式浮窗
     * @param delay 显示时长，默认2000毫秒
     */
    fun String.overlayToast(delay: Long = 2000) {
        AssistsService.getOrNull()?.let {
            CoroutineWrapper.launch(isMain = true) {
                val textView = TextView(it).apply {
                    text = this@overlayToast
                    setTextColor(Color.WHITE)
                    setPadding(SizeUtils.dp2px(10f))
                    layoutParams = ViewGroup.LayoutParams(-2, -2)
                }
                val assistsWindowWrapper = AssistsWindowWrapper(textView, wmLayoutParams = createLayoutParams().apply {
                    width = -2
                    height = -2
                }).apply {
                    showOption = false
                    initialCenter = true
                }
                add(assistsWindowWrapper, isTouchable = false, viewTag = OverlayToastViewTag)
                runIO { delay(delay) }
                removeWindow(assistsWindowWrapper.getView())
            }
        }
    }

    /**
     * 浮窗视图包装类
     * @param view 浮窗视图
     * @param layoutParams 布局参数
     * @param uniqueId 唯一标识
     * @param assistsWindowWrapper 关联的脚手架包装器（通过 [add] 传入 AssistsWindowWrapper 时写入）
     */
    class ViewWrapper(
        val view: View,
        val layoutParams: WindowManager.LayoutParams,
        val uniqueId: String = UUID.randomUUID().toString(),
        var assistsWindowWrapper: AssistsWindowWrapper? = null,
    ) {
        /** 锁屏策略覆盖值；null 表示继承管理器全局默认值 */
        var showWhenLockedOverride: Boolean? = null

        /** 解锁恢复策略覆盖值；null 表示继承管理器全局默认值 */
        var restoreAfterUnlockOverride: Boolean? = null

        /** 解锁后删除策略覆盖值；null 表示继承管理器全局默认值 */
        var removeAfterUnlockOverride: Boolean? = null
    }

    private data class LockScreenWindowDisposition(
        val restoreAfterUnlock: Boolean,
        val removeAfterUnlock: Boolean,
    )
}
