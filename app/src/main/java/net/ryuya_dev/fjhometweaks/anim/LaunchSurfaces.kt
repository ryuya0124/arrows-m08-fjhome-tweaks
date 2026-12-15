package net.ryuya_dev.fjhometweaks.anim

import android.app.ActivityManager
import android.content.Intent
import android.view.RemoteAnimationTarget
import android.view.SurfaceControl
import android.view.SurfaceControl.Transaction

private val activityTypeField =
    runCatching { ActivityManager.RunningTaskInfo::class.java.getField("topActivityType") }
        .getOrNull()

/** 同一パッケージのアイテム追加画面などは通常タスクとして扱う。 */
internal inline fun matchesHomeType(
    type: Int?,
    includeRecents: Boolean,
    hasHomeCategory: () -> Boolean,
) =
    when (type) {
        2 -> true
        3 -> includeRecents
        null,
        0 -> hasHomeCategory()
        else -> false
    }

internal fun isHomeTask(task: ActivityManager.RunningTaskInfo, includeRecents: Boolean): Boolean {
    val type = runCatching { activityTypeField?.getInt(task) }.getOrNull()
    return matchesHomeType(type, includeRecents) {
        task.baseIntent?.hasCategory(Intent.CATEGORY_HOME) == true
    }
}

internal fun isHome(target: RemoteAnimationTarget): Boolean =
    target.taskInfo?.let { isHomeTask(it, includeRecents = false) } == true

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
    target: RemoteAnimationTarget,
    geometry: LaunchFrame,
    corner: Float,
    alpha: Float,
    layer: Int,
    shadow: Float,
) {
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

internal fun Transaction.hideTask(leash: SurfaceControl?) {
    if (leash == null || !leash.isValid) return
    LaunchMethods.shadow(this, leash, 0f)
    setAlpha(leash, 0f).setVisibility(leash, false)
}
