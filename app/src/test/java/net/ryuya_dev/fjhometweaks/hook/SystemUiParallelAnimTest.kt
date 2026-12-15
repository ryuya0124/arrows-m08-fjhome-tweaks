package net.ryuya_dev.fjhometweaks.hook

import net.ryuya_dev.fjhometweaks.anim.TaskKind
import net.ryuya_dev.fjhometweaks.config.TweaksConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SystemUiParallelAnimTest {
    private interface Runner
    private class BothFields(val mRunner: Runner, val mListener: Runner)
    private class LegacyController(val mRunner: Runner)
    private class OtherListener(val mListener: Any, val mRunner: Runner)
    private class RenamedController(val callback: Runner)
    private class AmbiguousController(val first: Runner, val second: Runner)

    @Test fun listenerTakesPriorityOverLegacyRunner() {
        val field = resolveRecentsRunnerField(BothFields::class.java, Runner::class.java)
        assertEquals("mListener", field.name)
    }

    @Test fun legacyRunnerIsUsedWhenListenerIsMissingOrHasWrongType() {
        for (type in listOf(LegacyController::class.java, OtherListener::class.java)) {
            assertEquals("mRunner", resolveRecentsRunnerField(type, Runner::class.java).name)
        }
    }

    @Test fun unnamedRunnerMustBeUnique() {
        assertEquals("callback", resolveRecentsRunnerField(RenamedController::class.java, Runner::class.java).name)
        assertThrows(IllegalArgumentException::class.java) {
            resolveRecentsRunnerField(AmbiguousController::class.java, Runner::class.java)
        }
    }

    private class TaskState(val mTaskInfo: TaskKind, val mToken: Any = Any())

    private class WithoutClosingTasks {
        val mStartApp = true
        var mWillFinishToHome = false
        var mState = 1
        var mOpeningSeparateHome = true
        val mOpeningTasks = arrayListOf(TaskState(TaskKind.HOME))
        val mPausingTasks = arrayListOf(TaskState(TaskKind.APP))
    }

    private class WithoutSeparateHome {
        val mStartApp = true
        var mWillFinishToHome = true
        var mState = 1
        val mOpeningTasks = arrayListOf<TaskState>()
        val mPausingTasks = arrayListOf(TaskState(TaskKind.APP))
        val mClosingTasks = arrayListOf(TaskState(TaskKind.HOME))
    }

    private fun skipUnsupportedController(controller: Any) {
        val rollback = RecentsFinishRollback(controller.javaClass, TaskState::class.java) {
            error("未対応の構成でタスクを参照しました")
        }
        rollback.normalize(controller, toHome = false, ownsSession = true) { _, _, _ ->
            error("未対応の構成で終了処理を変更しました")
        }
    }

    @Test fun missingClosingFieldLeavesMergedLaunchUntouched() {
        val controller = WithoutClosingTasks()
        skipUnsupportedController(controller)
        assertEquals(1, controller.mState)
        assertTrue(controller.mOpeningSeparateHome)
        assertFalse(controller.mWillFinishToHome)
        assertEquals(TaskKind.HOME, controller.mOpeningTasks.single().mTaskInfo)
        assertEquals(TaskKind.APP, controller.mPausingTasks.single().mTaskInfo)
    }

    @Test fun missingSeparateHomeFieldLeavesCommitUntouched() {
        val controller = WithoutSeparateHome()
        skipUnsupportedController(controller)
        assertEquals(1, controller.mState)
        assertTrue(controller.mWillFinishToHome)
        assertTrue(controller.mOpeningTasks.isEmpty())
        assertEquals(TaskKind.APP, controller.mPausingTasks.single().mTaskInfo)
        assertEquals(TaskKind.HOME, controller.mClosingTasks.single().mTaskInfo)
    }

    private fun mixed(vararg changes: Pair<Int, TaskKind>) =
        hasMixedClosingTasks(changes.asList(), { it.first }, { it.second })

    @Test fun closingHomeAndAppAreMixedInEitherOrder() {
        for (homeMode in listOf(2, 4)) {
            for (appMode in listOf(2, 4)) {
                val home = homeMode to TaskKind.HOME
                val app = appMode to TaskKind.APP
                assertTrue(mixed(home, app, 1 to TaskKind.APP))
                assertTrue(mixed(app, 4 to TaskKind.UNKNOWN, home))
            }
        }
    }

    @Test fun openingOrChangingTasksNeverCountAsClosing() {
        for (mode in listOf(1, 3, 6)) {
            assertFalse(mixed(4 to TaskKind.HOME, mode to TaskKind.APP))
            assertFalse(mixed(mode to TaskKind.HOME, 2 to TaskKind.APP))
        }
    }

    @Test fun onlyClosingHomeOrOnlyClosingAppsAreSafe() {
        assertFalse(mixed())
        assertFalse(mixed(2 to TaskKind.HOME, 4 to TaskKind.RECENTS, 2 to TaskKind.UNKNOWN))
        assertFalse(mixed(2 to TaskKind.APP, 4 to TaskKind.APP, 2 to TaskKind.RECENTS))
    }

    @Test fun bothSettingsMustBeEnabled() {
        for (restore in listOf(false, true)) {
            for (parallel in listOf(false, true)) {
                val enabled = TweaksConfig.parallelAnimationEnabled { key, _ ->
                    when (key) {
                        TweaksConfig.KEY_RESTORE_OPEN_ANIMATION -> restore
                        TweaksConfig.KEY_PARALLEL_LAUNCH_ANIMATION -> parallel
                        else -> error("未知の設定キー $key")
                    }
                }
                assertEquals(restore && parallel, enabled)
            }
        }
    }

    @Test fun restorationPreservesNullAndResamplesAfterRecovery() {
        var value: Boolean? = null
        val flag = ReversibleFlag({ value }, { value = it })
        flag.set(true)
        flag.set(false)
        flag.restore()
        assertEquals(null, value)
        value = true
        flag.restore()
        assertEquals(true, value)
        flag.set(false)
        flag.restore()
        assertEquals(true, value)
    }

    @Test fun synchronousAndCallbackFailuresOnlyInvokeOriginalOnce() {
        var calls = 0
        var errors = 0
        val finish = TransitionFinish({ calls++ }, { errors++ })
        finish.run {
            finish.run { error("完了通知に失敗") }
            error("終了に失敗")
        }
        assertEquals(1, calls)
        assertEquals(2, errors)
    }
}
