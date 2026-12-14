package net.ryuya_dev.fjhometweaks.hook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RecentsFinishRollbackTest {
    private class TaskInfo(val home: Boolean)

    private class TaskState(val mTaskInfo: TaskInfo?)

    private class RecentsController {
        var mStartApp = true
        var mWillFinishToHome = false
        var mState = 1
        var mPausingTasks: ArrayList<TaskState>? = arrayListOf()
        var mOpeningTasks: ArrayList<TaskState>? = arrayListOf()
    }

    private val home = TaskState(TaskInfo(true))
    private val first = TaskState(TaskInfo(false))
    private val second = TaskState(TaskInfo(false))
    private val controller = RecentsController().apply {
        mPausingTasks = arrayListOf(home, first)
        mOpeningTasks = arrayListOf(second)
    }
    private val rollback = RecentsFinishRollback(RecentsController::class.java, TaskState::class.java) {
        (it as TaskInfo).home
    }

    private fun finish(toHome: Boolean = false): Pair<Int, Int>? {
        var result: Pair<Int, Int>? = null
        rollback.normalize(controller, toHome) { moved, remaining -> result = moved to remaining }
        return result
    }

    private fun assertUnchanged(toHome: Boolean = false) {
        val state = controller.mState
        val pausing = controller.mPausingTasks?.toList()
        val opening = controller.mOpeningTasks?.toList()
        assertNull(finish(toHome))
        assertEquals(state, controller.mState)
        assertEquals(pausing, controller.mPausingTasks)
        assertEquals(opening, controller.mOpeningTasks)
    }

    @Test fun ordinaryLaunch() {
        controller.mState = 0
        assertUnchanged()
    }

    @Test fun switchedRollbackKeepsOnlyHomeAndCanRepeat() {
        val recents = TaskState(TaskInfo(true))
        val third = TaskState(TaskInfo(false))
        controller.mPausingTasks!!.addAll(listOf(recents, third))
        assertEquals(2 to 2, finish())
        assertEquals(listOf(home, recents), controller.mPausingTasks)
        assertEquals(listOf(second, first, third), controller.mOpeningTasks)
        assertEquals(0, controller.mState)
        assertUnchanged()
    }

    @Test fun switchedRollbackSkipsExistingOpeningEntry() {
        controller.mOpeningTasks!!.add(first)
        assertEquals(1 to 1, finish())
        assertEquals(listOf(home), controller.mPausingTasks)
        assertEquals(listOf(second, first), controller.mOpeningTasks)
        assertEquals(0, controller.mState)
    }

    @Test fun missingHomePreservesState() {
        controller.mPausingTasks!!.remove(home)
        assertEquals(1 to 0, finish())
        assertEquals(emptyList<TaskState>(), controller.mPausingTasks)
        assertEquals(listOf(second, first), controller.mOpeningTasks)
        assertEquals(1, controller.mState)
    }

    @Test fun appCommit() {
        controller.mWillFinishToHome = true
        assertUnchanged()
    }

    @Test fun explicitFinishToHome() = assertUnchanged(toHome = true)

    @Test fun nonAppTransition() {
        controller.mStartApp = false
        assertUnchanged()
    }

    @Test fun missingPausingTasks() {
        controller.mPausingTasks = null
        assertUnchanged()
    }

    @Test fun missingOpeningTasks() {
        controller.mOpeningTasks = null
        assertUnchanged()
    }

    @Test fun missingTaskInfoPreservesBothLists() {
        controller.mPausingTasks!!.add(TaskState(null))
        assertUnchanged()
    }
}
