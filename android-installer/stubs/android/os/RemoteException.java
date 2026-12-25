package android.os;

/** Compile-only заглушка android.os.RemoteException. В helper.dex не попадает. */
public class RemoteException extends Exception {
    public RemoteException() {
        super();
    }

    public RemoteException(String message) {
        super(message);
    }
}
