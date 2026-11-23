package com.fuji.foundation.permission.checklist

import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.drawable.GradientDrawable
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
import androidx.recyclerview.widget.ConcatAdapter
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.fuji.foundation.R
import com.fuji.foundation.permission.BackgroundPermissions
import com.google.android.material.card.MaterialCardView
import com.google.android.material.progressindicator.LinearProgressIndicator

/** 有界高度的 RecyclerView 保证长清单可滚动；底部操作始终可见。 */
abstract class PermissionChecklistActivity : AppCompatActivity() {
    protected abstract val requirements: List<PermissionRequirement>
    protected abstract fun onRequirementsComplete()
    protected abstract fun openDiagnostics()
    protected open val showDiagnostics: Boolean = true

    /** 设置页只管理权限；启动入口默认仍须完成清单后才能继续。 */
    protected open val isSettingsMode: Boolean = false
    protected open val checklistTitle: Int = R.string.foundation_checklist_title

    private lateinit var adapter: RequirementAdapter
    private lateinit var overview: OverviewAdapter
    private lateinit var continueButton: Button
    private var dialog: AlertDialog? = null
    private val permissionLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        refreshChecklist()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        PermissionChecklist.validate(requirements)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(R.layout.foundation_activity_permission_checklist)
        findViewById<TextView>(R.id.foundation_checklist_title).setText(checklistTitle)
        findViewById<View>(R.id.foundation_checklist_back).apply {
            visibility = if (isSettingsMode) View.VISIBLE else View.GONE
            setOnClickListener { finish() }
        }
        findViewById<Button>(R.id.foundation_checklist_exit).apply {
            visibility = if (isSettingsMode) View.GONE else View.VISIBLE
            setOnClickListener { finishAffinity() }
        }
        val root = findViewById<View>(R.id.foundation_checklist_root)
        val padding = root.paddingLeft
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val safe = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            view.setPadding(padding + safe.left, padding + safe.top, padding + safe.right, padding + safe.bottom)
            insets
        }
        ViewCompat.requestApplyInsets(root)
        continueButton = findViewById(R.id.foundation_checklist_continue)
        // 显式提供禁用态颜色，深浅主题下都能读清剩余项目提示。
        val enabledStates = arrayOf(intArrayOf(android.R.attr.state_enabled), intArrayOf())
        continueButton.backgroundTintList = ColorStateList(enabledStates, intArrayOf(
            ContextCompat.getColor(this, R.color.foundation_checklist_primary),
            ContextCompat.getColor(this, R.color.foundation_checklist_disabled),
        ))
        continueButton.setTextColor(ColorStateList(enabledStates, intArrayOf(
            ContextCompat.getColor(this, R.color.foundation_checklist_on_primary),
            ContextCompat.getColor(this, R.color.foundation_checklist_disabled_text),
        )))
        overview = OverviewAdapter(isSettingsMode)
        adapter = RequirementAdapter(requirements, ::request, ::confirm)
        findViewById<RecyclerView>(R.id.foundation_checklist_list).apply {
            layoutManager = LinearLayoutManager(this@PermissionChecklistActivity)
            adapter = ConcatAdapter(overview, this@PermissionChecklistActivity.adapter)
            itemAnimator = null
        }
        continueButton.setOnClickListener {
            if (isSettingsMode) {
                // 返回后由宿主业务页复查必需权限，不在设置页重建任务或启动服务。
                onRequirementsComplete()
                return@setOnClickListener
            }
            // 点击时重新查询，不相信界面缓存或首次引导完成标志。
            refreshChecklist()
            continueOrConfirm()
        }
        findViewById<Button>(R.id.foundation_checklist_diagnostics).apply {
            if (showDiagnostics) setOnClickListener { openDiagnostics() }
            else visibility = View.GONE
        }
    }

    override fun onResume() {
        super.onResume()
        refreshChecklist()
    }

    override fun onDestroy() {
        dialog?.dismiss()
        super.onDestroy()
    }

    private fun refreshChecklist() {
        if (!::adapter.isInitialized) return
        val states = requirements.map { PermissionChecklist.state(this, it) }
        adapter.update(states)
        val required = requirements.indices.filter { requirements[it].required }
        val completed = required.count { states[it].complete }
        val ready = ChecklistPolicy.canContinue(requirements.indices.map {
            requirements[it].required to states[it]
        })
        overview.update(completed, required.size, ready)
        if (isSettingsMode) {
            continueButton.isEnabled = true
            continueButton.setText(R.string.foundation_checklist_done)
            return
        }
        val canOffer = ChecklistPolicy.canOfferContinue(requirements.indices.map {
            requirements[it].required to states[it]
        })
        continueButton.isEnabled = canOffer
        continueButton.text = when {
            ready -> getString(R.string.foundation_checklist_start)
            canOffer -> getString(R.string.foundation_checklist_continue_pending)
            else -> getString(R.string.foundation_checklist_remaining,
                required.count { states[it] == ChecklistState.DENIED })
        }
    }

    private fun continueOrConfirm() {
        val states = requirements.map { PermissionChecklist.state(this, it) }
        if (!ChecklistPolicy.canOfferContinue(requirements.indices.map {
                requirements[it].required to states[it]
            })) {
            refreshChecklist()
            return
        }
        val pending = requirements.filterIndexed { index, item ->
            item.required && states[index] == ChecklistState.UNKNOWN
        }
        if (pending.isEmpty()) {
            onRequirementsComplete()
            return
        }
        dialog?.dismiss()
        dialog = AlertDialog.Builder(this)
            .setTitle(R.string.foundation_checklist_pending_title)
            .setMessage(getString(R.string.foundation_checklist_pending_message,
                pending.joinToString("\n") { "• ${it.title}" }))
            .setNegativeButton(R.string.foundation_checklist_back_to_settings, null)
            .setPositiveButton(R.string.foundation_checklist_defer_continue) { _, _ ->
                // 只处理本次弹窗列出的项目；状态变化或新出现的未知项目需重新核验。
                pending.forEach { PermissionChecklist.defer(this, it) }
                refreshChecklist()
                if (PermissionChecklist.ready(this, requirements)) onRequirementsComplete()
                else continueOrConfirm()
            }.show()
    }

    private fun request(item: PermissionRequirement) {
        val runtime = PermissionChecklist.runtimePermission(item)
        if (runtime != null && ContextCompat.checkSelfPermission(this, runtime) != PackageManager.PERMISSION_GRANTED &&
            (!PermissionChecklist.wasAsked(this, runtime) || shouldShowRequestPermissionRationale(runtime))) {
            PermissionChecklist.markAsked(this, runtime)
            val additional = (item.access as? PermissionAccess.Runtime)?.additionalPermissions.orEmpty()
            permissionLauncher.launch((listOf(runtime) + additional).toTypedArray())
            return
        }
        // 设置页的查看操作不撤销已有确认；系统可检测的明确拒绝仍由 state() 清理。
        if (!isSettingsMode) PermissionChecklist.confirm(this, item, false)
        val opened = when (val access = item.access) {
            is PermissionAccess.Background -> BackgroundPermissions.openSettings(this, access.permission)
            is PermissionAccess.Runtime -> runCatching {
                startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
                true
            }.getOrDefault(false)
        }
        if (!opened) Toast.makeText(this, R.string.foundation_checklist_open_failed, Toast.LENGTH_LONG).show()
        refreshChecklist()
    }

    private fun confirm(item: PermissionRequirement) {
        if (PermissionChecklist.state(this, item) !in setOf(ChecklistState.UNKNOWN, ChecklistState.DEFERRED)) return
        dialog?.dismiss()
        dialog = AlertDialog.Builder(this)
            .setTitle(item.title)
            .setMessage(R.string.foundation_checklist_confirm_message)
            .setNegativeButton(R.string.foundation_checklist_cancel, null)
            .setPositiveButton(R.string.foundation_checklist_confirm) { _, _ ->
                // 私有接口可能在设置返回后恢复；明确拒绝时不允许人工覆盖。
                if (PermissionChecklist.state(this, item) in setOf(ChecklistState.UNKNOWN, ChecklistState.DEFERRED)) {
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
    private val pendingAnimations = mutableSetOf<String>()

    fun update(newStates: List<ChecklistState>) {
        val oldStates = states
        items.indices.forEach { index ->
            if (oldStates.getOrNull(index)?.complete == false &&
                newStates[index] in setOf(ChecklistState.GRANTED, ChecklistState.CONFIRMED)) {
                pendingAnimations.add(items[index].id)
            }
            if (!newStates[index].complete) pendingAnimations.remove(items[index].id)
        }
        states = newStates
        items.indices.forEach { index ->
            if (oldStates.getOrNull(index) != newStates[index]) notifyItemChanged(index)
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
        holder.title.text = item.title
        holder.required.setText(if (item.required) R.string.foundation_checklist_required
            else R.string.foundation_checklist_optional)
        holder.description.text = item.description
        holder.marker.animate().cancel()
        holder.marker.alpha = 1f
        holder.marker.scaleX = 1f
        holder.marker.scaleY = 1f
        holder.state.setText(when (state) {
            ChecklistState.GRANTED -> R.string.foundation_checklist_granted
            ChecklistState.CONFIRMED -> R.string.foundation_checklist_confirmed
            ChecklistState.DEFERRED -> R.string.foundation_checklist_deferred
            ChecklistState.NOT_APPLICABLE -> R.string.foundation_checklist_not_applicable
            ChecklistState.DENIED -> R.string.foundation_checklist_denied
            ChecklistState.UNKNOWN -> R.string.foundation_checklist_unknown
        })
        // 人工确认使用琥珀色，不能在视觉上冒充系统自动检测通过。
        val (foreground, soft, border) = when (state) {
            ChecklistState.GRANTED -> Triple(R.color.foundation_checklist_success,
                R.color.foundation_checklist_success_soft, R.color.foundation_checklist_success_border)
            ChecklistState.CONFIRMED, ChecklistState.UNKNOWN, ChecklistState.DEFERRED -> Triple(R.color.foundation_checklist_manual,
                R.color.foundation_checklist_manual_soft, R.color.foundation_checklist_manual_border)
            ChecklistState.NOT_APPLICABLE -> Triple(R.color.foundation_checklist_muted,
                R.color.foundation_checklist_background, R.color.foundation_checklist_border)
            ChecklistState.DENIED -> Triple(R.color.foundation_checklist_primary,
                R.color.foundation_checklist_primary_soft, R.color.foundation_checklist_border)
        }
        holder.card.strokeColor = ContextCompat.getColor(context, border)
        holder.marker.text = if (state == ChecklistState.GRANTED || state == ChecklistState.CONFIRMED)
            context.getString(R.string.foundation_checklist_checkmark)
            else context.getString(R.string.foundation_checklist_step, position + 1)
        holder.marker.setTextColor(ContextCompat.getColor(context, foreground))
        holder.marker.background = roundedBackground(context, soft, 14f)
        holder.state.setTextColor(ContextCompat.getColor(context, foreground))
        holder.state.background = roundedBackground(context, soft, 8f)
        holder.action.visibility = if (state == ChecklistState.NOT_APPLICABLE) View.GONE else View.VISIBLE
        holder.action.setText(if (state.complete) R.string.foundation_checklist_settings else R.string.foundation_checklist_open)
        holder.action.setOnClickListener { request(item) }
        // 无法核验时始终提供人工确认入口，避免设置页打不开或用户自行设置后无法继续。
        holder.confirm.visibility = if (state in setOf(ChecklistState.UNKNOWN, ChecklistState.DEFERRED)) View.VISIBLE else View.GONE
        holder.confirm.setOnClickListener { confirm(item) }
        if (pendingAnimations.remove(item.id)) {
            holder.marker.alpha = 0f
            holder.marker.scaleX = .85f
            holder.marker.scaleY = .85f
            holder.marker.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(260).start()
        }
    }
    override fun onViewRecycled(holder: Holder) {
        holder.marker.animate().cancel()
        super.onViewRecycled(holder)
    }
    class Holder(view: View) : RecyclerView.ViewHolder(view) {
        val card: MaterialCardView = view.findViewById(R.id.foundation_requirement_card)
        val marker: TextView = view.findViewById(R.id.foundation_requirement_marker)
        val title: TextView = view.findViewById(R.id.foundation_requirement_title)
        val required: TextView = view.findViewById(R.id.foundation_requirement_required)
        val description: TextView = view.findViewById(R.id.foundation_requirement_description)
        val state: TextView = view.findViewById(R.id.foundation_requirement_state)
        val action: Button = view.findViewById(R.id.foundation_requirement_action)
        val confirm: Button = view.findViewById(R.id.foundation_requirement_confirm)
    }
}


/** 放在 RecyclerView 内部，大字体和横屏时概览可以滚出屏幕。 */
private class OverviewAdapter(private val isSettingsMode: Boolean) : RecyclerView.Adapter<OverviewAdapter.Holder>() {
    private var summary = Triple(0, 0, false)

    fun update(completed: Int, total: Int, ready: Boolean) {
        val next = Triple(completed, total, ready)
        if (next != summary) {
            summary = next
            notifyItemChanged(0)
        }
    }

    override fun getItemCount() = 1
    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = Holder(
        LayoutInflater.from(parent.context).inflate(R.layout.foundation_item_permission_overview, parent, false),
    )
    override fun onBindViewHolder(holder: Holder, position: Int) {
        val (completed, total, ready) = summary
        val context = holder.itemView.context
        holder.heading.setText(if (isSettingsMode) R.string.foundation_checklist_settings_heading
            else R.string.foundation_checklist_heading)
        holder.intro.setText(if (isSettingsMode) R.string.foundation_checklist_settings_intro
            else R.string.foundation_checklist_intro)
        holder.summary.text = if (ready) context.getString(if (isSettingsMode)
            R.string.foundation_checklist_settings_ready else R.string.foundation_checklist_ready)
            else context.getString(R.string.foundation_checklist_progress, completed, total)
        holder.indicator.setProgressCompat(if (total == 0) 100 else completed * 100 / total, true)
    }
    class Holder(view: View) : RecyclerView.ViewHolder(view) {
        val heading: TextView = view.findViewById(R.id.foundation_checklist_heading)
        val intro: TextView = view.findViewById(R.id.foundation_checklist_intro)
        val summary: TextView = view.findViewById(R.id.foundation_checklist_progress)
        val indicator: LinearProgressIndicator = view.findViewById(R.id.foundation_checklist_progress_bar)
    }
}

private fun roundedBackground(context: Context, color: Int, radiusDp: Float) = GradientDrawable().apply {
    shape = GradientDrawable.RECTANGLE
    cornerRadius = radiusDp * context.resources.displayMetrics.density
    setColor(ContextCompat.getColor(context, color))
}

