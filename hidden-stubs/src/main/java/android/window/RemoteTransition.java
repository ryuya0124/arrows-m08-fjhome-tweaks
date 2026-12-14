package android.window;

import android.os.Parcel;
import android.os.Parcelable;

/** コンパイル時のみ参照する M08 フレームワークの型。 */
public final class RemoteTransition implements Parcelable {
    private RemoteTransition() { throw new UnsupportedOperationException(); }

    public IRemoteTransition getRemoteTransition() { throw new UnsupportedOperationException(); }
    public RemoteTransition setRemoteTransition(IRemoteTransition value) { throw new UnsupportedOperationException(); }
    public String getDebugName() { throw new UnsupportedOperationException(); }
    public void setRecentsAnimationRunner(IRecentsAnimationRunner runner) { throw new UnsupportedOperationException(); }
    public IRecentsAnimationRunner getRecentsAnimationRunner() { throw new UnsupportedOperationException(); }

    public int describeContents() { throw new UnsupportedOperationException(); }
    public void writeToParcel(Parcel dest, int flags) { throw new UnsupportedOperationException(); }
}
