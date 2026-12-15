package net.ryuya_dev.fjhometweaks.hook

import net.ryuya_dev.fjhometweaks.anim.matchesHomeType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RecentsFinishRollbackTest {
    private class TaskInfo(val type: Int, val homeCategory: Boolean = false)

    private class TaskState(val mTaskInfo: Any?)

    private class RecentsController {
        var mStartApp = true
        var mWillFinishToHome = false
        var mState = 1
        var mPausingTasks: ArrayList<TaskState?>? = arrayListOf()
        var mOpeningTasks: ArrayList<TaskState>? = arrayListOf()
    }

    private val home = TaskState(TaskInfo(2))
    private val first = TaskState(TaskInfo(1))
    private val second = TaskState(TaskInfo(1))
    private val controller = RecentsController().apply {
        mPausingTasks = arrayListOf(home, first)
        mOpeningTasks = arrayListOf(second)
    }
    private val rollback = RecentsFinishRollback(RecentsController::class.java, TaskState::class.java) {
        val info = it as? TaskInfo ?: return@RecentsFinishRollback null
        matchesHomeType(info.type, includeRecents = true) { info.homeCategory }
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
        val recents = TaskState(TaskInfo(3))
        val third = TaskState(TaskInfo(1))
        controller.mPausingTasks!!.addAll(listOf(recents, third))
        assertEquals(2 to 2, finish())
        assertEquals(listOf(home, recents), controller.mPausingTasks)
        assertEquals(listOf(second, first, third), controller.mOpeningTasks)
        assertEquals(0, controller.mState)
        assertUnchanged()
    }

    @Test fun standardActivityCannotBeRetainedByHomeCategory() {
        val addItem = TaskState(TaskInfo(1, homeCategory = true))
        val unknown = TaskState(TaskInfo(0, homeCategory = true))
        controller.mPausingTasks = arrayListOf(home, addItem, unknown)
        assertEquals(1 to 2, finish())
        assertEquals(listOf(home, unknown), controller.mPausingTasks)
        assertEquals(listOf(second, addItem), controller.mOpeningTasks)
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

    @Test fun nullPausingEntryPreservesBothLists() {
        controller.mPausingTasks!!.add(null)
        assertUnchanged()
    }

    @Test fun unknownTaskInfoPreservesBothLists() {
        controller.mPausingTasks!!.add(TaskState(Any()))
        assertUnchanged()
    }

    @Test fun missingTaskInfoPreservesBothLists() {
        controller.mPausingTasks!!.add(TaskState(null))
        assertUnchanged()
    }
}
