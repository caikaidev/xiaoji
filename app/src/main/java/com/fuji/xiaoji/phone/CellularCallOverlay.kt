package com.fuji.xiaoji.phone

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.provider.Settings
import android.telephony.TelephonyManager
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import timber.log.Timber

/**
 * 简单的蜂窝电话人工验证弹框。必须在主线程调用。
 * 悬浮窗可能被 OEM 系统电话 UI 遮挡；addView 成功不保证视觉可见。
 */
class CellularCallOverlay(private val context: Context) {
    private val windows = context.getSystemService(WindowManager::class.java)
    private var current: View? = null
    private var info: TextView? = null
    private var probeInfo: TextView? = null
    private var speakerInfo: TextView? = null

    fun showCall(onAnswer: () -> String, onProbe: () -> String, onClose: () -> Unit): Boolean =
        show(false, onAnswer, onProbe, onClose)
    fun showDemo(): Boolean = show(true, null, null, null)

    private fun show(
        demo: Boolean,
        onAnswer: (() -> String)?,
        onProbe: (() -> String)?,
        onClose: (() -> Unit)?,
    ): Boolean {
        dismiss()
        if (!Settings.canDrawOverlays(context)) {
            CellularCallDiagnostics.popup = "未显示：缺少悬浮窗权限"
            Timber.w("CellularCallOverlay: missing overlay permission")
            return false
        }
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(18), dp(20), dp(14))
            background = GradientDrawable().apply {
                setColor(Color.WHITE)
                cornerRadius = dp(18).toFloat()
            }
            elevation = dp(12).toFloat()
        }
        root.addView(TextView(context).apply {
            text = if (demo) "小集 · 模拟来电弹框" else "小集 · 检测到来电"
            textSize = 20f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.BLACK)
        })
        val message = TextView(context).apply {
            text = if (demo) "只测试能否弹出悬浮窗，不会接听任何电话。" else
                "小集自动监听来电，请直接说“接听”。\n也可以手动接听，不修改系统铃声。"
            textSize = 15f
            setTextColor(Color.DKGRAY)
            setPadding(0, dp(10), 0, dp(12))
        }
        info = message
        root.addView(message)
        if (!demo) {
            val liveStatus = TextView(context).apply {
                text = "正在准备来电语音监听…"
                textSize = 14f
                setTextColor(Color.rgb(24, 72, 114))
                setPadding(0, dp(6), 0, dp(8))
            }
            probeInfo = liveStatus
            root.addView(liveStatus)
            root.addView(Button(context).apply {
                text = "重新测试语音识别（不自动接听）"
                isAllCaps = false
                setOnClickListener {
                    val status = runCatching { onProbe?.invoke() ?: "测试不可用" }
                        .getOrElse { "无法启动测试：${it.javaClass.simpleName}" }
                    updateProbe(status)
                }
            })
            root.addView(Button(context).apply {
                text = "接听电话"
                isAllCaps = false
                setOnClickListener {
                    isEnabled = false
                    val status = runCatching { onAnswer?.invoke() ?: "接听接口不可用" }
                        .getOrElse { "接听异常：${it.javaClass.simpleName}" }
                    message.text = status
                    CellularCallDiagnostics.answer = status
                    Timber.i("CellularCallOverlay answer clicked: %s", status)
                }
            })
        }
        root.addView(Button(context).apply {
            text = if (demo) "关闭模拟弹框" else "关闭提示（不挂断）"
            isAllCaps = false
            setOnClickListener {
                if (!demo) onClose?.invoke()
                CellularCallDiagnostics.popup = if (demo) "模拟弹框被关闭" else "用户关闭提示"
                dismiss()
            }
        })
        val width = minOf(dp(400), (context.resources.displayMetrics.widthPixels * 0.92f).toInt())
        val params = WindowManager.LayoutParams(
            width, WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = dp(48)
        }
        return runCatching {
            windows.addView(root, params)
            current = root
            CellularCallDiagnostics.popup = if (demo) "模拟弹框 addView 成功" else "来电弹框 addView 成功"
            Timber.i("CellularCallOverlay added demo=%s", demo)
            root.post {
                Timber.i("CellularCallOverlay attached=%s visible=%s", root.isAttachedToWindow, root.windowVisibility)
            }
            true
        }.getOrElse {
            CellularCallDiagnostics.popup = "弹框失败：${it.javaClass.simpleName}"
            Timber.w(it, "CellularCallOverlay addView failed")
            info = null
            false
        }
    }

    /** 接通后专门验证 Android AudioManager，保留系统默认拨号器，不需要 HTTP/WS/讯飞。 */
    fun showSpeakerTest(onRequest: () -> String, onRestore: () -> String): Boolean {
        dismiss()
        if (!Settings.canDrawOverlays(context)) {
            CellularCallDiagnostics.popup = "免提测试弹框无法显示：悬浮窗未授权"
            return false
        }
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(18), dp(20), dp(14))
            background = GradientDrawable().apply {
                setColor(Color.WHITE)
                cornerRadius = dp(18).toFloat()
            }
            elevation = dp(12).toFloat()
        }
        root.addView(TextView(context).apply {
            text = "小集 · 通话免提验证"
            textSize = 20f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.BLACK)
        })
        val status = TextView(context).apply {
            text = "已进入 OFFHOOK。请点击测试免提，然后观察 vivo 通话界面的免提按钮和实际声音。"
            textSize = 14f
            setTextColor(Color.DKGRAY)
            setPadding(0, dp(10), 0, dp(10))
        }
        speakerInfo = status
        root.addView(status)
        root.addView(Button(context).apply {
            text = "测试开启免提"
            isAllCaps = false
            setOnClickListener {
                status.text = runCatching { onRequest() }.getOrElse {
                    "免提请求异常：${it.javaClass.simpleName}"
                }
            }
        })
        root.addView(Button(context).apply {
            text = "恢复系统默认路由"
            isAllCaps = false
            setOnClickListener {
                status.text = runCatching { onRestore() }.getOrElse {
                    "恢复路由失败：${it.javaClass.simpleName}"
                }
            }
        })
        root.addView(Button(context).apply {
            text = "关闭提示（不挂断）"
            isAllCaps = false
            setOnClickListener { dismiss() }
        })
        val params = WindowManager.LayoutParams(
            minOf(dp(400), (context.resources.displayMetrics.widthPixels * .92f).toInt()),
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = dp(48)
        }
        return runCatching {
            windows.addView(root, params)
            current = root
            CellularCallDiagnostics.popup = "免提测试弹框 addView 成功"
            true
        }.getOrElse {
            CellularCallDiagnostics.popup = "免提测试弹框失败：${it.javaClass.simpleName}"
            Timber.w(it, "Speaker test overlay failed")
            speakerInfo = null
            false
        }
    }

    fun updateSpeaker(status: String) {
        if (current != null) speakerInfo?.text = status
    }

    fun updateCaller(label: String) {
        if (current != null) info?.text = if (label == "有电话") {
            "有电话打进来了，是否接听？"
        } else "$label 来电，是否接听？"
    }

    fun updateProbe(status: String) {
        if (current != null) probeInfo?.text = status
    }

    fun dismiss() {
        current?.let { runCatching { windows.removeViewImmediate(it) }.onFailure { e -> Timber.w(e, "CellularCallOverlay remove failed") } }
        current = null
        info = null
        probeInfo = null
        speakerInfo = null
    }

    private fun dp(value: Int) = (value * context.resources.displayMetrics.density).toInt()
}
