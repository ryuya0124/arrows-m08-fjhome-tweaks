package android.window;

import android.app.ActivityManager;
import android.os.Parcel;
import android.os.Parcelable;
import java.util.List;

/** コンパイル時のみ参照する M08 フレームワークの型。 */
public final class TransitionInfo implements Parcelable {
    private TransitionInfo() { throw new UnsupportedOperationException(); }

    public List<Change> getChanges() { throw new UnsupportedOperationException(); }

    public static final class Change {
        private Change() { throw new UnsupportedOperationException(); }

        public int getMode() { throw new UnsupportedOperationException(); }
        public ActivityManager.RunningTaskInfo getTaskInfo() { throw new UnsupportedOperationException(); }
    }

    public void releaseAllSurfaces() { throw new UnsupportedOperationException(); }

    public int describeContents() { throw new UnsupportedOperationException(); }
    public void writeToParcel(Parcel dest, int flags) { throw new UnsupportedOperationException(); }
}
