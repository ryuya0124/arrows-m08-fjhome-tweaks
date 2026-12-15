package net.ryuya_dev.fjhometweaks.anim

/** タップの有効期限と、ホームへの終了を保留するハンドラーの所有権を管理する。 */
internal class ConcurrentCloseOpenState<I : Any, S : Any> {
    private var pending: (() -> I?)? = null
    private var tappedAt = 0L
    private var closingIconTouchedAt: Long? = null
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
        closingIconTouchedAt = null
        if (isTracking(handler)) active?.let { if (detach(it)) cleanup(it) }
    }

    fun retire(finish: (S) -> Unit) {
        closingIconTouchedAt = null
        retired = true
        pending = null
        active?.let(finish)
    }
}

/** 切り替え前に表示していたタスクは、縮小描画が完了するまで保持する。 */
internal class ConcurrentOpenTasks<T>(first: T) {
    var opening = first
        private set

    val exitingTasks = mutableListOf<T>()

    fun switchTo(next: T) {
        exitingTasks.add(opening)
        opening = next
    }
}
