package com.fuji.xiaoji.web

import org.junit.Assert.assertEquals
import org.junit.Test

class NativePageRouteTest {
    @Test fun opensRegisteredSettingsRoute() {
        listOf("xiaoji://settings", "xiaoji://settings/", "XIAOJI://SETTINGS").forEach {
            assertEquals(NativePageRoute.Result.Open(NativePageRoute.Destination.SETTINGS), NativePageRoute.resolve(it))
        }
    }

    @Test fun leavesOtherSchemesToExistingPolicy() {
        listOf("https://example.com", "http://example.com", "tel:123", "intent://settings", "").forEach {
            assertEquals(NativePageRoute.Result.NotNative, NativePageRoute.resolve(it))
        }
    }

    @Test fun rejectsUnknownMalformedAndParameterizedRoutes() {
        listOf(
            "xiaoji://unknown", "xiaoji:settings", "xiaoji://", "xiaoji://settings/child",
            "xiaoji://user@settings", "xiaoji://settings:80", "xiaoji://settings:",
            "xiaoji://settings?target=OtherActivity", "xiaoji://settings#fragment",
            "xiaoji://%73ettings", "xiaoji://settings/%2e%2e", "xiaoji://settings/ ",
        ).forEach {
            assertEquals(it, NativePageRoute.Result.Unsupported, NativePageRoute.resolve(it))
        }
    }

    @Test fun subframesCannotOpenNativePages() {
        assertEquals(NativePageRoute.Result.Unsupported, NativePageRoute.resolve("xiaoji://settings", false))
        assertEquals(NativePageRoute.Result.NotNative, NativePageRoute.resolve("https://example.com", false))
    }
}
