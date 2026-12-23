package com.fuji.foundation.device

import android.content.Context
import com.fuji.foundation.update.DeviceIds
import timber.log.Timber
import java.io.File

/** Android 平台适配：SharedPreferences + noBackupFilesDir 文件双写持久化。 */
object AndroidDeviceIdentity {
    private const val PREFS_NAME = "foundation_device_identity"
    private const val KEY_UUID = "equip_uuid"
    private const val KEY_ANDROID_ID = "android_id"
    private const val BACKUP_FILE = "foundation_device_identity.properties"

    fun createStore(context: Context): DeviceIdentityStore {
        val app = context.applicationContext
        val prefsStorage = object : DeviceIdentityStorage {
            private val prefs = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            override fun read(): StoredDeviceIdentity? {
                val uuid = prefs.getString(KEY_UUID, null)?.trim().orEmpty()
                val androidId = prefs.getString(KEY_ANDROID_ID, null)?.trim().orEmpty()
                if (uuid.isBlank() && androidId.isBlank()) return null
                return StoredDeviceIdentity(uuid = uuid, androidId = androidId)
            }

            override fun write(identity: StoredDeviceIdentity) {
                prefs.edit()
                    .putString(KEY_UUID, identity.uuid)
                    .putString(KEY_ANDROID_ID, identity.androidId)
                    .commit()
            }
        }
        val fileStorage = FileDeviceIdentityStorage(File(app.noBackupFilesDir, BACKUP_FILE))
        return DeviceIdentityStore(
            primary = prefsStorage,
            secondary = fileStorage,
            androidIdProvider = { DeviceIds.androidId(app) },
            onStorageError = { stage, error ->
                Timber.tag("DeviceIdentity").w(error, "设备身份读写异常：stage=%s", stage)
            },
        )
    }
}
