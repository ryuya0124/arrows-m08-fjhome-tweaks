package net.ryuya_dev.fjhometweaks.anim

/** タップの有効期限と、ホームへの終了を保留するハンドラーの所有権を管理する。 */
internal class ConcurrentCloseOpenState<I : Any, S : Any> {
    private var pending: (() -> I?)? = null
    private var tappedAt = 0L
    var closingIconTouchedAt: Long? = null
        private set
    private var owner: Any? = null
    private var retired = false
    var active: S? = null
        private set

    fun record(now: Long, resolve: () -> I?) {
        if (retired) return
        tappedAt = now
        pending = resolve
    }

    fun hasActiveSession() = active != null

    fun noteClosingIconTouchDown(now: Long) {
        if (!retired) closingIconTouchedAt = now
    }

    fun shouldBypassResumedCheck(now: Long) =
        !retired && (hasActiveSession() || closingIconTouchedAt?.let { now - it in 0L..800L } == true)

    fun isTracking(handler: Any) = owner === handler

    fun acceptsTask(taskId: Int, closingId: Int, openingId: Int?) =
        closingId >= 0 && taskId >= 0 && taskId != closingId && taskId != openingId

    fun claim(handler: Any, now: Long, start: (I) -> S, switch: (S, I?) -> Unit): S? {
        if (retired || (owner != null && owner !== handler)) return null
        val resolve = pending
        pending = null
        val icon = if (now - tappedAt in 0L..1500L) resolve?.invoke() else null
        active?.let {
            switch(it, icon)
            return it
        }
        val session = start(icon ?: return null)
        owner = handler
        active = session
        return session
    }

    fun detach(session: S): Boolean {
        if (active !== session) return false
        closingIconTouchedAt = null
        active = null
        owner = null
        pending = null
        return true
    }

    fun onHandlerEnded(handler: Any, cleanup: (S) -> Unit) {
        if (owner == null || isTracking(handler)) closingIconTouchedAt = null
        if (isTracking(handler)) active?.let { if (detach(it)) cleanup(it) }
    }

    fun retire(finish: (S) -> Unit) {
        retired = true
        suspendSessions(finish)
    }

    fun suspendSessions(finish: (S) -> Unit) {
        closingIconTouchedAt = null
        pending = null
        active?.let(finish)
    }
}

/** 切替時の進行度を起点に、純正の起動アニメーションをアイコン位置まで三次曲線で巻き戻す。 */
internal fun reverseOpenFraction(rawFraction: Float, startFraction: Float): Float {
    if (startFraction <= 0f) return 0f
    val normalized = (rawFraction / startFraction).coerceIn(0f, 1f)
    return startFraction * normalized * normalized * normalized
}

/** 切替時の進行度に応じて、元のアイコンへ戻る逆再生の所要時間（ms）を返す。 */
internal fun reverseOpenDurationMs(startFraction: Float): Long =
    (160L + (startFraction.coerceIn(0f, 1f) * 120f).toLong()).coerceIn(160L, 280L)

/** 純正アニメーターとそのタスクの表示操作。終了通知は取り消しの有無も伝える。 */
internal interface ConcurrentOpeningAnimation {
    val openingFraction: Float?
    fun start(layer: Int, ended: (cancelled: Boolean) -> Unit)
    fun reverse(startFraction: Float): Boolean
    fun hide()
    fun cancel()
    fun end()
}

/** 終了通知は逆再生や取り消しの呼び出し中にも同期的に届く。 */
internal class ConcurrentOpeningPlayback(private val finish: () -> Unit) {
    private var opening: ConcurrentOpeningAnimation? = null
    private val exiting = mutableSetOf<ConcurrentOpeningAnimation>()
    private var nextLayer = 1000

    fun start(
        next: ConcurrentOpeningAnimation?,
        onStart: (layer: Int, reversedPrevious: Boolean, previousFraction: Float?) -> Unit,
        showFallback: (layer: Int) -> Unit,
    ) {
        val previous = opening
        opening = next
        val previousFraction = previous?.openingFraction
        var reversed = false
        if (previous != null) {
            exiting.add(previous)
            reversed = previousFraction != null && previousFraction > 0.005f && previous.reverse(previousFraction)
            if (!reversed) cancelExit(previous)
        }

        val layer = nextLayer++
        onStart(layer, reversed, previousFraction)
        if (next == null) {
            showFallback(layer)
            finish()
            return
        }
        next.start(layer) { cancelled ->
            if (exiting.remove(next)) {
                next.hide()
            } else if (opening === next) {
                opening = null
                if (!cancelled) finish()
            }
        }
    }

    private fun cancelExit(animation: ConcurrentOpeningAnimation) {
        // 純正の終了リスナーがサーフェスを解放する前に非表示にする。
        exiting.remove(animation)
        animation.hide()
        animation.cancel()
    }

    fun stop(finishOpening: Boolean) {
        val latest = opening
        opening = null
        exiting.toList().forEach(::cancelExit)
        if (finishOpening) latest?.end() else latest?.cancel()
    }
}

/** 逆再生は開始後のフレームでも例外が発生するため、更新ごとに隔離する。 */
internal inline fun updateReverseFrame(update: () -> Unit, onFailure: (Throwable) -> Unit) {
    try {
        update()
    } catch (error: Throwable) {
        onFailure(error)
    }
}
