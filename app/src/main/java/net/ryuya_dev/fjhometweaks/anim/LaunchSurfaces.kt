package net.ryuya_dev.fjhometweaks.anim

import android.app.ActivityManager
import android.content.Intent
import android.view.RemoteAnimationTarget
import android.view.SurfaceControl
import android.view.SurfaceControl.Transaction

private val activityTypeField =
    runCatching { ActivityManager.RunningTaskInfo::class.java.getField("topActivityType") }
        .getOrNull()

private val configurationField =
    runCatching { RemoteAnimationTarget::class.java.getField("windowConfiguration") }.getOrNull()
private val activityTypeGetter =
    runCatching { configurationField?.type?.getMethod("getActivityType") }.getOrNull()

internal enum class TaskKind { APP, HOME, RECENTS, UNKNOWN }

/** 種別が食い違う場合や未対応の種別では、通常タスクの変形を許可しない。 */
internal inline fun classifyTask(
    taskType: Int?,
    windowType: Int?,
    hasHomeCategory: () -> Boolean,
): TaskKind {
    val task = taskType?.takeUnless { it == 0 }
    val window = windowType?.takeUnless { it == 0 }
    if (task != null && window != null && task != window) return TaskKind.UNKNOWN
    return when (task ?: window) {
        1 -> if (task == null && hasHomeCategory()) TaskKind.UNKNOWN else TaskKind.APP
        2 -> TaskKind.HOME
        3 -> TaskKind.RECENTS
        null -> if (hasHomeCategory()) TaskKind.HOME else TaskKind.UNKNOWN
        else -> TaskKind.UNKNOWN
    }
}

internal fun taskKind(task: ActivityManager.RunningTaskInfo?, windowType: Int? = null): TaskKind {
    val type = runCatching { task?.let { activityTypeField?.getInt(it) } }.getOrNull()
    return classifyTask(type, windowType) {
        task?.baseIntent?.hasCategory(Intent.CATEGORY_HOME) == true
    }
}

internal fun targetKind(target: RemoteAnimationTarget): TaskKind {
    val windowType = runCatching {
        val configuration = configurationField?.get(target) ?: return@runCatching null
        activityTypeGetter?.invoke(configuration) as? Int
    }.getOrNull()
    return taskKind(target.taskInfo, windowType)
}

/** 判定は受け取り時に一度だけ行い、描画・非表示の引数も確認済みの通常タスクに限定する。 */
@JvmInline
internal value class AppTarget private constructor(val target: RemoteAnimationTarget) {
    val leash get() = target.leash
    val taskId get() = target.taskId
    val screenSpaceBounds get() = target.screenSpaceBounds

    companion object {
        fun opening(target: RemoteAnimationTarget): AppTarget? =
            if (target.mode == RemoteAnimationTarget.MODE_OPENING && target.taskId >= 0 &&
                target.leash?.isValid == true && targetKind(target) == TaskKind.APP
            ) AppTarget(target) else null
    }
}

internal fun collectLaunchSurfaces(
    surfaces: MutableSet<SurfaceControl>,
    targets: Array<RemoteAnimationTarget>?,
) {
    targets?.forEach {
        it.leash?.let(surfaces::add)
        it.startLeash?.let(surfaces::add)
    }
}

private val RemoteAnimationTarget.localX
    get() = localBounds?.left ?: position?.x ?: screenSpaceBounds.left
private val RemoteAnimationTarget.localY
    get() = localBounds?.top ?: position?.y ?: screenSpaceBounds.top

internal fun Transaction.drawHome(target: RemoteAnimationTarget, scale: Float, layer: Int) {
    val leash = target.leash
    val bounds = target.screenSpaceBounds
    LaunchMethods.scale(this, leash, scale)
    setPosition(
            leash,
            target.localX + bounds.width() * (1f - scale) / 2f,
            target.localY + bounds.height() * (1f - scale) / 2f,
        )
        .setVisibility(leash, true)
        .setLayer(leash, layer)
        .setAlpha(leash, 1f)
}

internal fun Transaction.drawTask(
    app: AppTarget,
    geometry: LaunchFrame,
    corner: Float,
    alpha: Float,
    layer: Int,
    shadow: Float,
) {
    val target = app.target
    val bounds = target.screenSpaceBounds
    geometry.mapToSurface(bounds, bounds.left - target.localX, bounds.top - target.localY)
    val leash = target.leash
    LaunchMethods.scale(this, leash, geometry.scale)
    setPosition(leash, geometry.posX, geometry.posY)
        .setCrop(leash, geometry.crop)
        .setAlpha(leash, alpha)
        .setVisibility(leash, true)
        .setLayer(leash, layer)
    LaunchMethods.corner(this, leash, corner / geometry.scale)
    LaunchMethods.shadow(this, leash, shadow)
}

internal fun Transaction.hideTask(app: AppTarget) {
    val leash = app.leash
    if (leash == null || !leash.isValid) return
    LaunchMethods.shadow(this, leash, 0f)
    setAlpha(leash, 0f).setVisibility(leash, false)
}

internal fun Transaction.restoreApp(app: AppTarget) {
    val leash = app.leash ?: return
    if (!leash.isValid) return
    LaunchMethods.scale(this, leash, 1f)
    LaunchMethods.shadow(this, leash, 0f)
    LaunchMethods.corner(this, leash, 0f)
    setCrop(leash, null)
        .setPosition(leash, app.target.localX.toFloat(), app.target.localY.toFloat())
        .setAlpha(leash, 1f)
        .setVisibility(leash, true)
}
