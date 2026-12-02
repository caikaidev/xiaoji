package com.fuji.xiaoji.camera

import android.content.Context
import com.fuji.xiaoji.BuildConfig

/** 车上人工确认的方位优先。恢复默认后使用该构建配置的象限。 */
internal object CameraPositionMapping {
    val positions = mapOf("front" to "前方", "left" to "左侧", "right" to "右侧", "behind" to "车后")
    val gearLabels = mapOf("left" to "左转", "right" to "右转", "behind" to "倒车")

    fun read(context: Context, position: String): String {
        val fallback = when (position) {
            "front" -> "ch1"
            "left" -> BuildConfig.CAMERA_LEFT.ifBlank { "ch3" }
            "right" -> BuildConfig.CAMERA_RIGHT.ifBlank { "ch4" }
            "behind" -> BuildConfig.CAMERA_BEHIND.ifBlank { "ch2" }
            else -> return position
        }
        return context.getSharedPreferences("camera_positions", Context.MODE_PRIVATE)
            .getString(position, fallback) ?: fallback
    }

    fun resolve(context: Context, target: String): CameraMode? {
        if (target !in positions) return CameraMode.fromWire(target)
        return CameraMode.fromWire(read(context, target).lowercase())?.takeUnless { it == CameraMode.OVERVIEW }
    }

    fun save(context: Context, position: String, mode: CameraMode?) {
        require(position in positions && mode != CameraMode.OVERVIEW)
        context.getSharedPreferences("camera_positions", Context.MODE_PRIVATE).edit()
            .putString(position, mode?.name).apply()
        HikLog.i("现场标定 $position → ${read(context, position).ifBlank { "未配置" }}")
    }

    fun usesWholeGearFrame(context: Context, position: String): Boolean =
        position in gearLabels && context.getSharedPreferences("camera_positions", Context.MODE_PRIVATE)
            .getBoolean("gear_full_frame_$position", false)

    fun saveWholeGearFrame(context: Context, position: String, enabled: Boolean) {
        require(position in gearLabels)
        context.getSharedPreferences("camera_positions", Context.MODE_PRIVATE).edit()
            .putBoolean("gear_full_frame_$position", enabled).apply()
        HikLog.i("车辆信号取景 position=$position wholeInput=$enabled")
    }

    fun summary(context: Context) = positions.entries.joinToString("  ") { (key, name) ->
        val gear = if (usesWholeGearFrame(context, key)) "（车辆信号显示整帧）" else ""
        "$name=${read(context, key).ifBlank { "未配置" }}$gear"
    }
}
