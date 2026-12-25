package net.ryuya_dev.fjhometweaks.config

import android.content.SharedPreferences
import java.lang.reflect.Proxy
import net.ryuya_dev.fjhometweaks.config.AnimationParams.Field
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AnimationParamsTest {
    private val defaults = AnimationParams.DEFAULT

    @Test fun optimizedDefaultsNeedNoClamping() {
        val expected = AnimationParams(
            openDurationMs = 420,
            openBezierX1 = 0.22f, openBezierY1 = 0.60f,
            openBezierX2 = 0.16f, openBezierY2 = 1f,
            openAspectCurve = 0f, openHorizontalExponent = 1f,
            openIconFadeStart = 0.04f, openIconFadeEnd = 0.18f,
            openWindowAlphaDurationMs = 140, openHomeScale = 0.95f,
            closePosStiffness = 320f, closePosDamping = 0.92f,
            closeScaleStiffness = 360f, closeScaleDamping = 0.95f,
        )
        assertEquals(expected, defaults)
        assertEquals(expected, defaults.sanitized())
    }

    @Test fun arrowsDefaultsNeedNoClamping() {
        val expected = AnimationParams(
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
        assertEquals(expected, AnimationParams.ARROWS_DEFAULT)
        assertEquals(expected, AnimationParams.ARROWS_DEFAULT.sanitized())
    }

    @Test fun everyFieldClampsAndRejectsNonFiniteValues() {
        val base = defaults.copy(openIconFadeStart = 0f, openDurationMs = 800)
        for (field in Field.entries) {
            val low = field.update(base, -100f).sanitized()
            val high = field.update(base, 2000f).sanitized()
            assertEquals(field.minimum, field.read(low).toFloat(), 0f)
            assertEquals(field.maximum, field.read(high).toFloat(), 0f)
            if (field.read(base) is Float) {
                for (bad in listOf(Float.NaN, Float.NEGATIVE_INFINITY, Float.POSITIVE_INFINITY)) {
                    assertEquals(defaults, field.update(defaults, bad).sanitized())
                    assertEquals(defaults, AnimationParams.fromMap(mapOf(field.key to bad)))
                }
            }
        }
    }

    @Test fun fadeIntervalIsPositiveEvenAfterClamping() {
        for (start in listOf(0.2f, 0.5f, 1f)) {
            val safe = defaults.copy(openIconFadeStart = start, openIconFadeEnd = 0.2f).sanitized()
            assertEquals(safe.openIconFadeStart + 0.01f, safe.openIconFadeEnd, 0f)
            assertEquals(safe, safe.sanitized())
        }
    }

    @Test fun missingAndMistypedKeysFallBackIndependently() {
        assertEquals(defaults, AnimationParams.fromMap(null))
        assertEquals(defaults, AnimationParams.fromMap(emptyMap<String, Any>()))
        val values = mapOf(
            Field.DURATION.key to 800f,
            Field.X1.key to 1,
            Field.Y1.key to "0.8",
            Field.Y2.key to null,
            Field.WINDOW_ALPHA.key to 601,
            Field.HOME_SCALE.key to 0.83f,
        )
        assertEquals(defaults.copy(openHomeScale = 0.83f, openWindowAlphaDurationMs = defaults.openDurationMs),
            AnimationParams.fromMap(values))
        val unavailable = proxy<SharedPreferences> { _, _, _ -> error("切断") }
        assertEquals(defaults, AnimationParams.fromPreferences(unavailable))
    }

    @Test fun writeReadAndResetPreserveUnrelatedPreferences() {
        val params = defaults.copy(openDurationMs = 850, openBezierY1 = 1.3f, closePosDamping = 0.51f)
        assertPreferenceRoundTrip(params)
    }

    @Test fun arrowsDefaultsRoundTripAndClearToOptimizedDefaults() {
        assertPreferenceRoundTrip(AnimationParams.ARROWS_DEFAULT)
    }

    private fun assertPreferenceRoundTrip(params: AnimationParams) {
        val original = mapOf<String, Any>("unrelated" to true)
        val values = original.toMutableMap()
        val prefs = proxy<SharedPreferences> { _, name, _ ->
            check(name == "getAll")
            values
        }
        val editor = proxy<SharedPreferences.Editor> { instance, name, args ->
            val key = args[0] as String
            when (name) {
                "putInt", "putFloat" -> values[key] = args[1]
                "remove" -> values.remove(key)
                else -> error(name)
            }
            instance
        }
        params.writeTo(editor)
        assertEquals(16, values.size)
        assertTrue(values[Field.DURATION.key] is Int)
        assertTrue(values[Field.SCALE_STIFFNESS.key] is Float)
        assertEquals(params, AnimationParams.fromPreferences(prefs))
        assertEquals(true, values["unrelated"])
        AnimationParams.clearFrom(editor)
        assertEquals(original, values)
        assertEquals(defaults, AnimationParams.fromPreferences(prefs))
    }

    private inline fun <reified T> proxy(crossinline call: (Any, String, Array<out Any>) -> Any): T =
        Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { instance, method, args ->
            call(instance, method.name, args ?: emptyArray())
        } as T

    @Test fun windowAlphaCannotOutlastOpeningAfterLoadingOrShortening() {
        val loaded = AnimationParams.fromMap(mapOf(Field.DURATION.key to 150, Field.WINDOW_ALPHA.key to 600))
        assertEquals(150, loaded.openWindowAlphaDurationMs)
        val shortened = defaults.copy(openDurationMs = 10, openWindowAlphaDurationMs = 601).sanitized()
        assertEquals(loaded, shortened)
        assertEquals(loaded, loaded.sanitized())
    }
}
