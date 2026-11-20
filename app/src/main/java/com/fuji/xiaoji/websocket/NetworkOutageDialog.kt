package com.fuji.xiaoji.websocket

import android.app.Activity
import android.app.Application
import android.os.Bundle
import androidx.appcompat.app.AlertDialog
import com.fuji.xiaoji.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch

/** 只在当前可见页面展示，每次连续断线最多提示一次。 */
internal class NetworkOutageDialog(app: Application) : Application.ActivityLifecycleCallbacks {
    private var activity: Activity? = null
    private var dialog: AlertDialog? = null
    private var shown = false

    init {
        app.registerActivityLifecycleCallbacks(this)
        CoroutineScope(Dispatchers.Main.immediate).launch {
            ServerWebSocket.prolongedOutage.collect { overdue ->
                if (overdue) showIfNeeded() else {
                    shown = false
                    dialog?.dismiss()
                }
            }
        }
    }

    private fun showIfNeeded() {
        val host = activity ?: return
        if (shown || !ServerWebSocket.prolongedOutage.value || host.isFinishing || host.isDestroyed) return
        val alert = AlertDialog.Builder(host)
            .setTitle(R.string.network_outage_title)
            .setMessage(R.string.network_outage_message)
            .setPositiveButton(android.R.string.ok, null)
            .create()
        alert.setOnDismissListener { if (dialog === alert) dialog = null }
        alert.show()
        dialog = alert
        shown = true
    }

    override fun onActivityResumed(activity: Activity) {
        this.activity = activity
        showIfNeeded()
    }

    override fun onActivityPaused(activity: Activity) {
        if (this.activity !== activity) return
        this.activity = null
        dialog?.dismiss()
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
    override fun onActivityStarted(activity: Activity) = Unit
    override fun onActivityStopped(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
    override fun onActivityDestroyed(activity: Activity) = Unit
}
