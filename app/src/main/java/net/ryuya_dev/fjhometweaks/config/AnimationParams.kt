package net.ryuya_dev.fjhometweaks.config

import android.content.SharedPreferences
import kotlin.math.roundToInt

/** 一回の起動またはホーム復帰中に固定する設定値。 */
data class AnimationParams(
    val openDurationMs: Int = 420,
    val openBezierX1: Float = 0.22f,
    val openBezierY1: Float = 0.60f,
    val openBezierX2: Float = 0.16f,
    val openBezierY2: Float = 1.00f,
    val openAspectCurve: Float = 0f,
    val openHorizontalExponent: Float = 1f,
    val openIconFadeStart: Float = 0.04f,
    val openIconFadeEnd: Float = 0.18f,
    val openWindowAlphaDurationMs: Int = 140,
    val openHomeScale: Float = 0.95f,
    val closePosStiffness: Float = 320f,
    val closePosDamping: Float = 0.92f,
    val closeScaleStiffness: Float = 360f,
    val closeScaleDamping: Float = 0.95f,
) {
    /** 保存時の型、許容範囲、画面の刻み幅を同じ定義から参照する。 */
    enum class Field(
        val key: String,
        val minimum: Float,
        val maximum: Float,
        val step: Float,
        val read: AnimationParams.() -> Number,
        val update: AnimationParams.(Float) -> AnimationParams,
    ) {
        DURATION("open_duration_ms", 150f, 1500f, 10f, { openDurationMs },
            { copy(openDurationMs = it.roundToInt()) }),
        X1("open_bezier_x1", 0f, 1f, 0.01f, { openBezierX1 }, { copy(openBezierX1 = it) }),
        Y1("open_bezier_y1", 0f, 1.5f, 0.01f, { openBezierY1 }, { copy(openBezierY1 = it) }),
        X2("open_bezier_x2", 0f, 1f, 0.01f, { openBezierX2 }, { copy(openBezierX2 = it) }),
        Y2("open_bezier_y2", 0f, 1.5f, 0.01f, { openBezierY2 }, { copy(openBezierY2 = it) }),
        ASPECT("open_aspect_curve", 0f, 1f, 0.05f, { openAspectCurve },
            { copy(openAspectCurve = it) }),
        HORIZONTAL("open_horizontal_exponent", 1f, 2f, 0.05f, { openHorizontalExponent },
            { copy(openHorizontalExponent = it) }),
        FADE_START("open_icon_fade_start", 0f, 0.5f, 0.01f, { openIconFadeStart },
            { copy(openIconFadeStart = it) }),
        FADE_END("open_icon_fade_end", 0.02f, 0.8f, 0.01f, { openIconFadeEnd },
            { copy(openIconFadeEnd = it) }),
        WINDOW_ALPHA("open_window_alpha_duration_ms", 30f, 600f, 10f, { openWindowAlphaDurationMs },
            { copy(openWindowAlphaDurationMs = it.roundToInt()) }),
        HOME_SCALE("open_home_scale", 0.8f, 1f, 0.01f, { openHomeScale },
            { copy(openHomeScale = it) }),
        POSITION_STIFFNESS("close_pos_stiffness", 50f, 800f, 10f, { closePosStiffness },
            { copy(closePosStiffness = it) }),
        POSITION_DAMPING("close_pos_damping", 0.4f, 1.2f, 0.01f, { closePosDamping },
            { copy(closePosDamping = it) }),
        SCALE_STIFFNESS("close_scale_stiffness", 50f, 800f, 10f, { closeScaleStiffness },
            { copy(closeScaleStiffness = it) }),
        SCALE_DAMPING("close_scale_damping", 0.4f, 1.2f, 0.01f, { closeScaleDamping },
            { copy(closeScaleDamping = it) }),
    }

    // 読み取り直後の値でも、起動完了までに窓を完全に表示する。
    val effectiveWindowAlphaDurationMs: Int
        get() = openWindowAlphaDurationMs.coerceIn(1, openDurationMs.coerceAtLeast(1))

    fun sanitized(): AnimationParams {
        var result = this
        for (field in Field.entries) {
            val value = field.read(this).toFloat()
            val safe = if (value.isFinite()) value.coerceIn(field.minimum, field.maximum)
                else field.read(DEFAULT).toFloat()
            if (safe != value) result = field.update(result, safe)
        }
        if (result.openWindowAlphaDurationMs > result.openDurationMs) {
            result = result.copy(openWindowAlphaDurationMs = result.effectiveWindowAlphaDurationMs)
        }
        val earliestEnd = result.openIconFadeStart + MIN_FADE_INTERVAL
        return if (result.openIconFadeEnd < earliestEnd) result.copy(openIconFadeEnd = earliestEnd)
            else result
    }

    fun writeTo(editor: SharedPreferences.Editor): SharedPreferences.Editor {
        val params = sanitized()
        for (field in Field.entries) {
            when (val value = field.read(params)) {
                is Int -> editor.putInt(field.key, value)
                is Float -> editor.putFloat(field.key, value)
            }
        }
        return editor
    }

    companion object {
        val DEFAULT = AnimationParams()

        /** 従来の起動バネを三次ベジェで近似し、復帰時の横・縦の硬さを一つにまとめた arrows 既定値。 */
        val ARROWS_DEFAULT = AnimationParams(
            openDurationMs = 350,
            openBezierX1 = 0.26f,
            openBezierY1 = 0.25f,
            openBezierX2 = 0.19f,
            openBezierY2 = 1.05f,
            openAspectCurve = 0.35f,
            openHorizontalExponent = 1.30f,
            openIconFadeStart = 0.11f,
            openIconFadeEnd = 0.13f,
            openWindowAlphaDurationMs = 40,
            openHomeScale = 0.95f,
            closePosStiffness = 360f,
            closePosDamping = 0.96f,
            closeScaleStiffness = 240f,
            closeScaleDamping = 0.96f,
        )

        const val MIN_FADE_INTERVAL = 0.01f

        fun fromPreferences(prefs: SharedPreferences?): AnimationParams =
            fromMap(runCatching { prefs?.all }.getOrNull())

        fun fromMap(values: Map<String, *>?): AnimationParams {
            if (values == null) return DEFAULT
            var result = DEFAULT
            for (field in Field.entries) {
                val value = runCatching { values[field.key] }.getOrNull() ?: continue
                val default = field.read(DEFAULT)
                if (value is Number && value.javaClass == default.javaClass && value != default) {
                    result = field.update(result, value.toFloat())
                }
            }
            return result.sanitized()
        }

        fun clearFrom(editor: SharedPreferences.Editor): SharedPreferences.Editor {
            for (field in Field.entries) editor.remove(field.key)
            return editor
        }
    }
}
