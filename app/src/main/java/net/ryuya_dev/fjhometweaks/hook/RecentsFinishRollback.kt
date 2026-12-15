package net.ryuya_dev.fjhometweaks.hook

import net.ryuya_dev.fjhometweaks.anim.TaskKind

/** 割り込み起動を取り消すとき、純正の終了処理がホームだけを最前面に戻せるようにする。 */
internal class RecentsFinishRollback(
    controllerClass: Class<*>,
    taskStateClass: Class<*>,
    private val taskKind: (Any) -> TaskKind,
) {
    private fun Class<*>.field(name: String) = getDeclaredField(name).apply { isAccessible = true }

    private val startApp = controllerClass.field("mStartApp")
    private val willFinishToHome = controllerClass.field("mWillFinishToHome")
    private val state = controllerClass.field("mState")
    private val pausingTasks = controllerClass.field("mPausingTasks")
    private val openingTasks = controllerClass.field("mOpeningTasks")
    private val taskInfo = taskStateClass.field("mTaskInfo")
    private val taskToken = taskStateClass.field("mToken")

    fun normalize(
        controller: Any,
        toHome: Boolean,
        ownsSession: Boolean,
        onNormalized: (moved: Int, remaining: Int) -> Unit,
    ) {
        // 既存タスクの再オープンでは、混在していても M08 の mState は 0 のままになる。
        if (!ownsSession || toHome || !startApp.getBoolean(controller) ||
            willFinishToHome.getBoolean(controller)
        ) return
        @Suppress("UNCHECKED_CAST")
        val pausing = pausingTasks.get(controller) as? ArrayList<Any?> ?: return
        @Suppress("UNCHECKED_CAST")
        val opening = openingTasks.get(controller) as? ArrayList<Any?> ?: return
        if (pausing === opening) return

        // 両リストを検証し終えるまでは、純正のリストと状態に触れない。
        val kinds = HashMap<Any, TaskKind>()
        val nextOpening = ArrayList<Any>()
        val remaining = ArrayList<Any>()
        var hasHome = false
        for (tasks in listOf(opening, pausing)) {
            for (task in tasks) {
                if (task == null || !taskInfo.declaringClass.isInstance(task)) return
                val token = taskToken.get(task) ?: return
                val kind = taskKind(taskInfo.get(task) ?: return)
                if (kind == TaskKind.UNKNOWN) return
                val previous = kinds.put(token, kind)
                if (previous != null && previous != kind) return

                // 同じトークンなら、すでにオープン側にあるタスクのサーフェスを優先する。
                if (kind == TaskKind.APP) {
                    if (previous == null) nextOpening.add(task)
                } else if (tasks === pausing) {
                    if (kind == TaskKind.HOME) hasHome = true
                    remaining.add(task)
                } else {
                    nextOpening.add(task)
                }
            }
        }
        val moved = pausing.size - remaining.size
        if (!hasHome || moved == 0) return
        state.setInt(controller, 0)
        opening.clear()
        opening.addAll(nextOpening)
        pausing.clear()
        pausing.addAll(remaining)
        onNormalized(moved, remaining.size)
    }
}
