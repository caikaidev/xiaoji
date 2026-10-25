package com.fuji.foundation.permission.checklist

import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.fuji.foundation.R
import com.fuji.foundation.permission.BackgroundPermissions

/** 有界高度的 RecyclerView 保证长清单可滚动；底部操作始终可见。 */
abstract class PermissionChecklistActivity : AppCompatActivity() {
    protected abstract val requirements: List<PermissionRequirement>
    protected abstract fun onRequirementsComplete()
    protected abstract fun openDiagnostics()

    private lateinit var adapter: RequirementAdapter
    private lateinit var progress: TextView
    private lateinit var continueButton: Button
    private val visited = mutableSetOf<String>()
    private var dialog: AlertDialog? = null
    private val permissionLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        refreshChecklist()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        PermissionChecklist.validate(requirements)
        visited.addAll(savedInstanceState?.getStringArrayList("checklist.visited").orEmpty())
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(R.layout.foundation_activity_permission_checklist)
        val root = findViewById<View>(R.id.foundation_checklist_root)
        val padding = root.paddingLeft
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val safe = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            view.setPadding(padding + safe.left, padding + safe.top, padding + safe.right, padding + safe.bottom)
            insets
        }
        ViewCompat.requestApplyInsets(root)
        progress = findViewById(R.id.foundation_checklist_progress)
        continueButton = findViewById(R.id.foundation_checklist_continue)
        adapter = RequirementAdapter(requirements, ::request, ::confirm)
        findViewById<RecyclerView>(R.id.foundation_checklist_list).apply {
            layoutManager = LinearLayoutManager(this@PermissionChecklistActivity)
            adapter = this@PermissionChecklistActivity.adapter
            itemAnimator = null
        }
        continueButton.setOnClickListener {
            // 点击时重新查询，不相信界面缓存或首次引导完成标志。
            refreshChecklist()
            if (PermissionChecklist.ready(this, requirements)) onRequirementsComplete()
        }
        findViewById<Button>(R.id.foundation_checklist_diagnostics).setOnClickListener { openDiagnostics() }
        findViewById<Button>(R.id.foundation_checklist_exit).setOnClickListener { finishAffinity() }
    }

    override fun onResume() {
        super.onResume()
        refreshChecklist()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putStringArrayList("checklist.visited", ArrayList(visited))
        super.onSaveInstanceState(outState)
    }

    override fun onDestroy() {
        dialog?.dismiss()
        super.onDestroy()
    }

    private fun refreshChecklist() {
        if (!::adapter.isInitialized) return
        val states = requirements.map { PermissionChecklist.state(this, it) }
        adapter.update(states, visited)
        val required = requirements.indices.filter { requirements[it].required }
        progress.text = getString(R.string.foundation_checklist_progress,
            required.count { states[it].complete }, required.size)
        continueButton.isEnabled = ChecklistPolicy.canContinue(requirements.indices.map {
            requirements[it].required to states[it]
        })
    }

    private fun request(item: PermissionRequirement) {
        val runtime = PermissionChecklist.runtimePermission(item)
        if (runtime != null && ContextCompat.checkSelfPermission(this, runtime) != PackageManager.PERMISSION_GRANTED &&
            (!PermissionChecklist.wasAsked(this, runtime) || shouldShowRequestPermissionRationale(runtime))) {
            PermissionChecklist.markAsked(this, runtime)
            permissionLauncher.launch(runtime)
            return
        }
        PermissionChecklist.confirm(this, item, false)
        val opened = when (val access = item.access) {
            is PermissionAccess.Background -> BackgroundPermissions.openSettings(this, access.permission)
            is PermissionAccess.Runtime -> runCatching {
                startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
                true
            }.getOrDefault(false)
        }
        if (opened) visited.add(item.id)
        else Toast.makeText(this, R.string.foundation_checklist_open_failed, Toast.LENGTH_LONG).show()
        refreshChecklist()
    }

    private fun confirm(item: PermissionRequirement) {
        if (item.id !in visited || PermissionChecklist.state(this, item) != ChecklistState.UNKNOWN) return
        dialog?.dismiss()
        dialog = AlertDialog.Builder(this)
            .setTitle(item.title)
            .setMessage(R.string.foundation_checklist_confirm_message)
            .setNegativeButton(R.string.foundation_checklist_cancel, null)
            .setPositiveButton(R.string.foundation_checklist_confirm) { _, _ ->
                // 私有接口可能在设置返回后恢复；明确拒绝时不允许人工覆盖。
                if (PermissionChecklist.state(this, item) == ChecklistState.UNKNOWN) {
                    PermissionChecklist.confirm(this, item, true)
                }
                refreshChecklist()
            }.show()
    }
}

private class RequirementAdapter(
    private val items: List<PermissionRequirement>,
    private val request: (PermissionRequirement) -> Unit,
    private val confirm: (PermissionRequirement) -> Unit,
) : RecyclerView.Adapter<RequirementAdapter.Holder>() {
    private var states: List<ChecklistState> = emptyList()
    private var visited: Set<String> = emptySet()
    private val pendingAnimations = mutableSetOf<String>()

    fun update(newStates: List<ChecklistState>, newVisited: Set<String>) {
        val oldStates = states
        val oldVisited = visited
        items.indices.forEach { index ->
            if (oldStates.getOrNull(index)?.complete == false &&
                newStates[index] in setOf(ChecklistState.GRANTED, ChecklistState.CONFIRMED)) {
                pendingAnimations.add(items[index].id)
            }
            if (!newStates[index].complete) pendingAnimations.remove(items[index].id)
        }
        states = newStates
        visited = newVisited.toSet()
        items.indices.forEach { index ->
            if (oldStates.getOrNull(index) != newStates[index] ||
                (items[index].id in oldVisited) != (items[index].id in visited)) notifyItemChanged(index)
        }
    }

    override fun getItemCount() = items.size
    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = Holder(
        LayoutInflater.from(parent.context).inflate(R.layout.foundation_item_permission_requirement, parent, false),
    )
    override fun onBindViewHolder(holder: Holder, position: Int) {
        val item = items[position]
        val state = states.getOrNull(position) ?: ChecklistState.DENIED
        val context = holder.itemView.context
        holder.title.text = context.getString(if (item.required) R.string.foundation_checklist_required
            else R.string.foundation_checklist_optional, item.title)
        holder.description.text = item.description
        holder.state.animate().cancel()
        holder.state.alpha = 1f
        holder.state.scaleX = 1f
        holder.state.scaleY = 1f
        holder.state.setText(when (state) {
            ChecklistState.GRANTED -> R.string.foundation_checklist_granted
            ChecklistState.CONFIRMED -> R.string.foundation_checklist_confirmed
            ChecklistState.NOT_APPLICABLE -> R.string.foundation_checklist_not_applicable
            ChecklistState.DENIED -> R.string.foundation_checklist_denied
            ChecklistState.UNKNOWN -> R.string.foundation_checklist_unknown
        })
        holder.action.visibility = if (state == ChecklistState.NOT_APPLICABLE) View.GONE else View.VISIBLE
        holder.action.setText(if (state.complete) R.string.foundation_checklist_settings else R.string.foundation_checklist_open)
        holder.action.setOnClickListener { request(item) }
        holder.confirm.visibility = if (state == ChecklistState.UNKNOWN && item.id in visited) View.VISIBLE else View.GONE
        holder.confirm.setOnClickListener { confirm(item) }
        if (pendingAnimations.remove(item.id)) {
            holder.state.alpha = 0f
            holder.state.scaleX = .85f
            holder.state.scaleY = .85f
            holder.state.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(260).start()
        }
    }
    override fun onViewRecycled(holder: Holder) {
        holder.state.animate().cancel()
        super.onViewRecycled(holder)
    }
    class Holder(view: View) : RecyclerView.ViewHolder(view) {
        val title: TextView = view.findViewById(R.id.foundation_requirement_title)
        val description: TextView = view.findViewById(R.id.foundation_requirement_description)
        val state: TextView = view.findViewById(R.id.foundation_requirement_state)
        val action: Button = view.findViewById(R.id.foundation_requirement_action)
        val confirm: Button = view.findViewById(R.id.foundation_requirement_confirm)
    }
}
