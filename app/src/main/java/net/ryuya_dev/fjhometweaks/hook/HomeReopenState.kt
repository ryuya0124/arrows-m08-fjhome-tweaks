package net.ryuya_dev.fjhometweaks.hook

/** 通常のアプリアイコンだけを照合する。ホーム上の項目 ID はタスク ID ではない。 */
internal data class LauncherIcon(val component: String, val userId: Int)

/** ジェスチャーと描画対象、実タスクの三者が指す閉じ元を固定する。 */
internal data class ClosingTask(val id: Int, val icon: LauncherIcon) {
    fun matches(request: LauncherIcon?, itemType: Int, taskId: Int? = null) =
        itemType == 0 && request == icon && (taskId == null || taskId == id)

    companion object {
        fun resolve(
            gestureId: Int,
            targetId: Int,
            taskId: Int,
            icon: LauncherIcon?,
            originalComponent: String? = null,
        ): ClosingTask? {
            if (gestureId < 0 || gestureId != targetId || gestureId != taskId ||
                icon == null || icon.userId < 0 || icon.component.isBlank()) return null
            // 「設定」などの別名起動では、同じ画面を指す他の別名まで一致させない。
            val source = if (originalComponent == null) icon else icon.copy(component = originalComponent)
            return ClosingTask(gestureId, source)
        }
    }
}

/** 一つのホーム復帰だけを所有する。終了応答とホーム再開はどちらが先でもよい。 */
internal class HomeReopenState<T : Any>(
    val task: ClosingTask,
    private val release: (T?, Boolean, String) -> Unit,
) {
    var pending: T? = null
        private set
    var finished = false
        private set
    private var closed = false

    fun hold(request: T): T? {
        check(!closed)
        val previous = pending
        pending = request
        return previous
    }

    fun onOpeningTask(taskId: Int) {
        if (taskId >= 0 && taskId != task.id) cancel("other-task")
    }

    fun onRecentsComplete(toHome: Boolean) {
        if (closed || finished) return
        if (!toHome || pending == null) cancel(if (toHome) "no-request" else "to-app")
        else finished = true
    }

    fun onHandlerInvalidated() {
        // 正常終了時はシステムの応答に続いて純正側がハンドラーを破棄する。
        if (!finished) cancel("invalidated")
    }

    fun tryResume(resumed: Boolean) {
        if (finished && resumed) close(true, "home-resumed")
    }

    fun cancel(reason: String) = close(false, reason)

    private fun close(launch: Boolean, reason: String) {
        if (closed) return
        closed = true
        val request = pending
        pending = null
        release(request, launch, reason)
    }
}
