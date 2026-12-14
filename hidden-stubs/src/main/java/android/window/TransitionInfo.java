package android.window;

import android.os.Parcel;
import android.os.Parcelable;

/** コンパイル時のみ参照する M08 フレームワークの型。 */
public final class TransitionInfo implements Parcelable {
    private TransitionInfo() { throw new UnsupportedOperationException(); }

    public void releaseAllSurfaces() { throw new UnsupportedOperationException(); }

    public int describeContents() { throw new UnsupportedOperationException(); }
    public void writeToParcel(Parcel dest, int flags) { throw new UnsupportedOperationException(); }
}
