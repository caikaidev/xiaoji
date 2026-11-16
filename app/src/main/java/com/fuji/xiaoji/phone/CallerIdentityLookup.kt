package com.fuji.xiaoji.phone

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.ContactsContract
import androidx.core.content.ContextCompat
import timber.log.Timber

/**
 * 仅针对当前来电号码做本机 PhoneLookup 查询。
 * 不读历史通话、不扫描通讯录、不上传号码或联系人信息。
 */
internal object CallerIdentityLookup {
    fun label(context: Context, number: String?): String {
        if (number.isNullOrBlank()) return "有电话"
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS)
            != PackageManager.PERMISSION_GRANTED) return "陌生号码"
        return runCatching {
            val uri = Uri.withAppendedPath(
                ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(number))
            context.contentResolver.query(
                uri, arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME),
                null, null, null,
            )?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0)?.let(::sanitize) else null
            }?.ifBlank { null } ?: "陌生号码"
        }.onFailure { Timber.w("Caller lookup failed: %s", it.javaClass.simpleName) }
            .getOrDefault("陌生号码")
    }

    private fun sanitize(raw: String): String =
        raw.replace(Regex("[\\p{Cntrl}\\r\\n]"), " ")
            .trim().take(30).ifBlank { "陌生号码" }
}
