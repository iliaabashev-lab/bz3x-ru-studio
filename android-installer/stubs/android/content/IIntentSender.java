package android.content;

import android.os.Binder;
import android.os.Bundle;
import android.os.IBinder;
import android.os.IInterface;
import android.os.RemoteException;

/**
 * Compile-only заглушка android.content.IIntentSender с вложенным Stub.
 * Нужна, чтобы StatusReceiver мог наследоваться от Stub и переопределить send(...).
 * В helper.dex не попадает: при запуске используется настоящий класс платформы.
 */
public interface IIntentSender extends IInterface {
    void send(int code, Intent intent, String resolvedType, IBinder whitelistToken,
            IIntentReceiver finishedReceiver, String requiredPermission, Bundle options)
            throws RemoteException;

    abstract class Stub extends Binder implements IIntentSender {
        public Stub() {
            super();
        }

        public static IIntentSender asInterface(IBinder obj) {
            return null;
        }

        @Override
        public IBinder asBinder() {
            return this;
        }
    }
}
