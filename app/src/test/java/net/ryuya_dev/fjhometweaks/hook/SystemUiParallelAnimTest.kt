package net.ryuya_dev.fjhometweaks.hook

import net.ryuya_dev.fjhometweaks.config.TweaksConfig
import org.junit.Assert.assertEquals
import org.junit.Test

class SystemUiParallelAnimTest {
    @Test fun bothSettingsMustBeEnabled() {
        for (restore in listOf(false, true)) {
            for (parallel in listOf(false, true)) {
                val enabled = TweaksConfig.parallelAnimationEnabled { key, _ ->
                    when (key) {
                        TweaksConfig.KEY_RESTORE_OPEN_ANIMATION -> restore
                        TweaksConfig.KEY_PARALLEL_LAUNCH_ANIMATION -> parallel
                        else -> error("未知の設定キー $key")
                    }
                }
                assertEquals(restore && parallel, enabled)
            }
        }
    }
}
