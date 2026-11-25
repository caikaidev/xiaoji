package com.fuji.xiaoji.camera

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONTokener

/** 主机的档位码表示物理方向，画面象限由车上的标定决定。 */
internal enum class GearSignal(val position: String?) {
    CLOSE(null), REVERSE("behind"), LEFT("left"), RIGHT("right");

    companion object {
        /** 主机实测上报单条 JSON 数组，早期固件可直接上报数字字符串。 */
        fun parseCallbackCode(raw: String?): Int? {
            val value = raw?.trim() ?: return null
            value.toIntOrNull()?.let { return it }
            if (!value.startsWith("[")) return null
            return try {
                val tokener = JSONTokener(value)
                val entries = tokener.nextValue() as? JSONArray ?: return null
                if (entries.length() != 1 || tokener.nextClean() != '\u0000') return null
                entries.optJSONObject(0)?.opt("gear") as? Int
            } catch (_: JSONException) {
                null
            }
        }

        fun fromCode(code: Int?): GearSignal? = when (code) {
            in 0..15 -> CLOSE
            16 -> REVERSE
            17 -> LEFT
            18 -> RIGHT
            else -> null
        }
    }
}
