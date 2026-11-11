package com.fuji.foundation.update

import android.content.Context
import androidx.core.content.pm.PackageInfoCompat
import com.google.gson.Gson
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** 已确认的强制升级跨进程保留；网络失败不会解除限制，安装新版本后自动解除。 */
object RequiredUpdate {
    private val mutableRequired = MutableStateFlow(false)
    val required = mutableRequired.asStateFlow()
    private val gson = Gson()
    private fun prefs(context: Context) = context.getSharedPreferences("foundation_update", Context.MODE_PRIVATE)

    fun restore(context: Context): UpdateResult.UpdateAvailable? {
        val info = runCatching { gson.fromJson(prefs(context).getString("required_info", ""), UpdateInfo::class.java) }.getOrNull()
        val current = PackageInfoCompat.getLongVersionCode(context.packageManager.getPackageInfo(context.packageName, 0))
        val force = info?.minSupport?.let { current < it } == true && !info.url.isNullOrBlank()
        mutableRequired.value = force
        if (!force) prefs(context).edit().remove("required_info").apply()
        return if (force) UpdateResult.UpdateAvailable(info!!, true) else null
    }

    fun remember(context: Context, result: UpdateResult) {
        when (result) {
            is UpdateResult.Error -> Unit
            is UpdateResult.UpdateAvailable -> {
                if (result.force) prefs(context).edit().putString("required_info", gson.toJson(result.info)).apply()
                else prefs(context).edit().remove("required_info").apply()
                mutableRequired.value = result.force
            }
            is UpdateResult.NoUpdate -> {
                prefs(context).edit().remove("required_info").apply()
                mutableRequired.value = false
            }
        }
    }
}
