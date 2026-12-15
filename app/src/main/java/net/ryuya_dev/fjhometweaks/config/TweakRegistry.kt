package net.ryuya_dev.fjhometweaks.config

import net.ryuya_dev.fjhometweaks.R

/**
 * UI および設定画面に表示するランチャー拡張機能の一覧レジストリ。
 */
object TweakRegistry {
    /** 登録済みの全拡張機能定義 */
    val all: List<TweakDescriptor> =
        listOf(
            TweakDescriptor(
                prefKey = TweaksConfig.KEY_RESTORE_OPEN_ANIMATION,
                categoryResId = R.string.category_animation,
                titleResId = R.string.tweak_open_anim_title,
                summaryResId = R.string.tweak_open_anim_summary,
                defaultEnabled = TweaksConfig.DEFAULT_RESTORE_OPEN_ANIMATION,
                liveApply = true,
            ),
            TweakDescriptor(
                prefKey = TweaksConfig.KEY_PARALLEL_LAUNCH_ANIMATION,
                categoryResId = R.string.category_animation,
                titleResId = R.string.tweak_parallel_launch_title,
                summaryResId = R.string.tweak_parallel_launch_summary,
                defaultEnabled = TweaksConfig.DEFAULT_PARALLEL_LAUNCH_ANIMATION,
                liveApply = true,
            ),
            TweakDescriptor(
                prefKey = TweaksConfig.KEY_MPW_RESIZE_FIX,
                categoryResId = R.string.category_wallpaper,
                titleResId = R.string.tweak_mpw_resize_fix_title,
                summaryResId = R.string.tweak_mpw_resize_fix_summary,
                defaultEnabled = TweaksConfig.DEFAULT_MPW_RESIZE_FIX,
                liveApply = true,
            ),
        )
}
