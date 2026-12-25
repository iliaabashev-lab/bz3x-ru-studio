package android.os;

/** Compile-only заглушка android.os.Binder. В helper.dex не попадает. */
public class Binder implements IBinder {
    public Binder() {
    }

    public IBinder asBinder() {
        return this;
    }
}
