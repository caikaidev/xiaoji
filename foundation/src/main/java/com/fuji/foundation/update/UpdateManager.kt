package com.fuji.foundation.update

import android.content.Context
import android.widget.EditText
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.activity.ComponentActivity
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.fuji.foundation.Foundation
import com.fuji.foundation.R
import kotlinx.coroutines.launch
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

    /** 仅检测，不弹 UI。未配置 [UpdateConfig] 时返回 NoUpdate。 */
    suspend fun check(context: Context, config: UpdateConfig? = Foundation.updateConfig): UpdateResult {
        config ?: return UpdateResult.NoUpdate("update not configured")
        return UpdateChecker(context.applicationContext, config).check()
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
        activity.lifecycleScope.launch {
            when (val result = check(activity, config)) {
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
                UpdatePreferences.setUrlOverride(activity, if (url == config.defaultUrl) "" else url)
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
        if (activity.isFinishing || activity.isDestroyed) return
        val info = result.info
        val alert = UpdateAlertPlayer(activity.applicationContext, config.alertSoundRes)
        alert.start()
        // 页面销毁时停止提示音，避免泄漏
        val observer = object : DefaultLifecycleObserver {
            override fun onDestroy(owner: LifecycleOwner) = alert.stop()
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
            .setCancelable(!result.force)
            .setPositiveButton(R.string.foundation_update_download) { _, _ ->
                alert.stop()
                ApkDownloadManager(activity).startDownload(
                    url = info.url.orEmpty(),
                    title = activity.getString(R.string.foundation_update_download_title),
                    description = activity.getString(R.string.foundation_update_download_desc, info.versionName.orEmpty())
                )
            }
            .setOnDismissListener {
                if (!result.force) {
                    alert.stop()
                }
                activity.lifecycle.removeObserver(observer)
            }
        if (!result.force) {
            builder.setNegativeButton(R.string.foundation_update_later, null)
        }
        builder.show()
    }
}
