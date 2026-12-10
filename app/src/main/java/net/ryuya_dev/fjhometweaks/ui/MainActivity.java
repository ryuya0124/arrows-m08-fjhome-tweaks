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
import io.github.libxposed.service.XposedService;
import net.ryuya_dev.fjhometweaks.BuildConfig;
import net.ryuya_dev.fjhometweaks.R;
import net.ryuya_dev.fjhometweaks.config.TweakDescriptor;
import net.ryuya_dev.fjhometweaks.config.TweakRegistry;
import net.ryuya_dev.fjhometweaks.config.TweaksConfig;

/**
 * FjHome Tweaks のメイン設定画面。
 * Vector 接続・FjHome フック状態のリアルタイム表示と、各ランチャー拡張機能の個別 ON/OFF を提供する。
 */
public final class MainActivity extends AppCompatActivity {

    private View rootContainer;
    private MaterialCardView statusCard;
    private TextView statusTitleView;
    private TextView statusDetailView;
    private TextView targetStatusView;
    private LinearLayout tweaksContainer;
    private TextView footerInfoView;

    private final Map<String, MaterialSwitch> tweakSwitches = new LinkedHashMap<>();
    private final Map<String, TweakDescriptor> descriptorByKey = new LinkedHashMap<>();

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
        tweaksContainer = findViewById(R.id.tweaks_container);
        footerInfoView = findViewById(R.id.footer_info);

        MaterialButton openFjHomeSettingsButton = findViewById(R.id.btn_open_fjhome_info);
        MaterialButton refreshButton = findViewById(R.id.btn_refresh_status);

        setSupportActionBar(toolbar);
        applyEdgeToEdgeInsets();

        openFjHomeSettingsButton.setOnClickListener(v -> openFjHomeAppInfo());
        refreshButton.setOnClickListener(v -> renderServiceState(VectorServiceHolder.getService()));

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

    /** Vector 接続状態・FjHome フック状態・各トグル状態を画面へ反映する。 */
    private void renderServiceState(XposedService service) {
        if (service == null) {
            int containerColor = MaterialColors.getColor(
                    statusCard,
                    com.google.android.material.R.attr.colorErrorContainer
            );
            int onContainerColor = MaterialColors.getColor(
                    statusCard,
                    com.google.android.material.R.attr.colorOnErrorContainer
            );
            statusCard.setCardBackgroundColor(containerColor);
            statusTitleView.setTextColor(onContainerColor);
            statusDetailView.setTextColor(onContainerColor);
            targetStatusView.setTextColor(onContainerColor);

            statusTitleView.setText(R.string.status_disconnected_title);
            statusDetailView.setText(R.string.status_disconnected_detail);
            targetStatusView.setText(R.string.target_status_unknown);

            setSwitchesState(null);
            return;
        }

        int containerColor = MaterialColors.getColor(
                statusCard,
                com.google.android.material.R.attr.colorPrimaryContainer
        );
        int onContainerColor = MaterialColors.getColor(
                statusCard,
                com.google.android.material.R.attr.colorOnPrimaryContainer
        );
        statusCard.setCardBackgroundColor(containerColor);
        statusTitleView.setTextColor(onContainerColor);
        statusDetailView.setTextColor(onContainerColor);
        targetStatusView.setTextColor(onContainerColor);

        String frameworkName = service.getFrameworkName();
        String frameworkVersion = service.getFrameworkVersion();
        int apiVersion = service.getApiVersion();

        statusTitleView.setText(getString(
                R.string.status_connected_title,
                frameworkName,
                frameworkVersion
        ));

        boolean inScope = false;
        try {
            List<String> scope = service.getScope();
            inScope = scope != null && scope.contains(TweaksConfig.TARGET_PACKAGE);
        } catch (Throwable ignored) {
        }

        statusDetailView.setText(getString(
                inScope ? R.string.status_connected_in_scope : R.string.status_connected_no_scope,
                apiVersion
        ));

        targetStatusView.setText(buildTargetProcessStatus(service));

        SharedPreferences remotePrefs = null;
        try {
            remotePrefs = service.getRemotePreferences(TweaksConfig.PREFS_GROUP);
        } catch (Throwable throwable) {
            Snackbar.make(
                    rootContainer,
                    R.string.error_remote_prefs_unavailable,
                    Snackbar.LENGTH_LONG
            ).show();
        }
        setSwitchesState(remotePrefs);
    }

    /** 対象プロセス（FjHome）のフック稼働状態を文字列化する。 */
    private String buildTargetProcessStatus(XposedService service) {
        try {
            List<HookedTarget> targets = service.getRunningTargets();
            if (targets != null) {
                for (HookedTarget target : targets) {
                    if (TweaksConfig.TARGET_PACKAGE.equals(target.getProcessName())) {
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
                }
            }
        } catch (Throwable ignored) {
        }
        return getString(R.string.target_status_waiting_restart);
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
