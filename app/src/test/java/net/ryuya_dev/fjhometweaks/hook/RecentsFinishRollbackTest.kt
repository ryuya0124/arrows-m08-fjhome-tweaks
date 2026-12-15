package net.ryuya_dev.fjhometweaks.hook

import net.ryuya_dev.fjhometweaks.anim.TaskKind
import net.ryuya_dev.fjhometweaks.anim.classifyTask
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class RecentsFinishRollbackTest {
    private class TaskInfo(val type: Int, val homeCategory: Boolean = false)

    private class TaskState(val mTaskInfo: Any?, val mToken: Any? = Any())

    private class RecentsController {
        var mStartApp = true
        var mWillFinishToHome = false
        var mState = 1
        var mOpeningSeparateHome = false
        var mClosingTasks: ArrayList<Any?>? = arrayListOf()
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

    private data class Normalization(val mode: String, val moved: Int, val remaining: Int)

    private fun finish(toHome: Boolean = false): Normalization? {
        val opening = controller.mOpeningTasks
        val pausing = controller.mPausingTasks
        val closing = controller.mClosingTasks
        var result: Normalization? = null
        rollback.normalize(controller, toHome, owned) { mode, moved, remaining ->
            assertNull(result)
            result = Normalization(mode, moved, remaining)
        }
        assertSame(opening, controller.mOpeningTasks)
        assertSame(pausing, controller.mPausingTasks)
        assertSame(closing, controller.mClosingTasks)
        return result
    }

    private fun assertUnchanged(toHome: Boolean = false) {
        val state = controller.mState
        val startApp = controller.mStartApp
        val commitApp = controller.mWillFinishToHome
        val separateHome = controller.mOpeningSeparateHome
        val pausing = controller.mPausingTasks?.toList()
        val opening = controller.mOpeningTasks?.toList()
        val closing = controller.mClosingTasks?.toList()
        assertNull(finish(toHome))
        assertEquals(state, controller.mState)
        assertEquals(startApp, controller.mStartApp)
        assertEquals(commitApp, controller.mWillFinishToHome)
        assertEquals(separateHome, controller.mOpeningSeparateHome)
        assertEquals(pausing, controller.mPausingTasks)
        assertEquals(opening, controller.mOpeningTasks)
        assertEquals(closing, controller.mClosingTasks)
    }

    private fun assertReturnedHome(vararg hiddenApps: TaskState) {
        assertEquals(false, controller.mWillFinishToHome)
        assertEquals(0, controller.mState)
        assertEquals(false, controller.mOpeningSeparateHome)
        assertEquals(listOf(home), controller.mPausingTasks)
        assertEquals(hiddenApps.toList(), controller.mOpeningTasks)
        assertEquals(emptyList<Any>(), controller.mClosingTasks)
        assertUnchanged()
    }

    @Test fun appDeathMergedIntoLaunchReturnsHomeAfterReverse() {
        // 実機の遷移 #778 が #777 にマージされ、終了したアプリとホームの位置が入れ替わった。
        controller.mState = 0
        controller.mOpeningSeparateHome = true
        controller.mOpeningTasks = arrayListOf(home)
        controller.mPausingTasks = arrayListOf(first)
        assertEquals(Normalization("RETURN_HOME", 2, 1), finish())
        assertReturnedHome(first)
    }

    @Test fun closingHomeIsRestoredAndOpeningAppStaysFirst() {
        controller.mPausingTasks = arrayListOf(first)
        controller.mClosingTasks = arrayListOf(home)
        assertEquals(Normalization("RETURN_HOME", 2, 1), finish())
        assertReturnedHome(second, first)
    }

    @Test fun closingAppsAreHiddenAndRecentsAreRestored() {
        val recents = TaskState(TaskInfo(3))
        val third = TaskState(TaskInfo(1))
        controller.mClosingTasks = arrayListOf(third, recents)
        assertEquals(Normalization("RETURN_HOME", 3, 2), finish())
        assertEquals(listOf(second, first, third), controller.mOpeningTasks)
        assertEquals(listOf(home, recents), controller.mPausingTasks)
        assertEquals(emptyList<Any>(), controller.mClosingTasks)
        assertUnchanged()
    }

    @Test fun separateHomeFlagAloneIsCleared() {
        controller.mState = 0
        controller.mPausingTasks = arrayListOf(home)
        controller.mOpeningSeparateHome = true
        assertEquals(Normalization("RETURN_HOME", 0, 1), finish())
        assertReturnedHome(second)
    }

    @Test fun openingSurfaceWinsOverPausingAndClosingEvenForHome() {
        val staleHome = TaskState(TaskInfo(2), home.mToken)
        val staleApp = TaskState(TaskInfo(1), first.mToken)
        controller.mOpeningTasks = arrayListOf(home, second)
        controller.mPausingTasks = arrayListOf(staleHome, first, TaskState(TaskInfo(1), second.mToken))
        controller.mClosingTasks = arrayListOf(staleHome, staleApp, TaskState(TaskInfo(1), second.mToken))
        assertEquals(Normalization("RETURN_HOME", 7, 1), finish())
        assertReturnedHome(second, first)
    }

    @Test fun reopenedTaskRollsBackEvenWhenStateIsZero() {
        controller.mState = 0
        assertEquals(Normalization("RETURN_HOME", 1, 1), finish())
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

    @Test fun switchedWithoutPausingAppResetsOnlyState() {
        val recents = TaskState(TaskInfo(3))
        controller.mPausingTasks = arrayListOf(home, recents)
        assertEquals(Normalization("RETURN_HOME", 0, 2), finish())
        assertEquals(listOf(home, recents), controller.mPausingTasks)
        assertEquals(0, controller.mState)
        assertUnchanged()
    }

    @Test fun switchedRollbackKeepsOnlyHomeAndCanRepeat() {
        val recents = TaskState(TaskInfo(3))
        val third = TaskState(TaskInfo(1))
        controller.mPausingTasks!!.addAll(listOf(recents, third))
        assertEquals(Normalization("RETURN_HOME", 2, 2), finish())
        assertEquals(listOf(home, recents), controller.mPausingTasks)
        assertEquals(listOf(second, first, third), controller.mOpeningTasks)
        assertEquals(0, controller.mState)
        assertUnchanged()
    }

    @Test fun standardActivityCannotBeRetainedByHomeCategory() {
        val addItem = TaskState(TaskInfo(1, homeCategory = true))
        val unknown = TaskState(TaskInfo(0, homeCategory = true))
        controller.mPausingTasks = arrayListOf(home, addItem, unknown)
        assertEquals(Normalization("RETURN_HOME", 1, 2), finish())
        assertEquals(listOf(home, unknown), controller.mPausingTasks)
        assertEquals(listOf(second, addItem), controller.mOpeningTasks)
    }

    @Test fun switchedRollbackSkipsExistingOpeningEntry() {
        controller.mOpeningTasks!!.add(first)
        assertEquals(Normalization("RETURN_HOME", 1, 1), finish())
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
        assertEquals(Normalization("RETURN_HOME", 4, 1), finish())
        assertEquals(listOf(home), controller.mPausingTasks)
        assertEquals(listOf(existing, next), controller.mOpeningTasks)
        assertUnchanged()
    }

    @Test fun conflictingKindsForSameTokenPreserveAllLists() {
        controller.mOpeningTasks!!.add(TaskState(TaskInfo(1), home.mToken))
        assertUnchanged()
    }

    @Test fun missingTokenPreservesAllLists() {
        controller.mPausingTasks!!.add(TaskState(TaskInfo(1), null))
        assertUnchanged()
    }

    @Test fun malformedEntryInAnyListPreservesAllLists() {
        for (tasks in listOf(controller.mOpeningTasks!!, controller.mPausingTasks!!, controller.mClosingTasks!!)) {
            for (invalid in listOf(
                Any(), null, TaskState(TaskInfo(0)), TaskState(Any()), TaskState(null), TaskState(TaskInfo(1), null),
            )) {
                tasks.add(invalid)
                assertUnchanged()
                tasks.removeAt(tasks.lastIndex)
            }
        }
    }

    @Test fun aliasedListsPreserveState() {
        val opening = controller.mOpeningTasks
        controller.mOpeningTasks = controller.mPausingTasks
        assertUnchanged()
        controller.mOpeningTasks = opening
        controller.mClosingTasks = controller.mPausingTasks
        assertUnchanged()
        controller.mClosingTasks = opening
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

    @Test fun nullPausingEntryPreservesAllLists() {
        controller.mPausingTasks!!.add(null)
        assertUnchanged()
    }

    @Test fun unknownTaskInfoPreservesAllLists() {
        controller.mPausingTasks!!.add(TaskState(Any()))
        assertUnchanged()
    }

    @Test fun missingTaskInfoPreservesAllLists() {
        controller.mPausingTasks!!.add(TaskState(null))
        assertUnchanged()
    }

    @Test fun missingClosingTasksPreservesState() {
        controller.mClosingTasks = null
        assertUnchanged()
    }

    @Test fun conflictingClosingKindPreventsFallbackAndCancelBeforeAnyWrites() {
        controller.mWillFinishToHome = true
        controller.mOpeningTasks = arrayListOf()
        controller.mClosingTasks = arrayListOf(second, TaskState(TaskInfo(3), home.mToken))
        assertUnchanged()
        assertUnchanged(toHome = true)
    }

    @Test fun invalidClosingEntryPreventsMixedAppCommit() {
        controller.mWillFinishToHome = true
        controller.mOpeningSeparateHome = true
        controller.mOpeningTasks = arrayListOf(second, home)
        controller.mClosingTasks = arrayListOf(first, null)
        assertUnchanged()
    }

    @Test fun commitMovesOnlyOpeningHomeAndRecentsAndKeepsOtherAppsInPlace() {
        val recents = TaskState(TaskInfo(3))
        val third = TaskState(TaskInfo(1))
        controller.mWillFinishToHome = true
        controller.mOpeningSeparateHome = true
        controller.mOpeningTasks = arrayListOf(second, home, recents)
        controller.mPausingTasks = arrayListOf(first)
        controller.mClosingTasks = arrayListOf(third)
        assertEquals(Normalization("COMMIT_APP", 2, 3), finish())
        assertEquals(listOf(second), controller.mOpeningTasks)
        assertEquals(listOf(home, recents, first), controller.mPausingTasks)
        assertEquals(listOf(third), controller.mClosingTasks)
        assertEquals(true, controller.mWillFinishToHome)
        assertEquals(false, controller.mOpeningSeparateHome)
        assertEquals(1, controller.mState)
        assertUnchanged()
    }

    @Test fun commitNeverHidesTheOpeningSurfaceThroughAStaleDuplicate() {
        controller.mWillFinishToHome = true
        controller.mOpeningSeparateHome = true
        controller.mPausingTasks!!.add(TaskState(TaskInfo(1), second.mToken))
        controller.mClosingTasks = arrayListOf(TaskState(TaskInfo(1), second.mToken))
        assertEquals(Normalization("DEDUPLICATE", 2, 2), finish())
        assertEquals(listOf(second), controller.mOpeningTasks)
        assertEquals(listOf(home, first), controller.mPausingTasks)
        assertEquals(emptyList<Any>(), controller.mClosingTasks)
        assertEquals(true, controller.mOpeningSeparateHome)
        assertUnchanged()
    }

    @Test fun commitAfterAppDeathFallsBackToHome() {
        controller.mWillFinishToHome = true
        controller.mOpeningSeparateHome = true
        controller.mOpeningTasks = arrayListOf(home)
        controller.mPausingTasks = arrayListOf(first)
        controller.mClosingTasks = arrayListOf(second)
        assertEquals(Normalization("FALLBACK_HOME", 3, 1), finish())
        assertReturnedHome(first, second)
    }

    @Test fun commitWithoutAnyAppCanRecoverByChangingOnlyCommitFlag() {
        controller.mWillFinishToHome = true
        controller.mState = 0
        controller.mOpeningTasks = arrayListOf()
        controller.mPausingTasks = arrayListOf(home)
        assertEquals(Normalization("FALLBACK_HOME", 0, 1), finish())
        assertReturnedHome()
    }

    @Test fun commitCanRecoverHomeFromClosingWhenOpeningIsEmpty() {
        controller.mWillFinishToHome = true
        controller.mOpeningTasks = arrayListOf()
        controller.mPausingTasks = arrayListOf(first)
        controller.mClosingTasks = arrayListOf(home)
        assertEquals(Normalization("FALLBACK_HOME", 2, 1), finish())
        assertReturnedHome(first)
    }

    @Test fun ordinaryAppCommitDoesNotClearFlags() {
        controller.mWillFinishToHome = true
        controller.mOpeningSeparateHome = true
        controller.mPausingTasks = arrayListOf(home)
        assertUnchanged()
    }

    @Test fun cancelWithEmptyOpeningShowsHomeAndHidesApps() {
        controller.mOpeningTasks = arrayListOf()
        assertEquals(Normalization("CANCEL_HOME", 1, 1), finish(toHome = true))
        assertEquals(listOf(home), controller.mOpeningTasks)
        assertEquals(listOf(first), controller.mPausingTasks)
        assertEquals(emptyList<Any>(), controller.mClosingTasks)
        assertEquals(true, controller.mOpeningSeparateHome)
        assertEquals(false, controller.mWillFinishToHome)
        assertEquals(1, controller.mState)
        assertUnchanged(toHome = true)
    }

    @Test fun cancelWithOnlyRecentsOpeningRecoversClosingHomeEvenDuringCommit() {
        val recents = TaskState(TaskInfo(3))
        controller.mWillFinishToHome = true
        controller.mOpeningTasks = arrayListOf(recents)
        controller.mPausingTasks = arrayListOf(first)
        controller.mClosingTasks = arrayListOf(home, second)
        assertEquals(Normalization("CANCEL_HOME", 2, 2), finish(toHome = true))
        assertEquals(listOf(recents, home), controller.mOpeningTasks)
        assertEquals(listOf(first, second), controller.mPausingTasks)
        assertEquals(emptyList<Any>(), controller.mClosingTasks)
        assertEquals(true, controller.mOpeningSeparateHome)
        assertEquals(true, controller.mWillFinishToHome)
        assertEquals(1, controller.mState)
        assertUnchanged(toHome = true)
    }

    @Test fun cancelWithOpeningHomePreservesOriginalBranch() {
        controller.mOpeningTasks = arrayListOf(home)
        controller.mPausingTasks = arrayListOf(first)
        assertUnchanged(toHome = true)
    }

    @Test fun recentsWithoutHomeCannotTriggerFallbackOrCancelRecovery() {
        controller.mWillFinishToHome = true
        controller.mOpeningTasks = arrayListOf()
        controller.mPausingTasks = arrayListOf(TaskState(TaskInfo(3)), first)
        assertUnchanged()
        assertUnchanged(toHome = true)
    }

    @Test fun everyMergedPlacementWithHomeKeepsAVisibleTargetAndIsIdempotent() {
        val lists = listOf(controller.mOpeningTasks!!, controller.mPausingTasks!!, controller.mClosingTasks!!)
        val optionalLists = lists + listOf(null)
        val recents = TaskState(TaskInfo(3))
        val flags = listOf(false, true)
        // ホームは必ず存在し、アプリと履歴は消滅した場合も含める。
        for (homeList in lists) for (appList in optionalLists) for (recentsList in optionalLists) {
            for (toHome in flags) for (commit in flags) for (separate in flags) for (state in 0..1) {
                lists.forEach { it.clear() }
                homeList.add(home)
                appList?.add(first)
                recentsList?.add(recents)
                controller.mWillFinishToHome = commit
                controller.mOpeningSeparateHome = separate
                controller.mState = state
                val before = lists.flatten()
                val appWasOpening = appList === controller.mOpeningTasks

                finish(toHome)

                // 純正の終了処理が表示する側に、確定先のサーフェスが残っていることを確認する。
                val showPausing = !toHome && !controller.mWillFinishToHome && controller.mState == 0
                val visible = if (showPausing) controller.mPausingTasks!! else controller.mOpeningTasks!!
                val expected = if (appWasOpening && (toHome || commit)) first else home
                assertTrue(expected in visible)
                assertEquals(before.size, lists.sumOf { it.size })
                assertEquals(before.toSet(), lists.flatten().toSet())
                assertUnchanged(toHome)
            }
        }
    }

    @Test fun foreignAndNonAppSessionsSkipClassificationForEveryFinishPath() {
        val guarded = RecentsFinishRollback(RecentsController::class.java, TaskState::class.java) {
            error("介入対象外のタスクを参照しました")
        }
        for (ownsSession in listOf(false, true)) {
            controller.mStartApp = !ownsSession
            for (commit in listOf(false, true)) {
                controller.mWillFinishToHome = commit
                for (toHome in listOf(false, true)) {
                    guarded.normalize(controller, toHome, ownsSession) { _, _, _ -> error("介入対象外です") }
                }
            }
        }
    }
}
