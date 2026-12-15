package net.ryuya_dev.fjhometweaks.anim

import android.content.Intent
import android.view.RemoteAnimationTarget
import android.view.SurfaceControl
import net.ryuya_dev.fjhometweaks.config.TweaksConfig

private val cornerMethod =
    runCatching {
            SurfaceControl.Transaction::class
                .java
                .getMethod(
                    "setCornerRadius",
                    SurfaceControl::class.java,
                    Float::class.javaPrimitiveType,
                )
        }
        .getOrNull()

private val matrixMethod =
    runCatching {
            val scalar = Float::class.javaPrimitiveType
            SurfaceControl.Transaction::class
                .java
                .getMethod("setMatrix", SurfaceControl::class.java, scalar, scalar, scalar, scalar)
        }
        .getOrNull()

internal fun collectLaunchSurfaces(
    surfaces: MutableSet<SurfaceControl>,
    targets: Array<RemoteAnimationTarget>?,
) {
    targets?.forEach {
        surfaces.add(it.leash)
        it.startLeash?.let(surfaces::add)
    }
}

internal fun isHome(target: RemoteAnimationTarget): Boolean {
    val task = target.taskInfo ?: return false
    return task.baseActivity?.packageName == TweaksConfig.TARGET_PACKAGE ||
        task.baseIntent?.hasCategory(Intent.CATEGORY_HOME) == true
}

internal fun SurfaceControl.Transaction.drawTask(
    target: RemoteAnimationTarget,
    geometry: LaunchFrame,
    corner: Float,
    alpha: Float,
    layer: Int,
) {
    val bounds = target.screenSpaceBounds
    val rootX = bounds.left - (target.localBounds?.left ?: target.position?.x ?: bounds.left)
    val rootY = bounds.top - (target.localBounds?.top ?: target.position?.y ?: bounds.top)
    geometry.mapToSurface(bounds, rootX, rootY)
    val leash = target.leash
    setLaunchScale(leash, geometry.scale)
    setPosition(leash, geometry.posX, geometry.posY)
        .setCrop(leash, geometry.crop)
        .setAlpha(leash, alpha)
        .setVisibility(leash, true)
        .setLayer(leash, layer)
    cornerMethod?.invoke(this, leash, corner / geometry.scale)
}

internal fun SurfaceControl.Transaction.setLaunchScale(leash: SurfaceControl, scale: Float) {
    if (matrixMethod != null) matrixMethod.invoke(this, leash, scale, 0f, 0f, scale)
    else setScale(leash, scale, scale)
}
