package android.window;

import android.os.IInterface;
import android.os.RemoteException;
import android.view.RemoteAnimationTarget;
import android.view.SurfaceControl;
import com.android.internal.os.IResultReceiver;

public interface IRecentsAnimationController extends IInterface {
    void finish(boolean toHome, boolean sendUserLeaveHint, IResultReceiver receiver) throws RemoteException;
    void setWillFinishToHome(boolean willFinishToHome) throws RemoteException;
    void setInputConsumerEnabled(boolean enabled) throws RemoteException;
    void detachNavigationBarFromApp(boolean moveHomeToTop) throws RemoteException;
    void setFinishTaskTransaction(int taskId, PictureInPictureSurfaceTransaction transaction,
            SurfaceControl overlay) throws RemoteException;
    void handOffAnimation(RemoteAnimationTarget[] apps, WindowAnimationState[] states) throws RemoteException;
}
