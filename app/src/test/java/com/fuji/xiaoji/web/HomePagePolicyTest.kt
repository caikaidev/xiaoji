package com.fuji.xiaoji.web

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HomePagePolicyTest {
    @Test fun blankConfiguredUrlAlwaysUsesMockEvenWithExtraHosts() {
        listOf("", "  \n\t ").forEach { url ->
            assertEquals(null, HomePagePolicy.configurationError(url))
            val policy = HomePagePolicy.fromConfiguredUrl(url, "cdn.example.com")
            assertEquals(HomePagePolicy.LOCAL_URL, policy.entryUrl)
            assertTrue(policy.bridgeEnabled)
            assertFalse(policy.allowsResource("https://cdn.example.com/script.js"))
        }
    }

    @Test fun configuredUrlAllowsSiteNavigationAndHttpsResourcesWithoutBridge() {
        val url = " \nhttps://HOME.example.com/app?mode=car#home\t "
        assertEquals(null, HomePagePolicy.configurationError(url))
        val policy = HomePagePolicy.fromConfiguredUrl(url)
        assertEquals(url.trim(), policy.entryUrl)
        assertFalse(policy.bridgeEnabled)
        assertTrue(policy.allowsNavigation("https://home.example.com/next"))
        assertTrue(policy.allowsResource("https://home.example.com:443/app.js"))
        assertTrue(policy.allowsNavigation("https://sub.home.example.com/"))
        assertTrue(policy.allowsResource("https://cdn.other.example.com/app.js"))
        listOf("https://home.example.com.evil.test/", "https://other.example.com/", HomePagePolicy.LOCAL_URL)
            .forEach { assertFalse(it, policy.allowsNavigation(it)) }
        assertFalse(policy.allowsResource(HomePagePolicy.LOCAL_URL))
    }

    @Test fun configuredUrlKeepsExplicitBuildTimeResourceHosts() {
        val policy = HomePagePolicy.fromConfiguredUrl("https://home.example.com/", "cdn.example.com")
        assertTrue(policy.allowsResource("https://cdn.example.com/app.js"))
        assertFalse(policy.bridgeEnabled)
    }

    @Test fun invalidConfiguredUrlsAreRejectedAndDefensivelyFallBack() {
        listOf("http://example.com/", "https://example.com:8443/", "https://user:pass@example.com/",
            "https://appassets.androidplatform.net/", "example.com", "https://", "not a URL",
            "https://exa mple.com/", "file:///etc/passwd", "javascript:alert(1)",
            "data:text/html,test", "intent://settings").forEach { url ->
            assertTrue(url, HomePagePolicy.configurationError(url) != null)
            assertEquals(HomePagePolicy.LOCAL_URL, HomePagePolicy.fromConfiguredUrl(url).entryUrl)
        }
    }

    @Test fun changingConfiguredUrlResetsNavigationScopeAndBlankRestoresLocalIsolation() {
        val oldPage = HomePagePolicy.fromConfiguredUrl("https://old.example.com/")
        val newPage = HomePagePolicy.fromConfiguredUrl("https://new.example.com/")
        assertFalse(newPage.allowsNavigation(oldPage.entryUrl))
        assertTrue(newPage.allowsResource(oldPage.entryUrl)) // 无 Bridge 的远程模式允许 HTTPS 子资源。
        val reset = HomePagePolicy.fromConfiguredUrl("")
        assertTrue(reset.bridgeEnabled)
        assertFalse(reset.allowsNavigation(newPage.entryUrl))
    }

    @Test fun defaultUsesLocalMockWithBridge() {
        val policy = HomePagePolicy()
        assertEquals(HomePagePolicy.LOCAL_URL, policy.entryUrl)
        assertTrue(policy.bridgeEnabled)
        assertTrue(policy.allowsNavigation(HomePagePolicy.LOCAL_URL + "#state"))
    }

    @Test fun localAllowsOnlyPackagedHomeResources() {
        val policy = HomePagePolicy()
        listOf("index.html", "mock.js", "mock.css", "xiaoji-bridge.js").forEach {
            assertTrue(policy.allowsResource("https://appassets.androidplatform.net/assets/home/$it"))
        }
        listOf(
            "https://appassets.androidplatform.net/assets/aikit_resources/ivw/keyword.txt",
            "https://appassets.androidplatform.net/assets/home/../secret",
            "https://appassets.androidplatform.net/assets/home/%2e%2e/secret",
            "https://appassets.androidplatform.net/assets/home/index.html?url=https://evil.test",
            "https://appassets.androidplatform.net/assets/home/missing.js",
            "https://evil.test/mock.js",
        ).forEach { assertFalse(it, policy.allowsResource(it)) }
    }

    @Test fun localRejectsOtherPagesAndDangerousSchemes() {
        val policy = HomePagePolicy()
        listOf(
            "https://evil.test/", "http://appassets.androidplatform.net/assets/home/index.html",
            "https://appassets.androidplatform.net.evil.test/assets/home/index.html",
            "https://appassets.androidplatform.net@evil.test/assets/home/index.html",
            "https://evil@appassets.androidplatform.net/assets/home/index.html",
            "https://appassets.androidplatform.net:444/assets/home/index.html",
            "https://appassets.androidplatform.net/assets/home/mock.js",
            "file:///android_asset/home/index.html", "content://home/index.html",
            "javascript:window.XiaojiNative.openSettings()", "data:text/html,test",
            "intent://settings", "about:blank", "", "not a URL",
        ).forEach { assertFalse(it, policy.allowsNavigation(it)) }
        assertFalse(HomePagePolicy.isLocalPage(null))
    }

    @Test fun remoteEntryRequiresExplicitHostAndNavigationStaysWithinSite() {
        val policy = HomePagePolicy("https://home.example.com/app", " HOME.EXAMPLE.COM,cdn.example.com ")
        assertEquals("https://home.example.com/app", policy.entryUrl)
        assertFalse(policy.bridgeEnabled)
        assertTrue(policy.allowsNavigation("https://home.example.com/next#section"))
        assertTrue(policy.allowsResource("https://cdn.example.com:443/app.js"))
        assertTrue(policy.allowsNavigation("https://sub.home.example.com/app"))
        assertFalse(policy.allowsNavigation("https://home.example.com.evil.test/app"))
        assertFalse(policy.allowsNavigation("https://evil.test/?home.example.com"))
        listOf(
            HomePagePolicy.LOCAL_URL, "http://home.example.com/app", "https://home.example.com:8443/app",
            "https://home.example.com@evil.test/app", "https://user@home.example.com/app",
            "file:///etc/passwd",
        ).forEach {
            assertFalse(it, policy.allowsNavigation(it))
            assertFalse(it, policy.allowsResource(it))
        }
    }

    @Test fun baiduRedirectAndCdnResourcesAreAllowed() {
        val policy = HomePagePolicy.fromConfiguredUrl("https://baidu.com")
        assertEquals("https://baidu.com", policy.entryUrl)
        assertTrue(policy.allowsNavigation("https://www.baidu.com/"))
        assertTrue(policy.allowsNavigation("https://m.baidu.com/"))
        assertTrue(policy.allowsResource("https://ss0.bdstatic.com/5aV1bjqh_Q23odCf/static/superman/js/index.js"))
        assertFalse(policy.bridgeEnabled)
        assertFalse(policy.allowsNavigation("https://baidu.com.evil.test/"))
        assertFalse(policy.allowsNavigation("https://notbaidu.com/"))
        assertFalse(policy.allowsNavigation(HomePagePolicy.LOCAL_URL))
        assertFalse(policy.allowsResource(HomePagePolicy.LOCAL_URL))
        assertFalse(policy.allowsResource("http://ss0.bdstatic.com/script.js"))
    }

    @Test fun wwwEntryCanRedirectToBareHostWithoutBroadeningToParentDomains() {
        val policy = HomePagePolicy.fromConfiguredUrl("https://www.baidu.com/")
        assertTrue(policy.allowsNavigation("https://baidu.com/"))
        assertTrue(policy.allowsNavigation("https://m.baidu.com/"))
        val subdomain = HomePagePolicy.fromConfiguredUrl("https://account.example.com/")
        assertFalse(subdomain.allowsNavigation("https://example.com/"))
        assertFalse(subdomain.allowsNavigation("https://other.example.com/"))
    }

    @Test fun invalidRemoteConfigurationFallsBackToLocalWithoutGrantingRemoteAccess() {
        listOf(
            "https://home.example.com/" to "",
            "http://home.example.com/" to "home.example.com",
            "https://home.example.com:8443/" to "home.example.com",
            "https://home.example.com/" to "*.example.com",
            "https://appassets.androidplatform.net/other" to "appassets.androidplatform.net",
            "invalid URL" to "home.example.com",
        ).forEach { (url, hosts) ->
            val policy = HomePagePolicy(url, hosts)
            assertTrue(policy.bridgeEnabled)
            assertEquals(HomePagePolicy.LOCAL_URL, policy.entryUrl)
            assertFalse(policy.allowsNavigation("https://home.example.com/"))
        }
    }
}
