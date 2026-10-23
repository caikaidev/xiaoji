package com.fuji.xiaoji.service

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.fuji.xiaoji.MainActivity
import timber.log.Timber

/** 后台恢复受限时的用户操作入口；只在主线程调用，不直接在后台开启录音。 */
internal class VoiceRecoveryPrompt(private val context: Context) {
    private val windows = context.getSystemService(WindowManager::class.java)
    private val keyguard = context.getSystemService(KeyguardManager::class.java)
    private val prefs = context.getSharedPreferences("voice_recovery_prompt", Context.MODE_PRIVATE)
    private val bootCount = Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)
    private var shownThisProcess = false
    private var needed = false
    private var view: View? = null
    private var registered = false
    private val unlockReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_USER_PRESENT) showIfNeeded()
        }
    }

    fun update(required: Boolean) {
        needed = required
        if (required) {
            // 锁屏时不覆盖密码界面，解锁后再提示；通知始终保留。
            if (!registered) {
                runCatching {
                    ContextCompat.registerReceiver(context, unlockReceiver,
                        IntentFilter(Intent.ACTION_USER_PRESENT), ContextCompat.RECEIVER_NOT_EXPORTED)
                    registered = true
                }.onFailure { Timber.w(it, "语音恢复提示注册解锁监听失败") }
            }
            showIfNeeded()
        } else {
            close()
        }
    }

    private fun showIfNeeded() {
        val shownThisBoot = shownThisProcess ||
            (bootCount >= 0 && prefs.getInt("shown_boot", -2) == bootCount)
        if (!RecoveryPromptPolicy.shouldShow(needed, Settings.canDrawOverlays(context),
                keyguard.isKeyguardLocked, view != null, shownThisBoot)) return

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
            text = "系统已恢复小集，但语音监听尚未启用。请在方便操作时点击启用，打开小集恢复监听。"
            textSize = 17f
            setTextColor(Color.DKGRAY)
            setPadding(0, dp(12), 0, dp(16))
        })
        card.addView(Button(context).apply {
            text = "启用语音"
            setOnClickListener {
                Timber.i("语音恢复提示：用户点击启用")
                // 保持悬浮窗可见直至发出启动请求；麦克风恢复由可见 Activity 驱动。
                runCatching {
                    context.startActivity(Intent(context, MainActivity::class.java).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                    })
                }.onSuccess { close() }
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
                close()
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
                Timber.i("语音恢复提示已显示，boot=%d", bootCount)
            }.onFailure { Timber.w(it, "语音恢复悬浮窗显示失败，保留通知入口") }
    }

    fun close() {
        needed = false
        view?.let { current ->
            runCatching { windows.removeViewImmediate(current) }
                .onFailure { Timber.w(it, "语音恢复悬浮窗移除失败") }
        }
        view = null
        if (registered) {
            runCatching { context.unregisterReceiver(unlockReceiver) }
            registered = false
        }
    }

    private fun dp(value: Int) = (value * context.resources.displayMetrics.density).toInt()
}
