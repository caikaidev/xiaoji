package com.fuji.foundation.update

import android.content.Context
import android.view.View
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.activity.ComponentActivity
import androidx.core.content.pm.PackageInfoCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.fuji.foundation.Foundation
import com.fuji.foundation.R
import com.google.android.material.progressindicator.LinearProgressIndicator
import kotlinx.coroutines.launch
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import timber.log.Timber

/**
 * 检查更新的 UI 入口：检测 → 弹窗 → 下载安装。
 *
 * ```
 * // 启动页 onResume 中静默检查
 * UpdateManager.checkAndPrompt(this)
 * // 设置页"检查更新"按钮
 * UpdateManager.checkAndPrompt(this, silent = false)
 * ```
 */
object UpdateManager {
    private var promptJob: Job? = null
    private data class UpdatePrompt(val dialog: AlertDialog, val result: UpdateResult.UpdateAvailable)
    private var updatePrompt: UpdatePrompt? = null
    private var apkDownloads: ApkDownloadManager? = null
    private val automaticCheckMutex = Mutex()

    private fun downloads(context: Context): ApkDownloadManager =
        apkDownloads ?: ApkDownloadManager(context).also { apkDownloads = it }

    /** 只给自动静默升级的宿主展示状态，不改变普通升级流程。 */
    fun isAutomaticUpdateEnabled(): Boolean =
        Foundation.updateConfig?.let { it.automaticDownload && it.silentInstall } == true

    /** 复用当前系统下载任务；进度读取在 IO 线程，终态处理回到主线程。 */
    suspend fun automaticUpdateProgress(context: Context): AutomaticUpdateProgress =
        withContext(Dispatchers.Main.immediate) {
            if (!isAutomaticUpdateEnabled()) return@withContext AutomaticUpdateProgress.Idle
            val manager = downloads(context)
            val progress = manager.downloadProgress()
            AutomaticUpdateProgress.from(progress, manager.isInstalling(), manager.isVerifying,
                manager.readyUpdate() != null, manager.downloadFailed)
        }

    /** 前台业务页面观察待升级状态；后台下载不能直接拉起 Activity 或覆盖其他应用。 */
    fun observeReadyUpdate(activity: ComponentActivity, eligible: () -> Boolean) {
        if (!isAutomaticUpdateEnabled()) return
        activity.lifecycleScope.launch {
            activity.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                var dialog: AlertDialog? = null
                try {
                    while (isActive) {
                        if (eligible() && activity.hasWindowFocus() && !activity.isFinishing &&
                            dialog?.isShowing != true) {
                            val manager = downloads(activity)
                            val ready = manager.readyUpdate()
                            if (ready != null && manager.readyPromptDue()) {
                                dialog = AlertDialog.Builder(activity)
                                    .setTitle(R.string.foundation_update_ready_title)
                                    .setMessage(activity.getString(
                                        R.string.foundation_update_ready_message, ready.versionName))
                                    .setPositiveButton(R.string.foundation_update_download) { _, _ ->
                                        if (!manager.installReadyUpdate(ready.versionCode)) {
                                            Toast.makeText(activity, R.string.foundation_update_ready_expired,
                                                Toast.LENGTH_SHORT).show()
                                        }
                                    }
                                    .setNegativeButton(R.string.foundation_update_later) { _, _ ->
                                        manager.deferReadyPrompt(ready.versionCode)
                                    }
                                    .setOnCancelListener { manager.deferReadyPrompt(ready.versionCode) }
                                    .create().also {
                                        it.setCanceledOnTouchOutside(false)
                                        it.show()
                                        Timber.i("AutoUpdate ready_prompt target=%d", ready.versionCode)
                                    }
                            }
                        }
                        delay(1000L)
                    }
                } finally {
                    dialog?.dismiss()
                }
            }
        }
    }

    /** 任意前台页面都可调用，普通升级从设置授权返回也能续装。 */
    fun resumePendingInstallation(context: Context): Boolean = downloads(context).resumeAfterPermission()

    /**
     * 运行时设置或替换更新配置（如登录后按租户切换检测地址），传 null 关闭检查更新。
     * 不调用时使用 [com.fuji.foundation.FoundationConfig.update]。
     */
    fun configure(config: UpdateConfig?) {
        Foundation.updateConfig = config
        Timber.i("Update config replaced: %s", config?.defaultUrl)
    }

    /** 当前生效的检测地址。 */
    fun currentUrl(context: Context, config: UpdateConfig? = Foundation.updateConfig): String =
        config?.let { UpdatePreferences.resolveUrl(context, it) }.orEmpty()

    /**
     * 以代码方式覆盖检测地址并持久化（等同于在 [showUrlSettingsDialog] 中保存），
     * 传空串恢复为 [UpdateConfig.urlProvider] / [UpdateConfig.defaultUrl]。
     */
    fun setUpdateUrl(context: Context, url: String) {
        UpdatePreferences.setUrlOverride(context, url)
    }

    /** 普通宿主仅检测；自动升级宿主在同一条无 UI 链路检查并提交下载。 */
    suspend fun check(context: Context, config: UpdateConfig? = Foundation.updateConfig): UpdateResult {
        config ?: return UpdateResult.NoUpdate("update not configured")
        if (config.automaticDownload && config.silentInstall) {
            // 前台、设置页和常驻服务共享一次检查/下载入口。
            return try {
                withContext(Dispatchers.Main.immediate) {
                    automaticCheckMutex.withLock {
                        val manager = downloads(context)
                        if (manager.restoreAutomaticDownload()) {
                            return@withLock UpdateResult.NoUpdate("已有自动升级任务")
                        }
                        val result = UpdateChecker(context.applicationContext, config).check()
                        if (result !is UpdateResult.UpdateAvailable) return@withLock result
                        val current = PackageInfoCompat.getLongVersionCode(
                            context.packageManager.getPackageInfo(context.packageName, 0))
                        if (!AutomaticUpdatePolicy.isNewer(current, result.info.versionCode)) {
                            Timber.i("AutoUpdate skip current=%d remote=%s", current, result.info.versionCode)
                            return@withLock UpdateResult.NoUpdate("自动升级仅接受更高版本")
                        }
                        manager.startAutomaticDownload(result.info, current)
                        result
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                Timber.w(e, "AutoUpdate check_failed")
                UpdateResult.Error(e.message ?: "自动升级检测失败")
            }
        }
        val result = UpdateChecker(context.applicationContext, config).check()
        RequiredUpdate.remember(context, result)
        if (result is UpdateResult.UpdateAvailable) {
            runCatching { config.onUpdateAvailable?.invoke(result) }
                .onFailure { Timber.w(it, "升级检测回调失败") }
        }
        return result
    }

    /**
     * 检测并在有新版本时弹窗。
     * @param silent true 时"已是最新 / 检查失败"不提示（适合启动时自动检查）
     */
    fun checkAndPrompt(
        activity: ComponentActivity,
        silent: Boolean = true,
        config: UpdateConfig? = Foundation.updateConfig,
    ) {
        config ?: return
        if (activity.isFinishing || activity.isDestroyed || promptJob?.isActive == true) return
        if (config.automaticDownload && config.silentInstall) {
            // 检测阶段不弹框，完成下载并通过校验后由前台观察者提示。
            promptJob = activity.lifecycleScope.launch {
                val result = check(activity, config)
                if (!silent && !activity.isFinishing && !activity.isDestroyed) {
                    val message = when (result) {
                        is UpdateResult.UpdateAvailable -> "发现新版本，正在后台下载"
                        is UpdateResult.NoUpdate -> if (result.reason == "已有自动升级任务")
                            "正在后台下载或等待升级确认" else "当前无可自动升级的新版本"
                        is UpdateResult.Error -> activity.getString(R.string.foundation_update_check_failed, result.message)
                    }
                    Toast.makeText(activity, message, Toast.LENGTH_SHORT).show()
                }
            }
            return
        }
        val manager = downloads(activity)
        if (manager.resumeAfterPermission()) return
        val displayed = updatePrompt?.takeIf { it.dialog.isShowing }
        if (displayed?.result?.force == false) return
        val required = RequiredUpdate.restore(activity)
        if (manager.isDownloading() || manager.isInstalling()) {
            // 已开始下载时继续展示这次任务的进度，避免切换为另一份更新。
            required?.let { showUpdateDialog(activity, config, it) }
            return
        }
        promptJob = activity.lifecycleScope.launch {
            val result = resolveUpdatePrompt(required) { check(activity, config) }
            // 后台返回结果不弹窗，释放本次检查；下次前台重新检测，也不阻塞其他页面手动检查。
            if (!activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) ||
                activity.isFinishing || activity.isDestroyed || manager.isDownloading() || manager.isInstalling()) return@launch
            val current = updatePrompt?.takeIf { it.dialog.isShowing }
            if (current != null && current !== displayed) return@launch
            when (result) {
                is UpdateResult.UpdateAvailable -> if (current?.result != result) {
                    current?.dialog?.dismiss()
                    showUpdateDialog(activity, config, result)
                }
                is UpdateResult.NoUpdate -> {
                    current?.dialog?.dismiss()
                    if (!silent) Toast.makeText(activity, R.string.foundation_update_no_update, Toast.LENGTH_SHORT).show()
                }
                is UpdateResult.Error -> {
                    current?.dialog?.dismiss()
                    if (!silent) {
                        Toast.makeText(
                            activity,
                            activity.getString(R.string.foundation_update_check_failed, result.message),
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            }
        }
    }

    /** 修改检测地址的对话框（留空恢复默认）。 */
    fun showUrlSettingsDialog(
        activity: ComponentActivity,
        config: UpdateConfig? = Foundation.updateConfig,
    ) {
        config ?: return
        val input = EditText(activity).apply {
            hint = activity.getString(R.string.foundation_update_url_hint)
            setText(UpdatePreferences.resolveUrl(activity, config))
            setSingleLine()
        }
        AlertDialog.Builder(activity)
            .setTitle(R.string.foundation_update_settings_title)
            .setView(input)
            .setPositiveButton(R.string.foundation_action_save) { _, _ ->
                val url = input.text.toString().trim()
                // 与注入的地址相同则不保存覆盖值，后续注入地址变更时仍能生效
                val injected = config.urlProvider?.invoke(activity)?.trim()?.takeIf { it.isNotEmpty() }
                    ?: config.defaultUrl.trim()
                UpdatePreferences.setUrlOverride(activity, if (url == injected) "" else url)
                Timber.i("Update url override set: %s", url)
                Toast.makeText(activity, R.string.foundation_update_url_saved, Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton(R.string.foundation_action_cancel, null)
            .show()
    }

    private fun showUpdateDialog(
        activity: ComponentActivity,
        config: UpdateConfig,
        result: UpdateResult.UpdateAvailable,
    ) {
        if (activity.isFinishing || activity.isDestroyed || updatePrompt?.dialog?.isShowing == true ||
            ((downloads(activity).isDownloading() || downloads(activity).isInstalling()) && !result.force)) return
        val info = result.info
        val manager = downloads(activity)
        val alert = UpdateAlertPlayer(activity.applicationContext, config.alertSoundRes)
        if (!manager.hasTrackedDownload && !manager.isInstalling()) alert.start()
        val content = activity.layoutInflater.inflate(R.layout.foundation_update_download_progress, null)
        val progressBar = content.findViewById<LinearProgressIndicator>(R.id.foundation_update_progress_bar)
        val statusText = content.findViewById<TextView>(R.id.foundation_update_progress_status)
        progressBar.max = ApkDownloadProgress.SCALE
        var progressJob: Job? = null
        var message = activity.getString(
            R.string.foundation_update_available_message,
            info.versionName.orEmpty(),
            info.displayContent
        )
        if (result.force) {
            message += activity.getString(R.string.foundation_update_force_hint)
        }
        val builder = AlertDialog.Builder(activity)
            .setTitle(R.string.foundation_update_available_title)
            .setMessage(message)
            .setView(content)
            .setCancelable(!result.force)
            .setPositiveButton(R.string.foundation_update_download, null)
        if (!result.force) {
            builder.setNegativeButton(R.string.foundation_update_later, null)
        }
        val dialog = builder.create()
        val observer = object : DefaultLifecycleObserver {
            override fun onDestroy(owner: LifecycleOwner) {
                dialog.dismiss()
                alert.stop()
            }
        }
        dialog.setOnDismissListener {
            progressJob?.cancel()
            if (updatePrompt?.dialog === dialog) updatePrompt = null
            alert.stop()
            activity.lifecycle.removeObserver(observer)
        }
        activity.lifecycle.addObserver(observer)
        dialog.show()
        updatePrompt = UpdatePrompt(dialog, result)
        val positive = dialog.getButton(AlertDialog.BUTTON_POSITIVE)

        fun showDownloadProgress() {
            content.visibility = View.VISIBLE
            positive.visibility = View.GONE
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE)?.visibility = View.GONE
            progressBar.setProgressCompat(0, false)
            statusText.text = activity.getString(R.string.foundation_update_progress_percent, 0)
            progressJob = activity.lifecycleScope.launch {
                activity.repeatOnLifecycle(Lifecycle.State.STARTED) {
                    while (isActive) {
                        val progress = manager.downloadProgress()
                        if (manager.isInstalling()) {
                            progressBar.setProgressCompat(ApkDownloadProgress.SCALE, false)
                            statusText.setText(R.string.foundation_update_installing)
                            delay(350L)
                            continue
                        }
                        if (progress == null) {
                            // 普通安装、静默安装失败或下载失败：结束进度弹框。
                            dialog.dismiss()
                            return@repeatOnLifecycle
                        }
                        if (progress.bytes >= 0L) {
                            val position = progress.position
                            progressBar.setProgressCompat(position, true)
                            statusText.text = activity.getString(
                                R.string.foundation_update_progress_percent,
                                position / (ApkDownloadProgress.SCALE / 100),
                            )
                        }
                        delay(350L)
                    }
                }
            }
        }

        positive.setOnClickListener {
            alert.stop()
            manager.startDownload(
                url = info.url.orEmpty(),
                title = activity.getString(R.string.foundation_update_download_title),
                description = activity.getString(R.string.foundation_update_download_desc, info.versionName.orEmpty()),
            )
            if (manager.hasTrackedDownload || manager.isInstalling()) showDownloadProgress() else dialog.dismiss()
        }
        if (manager.hasTrackedDownload || manager.isInstalling()) showDownloadProgress()
    }
}
