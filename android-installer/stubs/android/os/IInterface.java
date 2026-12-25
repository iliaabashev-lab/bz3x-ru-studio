package android.os;

/** Compile-only заглушка android.os.IInterface. В helper.dex не попадает (см. build.sh). */
public interface IInterface {
    IBinder asBinder();
}
