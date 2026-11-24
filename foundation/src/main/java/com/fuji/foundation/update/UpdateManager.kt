package com.fuji.foundation.update

import android.content.Context
import android.text.format.Formatter
import android.view.View
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.EditText
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.activity.ComponentActivity
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.fuji.foundation.Foundation
import com.fuji.foundation.R
import kotlinx.coroutines.launch
import kotlinx.coroutines.Job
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
    private var updateDialog: AlertDialog? = null
    private var apkDownloads: ApkDownloadManager? = null
    private var downloadOffer: UpdateResult.UpdateAvailable? = null

    private fun downloads(context: Context): ApkDownloadManager =
        apkDownloads ?: ApkDownloadManager(context).also { apkDownloads = it }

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

    /** 仅检测，不弹 UI。未配置 [UpdateConfig] 时返回 NoUpdate。 */
    suspend fun check(context: Context, config: UpdateConfig? = Foundation.updateConfig): UpdateResult {
        config ?: return UpdateResult.NoUpdate("update not configured")
        return UpdateChecker(context.applicationContext, config).check().also { RequiredUpdate.remember(context, it) }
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
        if (downloads(activity).resumeAfterPermission()) return
        val required = RequiredUpdate.restore(activity)
        if (required != null && updateDialog?.isShowing != true) {
            showUpdateDialog(activity, config, required)
            return
        }
        if (activity.isFinishing || activity.isDestroyed || promptJob?.isActive == true ||
            updateDialog?.isShowing == true) return
        val activeUrl = downloads(activity).activeUrl
        if (activeUrl != null) {
            if (silent) return
            val activeOffer = downloadOffer?.takeIf { it.info.url == activeUrl }
            if (activeOffer != null) {
                showUpdateDialog(activity, config, activeOffer)
                return
            }
        }
        promptJob = activity.lifecycleScope.launch {
            val result = check(activity, config)
            // 后台返回结果不弹窗，释放本次检查；下次前台重新检测，也不阻塞其他页面手动检查。
            if (!activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) ||
                activity.isFinishing || activity.isDestroyed || updateDialog?.isShowing == true) return@launch
            when (result) {
                is UpdateResult.UpdateAvailable -> showUpdateDialog(activity, config, result)
                is UpdateResult.NoUpdate -> if (!silent) {
                    Toast.makeText(activity, R.string.foundation_update_no_update, Toast.LENGTH_SHORT).show()
                }
                is UpdateResult.Error -> if (!silent) {
                    Toast.makeText(
                        activity,
                        activity.getString(R.string.foundation_update_check_failed, result.message),
                        Toast.LENGTH_SHORT
                    ).show()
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
        if (activity.isFinishing || activity.isDestroyed || updateDialog?.isShowing == true) return
        val manager = downloads(activity)
        val info = result.info
        val url = info.url.orEmpty()
        // 可选更新只附着到同一任务；强制更新仍须显示门禁并等待当前下载结束。
        if (!result.force && manager.activeUrl?.let { it != url } == true) return
        val alert = UpdateAlertPlayer(activity.applicationContext, config.alertSoundRes)
        if (manager.activeUrl == null) alert.start()
        val content = activity.layoutInflater.inflate(R.layout.foundation_update_download_progress, null)
        val progressBar = content.findViewById<ProgressBar>(R.id.foundation_update_progress_bar)
        val statusText = content.findViewById<TextView>(R.id.foundation_update_progress_status)
        progressBar.max = ApkDownloadProgress.SCALE
        var progressJob: Job? = null
        // 页面销毁时停止提示音，避免泄漏
        val observer = object : DefaultLifecycleObserver {
            override fun onDestroy(owner: LifecycleOwner) {
                updateDialog?.dismiss()
                alert.stop()
            }
        }
        activity.lifecycle.addObserver(observer)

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
            .setOnDismissListener {
                progressJob?.cancel()
                updateDialog = null
                alert.stop()
                activity.lifecycle.removeObserver(observer)
            }
        if (!result.force) {
            builder.setNegativeButton(R.string.foundation_update_later, null)
        }
        val dialog = builder.show()
        updateDialog = dialog
        val positive = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        var displayed: ApkDownloadProgress? = null

        fun render(progress: ApkDownloadProgress) {
            // 缓存进度避免每次轮询都重新触发布局或动画。
            if (progress == displayed && positive.isEnabled == !progress.isBusy) return
            displayed = progress
            if (progress.phase != ApkDownloadPhase.IDLE) alert.stop()
            content.visibility = if (progress.phase == ApkDownloadPhase.IDLE) View.GONE else View.VISIBLE
            val position = progress.position
            progressBar.visibility = if (progress.phase == ApkDownloadPhase.FAILED) View.GONE else View.VISIBLE
            progressBar.isIndeterminate = position == null
            if (position != null) progressBar.setProgress(position, true)
            statusText.text = progress.label(activity)
            positive.isEnabled = !progress.isBusy
            positive.setText(when (progress.phase) {
                ApkDownloadPhase.FAILED -> R.string.foundation_update_button_retry
                ApkDownloadPhase.WAITING_PERMISSION -> R.string.foundation_update_button_permission
                ApkDownloadPhase.READY, ApkDownloadPhase.INSTALL_FAILED -> R.string.foundation_update_button_install
                else -> if (progress.isBusy) R.string.foundation_update_button_downloading else R.string.foundation_update_download
            })
            if (!result.force) dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setText(
                if (progress.isBusy) R.string.foundation_update_button_background else R.string.foundation_update_later,
            )
        }

        positive.setOnClickListener {
            alert.stop()
            downloadOffer = result
            if (displayed?.position == ApkDownloadProgress.SCALE) {
                positive.isEnabled = false
            } else {
                render(ApkDownloadProgress(ApkDownloadPhase.QUEUED))
            }
            manager.startDownload(
                url,
                activity.getString(R.string.foundation_update_download_title),
                activity.getString(R.string.foundation_update_download_desc, info.versionName.orEmpty()),
            )
        }
        progressJob = activity.lifecycleScope.launch {
            activity.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                while (isActive) {
                    render(manager.progressFor(url))
                    delay(350L)
                }
            }
        }
    }

    private fun ApkDownloadProgress.label(context: Context): String {
        val percent = position?.div(ApkDownloadProgress.SCALE / 100)
        return when (phase) {
            ApkDownloadPhase.IDLE -> ""
            ApkDownloadPhase.QUEUED -> context.getString(R.string.foundation_update_progress_queued)
            ApkDownloadPhase.OTHER_DOWNLOAD -> context.getString(R.string.foundation_update_progress_busy)
            ApkDownloadPhase.DOWNLOADING -> when {
                percent != null -> context.getString(R.string.foundation_update_progress_active, percent,
                    Formatter.formatShortFileSize(context, bytesDownloaded.coerceIn(0L, totalBytes)),
                    Formatter.formatShortFileSize(context, totalBytes))
                bytesDownloaded > 0 -> context.getString(R.string.foundation_update_progress_bytes,
                    Formatter.formatShortFileSize(context, bytesDownloaded))
                else -> context.getString(R.string.foundation_update_downloading)
            }
            ApkDownloadPhase.PAUSED -> if (percent == null) {
                context.getString(R.string.foundation_update_progress_paused)
            } else {
                context.getString(R.string.foundation_update_progress_paused_at, percent)
            }
            ApkDownloadPhase.FAILED -> context.getString(failureMessage ?: R.string.foundation_update_download_failed_generic)
            ApkDownloadPhase.READY -> context.getString(R.string.foundation_update_progress_ready)
            ApkDownloadPhase.WAITING_PERMISSION -> context.getString(R.string.foundation_update_progress_permission)
            ApkDownloadPhase.INSTALL_FAILED -> context.getString(R.string.foundation_update_progress_install_error)
        }
    }
}
