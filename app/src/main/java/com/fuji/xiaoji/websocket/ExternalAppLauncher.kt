package com.fuji.xiaoji.websocket

import android.app.Activity
import android.app.ActivityManager
import android.app.Application
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Display
import androidx.annotation.MainThread
import com.fuji.foundation.foreground.ForegroundAppMonitor
import com.fuji.xiaoji.voice.VoiceController
import com.fuji.xiaoji.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import timber.log.Timber

/** 按包名拉起外部应用或返回小集主任务。启动与宿主生命周期在主线程，系统前台观测在后台线程。 */
internal object ExternalAppLauncher : Application.ActivityLifecycleCallbacks {
    private const val TAG = "AppLaunch"
    private data class Resume(val sequence: Long, val since: Long)
    private val resumed = linkedMapOf<Activity, Resume>()
    private var resumeSequence = 0L
    private val handler = Handler(Looper.getMainLooper())
    private val observations = CoroutineScope(Dispatchers.IO)

    @MainThread
    fun focusedActivity(): Activity? = resumed.keys.lastOrNull {
        !it.isFinishing && !it.isDestroyed && it.hasWindowFocus()
    }

    class PackageNotInstalledException(cause: PackageManager.NameNotFoundException) :
        IllegalStateException("应用未安装", cause)

    @MainThread
    fun open(context: Context, packageName: String, source: String) {
        val host = currentActivity()
        val caller = host ?: context.applicationContext
        val resumeId = host?.let { resumed[it] }
        try {
            val intent = if (packageName == caller.packageName) {
                // 语音浮层有独立任务，明确以小集的桌面入口唤回主任务。
                Intent.makeMainActivity(ComponentName(caller, MainActivity::class.java))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            } else {
                launchIntent(caller.packageManager, packageName) ?: throw ActivityNotFoundException("应用没有启动入口")
            }
            Timber.tag(TAG).i(
                "event=start source=%s package=%s component=%s categories=%s flags=0x%s caller=%s task=%s focused=%s",
                source, packageName, intent.component?.flattenToShortString(), intent.categories,
                intent.flags.toString(16), host?.javaClass?.simpleName ?: "Application",
                host?.taskId, host?.hasWindowFocus(),
            )
            if (packageName == caller.packageName) {
                caller.startActivity(intent)
            } else {
                VoiceController.launchExternalApp(packageName) { caller.startActivity(intent) }
            }
        } catch (e: RuntimeException) {
            Timber.tag(TAG).w(e, "event=failed source=%s package=%s", source, packageName)
            if (e is ActivityNotFoundException) {
                try {
                    @Suppress("DEPRECATION")
                    caller.packageManager.getApplicationInfo(packageName, 0)
                } catch (missing: PackageManager.NameNotFoundException) {
                    throw PackageNotInstalledException(missing)
                }
            }
            throw e
        }
        // 后台启动没有宿主 Activity。延时采样只记录当时的前台，不推断出帧或修改回执。
        val app = caller.applicationContext
        val displayId = host?.window?.peekDecorView()?.display?.displayId ?: Display.DEFAULT_DISPLAY
        val submittedAt = SystemClock.elapsedRealtime()
        handler.postDelayed({
            val current = currentActivity()
            val stayedResumed = resumeId?.let { it in resumed.values }
            val currentHost = current?.javaClass?.simpleName
            val focused = current?.hasWindowFocus()
            observations.launch {
                val top = try {
                    ForegroundAppMonitor.current(app, displayId)
                } catch (error: RuntimeException) {
                    Timber.tag(TAG).w("event=host_after_launch source=%s package=%s observed=unknown error=%s",
                        source, packageName, error.javaClass.simpleName)
                    return@launch
                }
                val observed = when {
                    !top.isKnown || !top.hasExactTaskData || top.displayId != displayId -> "unknown"
                    top.packageName == packageName -> "target_package"
                    else -> "other_package"
                }
                Timber.tag(TAG).i(
                    "event=host_after_launch source=%s package=%s observed=%s topPackage=%s topActivity=%s " +
                        "display=%s requestedDisplay=%d sampleSource=%s error=%s elapsedMs=%d " +
                        "callerStayedResumed=%s currentHost=%s focused=%s",
                    source, packageName, observed, top.packageName, top.activityName, top.displayId, displayId,
                    top.source, top.error, top.sampledAtElapsedMs - submittedAt, stayedResumed, currentHost, focused,
                )
            }
        }, 1_000L)
    }

    @Suppress("DEPRECATION")
    private fun launchIntent(pm: PackageManager, packageName: String): Intent? {
        val query = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(packageName)
        val entry = pm.queryIntentActivities(query, 0).firstNotNullOfOrNull { match ->
            match.activityInfo?.takeIf { it.packageName == packageName && it.exported }
        }
        if (entry == null) {
            // 部分车机应用只提供 INFO 等系统入口。
            return pm.getLaunchIntentForPackage(packageName)?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return Intent.makeMainActivity(ComponentName(entry.packageName, entry.name))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
    }

    /** 只恢复信号到达时已有焦点的全屏页面，后排队的信号不能认领刚打开的小集。 */
    @MainThread
    fun focusedTaskAt(receivedAt: Long): Int? {
        val host = currentActivity() ?: return null
        val resume = resumed[host] ?: return null
        if (resume.since > receivedAt || !host.hasWindowFocus() || host.isInMultiWindowMode ||
            host.isInPictureInPictureMode || host.window.peekDecorView()?.display?.displayId != Display.DEFAULT_DISPLAY ||
            host is com.fuji.xiaoji.voice.ui.VoicePanelActivity) return null
        return host.taskId.takeIf { it >= 0 }
    }

    /** 仅将仍然存在的小集任务置前，保留栈顶设置页等原页面。 */
    @Suppress("DEPRECATION")
    @MainThread
    fun restoreOwnTask(context: Context, taskId: Int): Boolean {
        val manager = context.getSystemService(ActivityManager::class.java) ?: return false
        val task = manager.appTasks.firstOrNull {
            val info = it.taskInfo
            val id = if (android.os.Build.VERSION.SDK_INT >= 29) info.taskId else info.id
            id == taskId
        } ?: return false
        task.moveToFront()
        return true
    }

    private fun currentActivity(): Activity? {
        val active = resumed.keys.filterNot { it.isFinishing || it.isDestroyed }
        return active.lastOrNull { it.hasWindowFocus() } ?: active.lastOrNull()
    }

    override fun onActivityResumed(activity: Activity) {
        resumed[activity] = Resume(++resumeSequence, SystemClock.elapsedRealtime())
    }

    override fun onActivityPaused(activity: Activity) { resumed.remove(activity) }
    override fun onActivityDestroyed(activity: Activity) { resumed.remove(activity) }
    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
    override fun onActivityStarted(activity: Activity) = Unit
    override fun onActivityStopped(activity: Activity) { resumed.remove(activity) }
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
}
