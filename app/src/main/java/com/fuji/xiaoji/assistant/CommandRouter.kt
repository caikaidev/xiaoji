package com.fuji.xiaoji.assistant

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.ContactsContract
import androidx.core.content.ContextCompat
import com.fuji.xiaoji.voice.VoiceController
import com.fuji.xiaoji.voice.VoiceAnswer
import com.fuji.xiaoji.web.WebActivity
import timber.log.Timber

/**
 * 执行指令：把 [Command] 变成浮层上的一句话和要执行的动作。语音、调试页（以后还有服务端下发）都走这里。
 * 在工作线程调用（查通讯录是 IO）；动作本身由调用方在主线程执行。
 *
 * 从后台打开页面依赖"后台弹出页面 / 悬浮窗"权限，启动时的权限引导里已覆盖。
 */
class CommandRouter(context: Context) {

    private val context = context.applicationContext

    fun execute(command: Command): VoiceAnswer {
        Timber.i("Execute %s", command)
        return when (command) {
            is Command.Reply -> VoiceAnswer(command.say)
            is Command.LaunchApp -> launchApp(command)
            is Command.OpenWeb -> VoiceAnswer(command.say, Runnable {
                WebActivity.start(context, command.page.url, command.page.name)
            })
            is Command.Call -> call(command)
        }
    }

    private fun launchApp(command: Command.LaunchApp): VoiceAnswer {
        val intent = command.app.packages.firstNotNullOfOrNull { context.packageManager.getLaunchIntentForPackage(it) }
            ?: return VoiceAnswer("手机上没有安装${command.app.name}")
        return VoiceAnswer(command.say, Runnable {
            VoiceController.launchExternalApp(intent.component?.packageName ?: command.app.name) {
                startActivity(intent)
            }
        })
    }

    private fun call(command: Command.Call): VoiceAnswer {
        val number = command.number.ifEmpty {
            if (!granted(Manifest.permission.READ_CONTACTS)) {
                return VoiceAnswer("没有通讯录权限，查不到${command.contact}的号码，请打开小集授权")
            }
            lookupNumber(command.contact) ?: return VoiceAnswer("通讯录里没有找到${command.contact}")
        }
        val uri = Uri.fromParts("tel", number, null)
        if (!granted(Manifest.permission.CALL_PHONE)) {
            // 没有直接拨打权限时降级为打开拨号盘，由用户按拨出
            return VoiceAnswer("已打开拨号盘，请按拨出", Runnable { startActivity(Intent(Intent.ACTION_DIAL, uri)) })
        }
        // 识别错了可以在这段时间里关掉浮层取消
        return VoiceAnswer(
            "${command.say}，关闭浮层可取消",
            Runnable { startActivity(Intent(Intent.ACTION_CALL, uri)) },
            CALL_CONFIRM_DELAY_MS,
        )
    }

    /** 先按名字完全匹配，再按包含匹配，取第一个号码。 */
    private fun lookupNumber(name: String): String? {
        val projection = arrayOf(ContactsContract.CommonDataKinds.Phone.NUMBER)
        val column = ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME
        val queries = listOf("$column = ?" to name, "$column LIKE ?" to "%$name%")
        for ((selection, arg) in queries) {
            val number = runCatching {
                context.contentResolver.query(
                    ContactsContract.CommonDataKinds.Phone.CONTENT_URI, projection, selection, arrayOf(arg), null,
                )?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
            }.onFailure { Timber.w(it, "Lookup contact failed") }.getOrNull()
            if (!number.isNullOrBlank()) return Command.normalizeNumber(number)
        }
        return null
    }

    private fun startActivity(intent: Intent) {
        context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    private fun granted(permission: String) =
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

    companion object {
        private const val CALL_CONFIRM_DELAY_MS = 2_000L
    }
}
