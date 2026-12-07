package com.fuji.foundation.foreground

import android.app.ActivityManager
import android.content.ComponentName
import android.content.Context
import android.os.Binder
import android.os.IBinder
import android.os.IInterface
import android.os.Parcel
import java.lang.reflect.Proxy

/**
 * 系统任务接口仅在调用者已持有对应权限后进入。
 * 不打包 android.* 桩类、不固定 Binder transaction 编号，隔离 ROM 隐藏接口差异。
 */
internal object SystemTaskAccess {
    const val READ_TASKS = "android.permission.REAL_GET_TASKS"
    const val MANAGE_TASKS = "android.permission.MANAGE_ACTIVITY_TASKS"

    private const val TASK_SERVICE = "android.app.IActivityTaskManager"
    private const val TASK_LISTENER = "android.app.ITaskStackListener"

    fun focused(displayId: Int): ForegroundTask? {
        val serviceClass = Class.forName(TASK_SERVICE)
        val service = service()
        val focused = serviceClass.getMethod("getFocusedRootTaskInfo").invoke(service)
        val focusedTask = focused?.let(::readFocusedRoot)
        if (focusedTask != null && focusedTask.displayId == displayId) {
            return selectForegroundTask(listOf(focusedTask), displayId)
        }
        // 系统当前交互屏可能是副屏，必须回到配置指定的显示屏查询。
        val tasks = serviceClass.getMethod("getAllRootTaskInfosOnDisplay", Int::class.javaPrimitiveType)
            .invoke(service, displayId) as? List<*> ?: return null
        return selectForegroundTask(tasks.filterNotNull().mapNotNull(::readFocusedRoot), displayId)
    }

    @Suppress("DEPRECATION")
    fun running(context: Context, displayId: Int): ForegroundTask? {
        val manager = context.getSystemService(ActivityManager::class.java) ?: return null
        val tasks = manager.getRunningTasks(100)
        return selectForegroundTask(tasks.mapNotNull(::readTask), displayId)
    }

    /** AOSP 的 ITaskStackListener 是 oneway 接口；所有通知只作为重新查询的触发信号。 */
    fun register(onChanged: () -> Unit): Registration {
        val listenerClass = Class.forName(TASK_LISTENER)
        val serviceClass = Class.forName(TASK_SERVICE)
        val taskService = service()
        val callbackBinder = object : Binder() {
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                if (code == IBinder.INTERFACE_TRANSACTION) {
                    reply?.writeString(TASK_LISTENER)
                    return true
                }
                if (code in IBinder.FIRST_CALL_TRANSACTION..IBinder.LAST_CALL_TRANSACTION) {
                    data.enforceInterface(TASK_LISTENER)
                    // 不反序列化 TaskSnapshot 等私有载荷，实际状态由任务查询接口获取。
                    onChanged()
                    return true
                }
                return super.onTransact(code, data, reply, flags)
            }
        }
        val listener = Proxy.newProxyInstance(listenerClass.classLoader, arrayOf(listenerClass)) {
                proxy, method, args ->
            when (method.name) {
                "asBinder" -> callbackBinder
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.firstOrNull()
                "toString" -> "ForegroundTaskListener"
                else -> { onChanged(); null }
            }
        }
        callbackBinder.attachInterface(listener as IInterface, TASK_LISTENER)
        serviceClass.getMethod("registerTaskStackListener", listenerClass).invoke(taskService, listener)
        return Registration {
            serviceClass.getMethod("unregisterTaskStackListener", listenerClass).invoke(taskService, listener)
        }
    }

    class Registration(private val unregister: () -> Unit) {
        fun close() = unregister()
    }

    private fun service(): Any = Class.forName("android.app.ActivityTaskManager")
        .getMethod("getService").invoke(null) ?: error("task_service_unavailable")

    private fun readFocusedRoot(value: Any): ForegroundTask? {
        val children = value.javaClass.getField("childTaskIds").get(value) as? IntArray
            ?: return null
        // 根任务可能包含分屏等多个子任务，不能从根的 topActivity 猜用户正在操作哪一个。
        if (children.size > 1) return null
        return readTask(value)
    }

    private fun readTask(value: Any): ForegroundTask? {
        val type = value.javaClass
        val component = type.getField("topActivity").get(value) as? ComponentName ?: return null
        // 不对缺失字段猜默认值；旧版本或改动过的 ROM 会回报未知并保留原业务行为。
        return ForegroundTask(
            component.packageName,
            component.className,
            type.getField("displayId").getInt(value),
            runCatching { type.getField("taskId").getInt(value) }.getOrNull(),
            type.getField("isVisible").getBoolean(value),
            type.getField("isFocused").getBoolean(value),
        )
    }
}
