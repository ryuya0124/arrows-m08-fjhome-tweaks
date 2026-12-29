package net.ryuya_dev.fjhometweaks.ui

import android.content.Intent
import android.graphics.Rect
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.LayoutInflater
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.color.MaterialColors
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.snackbar.Snackbar
import io.github.libxposed.service.HookedTarget
import net.ryuya_dev.fjhometweaks.BuildConfig
import net.ryuya_dev.fjhometweaks.R
import net.ryuya_dev.fjhometweaks.config.TweakDescriptor
import net.ryuya_dev.fjhometweaks.config.TweakRegistry
import net.ryuya_dev.fjhometweaks.config.TweaksConfig
import net.ryuya_dev.fjhometweaks.guard.CrashGuard
import net.ryuya_dev.fjhometweaks.guard.GuardStatusStore
import net.ryuya_dev.fjhometweaks.guard.VectorSafetyState

/**
 * FjHome Tweaks のメイン設定画面。
 * Vector 接続・FjHome フック状態・クラッシュ保護＆DexKit 解析状態の表示と、
 * 各ランチャー拡張機能の個別 ON/OFF を提供する（ホットリロードは検査成功後のみ）。
 */
class MainActivity : AppCompatActivity() {
    private lateinit var rootContainer: View
    private lateinit var statusCard: MaterialCardView
    private lateinit var statusTitleView: TextView
    private lateinit var statusDetailView: TextView
    private lateinit var targetStatusView: TextView

    private lateinit var guardCard: MaterialCardView
    private lateinit var guardTitleView: TextView
    private lateinit var guardDetailView: TextView
    private lateinit var dexStatusView: TextView
    private lateinit var resetGuardButton: MaterialButton

    private lateinit var tweaksContainer: LinearLayout
    private lateinit var footerInfoView: TextView

    private val tweakSwitches = LinkedHashMap<String, MaterialSwitch>()
    private val descriptorByKey = LinkedHashMap<String, TweakDescriptor>()

    private var isBindingUi = false

    private var preferences: Map<String, *>? = null
    private var editable = false
    private val serviceListener = VectorServiceHolder.Listener(::renderServiceState)
    private val guardListener: () -> Unit = ::renderCrashGuardCard

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        rootContainer = findViewById(R.id.root_container)
        val toolbar = findViewById<MaterialToolbar>(R.id.toolbar)
        statusCard = findViewById(R.id.status_card)
        statusTitleView = findViewById(R.id.status_title)
        statusDetailView = findViewById(R.id.status_detail)
        targetStatusView = findViewById(R.id.target_status)

        guardCard = findViewById(R.id.guard_card)
        guardTitleView = findViewById(R.id.guard_title)
        guardDetailView = findViewById(R.id.guard_detail)
        dexStatusView = findViewById(R.id.dex_status)
        resetGuardButton = findViewById(R.id.btn_reset_crash_guard)

        tweaksContainer = findViewById(R.id.tweaks_container)
        footerInfoView = findViewById(R.id.footer_info)

        setSupportActionBar(toolbar)
        rootContainer.applyEdgeToEdgeInsets()

        findViewById<MaterialButton>(R.id.btn_open_fjhome_info).setOnClickListener {
            openFjHomeAppInfo()
        }
        findViewById<MaterialButton>(R.id.btn_refresh_status).setOnClickListener {
            VectorServiceHolder.triggerAutoHotReloadIfStale(force = true)
        }
        resetGuardButton.setOnClickListener { resetCrashGuard() }
        findViewById<MaterialButton>(R.id.btn_open_source_licenses).setOnClickListener {
            startActivity(Intent(this, LicensesActivity::class.java))
        }

        buildTweakCards()
        renderServiceState(null, null)
        footerInfoView.text =
            getString(
                R.string.footer_info_format,
                BuildConfig.VERSION_NAME,
                TweaksConfig.scopePackages.joinToString(", "),
            )
    }

    override fun onStart() {
        super.onStart()
        GuardStatusStore.observe(this, guardListener)
        VectorServiceHolder.attach(this, serviceListener)
    }

    override fun onStop() {
        GuardStatusStore.removeListener(guardListener)
        VectorServiceHolder.detach(serviceListener)
        super.onStop()
    }

    /** [TweakRegistry] からカテゴリ別の機能トグルカードを動的生成する。 */
    private fun buildTweakCards() {
        tweaksContainer.removeAllViews()
        tweakSwitches.clear()
        descriptorByKey.clear()

        val grouped = TweakRegistry.all.groupBy { it.categoryResId }
        val inflater = LayoutInflater.from(this)

        for ((categoryResId, descriptors) in grouped) {
            val categoryView =
                inflater.inflate(R.layout.item_tweak_category, tweaksContainer, false)
            categoryView.findViewById<TextView>(R.id.category_title).setText(categoryResId)
            val itemsHolder = categoryView.findViewById<LinearLayout>(R.id.category_items_holder)

            descriptors.forEachIndexed { index, descriptor ->
                descriptorByKey[descriptor.prefKey] = descriptor
                val rowView = inflater.inflate(R.layout.item_tweak_row, itemsHolder, false)
                rowView.findViewById<TextView>(R.id.tweak_title).setText(descriptor.titleResId)
                rowView.findViewById<TextView>(R.id.tweak_summary).setText(descriptor.summaryResId)
                rowView.findViewById<TextView>(R.id.tweak_badge).setText(
                    if (descriptor.liveApply) R.string.badge_live_apply
                    else R.string.badge_requires_restart,
                )
                rowView.findViewById<View>(R.id.row_divider).visibility =
                    if (index < descriptors.lastIndex) View.VISIBLE else View.GONE

                val toggleSwitch = rowView.findViewById<MaterialSwitch>(R.id.tweak_switch)
                toggleSwitch.setOnCheckedChangeListener { _, isChecked ->
                    if (!isBindingUi) {
                        persistTweakState(descriptor, isChecked)
                    }
                }
                rowView.setOnClickListener {
                    if (toggleSwitch.isEnabled) toggleSwitch.toggle()
                }

                itemsHolder.addView(rowView)
                tweakSwitches[descriptor.prefKey] = toggleSwitch
            }

            if (categoryResId == R.string.category_animation) {
                val details = inflater.inflate(R.layout.animation_settings_button, itemsHolder, false)
                details.setOnClickListener {
                    startActivity(Intent(this, AnimationSettingsActivity::class.java))
                }
                itemsHolder.addView(details)
            }
            tweaksContainer.addView(categoryView)
        }
    }

    /** Vector 接続状態・FjHome フック状態・クラッシュ保護状態・各トグル状態を画面へ反映する。 */
    private fun renderServiceState(service: VectorServiceHolder.Snapshot?, result: VectorDiagnostics.Result?) {
        val unsafe = result?.state?.allowsOperations == false
        val checking = result == null
        val diagnostic = findViewById<TextView>(R.id.vector_diagnostic)
        val message = when (result?.state) {
            VectorSafetyState.HEALTHY -> result.report?.let { getString(R.string.vector_healthy, it.descriptor) }
            null -> getString(R.string.vector_checking)
            VectorSafetyState.ROOT_UNAVAILABLE -> null
            VectorSafetyState.CONTAMINATED -> getString(R.string.vector_contaminated)
            VectorSafetyState.RESTARTED -> getString(R.string.vector_restarted)
            VectorSafetyState.UNKNOWN -> getString(R.string.vector_unknown)
        }
        diagnostic.visibility = if (message == null) View.GONE else View.VISIBLE
        diagnostic.text = message
        diagnostic.setBackgroundColor(if (unsafe) 0xffb00020.toInt() else android.graphics.Color.TRANSPARENT)
        if (checking && statusTitleView.text.isNullOrEmpty()) {
            applyCardColors(
                statusCard,
                com.google.android.material.R.attr.colorSurfaceContainerHigh,
                com.google.android.material.R.attr.colorOnSurface,
                statusTitleView,
                statusDetailView,
                targetStatusView,
            )
            statusTitleView.setText(R.string.app_name)
            statusDetailView.setText(R.string.target_status_unknown)
            targetStatusView.visibility = View.GONE
        }
        diagnostic.setTextColor(when {
            unsafe -> android.graphics.Color.WHITE
            checking -> statusTitleView.currentTextColor
            service == null -> MaterialColors.getColor(statusCard, com.google.android.material.R.attr.colorOnErrorContainer)
            else -> MaterialColors.getColor(statusCard, com.google.android.material.R.attr.colorOnPrimaryContainer)
        })
        val canRetry = result?.state?.requiresReboot == false
        findViewById<View>(R.id.btn_refresh_status).isEnabled = canRetry
        findViewById<View>(R.id.btn_open_fjhome_info).isEnabled = canRetry
        editable = result?.state?.allowsOperations == true && service?.preferences != null
        if (!checking) {
            if (service == null) preferences = null
            else if (service.preferences != null) preferences = service.preferences
        }
        renderCrashGuardCard()
        setSwitchesState()
        if (checking) return
        targetStatusView.visibility = View.VISIBLE
        if (service == null) {
            applyCardColors(
                statusCard,
                com.google.android.material.R.attr.colorErrorContainer,
                com.google.android.material.R.attr.colorOnErrorContainer,
                statusTitleView,
                statusDetailView,
                targetStatusView,
            )
            statusTitleView.setText(R.string.status_disconnected_title)
            statusDetailView.setText(R.string.status_disconnected_detail)
            targetStatusView.setText(R.string.target_status_unknown)
        } else {
            applyCardColors(
                statusCard,
                com.google.android.material.R.attr.colorPrimaryContainer,
                com.google.android.material.R.attr.colorOnPrimaryContainer,
                statusTitleView,
                statusDetailView,
                targetStatusView,
            )

            statusTitleView.text =
                getString(
                    R.string.status_connected_title,
                    service.framework,
                    service.version,
                )

            val scope = service.scope
            val inScope = scope.containsAll(TweaksConfig.requiredScopePackages)
            statusDetailView.text =
                getString(
                    if (inScope) R.string.status_connected_in_scope
                    else R.string.status_connected_no_scope,
                    service.api,
                )

            val targets = service.targets
            targetStatusView.text =
                if (targets == null) {
                    getString(R.string.target_status_unknown)
                } else {
                    fun representative(packageName: String) = targets
                        .filter { it.processName.substringBefore(':') == packageName }
                        .maxByOrNull {
                            when (it.state) {
                                HookedTarget.State.UP_TO_DATE -> 3
                                HookedTarget.State.RELOADING -> 2
                                HookedTarget.State.STALE -> 1
                                else -> 0
                            }
                        }
                    val wallpaper = representative(TweaksConfig.MPW_PACKAGE)
                    listOfNotNull(
                        formatTargetStatus("FjHome", representative(TweaksConfig.TARGET_PACKAGE)),
                        formatTargetStatus("SystemUI", representative(TweaksConfig.SYSTEMUI_PACKAGE)),
                        if (wallpaper != null || TweaksConfig.MPW_PACKAGE in scope)
                            formatTargetStatus("MultiplePictureWallpaper", wallpaper)
                        else null,
                    ).joinToString("\n")
                }
        }
    }

    /** クラッシュガードと DexKit 解決状態のカードを描画する。 */
    private fun renderCrashGuardCard() {
        val currentResetEpoch = preferences?.get(TweaksConfig.KEY_CRASH_GUARD_RESET_EPOCH) as? Long ?: 0L
        val snapshot = GuardStatusStore.readSnapshot()
        val hasCurrentReport = snapshot.hasReport && snapshot.moduleVersion == BuildConfig.VERSION_CODE
        val activeBlocked =
            snapshot.isActiveBlocked(BuildConfig.VERSION_CODE, currentResetEpoch)

        if (activeBlocked) {
            applyCardColors(
                guardCard,
                com.google.android.material.R.attr.colorErrorContainer,
                com.google.android.material.R.attr.colorOnErrorContainer,
                guardTitleView,
                guardDetailView,
                dexStatusView,
            )
            if (snapshot.resolverSource == GuardStatusStore.SOURCE_UNAVAILABLE) {
                guardTitleView.setText(R.string.guard_unavailable_title)
                guardDetailView.setText(R.string.guard_unavailable_detail)
                dexStatusView.setText(R.string.dex_status_standby)
                resetGuardButton.visibility = View.GONE
                return
            }
            guardTitleView.setText(R.string.guard_blocked_title)
            guardDetailView.text =
                getString(R.string.guard_blocked_detail, snapshot.strikes, CrashGuard.MAX_STRIKES)
            dexStatusView.setText(R.string.dex_status_safe_mode)
            resetGuardButton.visibility = View.VISIBLE
            resetGuardButton.isEnabled = editable
        } else {
            applyCardColors(
                guardCard,
                com.google.android.material.R.attr.colorSurfaceContainerHigh,
                com.google.android.material.R.attr.colorOnSurface,
                guardTitleView,
                guardDetailView,
                dexStatusView,
            )
            guardTitleView.setText(R.string.guard_healthy_title)
            guardDetailView.text =
                if (hasCurrentReport) {
                    getString(
                        R.string.guard_healthy_detail_reported,
                        snapshot.strikes,
                        CrashGuard.MAX_STRIKES,
                    )
                } else {
                    getString(R.string.guard_healthy_detail_standby, CrashGuard.MAX_STRIKES)
                }
            dexStatusView.text = formatResolverSource(if (hasCurrentReport) snapshot.resolverSource else "")
            val showReset = hasCurrentReport && snapshot.strikes > 0
            resetGuardButton.visibility = if (showReset) View.VISIBLE else View.GONE
            resetGuardButton.isEnabled = editable
        }
    }

    /** DexKit の解決ソースをユーザー向け文字列へ変換する。 */
    private fun formatResolverSource(source: String): String =
        when (source) {
            "dexkit_cache" -> getString(R.string.dex_status_cache)
            "dexkit_scan" -> getString(R.string.dex_status_scan)
            "reflection_fallback" -> getString(R.string.dex_status_fallback)
            else -> getString(R.string.dex_status_standby)
        }

    /** クラッシュガードを手動解除し、次回起動時にフックを再開させる。 */
    private fun resetCrashGuard() {
        if (!editable) return
        val app = applicationContext
        VectorServiceHolder.edit(
            changes = { saved ->
                val key = TweaksConfig.KEY_CRASH_GUARD_RESET_EPOCH
                val nextEpoch = maxOf(System.currentTimeMillis(), Math.addExact(saved[key] as? Long ?: 0L, 1L))
                mapOf(key to nextEpoch)
            },
            afterCommit = { GuardStatusStore.clearAll(app) },
            finishAfterDetach = true,
        ) { success ->
            val message = if (success) R.string.snackbar_guard_reset else R.string.error_save_failed
            if (!isFinishing && !isDestroyed) {
                Snackbar.make(rootContainer, message, Snackbar.LENGTH_LONG).show()
            }
        }
    }

    private fun applyCardColors(
        card: MaterialCardView,
        containerAttr: Int,
        onContainerAttr: Int,
        vararg textViews: TextView,
    ) {
        val containerColor = MaterialColors.getColor(card, containerAttr)
        val onContainerColor = MaterialColors.getColor(card, onContainerAttr)
        card.setCardBackgroundColor(containerColor)
        textViews.forEach { it.setTextColor(onContainerColor) }
    }

    /** 対象プロセスのフック稼働状態を文字列化する。 */
    private fun formatTargetStatus(label: String, target: HookedTarget?): String {
        if (target == null) return getString(R.string.target_status_waiting_restart, label)
        return when (target.state) {
            HookedTarget.State.UP_TO_DATE -> getString(R.string.target_status_active, label, target.pid)
            HookedTarget.State.RELOADING -> getString(R.string.target_status_reloading, label, target.pid)
            HookedTarget.State.STALE -> getString(R.string.target_status_stale, label, target.pid)
            else -> getString(R.string.target_status_other, label, target.pid, target.state.toString())
        }
    }

    /** RemotePreferences から各スイッチの表示状態と操作可否を同期する。 */
    private fun setSwitchesState() {
        isBindingUi = true
        try {
            for ((key, toggle) in tweakSwitches) {
                val defaultEnabled = descriptorByKey[key]?.defaultEnabled ?: false
                toggle.isEnabled = editable
                toggle.isChecked =
                    preferences?.get(key) as? Boolean ?: defaultEnabled
            }
            updateParallelSwitch(editable)
        } finally {
            isBindingUi = false
        }
    }

    private fun updateParallelSwitch(editable: Boolean) {
        val restore = tweakSwitches[TweaksConfig.KEY_RESTORE_OPEN_ANIMATION]
        tweakSwitches[TweaksConfig.KEY_PARALLEL_LAUNCH_ANIMATION]?.isEnabled =
            editable && restore?.isChecked == true
    }

    /** トグル変更を RemotePreferences へ保存し、結果を通知する。 */
    private fun persistTweakState(descriptor: TweakDescriptor, enabled: Boolean) {
        if (!editable) {
            setSwitchesState()
            return
        }
        if (descriptor.prefKey == TweaksConfig.KEY_RESTORE_OPEN_ANIMATION) updateParallelSwitch(editable)
        VectorServiceHolder.edit(
            changes = { mapOf(descriptor.prefKey to enabled) },
            finishAfterDetach = true,
        ) { success ->
            val message = when {
                !success -> R.string.error_save_failed
                descriptor.liveApply -> R.string.snackbar_applied_live
                else -> R.string.snackbar_applied_restart_needed
            }
            if (!isFinishing && !isDestroyed) {
                Snackbar.make(rootContainer, message, Snackbar.LENGTH_SHORT).show()
            }
        }
    }

    /** arrowsホームのアプリ情報画面を開き、強制停止・再起動を補助する。 */
    private fun openFjHomeAppInfo() {
        val intent =
            Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.fromParts("package", TweaksConfig.TARGET_PACKAGE, null),
            )
        runCatching { startActivity(intent) }
            .onFailure {
                Snackbar.make(rootContainer, R.string.error_open_app_info, Snackbar.LENGTH_SHORT)
                    .show()
            }
    }
}

/** Edge-to-Edge 表示時のシステムバー余白を適用する。 */
internal fun View.applyEdgeToEdgeInsets() {
    val scrollView = findViewById<View>(R.id.scroll_content)
    val appBar = findViewById<View>(R.id.app_bar)
    fun View.basePadding() = Rect(paddingLeft, paddingTop, paddingRight, paddingBottom)
    val baseScroll = scrollView.basePadding()
    val baseBar = appBar.basePadding()

    ViewCompat.setOnApplyWindowInsetsListener(this) { _, windowInsets ->
        val insets = windowInsets.getInsets(
            WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
        )
        appBar.setPadding(
            baseBar.left + insets.left,
            baseBar.top + insets.top,
            baseBar.right + insets.right,
            baseBar.bottom,
        )
        scrollView.setPadding(
            baseScroll.left + insets.left,
            baseScroll.top,
            baseScroll.right + insets.right,
            baseScroll.bottom + insets.bottom,
        )
        windowInsets
    }
}
