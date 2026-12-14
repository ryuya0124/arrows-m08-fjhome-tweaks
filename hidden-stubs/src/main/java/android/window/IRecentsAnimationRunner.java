package android.window;

import android.graphics.Rect;
import android.os.Binder;
import android.os.Bundle;
import android.os.IBinder;
import android.os.IInterface;
import android.os.RemoteException;
import android.view.RemoteAnimationTarget;

public interface IRecentsAnimationRunner extends IInterface {
    void onAnimationStart(IRecentsAnimationController controller, RemoteAnimationTarget[] apps,
            RemoteAnimationTarget[] wallpapers, Rect homeContentInsets, Rect minimizedHomeBounds,
            Bundle extras, TransitionInfo info) throws RemoteException;
    void onAnimationCanceled(int[] taskIds, TaskSnapshot[] taskSnapshots) throws RemoteException;
    void onTasksAppeared(RemoteAnimationTarget[] apps, TransitionInfo transitionInfo) throws RemoteException;

    abstract class Stub extends Binder implements IRecentsAnimationRunner {
        public Stub() { throw new UnsupportedOperationException(); }
        public static IRecentsAnimationRunner asInterface(IBinder obj) { throw new UnsupportedOperationException(); }
        public IBinder asBinder() { throw new UnsupportedOperationException(); }
    }
}
