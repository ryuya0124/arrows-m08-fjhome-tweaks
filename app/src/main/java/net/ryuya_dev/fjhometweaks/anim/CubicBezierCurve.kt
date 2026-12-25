package net.ryuya_dev.fjhometweaks.anim

import kotlin.math.sqrt

/** 始点 (0, 0)、終点 (1, 1) の三次ベジェ曲線。時間と位置の両方向から評価できる。 */
internal class CubicBezierCurve(x1: Float, y1: Float, x2: Float, y2: Float) {
    private val x = Axis(x1.unit(), x2.unit())
    private val y = Axis(y1.finite(), y2.finite())
    private val peak = y.firstPeak()

    fun sample(u: Float): Float = when {
        !u.isFinite() || u <= 0f -> 0f
        u >= 1f -> 1f
        else -> y.value(x.solve(u.toDouble())).toFloat()
    }

    fun slope(u: Float): Float {
        if (!u.isFinite()) return 0f
        return slopeAt(x.solve(u.unit()))
    }

    private fun parameter(u: Float) = x.solve(u.unit())
    private fun positionAt(t: Double) = y.value(t).toFloat()

    private fun slopeAt(t: Double) =
        (y.derivative(t) / x.derivative(t).coerceAtLeast(1e-6)).coerceIn(-100.0, 100.0).toFloat()

    /** 位置と速度の計算で同じ媒介変数を使い、毎フレームの探索と結果の割り当てを減らす。 */
    inline fun sampleAndSlope(u: Float, consume: (Float, Float) -> Unit) {
        if (!u.isFinite()) return consume(0f, 0f)
        val t = parameter(u)
        consume(positionAt(t), slopeAt(t))
    }

    fun inverse(p: Float): Float {
        if (!p.isFinite() || p <= 0f) return 0f
        if (p >= 1f) return 1f
        // 同じ高さを複数回通る場合は、最初の山の上り側を優先する。
        val end = if (peak != null && y.value(peak) >= p) peak else 1.0
        return x.value(y.solve(p.toDouble(), end)).coerceIn(0.0, 1.0).toFloat()
    }

    private fun Float.finite() = if (isFinite()) toDouble() else 0.0
    private fun Float.unit() = finite().coerceIn(0.0, 1.0)

    private class Axis(private val first: Double, private val second: Double) {
        fun value(a: Double): Double {
            val b = 1.0 - a
            return 3.0 * b * b * a * first + 3.0 * b * a * a * second + a * a * a
        }

        fun derivative(a: Double): Double {
            val b = 1.0 - a
            return 3.0 * (b * b * first + 2.0 * b * a * (second - first) + a * a * (1.0 - second))
        }

        /** 導関数が正から負へ変わる根だけを選ぶ。 */
        fun firstPeak(): Double? {
            if (first in 0.0..1.0 && second in 0.0..1.0) return null
            val quadratic = 1.0 + 3.0 * (first - second)
            val linear = second - 2.0 * first
            val discriminant = linear * linear - quadratic * first
            if (discriminant <= 0.0) return null
            val root = if (quadratic == 0.0) {
                if (linear >= 0.0) return null
                -first / (2.0 * linear)
            } else {
                (-linear - sqrt(discriminant)) / quadratic
            }
            return root.takeIf { it > 0.0 && it < 1.0 }
        }

        fun solve(target: Double, end: Double = 1.0): Double {
            if (target == 0.0 || target == 1.0) return target
            var low = 0.0
            var high = end
            repeat(40) {
                val middle = (low + high) * 0.5
                if (value(middle) < target) low = middle else high = middle
            }
            return (low + high) * 0.5
        }
    }
}

internal val WINDOW_ALPHA_CURVE = CubicBezierCurve(0f, 1f, 0f, 1f)

// 消え始めの傾きを抑え、既定の起動時間とフェード区間で窓との合成不透明度を 0.95 以上に保つ。
internal val ICON_FADE_CURVE = CubicBezierCurve(0.2f, 0.8f, 0.2f, 1f)
