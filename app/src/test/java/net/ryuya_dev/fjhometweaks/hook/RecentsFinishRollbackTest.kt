package net.ryuya_dev.fjhometweaks.hook

import net.ryuya_dev.fjhometweaks.anim.TaskKind
import net.ryuya_dev.fjhometweaks.anim.classifyTask
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RecentsFinishRollbackTest {
    private class TaskInfo(val type: Int, val homeCategory: Boolean = false)

    private class TaskState(val mTaskInfo: Any?, val mToken: Any? = Any())

    private class RecentsController {
        var mStartApp = true
        var mWillFinishToHome = false
        var mState = 1
        var mPausingTasks: ArrayList<Any?>? = arrayListOf()
        var mOpeningTasks: ArrayList<Any?>? = arrayListOf()
    }

    private val home = TaskState(TaskInfo(2))
    private val first = TaskState(TaskInfo(1))
    private val second = TaskState(TaskInfo(1))
    private val controller = RecentsController().apply {
        mPausingTasks = arrayListOf(home, first)
        mOpeningTasks = arrayListOf(second)
    }
    private var owned = true
    private val rollback = RecentsFinishRollback(RecentsController::class.java, TaskState::class.java) {
        val info = it as? TaskInfo ?: return@RecentsFinishRollback TaskKind.UNKNOWN
        classifyTask(info.type, null) { info.homeCategory }
    }

    private fun finish(toHome: Boolean = false): Pair<Int, Int>? {
        var result: Pair<Int, Int>? = null
        rollback.normalize(controller, toHome, owned) { moved, remaining -> result = moved to remaining }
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

    @Test fun reopenedTaskRollsBackEvenWhenStateIsZero() {
        controller.mState = 0
        assertEquals(1 to 1, finish())
        assertEquals(listOf(home), controller.mPausingTasks)
        assertEquals(listOf(second, first), controller.mOpeningTasks)
        assertEquals(0, controller.mState)
        assertUnchanged()
    }

    @Test fun ordinaryLaunchWithOnlyHomePreservesState() {
        controller.mState = 0
        controller.mPausingTasks = arrayListOf(home)
        assertUnchanged()
    }

    @Test fun switchedWithoutPausingAppKeepsStateAndRecents() {
        controller.mPausingTasks = arrayListOf(home, TaskState(TaskInfo(3)))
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

    @Test fun distinctTaskStatesWithEqualTokensPreferExistingOpeningAndFirstPausingEntry() {
        data class Token(val id: Int)
        val existing = TaskState(TaskInfo(1), Token(1))
        val next = TaskState(TaskInfo(1), Token(2))
        controller.mOpeningTasks = arrayListOf(existing, TaskState(TaskInfo(1), Token(1)))
        controller.mPausingTasks = arrayListOf(
            home, TaskState(TaskInfo(1), Token(1)), next, TaskState(TaskInfo(1), Token(2)),
        )
        assertEquals(3 to 1, finish())
        assertEquals(listOf(home), controller.mPausingTasks)
        assertEquals(listOf(existing, next), controller.mOpeningTasks)
        assertUnchanged()
    }

    @Test fun conflictingKindsForSameTokenPreserveBothLists() {
        controller.mOpeningTasks!!.add(TaskState(TaskInfo(1), home.mToken))
        assertUnchanged()
    }

    @Test fun missingTokenPreservesBothLists() {
        controller.mPausingTasks!!.add(TaskState(TaskInfo(1), null))
        assertUnchanged()
    }

    @Test fun malformedEntryInEitherListPreservesBothLists() {
        for (tasks in listOf(controller.mPausingTasks!!, controller.mOpeningTasks!!)) {
            for (invalid in listOf(Any(), null, TaskState(TaskInfo(0)), TaskState(Any()))) {
                tasks.add(invalid)
                assertUnchanged()
                tasks.removeAt(tasks.lastIndex)
            }
        }
    }

    @Test fun aliasedListsPreserveState() {
        controller.mOpeningTasks = controller.mPausingTasks
        assertUnchanged()
    }

    @Test fun missingHomePreservesState() {
        controller.mPausingTasks!!.remove(home)
        assertUnchanged()
    }

    @Test fun foreignSessionPreservesState() {
        owned = false
        assertUnchanged()
    }

    @Test fun recentsAloneDoesNotProveHome() {
        controller.mPausingTasks = arrayListOf(TaskState(TaskInfo(3)), first)
        assertUnchanged()
    }

    @Test fun unknownActivityTypeDoesNotBecomeApp() {
        controller.mPausingTasks!!.add(TaskState(TaskInfo(0)))
        assertUnchanged()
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
