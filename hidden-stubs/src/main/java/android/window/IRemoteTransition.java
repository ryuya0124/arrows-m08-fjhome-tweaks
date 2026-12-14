package android.window;

import android.os.Binder;
import android.os.IBinder;
import android.os.IInterface;
import android.os.Parcel;
import android.os.RemoteException;
import android.view.SurfaceControl;

public interface IRemoteTransition extends IInterface {
    void startAnimation(IBinder token, TransitionInfo info, SurfaceControl.Transaction transaction,
            IRemoteTransitionFinishedCallback finishCallback) throws RemoteException;
    void mergeAnimation(IBinder transition, TransitionInfo info, SurfaceControl.Transaction transaction,
            IBinder mergeTarget, IRemoteTransitionFinishedCallback finishCallback) throws RemoteException;
    void takeOverAnimation(IBinder transition, TransitionInfo info, SurfaceControl.Transaction transaction,
            IRemoteTransitionFinishedCallback finishCallback, WindowAnimationState[] states) throws RemoteException;
    void onTransitionConsumed(IBinder transition, boolean aborted) throws RemoteException;

    abstract class Stub extends Binder implements IRemoteTransition {
        public Stub() { throw new UnsupportedOperationException(); }
        public IBinder asBinder() { throw new UnsupportedOperationException(); }
        public boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
            throw new UnsupportedOperationException();
        }
    }
}
