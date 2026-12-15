package net.ryuya_dev.fjhometweaks.hook

/** 描画中の矩形と、拡縮・平行移動が終わったときの配置を別々に扱う。 */
internal data class TapBounds(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    fun contains(x: Float, y: Float) = x >= left && x < right && y >= top && y < bottom
}

/** 重なったウィジェットやフォルダを優先し、二つの矩形の間の空白は補間しない。 */
internal class ClosingIconHit<T : Any>(private val x: Float, private val y: Float) {
    private var drawn: T? = null
    private var settled: T? = null
    private var blocked = false

    fun consider(icon: T?, current: TapBounds, layout: TapBounds, alpha: Float) {
        val visibleHit = alpha > 0f && current.contains(x, y)
        val layoutHit = layout.contains(x, y)
        if (icon == null) {
            if (visibleHit || layoutHit) blocked = true
        } else {
            if (visibleHit && drawn == null) drawn = icon
            if (layoutHit && settled == null) settled = icon
        }
    }

    fun result(): T? = if (blocked) null else drawn ?: settled
}

/** 同一の物理操作が入力監視、プロキシ、ホームの順不同で届いても、起動権は一度だけ渡す。 */
internal class ClosingIconTap(
    val downTime: Long,
    val device: Int,
    val pointer: Int,
    private val x: Float,
    private val y: Float,
    slop: Int,
    private val timeout: Long,
) {
    private val limit = slop.toFloat() * slop
    private var confirmed = false
    private var released = false
    var rejected = false
        private set
    var claimed = false
        private set

    fun matches(time: Long, deviceId: Int) = time == downTime && deviceId == device

    // 入力監視だけでは、別ウィンドウに対するタップとの区別がつかない。
    fun confirmHomeDown() { confirmed = true }

    fun checkPointer(count: Int, id: Int) {
        if (count != 1 || id != pointer) cancel()
    }

    fun cancelDelivery(monitor: Boolean) {
        // プロキシだけが取り消されても、監視側で物理的な指離れを確認できることがある。
        if (monitor) cancel()
    }

    fun cancel() {
        if (!claimed) rejected = true
    }

    fun sample(rawX: Float, rawY: Float) {
        val dx = rawX - x
        val dy = rawY - y
        if (!(dx * dx + dy * dy <= limit)) cancel()
    }

    fun up(time: Long) {
        if (time - downTime !in 0 until timeout) cancel()
        released = true
    }

    fun ready() = confirmed && released && !rejected

    fun claim(): Boolean {
        if (claimed || !ready()) return false
        claimed = true
        return true
    }
}
