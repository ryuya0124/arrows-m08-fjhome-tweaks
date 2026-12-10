package net.ryuya_dev.fjhometweaks.config;

import java.util.Collections;
import java.util.List;

import net.ryuya_dev.fjhometweaks.R;

/**
 * UI および設定画面に表示するランチャー拡張機能の一覧レジストリ。
 */
public final class TweakRegistry {

    private static final List<TweakDescriptor> ALL_TWEAKS = Collections.singletonList(
            new TweakDescriptor(
                    TweaksConfig.KEY_RESTORE_OPEN_ANIMATION,
                    R.string.category_animation,
                    R.string.tweak_open_anim_title,
                    R.string.tweak_open_anim_summary,
                    TweaksConfig.DEFAULT_RESTORE_OPEN_ANIMATION,
                    true
            )
    );

    private TweakRegistry() {
    }

    /** 登録済みの全拡張機能定義を返す。 */
    public static List<TweakDescriptor> getAll() {
        return ALL_TWEAKS;
    }
}
