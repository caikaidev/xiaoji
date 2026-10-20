package com.fuji.xiaoji.voice

import android.content.Context
import android.content.pm.PackageManager
import timber.log.Timber
import java.io.File

/**
 * 讯飞离线资源准备：assets/aikit_resources 原样拷贝到 App 私有目录（SDK 的 workDir），并生成唤醒词文件。
 *
 * 只在首次安装 / 升级后拷贝一次，以安装时间做标记。
 */
object AikitResources {

    private const val ASSET_ROOT = "aikit_resources"
    private const val MARKER = ".copied"

    fun workDir(context: Context): File = File(context.filesDir, "aikit")

    fun keywordFile(context: Context): File = File(workDir(context), "ivw/keyword.txt")

    /** 在后台线程调用。返回 workDir；失败抛异常。 */
    fun prepare(context: Context, keyword: String, wakeThreshold: Int): File {
        val dir = workDir(context)
        val marker = File(dir, MARKER)
        val stamp = installStamp(context)
        if (marker.takeIf { it.exists() }?.readText() != stamp) {
            Timber.i("Copying AIKit resources to %s", dir)
            dir.deleteRecursively()
            copyAssets(context, ASSET_ROOT, dir)
            marker.writeText(stamp)
        }
        // 唤醒词每次都重写，内容很小，便于按配置更新
        keywordFile(context).apply { parentFile?.mkdirs() }
            .writeText(WakeText.buildKeywordFile(keyword, wakeThreshold), Charsets.UTF_8)
        // SDK 会把唤醒词文件编译成同名 .bin 缓存；唤醒词变化后旧缓存（包括讯飞 Demo 自带的
        // "你好小迪" keyword1.txt.bin）都要清掉，保证只认当前唤醒词
        keywordFile(context).parentFile?.listFiles { f -> f.name.endsWith(".txt.bin") }?.forEach {
            Timber.i("Delete stale keyword cache %s", it.name)
            it.delete()
        }
        Timber.i("Keyword file: %s", keywordFile(context).readText().trim())
        return dir
    }

    private fun copyAssets(context: Context, path: String, target: File) {
        val children = context.assets.list(path).orEmpty()
        if (children.isEmpty()) {
            target.parentFile?.mkdirs()
            context.assets.open(path).use { input -> target.outputStream().use { input.copyTo(it) } }
            return
        }
        target.mkdirs()
        children.forEach { copyAssets(context, "$path/$it", File(target, it)) }
    }

    private fun installStamp(context: Context): String {
        val info = context.packageManager.getPackageInfo(context.packageName, PackageManager.GET_META_DATA)
        return "${info.lastUpdateTime}"
    }
}
