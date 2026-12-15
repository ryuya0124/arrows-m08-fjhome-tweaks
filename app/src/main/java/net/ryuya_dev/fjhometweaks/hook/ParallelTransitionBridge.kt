package net.ryuya_dev.fjhometweaks.hook

import android.os.IBinder
import android.os.Parcel
import android.view.SurfaceControl
import android.window.IRecentsAnimationRunner
import android.window.IRemoteTransition
import android.window.IRemoteTransitionFinishedCallback
import android.window.RemoteTransition
import android.window.TransitionInfo
import android.window.WindowAnimationState
import net.ryuya_dev.fjhometweaks.anim.ParallelLaunchController

/** システムが遷移を作り直した後も、元の遷移と同じ経路でランナーを受け渡す。 */
internal object ParallelTransitionBridge {
    private const val TRANSACTION_GET_RECENTS_RUNNER = 0x00504152
    private const val BRIDGE_DESCRIPTOR = "net.ryuya_dev.fjhometweaks.IParallelBridge"

    fun wrap(original: IRemoteTransition, recentsRunner: IRecentsAnimationRunner): IRemoteTransition =
        object : IRemoteTransition.Stub() {
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                if (code != TRANSACTION_GET_RECENTS_RUNNER) return super.onTransact(code, data, reply, flags)
                data.enforceInterface(BRIDGE_DESCRIPTOR)
                reply?.writeNoException()
                reply?.writeStrongBinder(if (ParallelLaunchController.ownsRunner(recentsRunner)) recentsRunner.asBinder() else null)
                return true
            }

            override fun startAnimation(
                token: IBinder?,
                info: TransitionInfo?,
                transaction: SurfaceControl.Transaction?,
                finishCallback: IRemoteTransitionFinishedCallback?,
            ) = original.startAnimation(token, info, transaction, finishCallback)

            override fun mergeAnimation(
                transition: IBinder?,
                info: TransitionInfo?,
                transaction: SurfaceControl.Transaction?,
                mergeTarget: IBinder?,
                finishCallback: IRemoteTransitionFinishedCallback?,
            ) = original.mergeAnimation(transition, info, transaction, mergeTarget, finishCallback)

            override fun takeOverAnimation(
                transition: IBinder?,
                info: TransitionInfo?,
                transaction: SurfaceControl.Transaction?,
                finishCallback: IRemoteTransitionFinishedCallback?,
                states: Array<out WindowAnimationState>?,
            ) = original.takeOverAnimation(transition, info, transaction, finishCallback, states)

            override fun onTransitionConsumed(transition: IBinder?, aborted: Boolean) =
                original.onTransitionConsumed(transition, aborted)
        }

    fun queryRecentsRunner(remoteTransition: RemoteTransition): IRecentsAnimationRunner? =
        runCatching {
            if (remoteTransition.debugName != "QuickstepLaunch") return null
            val binder = remoteTransition.remoteTransition?.asBinder() ?: return null
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                data.writeInterfaceToken(BRIDGE_DESCRIPTOR)
                if (!binder.transact(TRANSACTION_GET_RECENTS_RUNNER, data, reply, 0)) return null
                reply.readException()
                IRecentsAnimationRunner.Stub.asInterface(reply.readStrongBinder())
            } finally {
                reply.recycle()
                data.recycle()
            }
        }.getOrNull()
}
