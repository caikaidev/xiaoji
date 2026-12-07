package com.fuji.xiaoji.service

import android.app.Activity
import android.app.Application
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.fuji.foundation.service.KeepAlive
import com.fuji.xiaoji.AppHostActivity
import com.fuji.xiaoji.web.HomePageSettings
import com.fuji.xiaoji.MainActivity
import com.fuji.xiaoji.permission.StartupPermissions
import com.fuji.xiaoji.voice.VoiceController
import timber.log.Timber

/** 开机先自动打开可见首页，失败再提供手动入口；只在主线程调用，不在后台直接开启录音。 */
internal class VoiceRecoveryPrompt(private val context: Context) {
    private val application = context.applicationContext as Application
    private val windows = context.getSystemService(WindowManager::class.java)
    private val keyguard = context.getSystemService(KeyguardManager::class.java)
    private val power = context.getSystemService(PowerManager::class.java)
    private val handler = Handler(Looper.getMainLooper())
    private val prefs = context.getSharedPreferences("voice_recovery_prompt", Context.MODE_PRIVATE)
    private val bootCount = runCatching {
        Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)
    }.getOrDefault(-1)
    private val recovery = BootVoiceRecoveryPolicy(
        bootCount, prefs.getInt("pending_boot", -1), prefs.getInt("auto_attempted_boot", -1),
    )
    private var savedPendingBoot = recovery.pendingBoot
    private var savedAttemptedBoot = recovery.attemptedBoot
    private var shownThisProcess = false
    private var needed = false
    private var backgroundRestore = false
    private var state = VoiceController.state.value
    private var view: View? = null
    private var registered = false
    private var observingActivities = false
    private var disposed = false
    private var serviceStarted = false
    private val timeout = Runnable { driveRecovery() }
    private val unlockReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_USER_PRESENT || intent?.action == Intent.ACTION_SCREEN_ON) {
                driveRecovery()
            }
        }
    }
    private val activityCallbacks = object : Application.ActivityLifecycleCallbacks {
        override fun onActivityResumed(activity: Activity) {
            if (activity !is AppHostActivity || !recovery.monitoring) return
            val previous = recovery.phase
            recovery.onActivityResumed(SystemClock.elapsedRealtime())
            if (previous != recovery.phase) {
                Timber.i("BootVoiceRecovery home_visible boot=%d", bootCount)
                persistRecovery()
                driveRecovery()
            }
        }
        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
        override fun onActivityStarted(activity: Activity) = Unit
        override fun onActivityPaused(activity: Activity) = Unit
        override fun onActivityStopped(activity: Activity) = Unit
        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
        override fun onActivityDestroyed(activity: Activity) = Unit
    }

    fun onServiceStarted(source: String?, micAllowed: Boolean) {
        serviceStarted = true
        recovery.onServiceStarted(fromBoot = source == KeepAlive.SOURCE_BOOT && !micAllowed)
        // 已从前台取得 microphone 类型时只需等待录音；用户手动打开首页也走这条路径。
        if (micAllowed) recovery.onActivityResumed(SystemClock.elapsedRealtime())
        if (!persistRecovery()) recovery.cancel()
        Timber.i("BootVoiceRecovery service_start source=%s boot=%d phase=%s micAllowed=%s",
            source, bootCount, recovery.phase, micAllowed)
    }

    fun update(current: VoiceController.UiState, fromBackground: Boolean) {
        state = current
        backgroundRestore = fromBackground
        driveRecovery()
    }

    private fun driveRecovery() {
        if (disposed || !serviceStarted) return
        handler.removeCallbacks(timeout)
        val active = KeepAlive.isActive(context)
        val blocked = state.status in setOf(
            VoiceController.Status.NO_MIC_ACCESS, VoiceController.Status.NO_PERMISSION,
        )
        val snapshot = BootVoiceRecoveryPolicy.Snapshot(
            nowMillis = SystemClock.elapsedRealtime(),
            active = active,
            restoreEnabled = KeepAlive.isRestoreOnBootEnabled(context),
            permissionsReady = StartupPermissions.ready(context),
            interactive = power.isInteractive,
            locked = keyguard.isKeyguardLocked,
            needsMicrophone = blocked,
            remoteHome = !HomePageSettings.page(context).bridgeEnabled,
            voiceReady = state.status == VoiceController.Status.WAITING_WAKE && state.audioReady,
            voiceFailed = state.status in setOf(
                VoiceController.Status.ERROR, VoiceController.Status.NOT_CONFIGURED,
            ),
        )
        val previousPhase = recovery.phase
        var action = recovery.next(snapshot)
        if (previousPhase != BootVoiceRecoveryPolicy.Phase.FALLBACK &&
            recovery.phase == BootVoiceRecoveryPolicy.Phase.FALLBACK
        ) {
            Timber.w("BootVoiceRecovery fallback from=%s status=%s audioReady=%s boot=%d",
                previousPhase, state.status, state.audioReady, bootCount)
        }
        if (!persistRecovery() && action == BootVoiceRecoveryPolicy.Action.OPEN_HOME) {
            // 无法可靠记账时不自动拉起，避免进程反复重启后不断抢前台。
            recovery.onLaunchFailed()
            action = BootVoiceRecoveryPolicy.Action.SHOW_PROMPT
            Timber.w("BootVoiceRecovery persist_failed; keep manual recovery")
        }
        needed = active && ((backgroundRestore && blocked) ||
            recovery.phase == BootVoiceRecoveryPolicy.Phase.FALLBACK)
        when (action) {
            BootVoiceRecoveryPolicy.Action.OPEN_HOME -> {
                observeRecovery()
                scheduleTimeout()
                Timber.i("BootVoiceRecovery open_home boot=%d", bootCount)
                runCatching {
                    context.startActivity(Intent(context, MainActivity::class.java).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                        putExtra(BootVoiceRecoveryPolicy.EXTRA_AUTOMATIC_BOOT_RECOVERY, true)
                    })
                }.onFailure {
                    Timber.w(it, "BootVoiceRecovery open_home_failed boot=%d", bootCount)
                    recovery.onLaunchFailed()
                    driveRecovery()
                }
                // startActivity 返回不表示页面已经可见；继续等生命周期回执和录音就绪。
            }
            BootVoiceRecoveryPolicy.Action.RECOVERED -> {
                Timber.i("BootVoiceRecovery ready boot=%d audioReady=true", bootCount)
                needed = false
                removePrompt()
                stopObserving()
            }
            BootVoiceRecoveryPolicy.Action.CANCELLED -> {
                Timber.i("BootVoiceRecovery cancelled boot=%d active=%s restore=%s permissions=%s",
                    bootCount, snapshot.active, snapshot.restoreEnabled, snapshot.permissionsReady)
                needed = false
                removePrompt()
                stopObserving()
            }
            else -> {
                if (recovery.monitoring || needed) {
                    observeRecovery()
                    scheduleTimeout()
                    // 等解锁、等 Activity、等录音期间不抢先显示人工确认框。
                    if (!recovery.monitoring || recovery.phase == BootVoiceRecoveryPolicy.Phase.FALLBACK) {
                        showIfNeeded()
                    } else {
                        removePrompt()
                    }
                } else {
                    removePrompt()
                    stopObserving()
                }
            }
        }
    }

    private fun observeRecovery() {
        if (!registered) {
            runCatching {
                val filter = IntentFilter(Intent.ACTION_USER_PRESENT).apply { addAction(Intent.ACTION_SCREEN_ON) }
                ContextCompat.registerReceiver(context, unlockReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
                registered = true
            }.onFailure { Timber.w(it, "语音恢复注册解锁监听失败") }
        }
        if (!observingActivities) {
            application.registerActivityLifecycleCallbacks(activityCallbacks)
            observingActivities = true
        }
    }

    private fun scheduleTimeout() {
        recovery.deadlineMillis?.let {
            handler.postDelayed(timeout, (it - SystemClock.elapsedRealtime()).coerceAtLeast(1L))
        }
    }

    private fun persistRecovery(): Boolean {
        if (savedPendingBoot == recovery.pendingBoot && savedAttemptedBoot == recovery.attemptedBoot) return true
        // 每次开机仅少量写入；同步落盘确保自动请求发出前已去重。
        val saved = prefs.edit()
            .putInt("pending_boot", recovery.pendingBoot)
            .putInt("auto_attempted_boot", recovery.attemptedBoot)
            .commit()
        if (saved) {
            savedPendingBoot = recovery.pendingBoot
            savedAttemptedBoot = recovery.attemptedBoot
        }
        return saved
    }

    private fun showIfNeeded() {
        val shownThisBoot = shownThisProcess ||
            (bootCount >= 0 && prefs.getInt("shown_boot", -2) == bootCount)
        if (!RecoveryPromptPolicy.shouldShow(needed, Settings.canDrawOverlays(context),
                keyguard.isKeyguardLocked || !power.isInteractive, view != null, shownThisBoot)) return

        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(20), dp(24), dp(16))
            background = GradientDrawable().apply {
                setColor(Color.WHITE)
                cornerRadius = dp(18).toFloat()
            }
            elevation = dp(12).toFloat()
        }
        card.addView(TextView(context).apply {
            text = "启用小集语音唤醒"
            textSize = 22f
            setTextColor(Color.BLACK)
        })
        card.addView(TextView(context).apply {
            text = if (recovery.phase == BootVoiceRecoveryPolicy.Phase.FALLBACK) {
                "自动恢复语音尚未完成。请在方便操作时打开小集；若仍无法唤醒，可在诊断页查看原因。"
            } else {
                "系统已恢复小集，但语音监听尚未启用。请在方便操作时打开小集恢复监听。"
            }
            textSize = 17f
            setTextColor(Color.DKGRAY)
            setPadding(0, dp(12), 0, dp(16))
        })
        card.addView(Button(context).apply {
            text = if (recovery.phase == BootVoiceRecoveryPolicy.Phase.FALLBACK) "打开小集" else "启用语音"
            setOnClickListener {
                Timber.i("语音恢复提示：用户点击启用")
                // 保持悬浮窗可见直至发出启动请求；麦克风恢复由可见 Activity 驱动。
                runCatching {
                    context.startActivity(Intent(context, MainActivity::class.java).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                    })
                }.onSuccess { dismissForThisBoot() }
                    .onFailure {
                        Timber.w(it, "语音恢复提示打开首页失败")
                        Toast.makeText(context, "请点击通知或桌面图标打开小集", Toast.LENGTH_LONG).show()
                    }
            }
        })
        card.addView(Button(context).apply {
            text = "稍后"
            setOnClickListener {
                Timber.i("语音恢复提示：用户选择稍后，本次开机不再弹出")
                dismissForThisBoot()
            }
        })
        val width = minOf(dp(420), (context.resources.displayMetrics.widthPixels * 0.9f).toInt())
        val params = WindowManager.LayoutParams(width, WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT).apply { gravity = Gravity.CENTER }
        runCatching { windows.addView(card, params) }
            .onSuccess {
                view = card
                shownThisProcess = true
                // 仅成功显示后记账；进程重建、闹钟与 Worker 重试不会重复弹出。
                if (bootCount >= 0) prefs.edit().putInt("shown_boot", bootCount).apply()
                Timber.i("BootVoiceRecovery fallback_prompt boot=%d phase=%s status=%s audioReady=%s",
                    bootCount, recovery.phase, state.status, state.audioReady)
            }.onFailure { Timber.w(it, "语音恢复悬浮窗显示失败，保留通知入口") }
    }

    /** 用户停用与服务销毁分开处理；销毁时保留尚在等解锁的开机记录。 */
    fun stop() {
        recovery.cancel()
        persistRecovery()
        needed = false
        serviceStarted = false
        removePrompt()
        stopObserving()
    }

    private fun dismissForThisBoot() {
        recovery.cancel()
        persistRecovery()
        needed = false
        removePrompt()
        stopObserving()
    }

    fun close() {
        disposed = true
        needed = false
        removePrompt()
        stopObserving()
    }

    private fun removePrompt() {
        view?.let { current ->
            runCatching { windows.removeViewImmediate(current) }
                .onFailure { Timber.w(it, "语音恢复悬浮窗移除失败") }
        }
        view = null
    }

    private fun stopObserving() {
        handler.removeCallbacks(timeout)
        if (registered) {
            runCatching { context.unregisterReceiver(unlockReceiver) }
            registered = false
        }
        if (observingActivities) {
            application.unregisterActivityLifecycleCallbacks(activityCallbacks)
            observingActivities = false
        }
    }

    private fun dp(value: Int) = (value * context.resources.displayMetrics.density).toInt()
}

