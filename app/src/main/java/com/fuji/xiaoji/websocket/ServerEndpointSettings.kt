package com.fuji.xiaoji.websocket

import android.content.Context
import android.util.Base64
import com.fuji.xiaoji.BuildConfig
import java.net.URI
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties

/** Runtime server settings. Password is encrypted with a non-exportable Android Keystore key. */
object ServerEndpointSettings {
    private const val PREF = "server_endpoint_settings"
    private const val ALIAS = "xiaoji_login_password_v1"
    private const val DEFAULT_USER = "bjh"
    private const val DEFAULT_PASSWORD = "123456"

    data class Values(val httpUrl: String, val username: String, val password: String)
    fun httpUrl(context: Context): String = context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        .getString("http_url", BuildConfig.HTTP_URL).orEmpty().trimEnd('/')
    fun username(context: Context): String = context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        .getString("username", DEFAULT_USER).orEmpty()
    fun password(context: Context): String {
        val stored = context.getSharedPreferences(PREF, Context.MODE_PRIVATE).getString("password", null)
            ?: return DEFAULT_PASSWORD
        return decrypt(stored)
    }
    fun values(context: Context) = Values(httpUrl(context), username(context), password(context))
    fun validateHttp(url: String): String? {
        val uri = runCatching { URI(url) }.getOrNull() ?: return "HTTP 地址格式不正确"
        if (uri.scheme !in listOf("http", "https") || uri.host.isNullOrBlank() ||
            uri.userInfo != null || uri.fragment != null || uri.query != null ||
            uri.port > 65535 || uri.port < -1) return "请输入完整的 http:// 或 https:// 地址（不能包含查询参数）"
        return null
    }
    fun save(context: Context, values: Values) {
        require(validateHttp(values.httpUrl) == null)
        require(values.username.isNotBlank() && values.password.isNotBlank())
        val encrypted = encrypt(values.password)
        check(context.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
            .putString("http_url", values.httpUrl.trimEnd('/'))
            .putString("username", values.username)
            .putString("password", encrypted).commit()) { "配置保存失败" }
    }
    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setRandomizedEncryptionRequired(true).build())
        return generator.generateKey()
    }
    private fun encrypt(plain: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        return Base64.encodeToString(cipher.iv + cipher.doFinal(plain.toByteArray(Charsets.UTF_8)), Base64.NO_WRAP)
    }
    private fun decrypt(stored: String): String {
        val bytes = Base64.decode(stored, Base64.NO_WRAP)
        require(bytes.size > 12) { "保存的登录密码无法读取，请重新设置" }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes.copyOfRange(0, 12)))
        return String(cipher.doFinal(bytes.copyOfRange(12, bytes.size)), Charsets.UTF_8)
    }
}
