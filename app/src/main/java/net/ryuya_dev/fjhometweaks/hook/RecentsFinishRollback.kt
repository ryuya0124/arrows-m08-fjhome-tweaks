package net.ryuya_dev.fjhometweaks.hook

import java.lang.reflect.Field
import net.ryuya_dev.fjhometweaks.anim.TaskKind

/** 遷移のマージ後も、純正の終了処理が並列起動の確定先を表示できるようにする。 */
internal class RecentsFinishRollback(
    controllerClass: Class<*>,
    taskStateClass: Class<*>,
    private val taskKind: (Any) -> TaskKind,
) {
    private enum class Mode { RETURN_HOME, COMMIT_APP, FALLBACK_HOME, CANCEL_HOME, DEDUPLICATE }

    private class Task(val value: Any, val kind: TaskKind, val source: TaskList)

    private class TaskList(val current: ArrayList<Any?>) {
        val next = ArrayList<Any>()

        fun applyChanges() {
            if (current.size == next.size && current.indices.all { current[it] === next[it] }) return
            current.clear()
            current.addAll(next)
        }
    }

    private fun Class<*>.field(name: String) = getDeclaredField(name).apply { isAccessible = true }

    private fun Class<*>.optionalField(name: String) = try {
        field(name)
    } catch (_: NoSuchFieldException) {
        null
    }

    @Suppress("UNCHECKED_CAST")
    private fun Field.tasks(controller: Any) = (get(controller) as? ArrayList<Any?>)?.let(::TaskList)

    private val startApp = controllerClass.field("mStartApp")
    private val willFinishToHome = controllerClass.field("mWillFinishToHome")
    private val state = controllerClass.field("mState")
    private val pausingTasks = controllerClass.field("mPausingTasks")
    private val openingTasks = controllerClass.field("mOpeningTasks")
    private val closingTasks = controllerClass.optionalField("mClosingTasks")
    private val openingSeparateHome = controllerClass.optionalField("mOpeningSeparateHome")
    private val taskInfo = taskStateClass.field("mTaskInfo")
    private val taskToken = taskStateClass.field("mToken")

    fun normalize(
        controller: Any,
        toHome: Boolean,
        ownsSession: Boolean,
        onNormalized: (mode: String, moved: Int, remaining: Int) -> Unit,
    ) {
        if (!ownsSession || !startApp.getBoolean(controller)) return
        val opening = openingTasks.tasks(controller) ?: return
        val pausing = pausingTasks.tasks(controller) ?: return
        val closing = closingTasks?.tasks(controller) ?: return
        val separateHome = openingSeparateHome ?: return
        if (pausing.current === opening.current || pausing.current === closing.current ||
            opening.current === closing.current
        ) return

        val tasks = validatedTasks(opening, pausing, closing) ?: return
        val commitApp = willFinishToHome.getBoolean(controller)
        val hasHome = tasks.any { it.kind == TaskKind.HOME }
        val openingApp = tasks.any { it.source === opening && it.kind == TaskKind.APP }
        val openingHome = tasks.any { it.source === opening && it.kind == TaskKind.HOME }
        val duplicates = opening.current.size + pausing.current.size + closing.current.size - tasks.size
        val mode = when {
            // キャンセル時は純正が開始側を表示する。履歴だけではホームを代替できない。
            toHome && !openingApp && !openingHome && hasHome -> Mode.CANCEL_HOME
            !toHome && !commitApp && hasHome -> Mode.RETURN_HOME
            // 起動先が終了していたら、アプリ確定を取り消してホーム復帰の分岐に戻す。
            !toHome && commitApp && !openingApp && hasHome -> Mode.FALLBACK_HOME
            !toHome && commitApp && openingApp &&
                tasks.any { it.source === opening && it.kind != TaskKind.APP } -> Mode.COMMIT_APP
            duplicates > 0 -> Mode.DEDUPLICATE
            else -> return
        }

        // 移動数には重複の除去も含め、残数は純正の一時停止リストの件数とする。
        var moved = duplicates
        for (task in tasks) {
            val app = task.kind == TaskKind.APP
            val destination = when (mode) {
                // ホーム復帰時だけは一時停止側が表示され、開始側が非表示になる。
                Mode.RETURN_HOME, Mode.FALLBACK_HOME -> if (app) opening else pausing
                Mode.CANCEL_HOME -> if (app) pausing else opening
                Mode.COMMIT_APP -> if (!app && task.source === opening) pausing else task.source
                Mode.DEDUPLICATE -> task.source
            }
            if (destination !== task.source) moved++
            destination.next.add(task.value)
        }

        val returnHome = mode == Mode.RETURN_HOME || mode == Mode.FALLBACK_HOME
        val resetState = returnHome && state.getInt(controller) != 0
        val separate = separateHome.getBoolean(controller)
        val nextSeparate = when (mode) {
            Mode.CANCEL_HOME -> true
            Mode.DEDUPLICATE -> separate
            else -> false
        }
        if (moved == 0 && !resetState && separate == nextSeparate && mode != Mode.FALLBACK_HOME) return

        if (mode == Mode.FALLBACK_HOME) willFinishToHome.setBoolean(controller, false)
        if (resetState) state.setInt(controller, 0)
        if (separate != nextSeparate) separateHome.setBoolean(controller, nextSeparate)
        opening.applyChanges()
        pausing.applyChanges()
        closing.applyChanges()
        onNormalized(mode.name, moved, pausing.next.size)
    }

    private fun validatedTasks(vararg sources: TaskList): Collection<Task>? {
        // 先に現れたサーフェスを残す。重複分も含めて全件を検証するまで純正の状態には触れない。
        val tasks = LinkedHashMap<Any, Task>()
        for (source in sources) {
            for (task in source.current) {
                if (task == null || !taskInfo.declaringClass.isInstance(task)) return null
                val token = taskToken.get(task) ?: return null
                val kind = taskKind(taskInfo.get(task) ?: return null)
                if (kind == TaskKind.UNKNOWN) return null
                val previous = tasks[token]
                if (previous == null) {
                    tasks[token] = Task(task, kind, source)
                } else if (previous.kind != kind) {
                    return null
                }
            }
        }
        return tasks.values
    }
}
