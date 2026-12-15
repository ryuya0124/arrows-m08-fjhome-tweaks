package net.ryuya_dev.fjhometweaks.hook

/** 割り込み起動を取り消すとき、純正の終了処理がホームだけを最前面に戻せるようにする。 */
internal class RecentsFinishRollback(
    controllerClass: Class<*>,
    taskStateClass: Class<*>,
    private val isHomeTask: (Any) -> Boolean?,
) {
    private fun Class<*>.field(name: String) = getDeclaredField(name).apply { isAccessible = true }

    private val startApp = controllerClass.field("mStartApp")
    private val willFinishToHome = controllerClass.field("mWillFinishToHome")
    private val state = controllerClass.field("mState")
    private val pausingTasks = controllerClass.field("mPausingTasks")
    private val openingTasks = controllerClass.field("mOpeningTasks")
    private val taskInfo = taskStateClass.field("mTaskInfo")

    fun normalize(
        controller: Any,
        toHome: Boolean,
        onNormalized: (moved: Int, remaining: Int) -> Unit,
    ) {
        if (toHome || !startApp.getBoolean(controller) ||
            willFinishToHome.getBoolean(controller) || state.getInt(controller) == 0
        ) return
        val pausing = pausingTasks.get(controller) as? ArrayList<*> ?: return
        @Suppress("UNCHECKED_CAST")
        val opening = openingTasks.get(controller) as? ArrayList<Any> ?: return

        // 全件を先に判定し、フィールドの読み取り失敗で片方のリストだけが変わるのを防ぐ。
        val apps = ArrayList<Any>()
        for (task in pausing) {
            if (task == null || !taskInfo.declaringClass.isInstance(task)) return
            val info = taskInfo.get(task) ?: return
            val home = isHomeTask(info) ?: return
            if (!home) apps.add(task)
        }
        for (app in apps) {
            if (app !in opening) opening.add(app)
            pausing.remove(app)
        }
        if (pausing.isNotEmpty()) state.setInt(controller, 0)
        onNormalized(apps.size, pausing.size)
    }
}
