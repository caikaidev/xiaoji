package com.fuji.xiaoji.camera

import android.app.Application
import android.content.Context
import android.os.Build
import com.hikauto.sdk.record.bean.RecordCameraStatusInfo
import com.hikauto.sdk.record.manager.HikRecordMediaManager
import com.hikauto.sdk.record.observer.HikRecordMediaObserver
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.time.LocalDateTime

/** 只查询录像服务的通道状态，不修改预览、编码或录像配置。 */
object HikCameraInventory {
    internal const val RECORD_PACKAGE = "com.hikauto.record"

    suspend fun query(context: Context): String {
        val app = context.applicationContext
        val result = try {
            if (Build.VERSION.SDK_INT < HikCameraSource.MIN_SDK) {
                "不支持：需要 Android 11+。摄像头数量未知。"
            } else {
                val installed = runCatching { app.packageManager.getPackageInfo(RECORD_PACKAGE, 0) }.getOrNull()
                if (installed == null) {
                    "未找到录像服务 $RECORD_PACKAGE。摄像头数量未知；HDS 画面仍可单独测试。"
                } else {
                    // SDK 构造时会创建 Handler，必须在主线程初始化；仅保存 Application。
                    val manager = withContext(Dispatchers.Main.immediate) {
                        HikRecordMediaManager.init(app as Application)
                        HikRecordMediaManager.getInstance()
                    }
                    "录像服务版本：${installed.versionName}\n${readStatus(manager)}"
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            HikLog.e("摄像头检测异常", error)
            "查询异常：${error.javaClass.simpleName}。摄像头数量未知，详见日志。"
        } catch (error: LinkageError) {
            HikLog.e("摄像头检测 SDK 不兼容", error)
            "SDK 不兼容：${error.javaClass.simpleName}。摄像头数量未知。"
        }
        return "检测时间：${LocalDateTime.now()}\n$result".also { HikLog.i("摄像头检测结果\n$it") }
    }

    private suspend fun readStatus(manager: HikRecordMediaManager): String {
        // 回调不持有 Activity；退出页面或超时后，迟到的结果不会覆盖下一次查询。
        val reply = CompletableDeferred<String>()
        val observer = object : HikRecordMediaObserver() {
            override fun onQueryAllRecordStatus(items: MutableList<RecordCameraStatusInfo>?) {
                if (!reply.isActive) return
                val text = if (items == null) {
                    "服务返回 null，摄像头数量未知。"
                } else {
                    buildString {
                        appendLine("SDK 返回 ${items.size} 条记录，${items.map { it.chanNo }.distinct().size} 个不同通道号。")
                        appendLine("这不是物理摄像头在线数量；空列表也不能证明没有安装摄像头。")
                        items.forEach { item ->
                            appendLine("通道=${item.chanNo} 名称=${item.name.orEmpty().take(80)}")
                            appendLine("  connStat=${item.connStat} recStatus=${item.recStatus} subRecStatus=${item.subRecStatus}")
                        }
                        append("状态保留 SDK 原始值，含义需按当前固件确认；请逐路遮挡镜头核对实际数量与位置。")
                    }
                }
                reply.complete(text)
            }

            override fun onFailure(code: Int) {
                reply.complete("SDK 查询失败，错误码=$code。摄像头数量未知。")
            }
        }
        return try {
            withTimeoutOrNull(8_000L) {
                var accepted = false
                // 刚初始化时服务可能尚未绑定；只在请求未受理时有限重试。
                for (attempt in 0 until 6) {
                    accepted = withContext(Dispatchers.IO) { manager.queryAllCameraStatus(observer) }
                    if (accepted || reply.isCompleted) break
                    if (attempt < 5) delay(500L)
                }
                if (!accepted && !reply.isCompleted) {
                    "查询未受理：录像服务未就绪或设备不支持该接口。摄像头数量未知；稍后可重试。"
                } else {
                    reply.await()
                }
            } ?: "查询超时（8 秒）：没有收到有效结果，摄像头数量未知。"
        } finally {
            reply.cancel()
        }
    }
}
