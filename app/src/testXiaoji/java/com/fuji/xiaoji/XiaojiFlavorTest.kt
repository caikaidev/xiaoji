package com.fuji.xiaoji

import com.fuji.foundation.audio.RingerModeResult
import com.fuji.foundation.audio.SystemVolumeMaximizeReport
import com.fuji.xiaoji.audio.StartupVolumePolicy
import com.fuji.xiaoji.permission.StartupPermissions
import com.fuji.xiaoji.update.ServerVersionClient
import com.fuji.xiaoji.websocket.ServerDeviceTokenClient
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class XiaojiFlavorTest {
    @Test
    fun xiaojiKeepsOriginalApplicationIdAndVehicleFlags() {
        assertEquals("xiaoji", BuildConfig.FLAVOR)
        assertEquals("com.fuji.xiaoji", BuildConfig.APPLICATION_ID)
        assertEquals("", BuildConfig.CLIENT_TYPE)
        assertTrue(BuildConfig.LOCATION_UPLOAD_ENABLED)
        assertFalse(BuildConfig.USE_GENERATED_EQUIP_CODE)
        assertFalse(BuildConfig.INCOMING_CALL_SERVER_GATE)
        assertTrue(BuildConfig.MAX_SYSTEM_VOLUME_ON_STARTUP)
        assertTrue(StartupPermissions.requirements.any { it.id == "location" })
    }

    @Test
    fun xiaojiEnablesStartupSystemVolumeMaximization() {
        var called = 0
        val report = StartupVolumePolicy.applyIfEnabled {
            called++
            SystemVolumeMaximizeReport(
                volumeFixed = false,
                ringerModeResult = RingerModeResult.ALREADY_NORMAL,
                results = emptyList(),
            )
        }
        assertEquals(1, called)
        assertNotNull(report)
    }

    @Test
    fun xiaojiOmitsClientTypeInTokenAndVersionApis() {
        MockWebServer().use { server ->
            val base = server.url("/").toString()

            server.enqueue(MockResponse().setBody("""{"code":0,"data":{"user":{"token":"tok"}}}"""))
            ServerDeviceTokenClient(OkHttpClient()).fetch(base, "vehicle-android-id", "0.1.8")
            val tokenBody = JSONObject(server.takeRequest().body.readUtf8())
            assertFalse(tokenBody.has("client_type"))
            assertEquals("vehicle-android-id", tokenBody.getString("equipCode"))

            server.enqueue(MockResponse().setBody("""{"code":0,"data":null}"""))
            ServerVersionClient().check(server.url("/app-api/app/version").toString(), "vehicle-android-id", "0.1.8", 18)
            val versionBody = JSONObject(server.takeRequest().body.readUtf8())
            assertFalse(versionBody.has("client_type"))
            assertEquals("vehicle-android-id", versionBody.getString("equipCode"))
        }
    }
}
