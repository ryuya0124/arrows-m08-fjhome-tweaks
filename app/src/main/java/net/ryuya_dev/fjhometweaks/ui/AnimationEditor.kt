package net.ryuya_dev.fjhometweaks.ui

import net.ryuya_dev.fjhometweaks.config.AnimationParams
import net.ryuya_dev.fjhometweaks.config.AnimationParams.Field

/** 検査開始時の空通知と指で操作中の再通知からプレビューを保護する。 */
internal class AnimationEditor {
    var confirmed = AnimationParams.DEFAULT
        private set
    var preview = confirmed
        private set
    var tracking = false
        private set

    fun sync(snapshot: AnimationParams?) {
        if (snapshot == null || tracking) return
        confirmed = snapshot
        preview = snapshot
    }

    fun startTracking() {
        tracking = true
    }

    fun stopTracking() {
        tracking = false
    }

    fun change(field: Field, value: Float) {
        var next = field.update(preview, value)
        if (field == Field.FADE_END) {
            // 完了を早めた場合だけ、開始側を先に移動させる。
            next = next.copy(openIconFadeStart = minOf(
                next.openIconFadeStart, value - AnimationParams.MIN_FADE_INTERVAL,
            ))
        }
        preview = next.sanitized()
    }
}
