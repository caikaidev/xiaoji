package com.fuji.xiaoji.websocket

import android.app.Activity
import android.app.Application
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.annotation.MainThread
import com.fuji.xiaoji.MainActivity
import timber.log.Timber

/** 按包名拉起外部应用或返回小集主任务。所有访问都在主线程。 */
internal object ExternalAppLauncher : Application.ActivityLifecycleCallbacks {
    private const val TAG = "AppLaunch"
    private val resumed = linkedMapOf<Activity, Long>()
    private var resumeSequence = 0L
    private val handler = Handler(Looper.getMainLooper())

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
            caller.startActivity(intent)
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
        // 只观察小集自己的生命周期。快速返回同一页会拿到新的 resumeId。
        if (resumeId == null) return
        handler.postDelayed({
            val current = currentActivity()
            Timber.tag(TAG).i(
                "event=host_after_launch source=%s package=%s callerStayedResumed=%s currentHost=%s focused=%s",
                source, packageName, resumeId in resumed.values, current?.javaClass?.simpleName, current?.hasWindowFocus(),
            )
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

    private fun currentActivity(): Activity? {
        val active = resumed.keys.filterNot { it.isFinishing || it.isDestroyed }
        return active.lastOrNull { it.hasWindowFocus() } ?: active.lastOrNull()
    }

    override fun onActivityResumed(activity: Activity) {
        resumed[activity] = ++resumeSequence
    }

    override fun onActivityPaused(activity: Activity) { resumed.remove(activity) }
    override fun onActivityDestroyed(activity: Activity) { resumed.remove(activity) }
    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
    override fun onActivityStarted(activity: Activity) = Unit
    override fun onActivityStopped(activity: Activity) { resumed.remove(activity) }
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
}
