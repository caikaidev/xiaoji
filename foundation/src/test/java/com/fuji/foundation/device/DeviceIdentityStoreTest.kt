package com.fuji.foundation.device

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File
import kotlin.io.path.createTempDirectory

class DeviceIdentityStoreTest {
    private class MemoryStorage(var data: StoredDeviceIdentity? = null) : DeviceIdentityStorage {
        var writes = 0
        override fun read(): StoredDeviceIdentity? = data
        override fun write(identity: StoredDeviceIdentity) {
            writes++
            data = identity
        }
    }

    @Test
    fun `首次启动自生成 UUID 并与 Android ID 双写持久化，后续启动复用同一 UUID`() {
        val primary = MemoryStorage()
        val secondary = MemoryStorage()
        var generatedCount = 0
        val store = DeviceIdentityStore(
            primary = primary,
            secondary = secondary,
            androidIdProvider = { "android-id-001" },
            uuidGenerator = { "uuid-${++generatedCount}" },
        )

        val first = store.resolve(useGeneratedEquipCode = true)
        assertEquals("uuid-1", first.uuid)
        assertEquals("android-id-001", first.androidId)
        assertEquals("uuid-1", first.equipCode)
        assertEquals(StoredDeviceIdentity("uuid-1", "android-id-001"), primary.data)
        assertEquals(StoredDeviceIdentity("uuid-1", "android-id-001"), secondary.data)
        assertEquals(1, primary.writes)
        assertEquals(1, secondary.writes)

        val second = store.resolve(useGeneratedEquipCode = true)
        assertEquals(first, second)
        assertEquals(1, generatedCount)
        assertEquals(1, primary.writes)
        assertEquals(1, secondary.writes)
    }

    @Test
    fun `车机端不启用自生成 equipCode 时保持 Android ID 同时双写记录 UUID`() {
        val primary = MemoryStorage()
        val secondary = MemoryStorage()
        val store = DeviceIdentityStore(
            primary = primary,
            secondary = secondary,
            androidIdProvider = { "vehicle-android-id" },
            uuidGenerator = { "generated-uuid-1" },
        )

        val record = store.resolve(useGeneratedEquipCode = false)
        assertEquals("vehicle-android-id", record.equipCode)
        assertEquals("vehicle-android-id", record.androidId)
        assertEquals("generated-uuid-1", record.uuid)
        assertEquals(StoredDeviceIdentity("generated-uuid-1", "vehicle-android-id"), primary.data)
        assertEquals(StoredDeviceIdentity("generated-uuid-1", "vehicle-android-id"), secondary.data)
    }

    @Test
    fun `主存储丢失时从备份存储恢复原 UUID 并补写主存储`() {
        val primary = MemoryStorage(null)
        val secondary = MemoryStorage(StoredDeviceIdentity("persisted-uuid", "old-android-id"))
        val store = DeviceIdentityStore(
            primary = primary,
            secondary = secondary,
            androidIdProvider = { "new-android-id" },
            uuidGenerator = { "should-not-generate" },
        )

        val record = store.resolve(useGeneratedEquipCode = true)
        assertEquals("persisted-uuid", record.uuid)
        assertEquals("persisted-uuid", record.equipCode)
        assertEquals("new-android-id", record.androidId)
        assertEquals(StoredDeviceIdentity("persisted-uuid", "new-android-id"), primary.data)
        assertEquals(StoredDeviceIdentity("persisted-uuid", "new-android-id"), secondary.data)
    }

    @Test
    fun `文件备份存储支持完整读写与空文件判定`() {
        val dir = createTempDirectory("device-identity-test").toFile()
        try {
            val file = File(dir, "identity.properties")
            val storage = FileDeviceIdentityStorage(file)
            assertNull(storage.read())

            val expected = StoredDeviceIdentity("550e8400-e29b-41d4-a716-446655440000", "abc123def456")
            storage.write(expected)
            assertEquals(expected, storage.read())
            assertNotEquals("", expected.uuid)
        } finally {
            dir.deleteRecursively()
        }
    }
}
