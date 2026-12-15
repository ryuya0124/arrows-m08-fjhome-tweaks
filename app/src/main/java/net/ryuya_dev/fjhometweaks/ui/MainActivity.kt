package net.ryuya_dev.fjhometweaks.ui

import android.content.Intent
import android.content.SharedPreferences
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
import io.github.libxposed.service.XposedService
import net.ryuya_dev.fjhometweaks.BuildConfig
import net.ryuya_dev.fjhometweaks.R
import net.ryuya_dev.fjhometweaks.config.TweakDescriptor
import net.ryuya_dev.fjhometweaks.config.TweakRegistry
import net.ryuya_dev.fjhometweaks.config.TweaksConfig
import net.ryuya_dev.fjhometweaks.guard.CrashGuard
import net.ryuya_dev.fjhometweaks.guard.GuardStatusStore

/**
 * FjHome Tweaks のメイン設定画面。
 * Vector 接続・FjHome フック状態・クラッシュ保護＆DexKit 解析状態の表示と、
 * 各ランチャー拡張機能の個別 ON/OFF を提供する（ホットリロードは更新時に自動発動）。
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

    private var staleTargets = emptySet<Pair<Int, Long>>()
    private val serviceListener = VectorServiceHolder.Listener { renderServiceState(it) }
    private val guardListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == GuardStatusStore.KEY_UPDATED_AT) {
            val prefs = runCatching {
                VectorServiceHolder.getService()?.getRemotePreferences(TweaksConfig.PREFS_GROUP)
            }.getOrNull()
            renderCrashGuardCard(prefs)
        }
    }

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
        applyEdgeToEdgeInsets()

        findViewById<MaterialButton>(R.id.btn_open_fjhome_info).setOnClickListener {
            openFjHomeAppInfo()
        }
        findViewById<MaterialButton>(R.id.btn_refresh_status).setOnClickListener {
            val service = VectorServiceHolder.getService()
            VectorServiceHolder.triggerAutoHotReloadIfStale(service, force = true)
            renderServiceState(service)
        }
        resetGuardButton.setOnClickListener { resetCrashGuard() }

        buildTweakCards()
        footerInfoView.text =
            getString(
                R.string.footer_info_format,
                BuildConfig.VERSION_NAME,
                TweaksConfig.scopePackages.joinToString(", "),
            )
    }

    override fun onStart() {
        super.onStart()
        GuardStatusStore.preferences(this).registerOnSharedPreferenceChangeListener(guardListener)
        VectorServiceHolder.addListener(serviceListener)
    }

    override fun onStop() {
        GuardStatusStore.preferences(this).unregisterOnSharedPreferenceChangeListener(guardListener)
        VectorServiceHolder.removeListener(serviceListener)
        staleTargets = emptySet()
        super.onStop()
    }

    /** Edge-to-Edge 表示時のシステムバー余白を適用する。 */
    private fun applyEdgeToEdgeInsets() {
        val scrollView = findViewById<View>(R.id.scroll_content)
        val appBar = findViewById<View>(R.id.app_bar)
        fun View.basePadding() = Rect(paddingLeft, paddingTop, paddingRight, paddingBottom)
        val baseScroll = scrollView.basePadding()
        val baseBar = appBar.basePadding()

        ViewCompat.setOnApplyWindowInsetsListener(rootContainer) { _, windowInsets ->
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

            tweaksContainer.addView(categoryView)
        }
    }

    /** Vector 接続状態・FjHome フック状態・クラッシュ保護状態・各トグル状態を画面へ反映する。 */
    private fun renderServiceState(service: XposedService?) {
        var remotePrefs: SharedPreferences? = null

        if (service == null) {
            staleTargets = emptySet()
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
                    service.frameworkName,
                    service.frameworkVersion,
                )

            val scope = runCatching { service.scope }.getOrNull().orEmpty()
            val inScope = scope.containsAll(TweaksConfig.requiredScopePackages)
            statusDetailView.text =
                getString(
                    if (inScope) R.string.status_connected_in_scope
                    else R.string.status_connected_no_scope,
                    service.apiVersion,
                )

            val targets = runCatching { service.runningTargets }.getOrNull()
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
            if (targets != null) {
                // 代表に選ばれなかった旧プロセスも拾い、失敗通知での再描画からは再送しない。
                val stale = targets.filter { it.state == HookedTarget.State.STALE }
                    .mapTo(mutableSetOf()) { it.pid to it.loadedVersionCode }
                val newlyStale = stale.any { it !in staleTargets }
                staleTargets = stale
                if (newlyStale) VectorServiceHolder.triggerAutoHotReloadIfStale(service)
            }

            remotePrefs =
                runCatching { service.getRemotePreferences(TweaksConfig.PREFS_GROUP) }
                    .onFailure {
                        Snackbar.make(
                                rootContainer,
                                R.string.error_remote_prefs_unavailable,
                                Snackbar.LENGTH_LONG,
                            )
                            .show()
                    }
                    .getOrNull()
        }

        renderCrashGuardCard(remotePrefs)
        setSwitchesState(remotePrefs)
    }

    /** クラッシュガードと DexKit 解決状態のカードを描画する。 */
    private fun renderCrashGuardCard(remotePrefs: SharedPreferences?) {
        val currentResetEpoch =
            runCatching {
                    remotePrefs?.getLong(TweaksConfig.KEY_CRASH_GUARD_RESET_EPOCH, 0L) ?: 0L
                }
                .getOrDefault(0L)

        val snapshot = GuardStatusStore.readSnapshot(this)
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
            guardTitleView.setText(R.string.guard_blocked_title)
            guardDetailView.text =
                getString(R.string.guard_blocked_detail, snapshot.strikes, CrashGuard.MAX_STRIKES)
            dexStatusView.setText(R.string.dex_status_safe_mode)
            resetGuardButton.visibility = View.VISIBLE
            resetGuardButton.isEnabled = remotePrefs != null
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
            resetGuardButton.isEnabled = remotePrefs != null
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
        val service = VectorServiceHolder.getService() ?: return
        runCatching {
                val remotePrefs = service.getRemotePreferences(TweaksConfig.PREFS_GROUP)
                val key = TweaksConfig.KEY_CRASH_GUARD_RESET_EPOCH
                val currentResetEpoch = remotePrefs.getLong(key, 0L)
                val nextEpoch = maxOf(System.currentTimeMillis(), Math.addExact(currentResetEpoch, 1L))
                check(remotePrefs.edit().putLong(key, nextEpoch).commit())
                check(GuardStatusStore.clearAll(this))
                renderCrashGuardCard(remotePrefs)
                Snackbar.make(rootContainer, R.string.snackbar_guard_reset, Snackbar.LENGTH_LONG)
                    .show()
            }
            .onFailure {
                Snackbar.make(rootContainer, R.string.error_save_failed, Snackbar.LENGTH_LONG)
                    .show()
                renderServiceState(VectorServiceHolder.getService())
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
    private fun setSwitchesState(remotePrefs: SharedPreferences?) {
        isBindingUi = true
        try {
            val editable = remotePrefs != null
            for ((key, toggle) in tweakSwitches) {
                val defaultEnabled = descriptorByKey[key]?.defaultEnabled ?: false
                toggle.isEnabled = editable
                toggle.isChecked =
                    if (editable) remotePrefs.getBoolean(key, defaultEnabled) else defaultEnabled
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
        val service = VectorServiceHolder.getService()
        if (service == null) {
            renderServiceState(null)
            return
        }
        runCatching {
                val remotePrefs = service.getRemotePreferences(TweaksConfig.PREFS_GROUP)
                check(remotePrefs.edit().putBoolean(descriptor.prefKey, enabled).commit())
                updateParallelSwitch(editable = true)
                val messageResId =
                    if (descriptor.liveApply) R.string.snackbar_applied_live
                    else R.string.snackbar_applied_restart_needed
                Snackbar.make(rootContainer, messageResId, Snackbar.LENGTH_SHORT).show()
            }
            .onFailure {
                Snackbar.make(rootContainer, R.string.error_save_failed, Snackbar.LENGTH_LONG)
                    .show()
                renderServiceState(VectorServiceHolder.getService())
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
