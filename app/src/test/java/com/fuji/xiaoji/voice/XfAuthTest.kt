package com.fuji.xiaoji.voice

import java.util.Date
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class XfAuthTest {

    private val date = Date(1_700_000_000_000L) // Tue, 14 Nov 2023 22:13:20 GMT

    @Test
    fun rfc1123_usesGmtAndEnglish() {
        assertEquals("Tue, 14 Nov 2023 22:13:20 GMT", XfAuth.rfc1123(date))
    }

    @Test
    fun signedUrl_matchesReferenceSignature() {
        val url = XfAuth.signedUrl("iat-api.xfyun.cn", "/v2/iat", "key123", "secret456", date)
        assertTrue(url.startsWith("wss://iat-api.xfyun.cn/v2/iat?authorization="))
        assertEquals(EXPECTED, url)
    }

    companion object {
        // 用独立实现（Python hmac / base64 / urllib.parse.quote）按讯飞文档算出的参考值
        const val EXPECTED = "wss://iat-api.xfyun.cn/v2/iat?authorization=YXBpX2tleT0ia2V5MTIzIiwgYWxnb3JpdGhtPSJobWFjLXNoYTI1NiIsIGhlYWRlcnM9Imhvc3QgZGF0ZSByZXF1ZXN0LWxpbmUiLCBzaWduYXR1cmU9Imd1VTg0VmpVYjR2akJLZ1NZYk16RkhTMnVJRWw5OWxVZjNMWG5hVzBPcTg9Ig%3D%3D&date=Tue%2C%2014%20Nov%202023%2022%3A13%3A20%20GMT&host=iat-api.xfyun.cn"
    }
}
