package com.fuji.foundation.device

import java.io.File
import java.util.Properties
import java.util.UUID

/** 持久化存储中的双写设备身份记录。 */
data class StoredDeviceIdentity(
    val uuid: String,
    val androidId: String,
)

/** 解析后的设备身份：同时保留自生成 UUID、本机 Android ID 及当前生效的 equipCode。 */
data class DeviceIdentityRecord(
    val uuid: String,
    val androidId: String,
    val equipCode: String,
)

/** 设备身份持久化介质抽象，便于纯逻辑测试和双写备份。 */
interface DeviceIdentityStorage {
    fun read(): StoredDeviceIdentity?
    fun write(identity: StoredDeviceIdentity)
}

/**
 * 基于文件的备用存储，与 SharedPreferences 配合实现双写，避免单介质损坏丢失首次生成的 UUID。
 */
class FileDeviceIdentityStorage(private val file: File) : DeviceIdentityStorage {
    override fun read(): StoredDeviceIdentity? {
        if (!file.isFile) return null
        val props = Properties()
        file.inputStream().use { props.load(it) }
        val uuid = props.getProperty(KEY_UUID)?.trim().orEmpty()
        val androidId = props.getProperty(KEY_ANDROID_ID)?.trim().orEmpty()
        if (uuid.isBlank() && androidId.isBlank()) return null
        return StoredDeviceIdentity(uuid = uuid, androidId = androidId)
    }

    override fun write(identity: StoredDeviceIdentity) {
        val parent = file.parentFile
        if (parent != null && !parent.exists()) parent.mkdirs()
        val props = Properties().apply {
            setProperty(KEY_UUID, identity.uuid)
            setProperty(KEY_ANDROID_ID, identity.androidId)
        }
        val tmp = File(parent, "${file.name}.tmp")
        tmp.outputStream().use { props.store(it, "foundation_device_identity") }
        if (!tmp.renameTo(file)) {
            file.outputStream().use { props.store(it, "foundation_device_identity") }
            tmp.delete()
        }
    }

    private companion object {
        const val KEY_UUID = "uuid"
        const val KEY_ANDROID_ID = "android_id"
    }
}

/**
 * equipCode 双写纯逻辑：
 * - 首次启动自生成 UUID 并持久化；同时读取并记录 Android ID。
 * - 同时写入主存储与备用存储；任意一处丢失时自动从另一处恢复并补写。
 * - [useGeneratedEquipCode] 为 true 时对外提供自生成 UUID 作为 equipCode（司机端）；
 *   为 false 时沿用 Android ID（车机端不变）。
 */
class DeviceIdentityStore(
    private val primary: DeviceIdentityStorage,
    private val secondary: DeviceIdentityStorage? = null,
    private val androidIdProvider: () -> String,
    private val uuidGenerator: () -> String = { UUID.randomUUID().toString() },
    private val onStorageError: (String, Throwable) -> Unit = { _, _ -> },
) {
    private val lock = Any()

    fun resolve(useGeneratedEquipCode: Boolean): DeviceIdentityRecord = synchronized(lock) {
        val primaryRecord = runCatching { primary.read() }
            .onFailure { onStorageError("primary_read", it) }
            .getOrNull()
        val secondaryRecord = secondary?.let { store ->
            runCatching { store.read() }
                .onFailure { onStorageError("secondary_read", it) }
                .getOrNull()
        }

        val currentAndroidId = runCatching { androidIdProvider().trim() }
            .onFailure { onStorageError("android_id_read", it) }
            .getOrDefault("")

        val uuid = primaryRecord?.uuid?.takeIf { it.isNotBlank() }
            ?: secondaryRecord?.uuid?.takeIf { it.isNotBlank() }
            ?: uuidGenerator().trim().also {
                require(it.isNotBlank()) { "生成的设备 UUID 为空" }
            }

        val recordedAndroidId = currentAndroidId.takeIf { it.isNotBlank() }
            ?: primaryRecord?.androidId?.takeIf { it.isNotBlank() }
            ?: secondaryRecord?.androidId?.takeIf { it.isNotBlank() }
            ?: ""

        val target = StoredDeviceIdentity(uuid = uuid, androidId = recordedAndroidId)
        if (primaryRecord != target) {
            runCatching { primary.write(target) }
                .onFailure { onStorageError("primary_write", it) }
        }
        secondary?.let { store ->
            if (secondaryRecord != target) {
                runCatching { store.write(target) }
                    .onFailure { onStorageError("secondary_write", it) }
            }
        }

        val equipCode = if (useGeneratedEquipCode) uuid else recordedAndroidId
        DeviceIdentityRecord(
            uuid = uuid,
            androidId = recordedAndroidId,
            equipCode = equipCode,
        )
    }
}
