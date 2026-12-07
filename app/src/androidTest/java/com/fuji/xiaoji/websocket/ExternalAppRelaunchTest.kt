package com.fuji.xiaoji.websocket

import android.accessibilityservice.AccessibilityService
import android.app.UiAutomation
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ExternalAppRelaunchTest {
    @Test fun backToXiaojiCanReopenSameTargetTask() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext
        val targetPackage = instrumentation.context.packageName
        val ui = instrumentation.uiAutomation
        // 测试初始状态固定为小集在前台；随后三次下发都使用生产代码。
        val home = checkNotNull(app.packageManager.getLaunchIntentForPackage(app.packageName)?.component)
        val start = ui.executeShellCommand("am start -W -a android.intent.action.MAIN " +
            "-c android.intent.category.LAUNCHER -n ${home.flattenToShortString()}")
        ParcelFileDescriptor.AutoCloseInputStream(start).use { it.readBytes() }
        waitForWindow(ui, app.packageName)

        var originalPage: String? = null
        repeat(3) { attempt ->
            instrumentation.runOnMainSync { ExternalAppLauncher.open(app, targetPackage, "设备测试/$attempt") }
            val page = waitForWindow(ui, targetPackage, readPageId = true)
            if (attempt == 0) originalPage = page else assertEquals(originalPage, page)
            assertTrue(ui.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK))
            waitForWindow(ui, app.packageName)
        }
    }

    @Test fun openingOwnPackageFromExternalAppBringsXiaojiBack() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext
        val targetPackage = instrumentation.context.packageName
        val ui = instrumentation.uiAutomation
        instrumentation.runOnMainSync { ExternalAppLauncher.open(app, app.packageName, "测试准备") }
        waitForWindow(ui, app.packageName)
        repeat(2) {
            instrumentation.runOnMainSync { ExternalAppLauncher.open(app, targetPackage, "外部预览") }
            waitForWindow(ui, targetPackage)
            instrumentation.runOnMainSync { ExternalAppLauncher.open(app, app.packageName, "语音返回") }
            waitForWindow(ui, app.packageName)
        }
    }

    private fun waitForWindow(ui: UiAutomation, packageName: String, readPageId: Boolean = false): String {
        val deadline = SystemClock.uptimeMillis() + 8_000L
        do {
            val root = ui.rootInActiveWindow
            if (root?.packageName?.toString() == packageName) {
                if (!readPageId) return packageName
                root.findAccessibilityNodeInfosByText("外部测试页").firstOrNull()?.text?.let { return it.toString() }
            }
            SystemClock.sleep(50)
        } while (SystemClock.uptimeMillis() < deadline)
        throw AssertionError("等待 $packageName 的前台窗口超时")
    }
}
