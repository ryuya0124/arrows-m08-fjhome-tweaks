package net.ryuya_dev.fjhometweaks.ui

import android.os.Bundle
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.slider.Slider
import com.google.android.material.snackbar.Snackbar
import kotlin.math.roundToInt
import net.ryuya_dev.fjhometweaks.R
import net.ryuya_dev.fjhometweaks.config.AnimationParams
import net.ryuya_dev.fjhometweaks.config.AnimationParams.Field
import net.ryuya_dev.fjhometweaks.guard.VectorSafetyState

class AnimationSettingsActivity : AppCompatActivity() {
    private lateinit var root: View
    private lateinit var status: TextView
    private lateinit var resetButton: MaterialButton
    private lateinit var arrowsResetButton: MaterialButton
    private lateinit var preview: BezierPreviewView
    private val editor = AnimationEditor()
    private val rows = mutableMapOf<Field, Row>()
    private val listener = VectorServiceHolder.Listener(::render)
    private var editable = false
    private var pendingSaves = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_animation_settings)
        root = findViewById(R.id.root_container)
        root.applyEdgeToEdgeInsets()
        setSupportActionBar(findViewById<MaterialToolbar>(R.id.toolbar))
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        status = findViewById(R.id.animation_status)
        resetButton = findViewById(R.id.reset_animation)
        resetButton.setOnClickListener { confirmReset(ResetProfile.OPTIMIZED) }
        arrowsResetButton = findViewById(R.id.reset_animation_arrows)
        arrowsResetButton.setOnClickListener { confirmReset(ResetProfile.ARROWS) }
        val open = card(R.string.animation_open)
        preview = BezierPreviewView(this)
        open.addView(
            preview,
            LinearLayout.LayoutParams.MATCH_PARENT,
            (176 * resources.displayMetrics.density).roundToInt(),
        )
        row(open, Field.DURATION, R.string.open_duration, R.string.open_duration_summary)
        row(open, Field.X1, R.string.open_x1, R.string.open_x1_summary)
        row(open, Field.Y1, R.string.open_y1, R.string.open_y1_summary)
        row(open, Field.X2, R.string.open_x2, R.string.open_x2_summary)
        row(open, Field.Y2, R.string.open_y2, R.string.open_y2_summary)
        row(open, Field.ASPECT, R.string.open_aspect, R.string.open_aspect_summary)
        row(open, Field.HORIZONTAL, R.string.open_horizontal, R.string.open_horizontal_summary)
        row(open, Field.FADE_START, R.string.open_fade_start, R.string.open_fade_start_summary)
        row(open, Field.FADE_END, R.string.open_fade_end, R.string.open_fade_end_summary)
        row(open, Field.WINDOW_ALPHA, R.string.open_alpha, R.string.open_alpha_summary)
        row(open, Field.HOME_SCALE, R.string.open_home_scale, R.string.open_home_scale_summary)

        val close = card(R.string.animation_close)
        row(close, Field.POSITION_STIFFNESS, R.string.pos_stiffness, R.string.pos_stiffness_summary)
        row(close, Field.POSITION_DAMPING, R.string.pos_damping, R.string.pos_damping_summary)
        row(close, Field.SCALE_STIFFNESS, R.string.scale_stiffness, R.string.scale_stiffness_summary)
        row(close, Field.SCALE_DAMPING, R.string.scale_damping, R.string.scale_damping_summary)
        render(null, null)
        bind()
    }

    private enum class ResetProfile(val params: AnimationParams, val title: Int, val message: Int) {
        OPTIMIZED(AnimationParams.DEFAULT, R.string.animation_reset, R.string.animation_reset_done),
        ARROWS(AnimationParams.ARROWS_DEFAULT, R.string.animation_reset_arrows, R.string.animation_reset_arrows_done),
    }

    private fun confirmReset(profile: ResetProfile) {
        MaterialAlertDialogBuilder(this)
            .setTitle(profile.title)
            .setMessage(R.string.animation_reset_message)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.animation_reset_confirm) { _, _ -> save(profile) }
            .show()
    }

    override fun onSupportNavigateUp(): Boolean {
        finish()
        return true
    }

    override fun onStart() {
        super.onStart()
        VectorServiceHolder.attach(this, listener)
    }

    override fun onStop() {
        VectorServiceHolder.detach(listener)
        // この画面を離れた後の完了通知は届かないため、次の接続時は取得した値を使う。
        pendingSaves = 0
        editor.stopTracking()
        super.onStop()
    }

    private fun card(title: Int): LinearLayout {
        val parent = findViewById<LinearLayout>(R.id.animation_cards)
        val card = layoutInflater.inflate(R.layout.item_tweak_category, parent, false)
        card.findViewById<TextView>(R.id.category_title).setText(title)
        parent.addView(card)
        return card.findViewById(R.id.category_items_holder)
    }

    private fun row(parent: LinearLayout, field: Field, label: Int, summary: Int) {
        val view = layoutInflater.inflate(R.layout.item_animation_slider, parent, false)
        view.findViewById<TextView>(R.id.param_label).setText(label)
        view.findViewById<TextView>(R.id.param_summary).setText(summary)
        val slider = view.findViewById<Slider>(R.id.param_slider)
        rows[field] = Row(field, slider, view.findViewById(R.id.param_value))
        slider.contentDescription = getString(label)
        parent.addView(view)
    }

    /** 整数の目盛りを使い、小数の丸め誤差や刻み幅に合わない外部設定を吸収する。 */
    private inner class Row(val field: Field, val slider: Slider, val display: TextView) {
        private var shownValue = Float.NaN
        private val steps = ((field.maximum - field.minimum) / field.step).roundToInt()

        init {
            slider.valueTo = steps.toFloat()
            slider.stepSize = 1f
            slider.setLabelFormatter { format(valueAt(it)) }
            slider.addOnSliderTouchListener(object : Slider.OnSliderTouchListener {
                override fun onStartTrackingTouch(slider: Slider) = editor.startTracking()

                override fun onStopTrackingTouch(slider: Slider) {
                    editor.stopTracking()
                    save()
                }
            })
            slider.addOnChangeListener { _, tick, fromUser ->
                if (fromUser && editable) {
                    editor.change(field, valueAt(tick))
                    bind()
                    // キーボードや読み上げ操作ではタッチ終了通知が発生しない。
                    if (!editor.tracking) save()
                }
            }
        }

        private fun valueAt(tick: Float) =
            ((field.minimum + tick * field.step) * 100).roundToInt() / 100f

        private fun format(value: Float) = when {
            field == Field.DURATION || field == Field.WINDOW_ALPHA ->
                getString(R.string.animation_ms, value.roundToInt())
            field.step >= 1f -> value.roundToInt().toString()
            else -> getString(R.string.animation_decimal, value)
        }

        fun show(params: AnimationParams) {
            val value = field.read(params).toFloat()
            val maxTick = if (field == Field.WINDOW_ALPHA) {
                ((params.openDurationMs - field.minimum) / field.step).roundToInt().coerceIn(1, steps)
            } else steps
            val tick = ((value - field.minimum) / field.step).roundToInt().coerceIn(0, maxTick).toFloat()
            if (slider.valueTo != maxTick.toFloat()) slider.valueTo = maxTick.toFloat()
            if (slider.value != tick) slider.value = tick
            if (shownValue == value) return
            shownValue = value
            display.text = format(value)
        }
    }

    private fun bind() {
        preview.params = editor.preview
        rows.values.forEach { it.show(editor.preview) }
    }

    private fun render(snapshot: VectorServiceHolder.Snapshot?, result: VectorDiagnostics.Result?) {
        val values = snapshot?.preferences
        editable = result?.state?.allowsOperations == true && values != null
        resetButton.isEnabled = editable
        arrowsResetButton.isEnabled = editable
        rows.values.forEach { it.slider.isEnabled = editable }
        status.setText(when {
            result == null -> R.string.vector_checking
            result.state == VectorSafetyState.CONTAMINATED -> R.string.vector_contaminated
            result.state == VectorSafetyState.RESTARTED -> R.string.vector_restarted
            snapshot == null -> R.string.status_disconnected_title
            !result.state.allowsOperations -> R.string.vector_unknown
            values == null -> R.string.error_remote_prefs_unavailable
            else -> R.string.animation_live
        })
        if (result != null && !editable && editor.tracking) {
            editor.stopTracking()
            editor.sync(editor.confirmed)
            bind()
        }
        if (result != null && values != null && !editor.tracking) {
            editor.sync(AnimationParams.fromMap(values))
            bind()
        }
    }

    private fun save(reset: ResetProfile? = null) {
        val previous = editor.confirmed
        val next = reset?.params ?: editor.preview
        // 前の書き込みが未完了なら、元の値へ戻す操作も保存する。
        val hasPendingSave = pendingSaves > 0
        if (!editable || (reset == null && !hasPendingSave && next == previous)) return
        ++pendingSaves
        VectorServiceHolder.edit(
            changes = {
                Field.entries.associate { field ->
                    field.key to if (reset == ResetProfile.OPTIMIZED) null else field.read(next)
                }
            },
            finishAfterDetach = true,
        ) { success ->
            pendingSaves = (pendingSaves - 1).coerceAtLeast(0)
            // 先行する保存の応答では、後続の編集やドラッグ中のプレビューを上書きしない。
            if (success) editor.confirmSaved(next)
            if (pendingSaves == 0 && !editor.tracking) {
                editor.sync(editor.confirmed)
                bind()
            }
            val message = when {
                !success -> R.string.error_save_failed
                reset != null -> reset.message
                else -> return@edit
            }
            if (!isFinishing && !isDestroyed) {
                Snackbar.make(root, message, Snackbar.LENGTH_SHORT).show()
            }
        }
    }
}
