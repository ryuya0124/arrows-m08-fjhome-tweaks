package android.view;

import android.os.Parcel;
import android.os.Parcelable;

/** コンパイル時のみ参照する M08 フレームワークの型。 */
public class RemoteAnimationTarget implements Parcelable {
    private RemoteAnimationTarget() { throw new UnsupportedOperationException(); }

    public static final int MODE_OPENING = 0;
    public static final int MODE_CLOSING = 1;
    public final int taskId;
    public final int mode;
    public final SurfaceControl leash;
    public final SurfaceControl startLeash;
    public final boolean isTranslucent;
    public final android.graphics.Rect screenSpaceBounds;
    public final android.graphics.Rect localBounds;
    public final android.graphics.Point position;
    public final android.app.ActivityManager.RunningTaskInfo taskInfo;
    public int rotationChange;

    public int describeContents() { throw new UnsupportedOperationException(); }
    public void writeToParcel(Parcel dest, int flags) { throw new UnsupportedOperationException(); }
}
