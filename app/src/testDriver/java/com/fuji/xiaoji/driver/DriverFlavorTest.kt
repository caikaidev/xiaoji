package com.fuji.xiaoji.driver

import com.fuji.foundation.audio.SystemVolumeMaximizeReport
import com.fuji.xiaoji.BuildConfig
import com.fuji.xiaoji.audio.StartupVolumePolicy
import com.fuji.xiaoji.permission.StartupPermissions
import com.fuji.xiaoji.phone.ServerIncomingCallClient
import com.fuji.xiaoji.update.ServerVersionClient
import com.fuji.xiaoji.websocket.ServerDeviceTokenClient
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DriverFlavorTest {
    @Test
    fun driverUsesSeparateApplicationIdAndBuildConfigFlags() {
        assertEquals("driver", BuildConfig.FLAVOR)
        assertEquals("com.fuji.xiaoji.driver", BuildConfig.APPLICATION_ID)
        assertEquals("phone", BuildConfig.CLIENT_TYPE)
        assertFalse(BuildConfig.LOCATION_UPLOAD_ENABLED)
        assertTrue(BuildConfig.USE_GENERATED_EQUIP_CODE)
        assertTrue(BuildConfig.INCOMING_CALL_SERVER_GATE)
        assertFalse(BuildConfig.MAX_SYSTEM_VOLUME_ON_STARTUP)
        assertFalse(StartupPermissions.requirements.any { it.id == "location" })
    }

    @Test
    fun driverDisablesStartupSystemVolumeMaximization() {
        var called = 0
        val report = StartupVolumePolicy.applyIfEnabled {
            called++
            SystemVolumeMaximizeReport(volumeFixed = false, ringerModeResult = null, results = emptyList())
        }
        assertEquals(0, called)
        assertNull(report)
    }

    @Test
    fun driverSendsClientTypeOnlyInTokenAndVersionRequests() {
        MockWebServer().use { server ->
            val base = server.url("/").toString()

            server.enqueue(MockResponse().setBody("""{"code":0,"data":{"user":{"token":"tok"}}}"""))
            ServerDeviceTokenClient(OkHttpClient()).fetch(base, "driver-uuid", "0.1.8")
            val tokenBody = JSONObject(server.takeRequest().body.readUtf8())
            assertEquals("phone", tokenBody.getString("client_type"))
            assertEquals("driver-uuid", tokenBody.getString("equipCode"))

            server.enqueue(MockResponse().setBody("""{"code":0,"data":null}"""))
            ServerVersionClient().check(server.url("/app-api/app/version").toString(), "driver-uuid", "0.1.8", 18)
            val versionBody = JSONObject(server.takeRequest().body.readUtf8())
            assertEquals("phone", versionBody.getString("client_type"))
            assertEquals("driver-uuid", versionBody.getString("equipCode"))

            server.enqueue(MockResponse().setBody("""{"code":0,"data":{"enableAnswer":true}}"""))
            val decision = ServerIncomingCallClient(OkHttpClient()).report(base, "driver-uuid", "13800138000")
            val callBody = JSONObject(server.takeRequest().body.readUtf8())
            assertEquals(2, callBody.length())
            assertEquals("13800138000", callBody.getString("phone"))
            assertEquals("driver-uuid", callBody.getString("equipCode"))
            assertTrue(decision.enableAnswer)
        }
    }
}
