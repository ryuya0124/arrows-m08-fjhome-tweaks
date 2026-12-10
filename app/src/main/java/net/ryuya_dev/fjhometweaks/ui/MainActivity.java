package net.ryuya_dev.fjhometweaks.ui;

import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Bundle;
import android.provider.Settings;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.activity.EdgeToEdge;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;

import com.google.android.material.appbar.MaterialToolbar;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.card.MaterialCardView;
import com.google.android.material.color.MaterialColors;
import com.google.android.material.materialswitch.MaterialSwitch;
import com.google.android.material.snackbar.Snackbar;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import io.github.libxposed.service.HookedTarget;
import io.github.libxposed.service.HotReloadResult;
import io.github.libxposed.service.XposedService;
import net.ryuya_dev.fjhometweaks.BuildConfig;
import net.ryuya_dev.fjhometweaks.R;
import net.ryuya_dev.fjhometweaks.config.TweakDescriptor;
import net.ryuya_dev.fjhometweaks.config.TweakRegistry;
import net.ryuya_dev.fjhometweaks.config.TweaksConfig;
import net.ryuya_dev.fjhometweaks.guard.CrashGuard;
import net.ryuya_dev.fjhometweaks.guard.GuardStatusStore;

/**
 * FjHome Tweaks のメイン設定画面。
 * Vector 接続・FjHome フック状態・ホットリロード実行・クラッシュ保護＆DexKit 解析状態の表示と、
 * 各ランチャー拡張機能の個別 ON/OFF を提供する。
 */
public final class MainActivity extends AppCompatActivity {

    private View rootContainer;
    private MaterialCardView statusCard;
    private TextView statusTitleView;
    private TextView statusDetailView;
    private TextView targetStatusView;
    private MaterialButton hotReloadButton;

    private MaterialCardView guardCard;
    private TextView guardTitleView;
    private TextView guardDetailView;
    private TextView dexStatusView;
    private MaterialButton resetGuardButton;

    private LinearLayout tweaksContainer;
    private TextView footerInfoView;

    private final Map<String, MaterialSwitch> tweakSwitches = new LinkedHashMap<>();
    private final Map<String, TweakDescriptor> descriptorByKey = new LinkedHashMap<>();

    private HookedTarget activeFjHomeTarget;
    private boolean isBindingUi;

    private final VectorServiceHolder.Listener serviceListener = this::renderServiceState;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        EdgeToEdge.enable(this);
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        rootContainer = findViewById(R.id.root_container);
        MaterialToolbar toolbar = findViewById(R.id.toolbar);
        statusCard = findViewById(R.id.status_card);
        statusTitleView = findViewById(R.id.status_title);
        statusDetailView = findViewById(R.id.status_detail);
        targetStatusView = findViewById(R.id.target_status);
        hotReloadButton = findViewById(R.id.btn_hot_reload);

        guardCard = findViewById(R.id.guard_card);
        guardTitleView = findViewById(R.id.guard_title);
        guardDetailView = findViewById(R.id.guard_detail);
        dexStatusView = findViewById(R.id.dex_status);
        resetGuardButton = findViewById(R.id.btn_reset_crash_guard);

        tweaksContainer = findViewById(R.id.tweaks_container);
        footerInfoView = findViewById(R.id.footer_info);

        MaterialButton openFjHomeSettingsButton = findViewById(R.id.btn_open_fjhome_info);
        MaterialButton refreshButton = findViewById(R.id.btn_refresh_status);

        setSupportActionBar(toolbar);
        applyEdgeToEdgeInsets();

        hotReloadButton.setOnClickListener(v -> triggerHotReload());
        openFjHomeSettingsButton.setOnClickListener(v -> openFjHomeAppInfo());
        refreshButton.setOnClickListener(v -> renderServiceState(VectorServiceHolder.getService()));
        resetGuardButton.setOnClickListener(v -> resetCrashGuard());

        buildTweakCards();
        footerInfoView.setText(getString(
                R.string.footer_info_format,
                BuildConfig.VERSION_NAME,
                TweaksConfig.TARGET_PACKAGE
        ));
    }

    @Override
    protected void onStart() {
        super.onStart();
        VectorServiceHolder.addListener(serviceListener);
    }

    @Override
    protected void onStop() {
        VectorServiceHolder.removeListener(serviceListener);
        super.onStop();
    }

    /** Edge-to-Edge 表示時のシステムバー余白を適用する。 */
    private void applyEdgeToEdgeInsets() {
        View scrollView = findViewById(R.id.scroll_content);
        View appBar = findViewById(R.id.app_bar);
        final int baseBottomPadding = scrollView.getPaddingBottom();

        ViewCompat.setOnApplyWindowInsetsListener(rootContainer, (view, windowInsets) -> {
            Insets systemBars = windowInsets.getInsets(WindowInsetsCompat.Type.systemBars());
            appBar.setPadding(systemBars.left, systemBars.top, systemBars.right, 0);
            scrollView.setPadding(
                    systemBars.left,
                    scrollView.getPaddingTop(),
                    systemBars.right,
                    baseBottomPadding + systemBars.bottom
            );
            return windowInsets;
        });
    }

    /** {@link TweakRegistry} からカテゴリ別の機能トグルカードを動的生成する。 */
    private void buildTweakCards() {
        tweaksContainer.removeAllViews();
        tweakSwitches.clear();
        descriptorByKey.clear();

        Map<Integer, List<TweakDescriptor>> grouped = new LinkedHashMap<>();
        for (TweakDescriptor descriptor : TweakRegistry.getAll()) {
            grouped.computeIfAbsent(descriptor.getCategoryResId(), k -> new ArrayList<>())
                    .add(descriptor);
            descriptorByKey.put(descriptor.getPrefKey(), descriptor);
        }

        LayoutInflater inflater = LayoutInflater.from(this);
        for (Map.Entry<Integer, List<TweakDescriptor>> entry : grouped.entrySet()) {
            View categoryView = inflater.inflate(R.layout.item_tweak_category, tweaksContainer, false);
            TextView categoryTitle = categoryView.findViewById(R.id.category_title);
            LinearLayout itemsHolder = categoryView.findViewById(R.id.category_items_holder);
            categoryTitle.setText(entry.getKey());

            List<TweakDescriptor> descriptors = entry.getValue();
            for (int i = 0; i < descriptors.size(); i++) {
                TweakDescriptor descriptor = descriptors.get(i);
                View rowView = inflater.inflate(R.layout.item_tweak_row, itemsHolder, false);
                TextView titleView = rowView.findViewById(R.id.tweak_title);
                TextView summaryView = rowView.findViewById(R.id.tweak_summary);
                TextView badgeView = rowView.findViewById(R.id.tweak_badge);
                MaterialSwitch toggleSwitch = rowView.findViewById(R.id.tweak_switch);
                View divider = rowView.findViewById(R.id.row_divider);

                titleView.setText(descriptor.getTitleResId());
                summaryView.setText(descriptor.getSummaryResId());
                badgeView.setText(descriptor.isLiveApply()
                        ? R.string.badge_live_apply
                        : R.string.badge_requires_restart);
                divider.setVisibility(i < descriptors.size() - 1 ? View.VISIBLE : View.GONE);

                toggleSwitch.setOnCheckedChangeListener((buttonView, isChecked) -> {
                    if (isBindingUi) {
                        return;
                    }
                    persistTweakState(descriptor, isChecked);
                });

                rowView.setOnClickListener(v -> {
                    if (toggleSwitch.isEnabled()) {
                        toggleSwitch.toggle();
                    }
                });

                itemsHolder.addView(rowView);
                tweakSwitches.put(descriptor.getPrefKey(), toggleSwitch);
            }

            tweaksContainer.addView(categoryView);
        }
    }

    /** Vector 接続状態・FjHome フック状態・クラッシュ保護状態・各トグル状態を画面へ反映する。 */
    private void renderServiceState(XposedService service) {
        SharedPreferences remotePrefs = null;
        activeFjHomeTarget = null;

        if (service == null) {
            applyCardColors(
                    statusCard,
                    com.google.android.material.R.attr.colorErrorContainer,
                    com.google.android.material.R.attr.colorOnErrorContainer,
                    statusTitleView,
                    statusDetailView,
                    targetStatusView
            );
            statusTitleView.setText(R.string.status_disconnected_title);
            statusDetailView.setText(R.string.status_disconnected_detail);
            targetStatusView.setText(R.string.target_status_unknown);
            hotReloadButton.setVisibility(View.GONE);
        } else {
            applyCardColors(
                    statusCard,
                    com.google.android.material.R.attr.colorPrimaryContainer,
                    com.google.android.material.R.attr.colorOnPrimaryContainer,
                    statusTitleView,
                    statusDetailView,
                    targetStatusView
            );

            statusTitleView.setText(getString(
                    R.string.status_connected_title,
                    service.getFrameworkName(),
                    service.getFrameworkVersion()
            ));

            boolean inScope = false;
            try {
                List<String> scope = service.getScope();
                inScope = scope != null && scope.contains(TweaksConfig.TARGET_PACKAGE);
            } catch (Throwable ignored) {
            }

            statusDetailView.setText(getString(
                    inScope ? R.string.status_connected_in_scope : R.string.status_connected_no_scope,
                    service.getApiVersion()
            ));

            activeFjHomeTarget = findFjHomeTarget(service);
            targetStatusView.setText(formatTargetStatus(activeFjHomeTarget));

            boolean canHotReload = activeFjHomeTarget != null;
            hotReloadButton.setVisibility(canHotReload ? View.VISIBLE : View.GONE);
            hotReloadButton.setEnabled(canHotReload);

            try {
                remotePrefs = service.getRemotePreferences(TweaksConfig.PREFS_GROUP);
            } catch (Throwable throwable) {
                Snackbar.make(
                        rootContainer,
                        R.string.error_remote_prefs_unavailable,
                        Snackbar.LENGTH_LONG
                ).show();
            }
        }

        renderCrashGuardCard(remotePrefs);
        setSwitchesState(remotePrefs);
    }

    /** 稼働中の FjHome プロセスに対して Vector API 102 ホットリロードを実行する。 */
    private void triggerHotReload() {
        XposedService service = VectorServiceHolder.getService();
        HookedTarget target = activeFjHomeTarget;
        if (service == null || target == null) {
            return;
        }
        hotReloadButton.setEnabled(false);
        try {
            service.hotReloadModule(target, new Bundle(), (reloadedTarget, result) -> runOnUiThread(() -> {
                hotReloadButton.setEnabled(true);
                HotReloadResult.Status status = result != null ? result.status() : HotReloadResult.Status.FAILED;
                if (status == HotReloadResult.Status.SUCCEEDED) {
                    Snackbar.make(rootContainer, R.string.snackbar_hot_reload_success, Snackbar.LENGTH_SHORT).show();
                    rootContainer.postDelayed(
                            () -> renderServiceState(VectorServiceHolder.getService()),
                            600L
                    );
                } else {
                    String detail = (result != null && result.message() != null && !result.message().isEmpty())
                            ? result.message()
                            : String.valueOf(status);
                    Snackbar.make(
                            rootContainer,
                            getString(R.string.snackbar_hot_reload_failed, detail),
                            Snackbar.LENGTH_LONG
                    ).show();
                }
            }));
        } catch (Throwable throwable) {
            hotReloadButton.setEnabled(true);
            Snackbar.make(
                    rootContainer,
                    getString(R.string.snackbar_hot_reload_failed, throwable.getMessage()),
                    Snackbar.LENGTH_LONG
            ).show();
        }
    }

    /** クラッシュガードと DexKit 解決状態のカードを描画する。 */
    private void renderCrashGuardCard(SharedPreferences remotePrefs) {
        long currentResetEpoch = 0L;
        if (remotePrefs != null) {
            try {
                currentResetEpoch = remotePrefs.getLong(TweaksConfig.KEY_CRASH_GUARD_RESET_EPOCH, 0L);
            } catch (Throwable ignored) {
            }
        }

        GuardStatusStore.Snapshot snapshot = GuardStatusStore.readSnapshot(this);
        boolean activeBlocked = snapshot.isActiveBlocked(BuildConfig.VERSION_CODE, currentResetEpoch);

        if (activeBlocked) {
            applyCardColors(
                    guardCard,
                    com.google.android.material.R.attr.colorErrorContainer,
                    com.google.android.material.R.attr.colorOnErrorContainer,
                    guardTitleView,
                    guardDetailView,
                    dexStatusView
            );
            guardTitleView.setText(R.string.guard_blocked_title);
            guardDetailView.setText(getString(
                    R.string.guard_blocked_detail,
                    snapshot.strikes,
                    CrashGuard.MAX_STRIKES
            ));
            dexStatusView.setText(R.string.dex_status_safe_mode);
            resetGuardButton.setVisibility(View.VISIBLE);
            resetGuardButton.setEnabled(remotePrefs != null);
        } else {
            applyCardColors(
                    guardCard,
                    com.google.android.material.R.attr.colorSurfaceContainerHigh,
                    com.google.android.material.R.attr.colorOnSurface,
                    guardTitleView,
                    guardDetailView,
                    dexStatusView
            );
            guardTitleView.setText(R.string.guard_healthy_title);
            if (snapshot.hasReport && snapshot.moduleVersion == BuildConfig.VERSION_CODE) {
                guardDetailView.setText(getString(
                        R.string.guard_healthy_detail_reported,
                        snapshot.strikes,
                        CrashGuard.MAX_STRIKES
                ));
            } else {
                guardDetailView.setText(getString(
                        R.string.guard_healthy_detail_standby,
                        CrashGuard.MAX_STRIKES
                ));
            }
            dexStatusView.setText(formatResolverSource(snapshot.resolverSource));
            boolean showReset = snapshot.hasReport
                    && snapshot.moduleVersion == BuildConfig.VERSION_CODE
                    && snapshot.strikes > 0;
            resetGuardButton.setVisibility(showReset ? View.VISIBLE : View.GONE);
            resetGuardButton.setEnabled(remotePrefs != null);
        }
    }

    /** DexKit の解決ソースをユーザー向け文字列へ変換する。 */
    private String formatResolverSource(String source) {
        if ("dexkit_cache".equals(source)) {
            return getString(R.string.dex_status_cache);
        }
        if ("dexkit_scan".equals(source)) {
            return getString(R.string.dex_status_scan);
        }
        if ("reflection_fallback".equals(source)) {
            return getString(R.string.dex_status_fallback);
        }
        return getString(R.string.dex_status_standby);
    }

    /** クラッシュガードを手動解除し、次回起動またはホットリロード時にフックを再開させる。 */
    private void resetCrashGuard() {
        XposedService service = VectorServiceHolder.getService();
        if (service == null) {
            return;
        }
        try {
            SharedPreferences remotePrefs = service.getRemotePreferences(TweaksConfig.PREFS_GROUP);
            long newEpoch = System.currentTimeMillis();
            remotePrefs.edit()
                    .putLong(TweaksConfig.KEY_CRASH_GUARD_RESET_EPOCH, newEpoch)
                    .apply();
            GuardStatusStore.clearAll(this);
            renderCrashGuardCard(remotePrefs);
            Snackbar.make(rootContainer, R.string.snackbar_guard_reset, Snackbar.LENGTH_LONG).show();
        } catch (Throwable throwable) {
            Snackbar.make(rootContainer, R.string.error_save_failed, Snackbar.LENGTH_LONG).show();
        }
    }

    private static void applyCardColors(
            MaterialCardView card,
            int containerAttr,
            int onContainerAttr,
            TextView... textViews
    ) {
        int containerColor = MaterialColors.getColor(card, containerAttr);
        int onContainerColor = MaterialColors.getColor(card, onContainerAttr);
        card.setCardBackgroundColor(containerColor);
        for (TextView textView : textViews) {
            textView.setTextColor(onContainerColor);
        }
    }

    private static HookedTarget findFjHomeTarget(XposedService service) {
        try {
            List<HookedTarget> targets = service.getRunningTargets();
            if (targets != null) {
                for (HookedTarget target : targets) {
                    if (TweaksConfig.TARGET_PACKAGE.equals(target.getProcessName())) {
                        return target;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    /** 対象プロセス（FjHome）のフック稼働状態を文字列化する。 */
    private String formatTargetStatus(HookedTarget target) {
        if (target == null) {
            return getString(R.string.target_status_waiting_restart);
        }
        HookedTarget.State state = target.getState();
        if (state == HookedTarget.State.UP_TO_DATE) {
            return getString(R.string.target_status_active, target.getPid());
        }
        if (state == HookedTarget.State.STALE) {
            return getString(R.string.target_status_stale, target.getPid());
        }
        return getString(
                R.string.target_status_other,
                target.getPid(),
                String.valueOf(state)
        );
    }

    /** RemotePreferences から各スイッチの表示状態と操作可否を同期する。 */
    private void setSwitchesState(SharedPreferences remotePrefs) {
        isBindingUi = true;
        try {
            boolean editable = (remotePrefs != null);
            for (Map.Entry<String, MaterialSwitch> entry : tweakSwitches.entrySet()) {
                String key = entry.getKey();
                MaterialSwitch toggle = entry.getValue();
                TweakDescriptor descriptor = descriptorByKey.get(key);
                boolean defaultEnabled = descriptor != null && descriptor.isDefaultEnabled();

                toggle.setEnabled(editable);
                if (editable) {
                    toggle.setChecked(remotePrefs.getBoolean(key, defaultEnabled));
                } else {
                    toggle.setChecked(defaultEnabled);
                }
            }
        } finally {
            isBindingUi = false;
        }
    }

    /** トグル変更を RemotePreferences へ保存し、結果を通知する。 */
    private void persistTweakState(TweakDescriptor descriptor, boolean enabled) {
        XposedService service = VectorServiceHolder.getService();
        if (service == null) {
            renderServiceState(null);
            return;
        }
        try {
            SharedPreferences remotePrefs = service.getRemotePreferences(TweaksConfig.PREFS_GROUP);
            remotePrefs.edit().putBoolean(descriptor.getPrefKey(), enabled).apply();
            int messageResId = descriptor.isLiveApply()
                    ? R.string.snackbar_applied_live
                    : R.string.snackbar_applied_restart_needed;
            Snackbar.make(rootContainer, messageResId, Snackbar.LENGTH_SHORT).show();
        } catch (Throwable throwable) {
            Snackbar.make(rootContainer, R.string.error_save_failed, Snackbar.LENGTH_LONG).show();
            renderServiceState(service);
        }
    }

    /** arrowsホームのアプリ情報画面を開き、強制停止・再起動を補助する。 */
    private void openFjHomeAppInfo() {
        Intent intent = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
        intent.setData(Uri.fromParts("package", TweaksConfig.TARGET_PACKAGE, null));
        try {
            startActivity(intent);
        } catch (Throwable throwable) {
            Snackbar.make(rootContainer, R.string.error_open_app_info, Snackbar.LENGTH_SHORT).show();
        }
    }
}
