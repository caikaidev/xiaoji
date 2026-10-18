package com.fuji.xiaoji

import android.os.Bundle
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.fuji.foundation.permission.BackgroundPermission
import com.fuji.foundation.permission.BackgroundPermissions
import com.fuji.foundation.permission.PermissionGuide
import com.fuji.foundation.permission.PermissionState
import com.fuji.foundation.service.KeepAlive
import com.fuji.foundation.update.UpdateManager
import com.fuji.xiaoji.service.XiaojiService
import com.google.android.material.button.MaterialButton

class MainActivity : AppCompatActivity() {

    private lateinit var serviceStatus: TextView
    private lateinit var permissionStatus: TextView
    private lateinit var toggleService: MaterialButton

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        serviceStatus = findViewById(R.id.service_status)
        permissionStatus = findViewById(R.id.permission_status)
        toggleService = findViewById(R.id.toggle_service)

        toggleService.setOnClickListener {
            if (KeepAlive.isRunning(this, XiaojiService::class.java)) {
                KeepAlive.stop(this, XiaojiService::class.java)
            } else {
                KeepAlive.start(this, XiaojiService::class.java)
            }
            toggleService.postDelayed({ refresh() }, 300)
        }
        findViewById<MaterialButton>(R.id.check_permissions).setOnClickListener {
            PermissionGuide.resetConfirmations(this)
            PermissionGuide(this) { refresh() }.start()
        }
        findViewById<MaterialButton>(R.id.check_update).setOnClickListener {
            UpdateManager.checkAndPrompt(this, silent = false)
        }
        findViewById<MaterialButton>(R.id.update_settings).setOnClickListener {
            UpdateManager.showUrlSettingsDialog(this)
        }

        if (savedInstanceState == null) {
            // 启动即拉起常驻服务；随后检查后台权限，权限引导结束后再静默检查更新，避免弹窗叠加
            KeepAlive.start(this, XiaojiService::class.java)
            PermissionGuide(this) {
                refresh()
                UpdateManager.checkAndPrompt(this)
            }.start()
        }
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    private fun refresh() {
        val running = KeepAlive.isRunning(this, XiaojiService::class.java)
        serviceStatus.text = getString(if (running) R.string.service_running else R.string.service_stopped)
        toggleService.setText(if (running) R.string.action_stop_service else R.string.action_start_service)
        permissionStatus.text = BackgroundPermissions.checkAll(this).entries.joinToString("\n") { (permission, state) ->
            "${getString(labelOf(permission))}：${getString(labelOf(state))}"
        }
    }

    private fun labelOf(permission: BackgroundPermission) = when (permission) {
        BackgroundPermission.NOTIFICATION -> R.string.perm_notification
        BackgroundPermission.BATTERY_OPTIMIZATION -> R.string.perm_battery
        BackgroundPermission.AUTO_START -> R.string.perm_autostart
        BackgroundPermission.BACKGROUND_POPUP -> R.string.perm_popup
    }

    private fun labelOf(state: PermissionState) = when (state) {
        PermissionState.GRANTED -> R.string.perm_state_granted
        PermissionState.DENIED -> R.string.perm_state_denied
        PermissionState.UNKNOWN -> R.string.perm_state_unknown
    }
}
