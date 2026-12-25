package net.ryuya_dev.fjhometweaks.ui

import net.ryuya_dev.fjhometweaks.config.AnimationParams
import net.ryuya_dev.fjhometweaks.config.AnimationParams.Field
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AnimationEditorTest {
    @Test fun pendingChecksAndRefreshesDoNotOverwriteTheLocalPreview() {
        val editor = AnimationEditor()
        val saved = AnimationParams(openDurationMs = 900)
        editor.sync(saved)
        editor.startTracking()
        editor.change(Field.DURATION, 400f)
        editor.sync(saved)
        editor.stopTracking()
        editor.sync(null)
        assertEquals(400, editor.preview.openDurationMs)
        assertEquals(saved, editor.confirmed)
        editor.sync(saved)
        assertEquals(saved, editor.preview)
        editor.sync(AnimationParams.DEFAULT)
        assertEquals(AnimationParams.DEFAULT, editor.preview)
    }

    @Test fun eitherFadeSliderMovesItsNeighbourWhenNecessary() {
        val editor = AnimationEditor()
        editor.change(Field.FADE_START, 0.5f)
        assertEquals(0.51f, editor.preview.openIconFadeEnd, 0f)
        editor.change(Field.FADE_END, 0.02f)
        assertEquals(0.01f, editor.preview.openIconFadeStart, 0f)
        for (tick in 2..80) {
            editor.change(Field.FADE_START, 0.5f)
            editor.change(Field.FADE_END, tick / 100f)
            val params = editor.preview
            assertTrue(params.openIconFadeEnd >= params.openIconFadeStart + 0.01f)
            assertEquals(tick / 100f, params.openIconFadeEnd, 0.000001f)
        }
    }

    @Test fun successfulSaveDuringNextDragAdvancesOnlyConfirmedValue() {
        val editor = AnimationEditor()
        editor.change(Field.DURATION, 800f)
        val first = editor.preview
        editor.startTracking()
        editor.change(Field.DURATION, 420f)
        editor.confirmSaved(first)
        assertEquals(800, editor.confirmed.openDurationMs)
        assertEquals(420, editor.preview.openDurationMs)
        editor.stopTracking()
        editor.sync(editor.confirmed)
        assertEquals(first, editor.preview)
    }
}
