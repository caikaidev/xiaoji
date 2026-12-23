package com.fuji.xiaoji.device

import android.content.Context
import com.fuji.foundation.device.AndroidDeviceIdentity
import com.fuji.foundation.device.DeviceIdentityRecord
import com.fuji.xiaoji.BuildConfig
import timber.log.Timber

/**
 * 应用内统一的 equipCode 获取入口。
 * - 车机端（xiaoji）：保持使用 ANDROID_ID，同时完成 UUID 与 Android ID 双写记录，不改变现有车机行为。
 * - 司机端（driver）：首次启动自生成 UUID 持久化并记录 Android ID，所有接口上报的 equipCode 均接入此处。
 */
internal object AppDeviceIdentity {
    @Volatile
    private var cached: DeviceIdentityRecord? = null

    fun init(context: Context): DeviceIdentityRecord = resolve(context).also { record ->
        Timber.tag("DeviceIdentity").i(
            "设备身份已就绪：flavor=%s clientType=%s useGenerated=%s equipCode=%s hasAndroidId=%s",
            BuildConfig.FLAVOR,
            BuildConfig.CLIENT_TYPE.ifBlank { "terminal(default)" },
            BuildConfig.USE_GENERATED_EQUIP_CODE,
            record.equipCode,
            record.androidId.isNotBlank(),
        )
    }

    fun record(context: Context): DeviceIdentityRecord = cached ?: resolve(context)

    fun equipCode(context: Context): String = record(context).equipCode

    fun cachedRecord(): DeviceIdentityRecord? = cached

    @Synchronized
    private fun resolve(context: Context): DeviceIdentityRecord {
        cached?.let { return it }
        return AndroidDeviceIdentity.createStore(context)
            .resolve(useGeneratedEquipCode = BuildConfig.USE_GENERATED_EQUIP_CODE)
            .also { cached = it }
    }
}
