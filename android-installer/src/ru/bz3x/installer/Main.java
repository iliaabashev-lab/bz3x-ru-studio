package ru.bz3x.installer;

import android.content.IIntentReceiver;
import android.content.IIntentSender;
import android.content.Intent;
import android.content.IntentSender;
import android.os.Bundle;
import android.os.IBinder;

import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * DEX-помощник установки APK для bZ3X-RU Studio (Android 11, API 30, arm64, сборка user).
 *
 * На сборке user/release-keys команда {@code pm install-*} из adb shell отклоняется
 * («Error: adb install be disabled»), а программный путь — сессия PackageInstaller через
 * системный API — от shell (UID 2000) проходит: проверка требует лишь INSTALL_PACKAGES,
 * имя установщика передаётся пустым. Помощник запускается так:
 *
 *   settings put global hidden_api_policy 1
 *   CLASSPATH=/data/local/tmp/bz3x/helper.dex app_process64 /system/bin \
 *       ru.bz3x.installer.Main install --user <driver> <apk> [<apk> ...]
 *
 * и печатает одну итоговую строку статуса:
 *   BZ3X-INSTALL status=SUCCESS package=<pkg> session=<id>
 *   BZ3X-INSTALL status=FAILURE code=<n> message=<текст>
 * Код 2 — отказ создания сессии (магнитола не разрешает установку), 3 — разбор/установка APK.
 *
 * Скрытые AIDL-интерфейсы (IPackageManager, IPackageInstaller, IPackageInstallerSession)
 * зовутся рефлексией — так helper.dex не несёт ни одного класса android.* и один dex
 * работает и на API 30 (createSession с 3 аргументами), и на API 31+ (4 аргумента).
 */
public final class Main {

    static final String TAG = "BZ3X-INSTALL";
    static final String EXTRA_STATUS = "android.content.pm.extra.STATUS";
    static final String EXTRA_STATUS_MESSAGE = "android.content.pm.extra.STATUS_MESSAGE";
    static final String EXTRA_PACKAGE_NAME = "android.content.pm.extra.PACKAGE_NAME";
    static final String EXTRA_SESSION_ID = "android.content.pm.extra.SESSION_ID";

    static final int MODE_FULL_INSTALL = 1;
    // installFlags через рефлексию:
    //   0x02 REPLACE_EXISTING  — ставить поверх уже стоящего пакета;
    //   0x40 ALL_USERS         — пакет становится у всех профилей, включая постоянного user 0,
    //                            поэтому переживает перезагрузку и смену гостя (машина сейчас гость);
    //   0x80 REQUEST_DOWNGRADE — разрешить версию не выше установленной;
    //   0x100 GRANT_RUNTIME_PERMISSIONS.
    // userId у createSession остаётся настоящим (водитель): USER_ALL (-1) createSession отвергает,
    // «на все профили» даёт именно флаг ALL_USERS, а не userId -1.
    static final int INSTALL_FLAGS = 0x00000002 | 0x00000040 | 0x00000080 | 0x00000100;
    static final int STATUS_SUCCESS = 0;
    static final long COMMIT_TIMEOUT_MS = 180_000L;
    static final int BUFFER = 1 << 16;

    // Коды выхода и поля message= для понятной ошибки оператору на стороне Python.
    static final int CODE_USAGE = 1;
    static final int CODE_SESSION_REFUSED = 2;
    static final int CODE_INSTALL_FAILED = 3;
    static final int CODE_TIMEOUT = 4;
    static final int CODE_INTERNAL = 5;

    private Main() {}

    public static void main(String[] args) {
        // Многим системным вызовам нужен главный Looper в процессе; защёлку статуса это не трогает
        // (ответ приходит на binder-поток). Отсутствие Looper не должно ронять помощника.
        try {
            Class<?> looper = Class.forName("android.os.Looper");
            looper.getMethod("prepareMainLooper").invoke(null);
        } catch (Throwable ignored) {
            // app_process без Looper: продолжаем, статус всё равно примет IIntentSender.Stub.
        }
        int code;
        try {
            code = run(args);
        } catch (Throwable t) {
            code = CODE_INTERNAL;
            failure(CODE_INTERNAL, describe(t));
        }
        System.out.flush();
        System.exit(code);
    }

    static int run(String[] args) throws Exception {
        String command = args.length > 0 ? args[0] : "";
        int userId = argInt(args, "--user", -1);
        List<String> apks = new ArrayList<>();
        for (int i = 1; i < args.length; i++) {
            if ("--user".equals(args[i])) {
                i++;
            } else if (!args[i].startsWith("--")) {
                apks.add(args[i]);
            }
        }
        if ("probe".equals(command)) {
            return probe(userId);
        }
        if (!"install".equals(command)) {
            return failure(CODE_USAGE, "unknown command: " + command);
        }
        if (apks.isEmpty()) {
            return failure(CODE_USAGE, "no APK files given");
        }
        return install(userId, apks);
    }

    // --- режимы ------------------------------------------------------------------------

    /** Проба программного пути: создать сессию и сразу закрыть; машину не меняет. */
    static int probe(int userId) {
        Object installer;
        int sessionId;
        try {
            installer = packageInstaller();
            Object params = sessionParams(0L);
            sessionId = createSession(installer, params, userId);
        } catch (Throwable t) {
            return failure(CODE_SESSION_REFUSED, describe(t));
        }
        try {
            abandon(installer, sessionId);
        } catch (Throwable ignored) {
            // не важно: проба закончилась.
        }
        System.out.println(TAG + " status=SUCCESS probe=1");
        return 0;
    }

    static int install(int userId, List<String> apks) throws Exception {
        long total = 0L;
        for (String apk : apks) {
            total += new java.io.File(apk).length();
        }
        Object installer = packageInstaller();
        Object params = sessionParams(total);
        int sessionId;
        try {
            sessionId = createSession(installer, params, userId);
        } catch (Throwable t) {
            return failure(CODE_SESSION_REFUSED, describe(t));
        }
        boolean committed = false;
        try {
            Object session = openSession(installer, sessionId);
            try {
                int index = 0;
                for (String apk : apks) {
                    writeApk(session, "bz3x_" + (index++), apk);
                }
                StatusReceiver receiver = new StatusReceiver();
                commit(session, receiver.sender());
                Intent result = receiver.await(COMMIT_TIMEOUT_MS);
                if (result == null) {
                    return failure(CODE_TIMEOUT, "no status within " + COMMIT_TIMEOUT_MS + " ms");
                }
                int status = result.getIntExtra(EXTRA_STATUS, Integer.MIN_VALUE);
                if (status == STATUS_SUCCESS) {
                    committed = true;
                    String pkg = result.getStringExtra(EXTRA_PACKAGE_NAME);
                    System.out.println(
                            TAG + " status=SUCCESS package=" + (pkg == null ? "?" : pkg)
                                    + " session=" + sessionId);
                    return 0;
                }
                String message = result.getStringExtra(EXTRA_STATUS_MESSAGE);
                return failure(CODE_INSTALL_FAILED,
                        "status=" + status + " " + (message == null ? "" : message));
            } finally {
                closeQuietly(session);
            }
        } finally {
            if (!committed) {
                try {
                    abandon(installer, sessionId);
                } catch (Throwable ignored) {
                    // связь/права: Python уберёт файлы и вернёт hidden_api_policy в finally.
                }
            }
        }
    }

    // --- сессия PackageInstaller через рефлексию --------------------------------------

    static Object packageInstaller() throws Exception {
        Class<?> serviceManager = Class.forName("android.os.ServiceManager");
        Object binder = serviceManager.getMethod("getService", String.class).invoke(null, "package");
        if (binder == null) {
            throw new IllegalStateException("ServiceManager нет сервиса package");
        }
        Class<?> stub = Class.forName("android.content.pm.IPackageManager$Stub");
        Object pm = stub.getMethod("asInterface", Class.forName("android.os.IBinder"))
                .invoke(null, binder);
        return invoke(pm, "getPackageInstaller");
    }

    static Object sessionParams(long size) throws Exception {
        Class<?> cls = Class.forName("android.content.pm.PackageInstaller$SessionParams");
        Object params = cls.getConstructor(int.class).newInstance(MODE_FULL_INSTALL);
        cls.getMethod("setInstallerPackageName", String.class).invoke(params, (Object) null);
        if (size > 0L) {
            cls.getMethod("setSize", long.class).invoke(params, size);
        }
        // Публичного сеттера нужных флагов нет: поле installFlags ставится рефлексией.
        Field flags = cls.getDeclaredField("installFlags");
        flags.setAccessible(true);
        flags.setInt(params, flags.getInt(params) | INSTALL_FLAGS);
        return params;
    }

    /** createSession(params, installerPackageName=null, userId): 3 аргумента на API 30, 4 на API 31+. */
    static int createSession(Object installer, Object params, int userId) throws Exception {
        Class<?> paramsCls = Class.forName("android.content.pm.PackageInstaller$SessionParams");
        for (Method m : installer.getClass().getMethods()) {
            if (!"createSession".equals(m.getName())) {
                continue;
            }
            Class<?>[] p = m.getParameterTypes();
            if (p.length == 3 && p[0].isAssignableFrom(paramsCls)) {
                return (Integer) m.invoke(installer, params, null, userId);
            }
            if (p.length == 4 && p[0].isAssignableFrom(paramsCls)) {
                // API 31+: (params, installerPackageName, attributionTag, userId).
                return (Integer) m.invoke(installer, params, null, null, userId);
            }
        }
        throw new NoSuchMethodException("IPackageInstaller.createSession не найден");
    }

    static Object openSession(Object installer, int sessionId) throws Exception {
        return installer.getClass().getMethod("openSession", int.class).invoke(installer, sessionId);
    }

    static void abandon(Object installer, int sessionId) throws Exception {
        installer.getClass().getMethod("abandonSession", int.class).invoke(installer, sessionId);
    }

    static void writeApk(Object session, String name, String path) throws Exception {
        long length = new java.io.File(path).length();
        Object pfd = invokeArgs(session, "openWrite",
                new Class<?>[] {String.class, long.class, long.class},
                new Object[] {name, 0L, length});
        FileDescriptor fd = (FileDescriptor) invoke(pfd, "getFileDescriptor");
        FileOutputStream out = new FileOutputStream(fd);
        try (InputStream in = new FileInputStream(path)) {
            byte[] buffer = new byte[BUFFER];
            int read;
            while ((read = in.read(buffer)) != -1) {
                out.write(buffer, 0, read);
            }
            out.flush();
            Class.forName("android.system.Os").getMethod("fsync", FileDescriptor.class)
                    .invoke(null, fd);
        } finally {
            // Закрывает дескриптор один раз: FileOutputStream владеет fd, pfd.close() не дублируем.
            try {
                out.close();
            } catch (Throwable ignored) {
                // дескриптор уже отдан сессии.
            }
            closeQuietly(pfd);
        }
    }

    static void commit(Object session, Object intentSender) throws Exception {
        for (Method m : session.getClass().getMethods()) {
            if ("commit".equals(m.getName()) && m.getParameterTypes().length == 2) {
                m.invoke(session, intentSender, false);
                return;
            }
        }
        throw new NoSuchMethodException("IPackageInstallerSession.commit не найден");
    }

    // --- приём асинхронного статуса ----------------------------------------------------

    static final class StatusReceiver extends IIntentSender.Stub {
        private final CountDownLatch latch = new CountDownLatch(1);
        private volatile Intent result;

        @Override
        public void send(int code, Intent intent, String resolvedType, IBinder whitelistToken,
                IIntentReceiver finishedReceiver, String requiredPermission, Bundle options) {
            this.result = intent;
            latch.countDown();
        }

        Intent await(long millis) throws InterruptedException {
            latch.await(millis, TimeUnit.MILLISECONDS);
            return result;
        }

        IntentSender sender() {
            return new IntentSender((IIntentSender) this);
        }
    }

    // --- мелочи ------------------------------------------------------------------------

    static Object invoke(Object target, String name) throws Exception {
        return target.getClass().getMethod(name).invoke(target);
    }

    static Object invokeArgs(Object target, String name, Class<?>[] types, Object[] a)
            throws Exception {
        return target.getClass().getMethod(name, types).invoke(target, a);
    }

    static void closeQuietly(Object closeable) {
        if (closeable == null) {
            return;
        }
        try {
            closeable.getClass().getMethod("close").invoke(closeable);
        } catch (Throwable ignored) {
            // закрытие без последствий.
        }
    }

    static int argInt(String[] args, String key, int fallback) {
        for (int i = 0; i < args.length - 1; i++) {
            if (key.equals(args[i])) {
                try {
                    return Integer.parseInt(args[i + 1]);
                } catch (NumberFormatException ignored) {
                    return fallback;
                }
            }
        }
        return fallback;
    }

    static int failure(int code, String message) {
        String one = (message == null ? "" : message).replace('\n', ' ').replace('\r', ' ').trim();
        System.out.println(TAG + " status=FAILURE code=" + code + " message=" + one);
        return code;
    }

    static String describe(Throwable t) {
        Throwable root = t;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        String name = root.getClass().getName();
        String message = root.getMessage();
        return message == null ? name : name + ": " + message;
    }
}
