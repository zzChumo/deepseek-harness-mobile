package com.dshmobile.app;

import android.os.Binder;
import android.os.IBinder;
import android.os.IInterface;
import android.os.Parcel;
import android.os.ParcelFileDescriptor;
import android.os.RemoteException;

import java.util.List;

/**
 * Shizuku UserService 手写 Binder 接口（不启用 Gradle AIDL 编译，避免 aarch64 构建机执行 x86_64 aidl）。
 */
public interface IShizukuShellService extends IInterface {

    String DESCRIPTOR = "com.dshmobile.app.IShizukuShellService";

    /** Shizuku server 发起销毁通知的事务码（ShizukuApiConstants.USER_SERVICE_TRANSACTION_destroy）。 */
    int TRANSACTION_destroy = 16777115;

    int TRANSACTION_getUid = IBinder.FIRST_CALL_TRANSACTION;
    int TRANSACTION_startProcess = IBinder.FIRST_CALL_TRANSACTION + 1;
    int TRANSACTION_waitForProcess = IBinder.FIRST_CALL_TRANSACTION + 2;
    int TRANSACTION_isProcessAlive = IBinder.FIRST_CALL_TRANSACTION + 3;
    int TRANSACTION_destroyProcess = IBinder.FIRST_CALL_TRANSACTION + 4;
    int TRANSACTION_killByTag = IBinder.FIRST_CALL_TRANSACTION + 5;
    int TRANSACTION_killStaleProcesses = IBinder.FIRST_CALL_TRANSACTION + 6;
    int TRANSACTION_statPath = IBinder.FIRST_CALL_TRANSACTION + 7;
    int TRANSACTION_listDir = IBinder.FIRST_CALL_TRANSACTION + 8;
    int TRANSACTION_mkdirs = IBinder.FIRST_CALL_TRANSACTION + 9;
    int TRANSACTION_deletePath = IBinder.FIRST_CALL_TRANSACTION + 10;
    int TRANSACTION_readFileBytes = IBinder.FIRST_CALL_TRANSACTION + 11;
    int TRANSACTION_writeFileBytes = IBinder.FIRST_CALL_TRANSACTION + 12;
    int TRANSACTION_copyFromFd = IBinder.FIRST_CALL_TRANSACTION + 13;
    int TRANSACTION_copyToFd = IBinder.FIRST_CALL_TRANSACTION + 14;
    int TRANSACTION_runInstall = IBinder.FIRST_CALL_TRANSACTION + 15;
    int TRANSACTION_cancelInstall = IBinder.FIRST_CALL_TRANSACTION + 16;
    int TRANSACTION_needsNodePtyFix = IBinder.FIRST_CALL_TRANSACTION + 17;
    int TRANSACTION_fixNodePty = IBinder.FIRST_CALL_TRANSACTION + 18;
    int TRANSACTION_ensureRuntimeAndOverlay = IBinder.FIRST_CALL_TRANSACTION + 19;
    int TRANSACTION_ensureSshServerInstalled = IBinder.FIRST_CALL_TRANSACTION + 20;

    void destroy() throws RemoteException;

    int getUid() throws RemoteException;

    int startProcess(String[] argv, String[] envPairs, String cwd,
                     ParcelFileDescriptor stdinRead, ParcelFileDescriptor stdoutWrite,
                     String tag) throws RemoteException;

    /** 返回进程退出码；超时仍在运行返回 {@link Integer#MIN_VALUE}。 */
    int waitForProcess(int procId, long timeoutMs) throws RemoteException;

    boolean isProcessAlive(int procId) throws RemoteException;

    void destroyProcess(int procId, boolean force) throws RemoteException;

    void killByTag(String tag) throws RemoteException;

    void killStaleProcesses(String rootfsPath, String filterSubstring) throws RemoteException;

    /** 返回路径类型掩码：1=普通文件，2=目录，4=符号链接；0 表示不存在或越界。 */
    int statPath(String path) throws RemoteException;

    String[] listDir(String path) throws RemoteException;

    boolean mkdirs(String path, int mode) throws RemoteException;

    boolean deletePath(String path) throws RemoteException;

    byte[] readFileBytes(String path, int maxBytes) throws RemoteException;

    boolean writeFileBytes(String path, byte[] data, int mode) throws RemoteException;

    boolean copyFromFd(ParcelFileDescriptor srcFd, String destPath, int mode) throws RemoteException;

    boolean copyToFd(String srcPath, ParcelFileDescriptor dstFd) throws RemoteException;

    boolean runInstall(String rootfsUrl, String nodeMirror, String npmRegistry,
                       String sdPath, ParcelFileDescriptor eventPipe) throws RemoteException;

    void cancelInstall() throws RemoteException;

    boolean needsNodePtyFix() throws RemoteException;

    boolean fixNodePty(String nodeMirror, String sdPath, ParcelFileDescriptor logPipe) throws RemoteException;

    boolean ensureRuntimeAndOverlay(String nodeMirror, String npmRegistry, String sdPath,
                                    boolean allowAlign, ParcelFileDescriptor logPipe) throws RemoteException;

    boolean ensureSshServerInstalled(String sdPath, ParcelFileDescriptor logPipe) throws RemoteException;

    abstract class Stub extends Binder implements IShizukuShellService {

        public Stub() {
            attachInterface(this, DESCRIPTOR);
        }

        public static IShizukuShellService asInterface(IBinder obj) {
            if (obj == null) return null;
            IInterface iin = obj.queryLocalInterface(DESCRIPTOR);
            if (iin instanceof IShizukuShellService) {
                return (IShizukuShellService) iin;
            }
            return new Proxy(obj);
        }

        @Override
        public IBinder asBinder() {
            return this;
        }

        private static ParcelFileDescriptor readPfd(Parcel data) {
            if (data.readInt() == 0) return null;
            return ParcelFileDescriptor.CREATOR.createFromParcel(data);
        }

        private static void writePfd(Parcel data, ParcelFileDescriptor pfd) {
            if (pfd != null) {
                data.writeInt(1);
                pfd.writeToParcel(data, 0);
            } else {
                data.writeInt(0);
            }
        }

        @Override
        protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
            if (code == INTERFACE_TRANSACTION) {
                reply.writeString(DESCRIPTOR);
                return true;
            }
            switch (code) {
                case TRANSACTION_destroy: {
                    data.enforceInterface(DESCRIPTOR);
                    destroy();
                    return true;
                }
                case TRANSACTION_getUid: {
                    data.enforceInterface(DESCRIPTOR);
                    int r = getUid();
                    reply.writeNoException();
                    reply.writeInt(r);
                    return true;
                }
                case TRANSACTION_startProcess: {
                    data.enforceInterface(DESCRIPTOR);
                    String[] argv = data.createStringArray();
                    String[] envPairs = data.createStringArray();
                    String cwd = data.readString();
                    ParcelFileDescriptor stdinRead = readPfd(data);
                    ParcelFileDescriptor stdoutWrite = readPfd(data);
                    String tag = data.readString();
                    int r = startProcess(argv, envPairs, cwd, stdinRead, stdoutWrite, tag);
                    reply.writeNoException();
                    reply.writeInt(r);
                    return true;
                }
                case TRANSACTION_waitForProcess: {
                    data.enforceInterface(DESCRIPTOR);
                    int procId = data.readInt();
                    long timeoutMs = data.readLong();
                    int r = waitForProcess(procId, timeoutMs);
                    reply.writeNoException();
                    reply.writeInt(r);
                    return true;
                }
                case TRANSACTION_isProcessAlive: {
                    data.enforceInterface(DESCRIPTOR);
                    int procId = data.readInt();
                    boolean r = isProcessAlive(procId);
                    reply.writeNoException();
                    reply.writeInt(r ? 1 : 0);
                    return true;
                }
                case TRANSACTION_destroyProcess: {
                    data.enforceInterface(DESCRIPTOR);
                    int procId = data.readInt();
                    boolean force = data.readInt() != 0;
                    destroyProcess(procId, force);
                    reply.writeNoException();
                    return true;
                }
                case TRANSACTION_killByTag: {
                    data.enforceInterface(DESCRIPTOR);
                    killByTag(data.readString());
                    reply.writeNoException();
                    return true;
                }
                case TRANSACTION_killStaleProcesses: {
                    data.enforceInterface(DESCRIPTOR);
                    String rootfsPath = data.readString();
                    String filter = data.readString();
                    killStaleProcesses(rootfsPath, filter);
                    reply.writeNoException();
                    return true;
                }
                case TRANSACTION_statPath: {
                    data.enforceInterface(DESCRIPTOR);
                    int r = statPath(data.readString());
                    reply.writeNoException();
                    reply.writeInt(r);
                    return true;
                }
                case TRANSACTION_listDir: {
                    data.enforceInterface(DESCRIPTOR);
                    String[] r = listDir(data.readString());
                    reply.writeNoException();
                    reply.writeStringArray(r);
                    return true;
                }
                case TRANSACTION_mkdirs: {
                    data.enforceInterface(DESCRIPTOR);
                    String path = data.readString();
                    int mode = data.readInt();
                    boolean r = mkdirs(path, mode);
                    reply.writeNoException();
                    reply.writeInt(r ? 1 : 0);
                    return true;
                }
                case TRANSACTION_deletePath: {
                    data.enforceInterface(DESCRIPTOR);
                    boolean r = deletePath(data.readString());
                    reply.writeNoException();
                    reply.writeInt(r ? 1 : 0);
                    return true;
                }
                case TRANSACTION_readFileBytes: {
                    data.enforceInterface(DESCRIPTOR);
                    String path = data.readString();
                    int maxBytes = data.readInt();
                    byte[] r = readFileBytes(path, maxBytes);
                    reply.writeNoException();
                    reply.writeByteArray(r);
                    return true;
                }
                case TRANSACTION_writeFileBytes: {
                    data.enforceInterface(DESCRIPTOR);
                    String path = data.readString();
                    byte[] bytes = data.createByteArray();
                    int mode = data.readInt();
                    boolean r = writeFileBytes(path, bytes, mode);
                    reply.writeNoException();
                    reply.writeInt(r ? 1 : 0);
                    return true;
                }
                case TRANSACTION_copyFromFd: {
                    data.enforceInterface(DESCRIPTOR);
                    ParcelFileDescriptor srcFd = readPfd(data);
                    String destPath = data.readString();
                    int mode = data.readInt();
                    boolean r = copyFromFd(srcFd, destPath, mode);
                    reply.writeNoException();
                    reply.writeInt(r ? 1 : 0);
                    return true;
                }
                case TRANSACTION_copyToFd: {
                    data.enforceInterface(DESCRIPTOR);
                    String srcPath = data.readString();
                    ParcelFileDescriptor dstFd = readPfd(data);
                    boolean r = copyToFd(srcPath, dstFd);
                    reply.writeNoException();
                    reply.writeInt(r ? 1 : 0);
                    return true;
                }
                case TRANSACTION_runInstall: {
                    data.enforceInterface(DESCRIPTOR);
                    String rootfsUrl = data.readString();
                    String nodeMirror = data.readString();
                    String npmRegistry = data.readString();
                    String sdPath = data.readString();
                    ParcelFileDescriptor eventPipe = readPfd(data);
                    boolean r = runInstall(rootfsUrl, nodeMirror, npmRegistry, sdPath, eventPipe);
                    reply.writeNoException();
                    reply.writeInt(r ? 1 : 0);
                    return true;
                }
                case TRANSACTION_cancelInstall: {
                    data.enforceInterface(DESCRIPTOR);
                    cancelInstall();
                    reply.writeNoException();
                    return true;
                }
                case TRANSACTION_needsNodePtyFix: {
                    data.enforceInterface(DESCRIPTOR);
                    boolean r = needsNodePtyFix();
                    reply.writeNoException();
                    reply.writeInt(r ? 1 : 0);
                    return true;
                }
                case TRANSACTION_fixNodePty: {
                    data.enforceInterface(DESCRIPTOR);
                    String nodeMirror = data.readString();
                    String sdPath = data.readString();
                    ParcelFileDescriptor logPipe = readPfd(data);
                    boolean r = fixNodePty(nodeMirror, sdPath, logPipe);
                    reply.writeNoException();
                    reply.writeInt(r ? 1 : 0);
                    return true;
                }
                case TRANSACTION_ensureRuntimeAndOverlay: {
                    data.enforceInterface(DESCRIPTOR);
                    String nodeMirror = data.readString();
                    String npmRegistry = data.readString();
                    String sdPath = data.readString();
                    boolean allowAlign = data.readInt() != 0;
                    ParcelFileDescriptor logPipe = readPfd(data);
                    boolean r = ensureRuntimeAndOverlay(nodeMirror, npmRegistry, sdPath, allowAlign, logPipe);
                    reply.writeNoException();
                    reply.writeInt(r ? 1 : 0);
                    return true;
                }
                case TRANSACTION_ensureSshServerInstalled: {
                    data.enforceInterface(DESCRIPTOR);
                    String sdPath = data.readString();
                    ParcelFileDescriptor logPipe = readPfd(data);
                    boolean r = ensureSshServerInstalled(sdPath, logPipe);
                    reply.writeNoException();
                    reply.writeInt(r ? 1 : 0);
                    return true;
                }
                default:
                    return super.onTransact(code, data, reply, flags);
            }
        }

        private static final class Proxy implements IShizukuShellService {
            private final IBinder remote;

            Proxy(IBinder remote) {
                this.remote = remote;
            }

            @Override
            public IBinder asBinder() {
                return remote;
            }

            @Override
            public void destroy() throws RemoteException {
                Parcel data = Parcel.obtain();
                try {
                    data.writeInterfaceToken(DESCRIPTOR);
                    remote.transact(TRANSACTION_destroy, data, null, IBinder.FLAG_ONEWAY);
                } finally {
                    data.recycle();
                }
            }

            @Override
            public int getUid() throws RemoteException {
                Parcel data = Parcel.obtain();
                Parcel reply = Parcel.obtain();
                try {
                    data.writeInterfaceToken(DESCRIPTOR);
                    remote.transact(TRANSACTION_getUid, data, reply, 0);
                    reply.readException();
                    return reply.readInt();
                } finally {
                    reply.recycle();
                    data.recycle();
                }
            }

            @Override
            public int startProcess(String[] argv, String[] envPairs, String cwd,
                                    ParcelFileDescriptor stdinRead, ParcelFileDescriptor stdoutWrite,
                                    String tag) throws RemoteException {
                Parcel data = Parcel.obtain();
                Parcel reply = Parcel.obtain();
                try {
                    data.writeInterfaceToken(DESCRIPTOR);
                    data.writeStringArray(argv);
                    data.writeStringArray(envPairs);
                    data.writeString(cwd);
                    writePfd(data, stdinRead);
                    writePfd(data, stdoutWrite);
                    data.writeString(tag);
                    remote.transact(TRANSACTION_startProcess, data, reply, 0);
                    reply.readException();
                    return reply.readInt();
                } finally {
                    reply.recycle();
                    data.recycle();
                }
            }

            @Override
            public int waitForProcess(int procId, long timeoutMs) throws RemoteException {
                Parcel data = Parcel.obtain();
                Parcel reply = Parcel.obtain();
                try {
                    data.writeInterfaceToken(DESCRIPTOR);
                    data.writeInt(procId);
                    data.writeLong(timeoutMs);
                    remote.transact(TRANSACTION_waitForProcess, data, reply, 0);
                    reply.readException();
                    return reply.readInt();
                } finally {
                    reply.recycle();
                    data.recycle();
                }
            }

            @Override
            public boolean isProcessAlive(int procId) throws RemoteException {
                Parcel data = Parcel.obtain();
                Parcel reply = Parcel.obtain();
                try {
                    data.writeInterfaceToken(DESCRIPTOR);
                    data.writeInt(procId);
                    remote.transact(TRANSACTION_isProcessAlive, data, reply, 0);
                    reply.readException();
                    return reply.readInt() != 0;
                } finally {
                    reply.recycle();
                    data.recycle();
                }
            }

            @Override
            public void destroyProcess(int procId, boolean force) throws RemoteException {
                Parcel data = Parcel.obtain();
                Parcel reply = Parcel.obtain();
                try {
                    data.writeInterfaceToken(DESCRIPTOR);
                    data.writeInt(procId);
                    data.writeInt(force ? 1 : 0);
                    remote.transact(TRANSACTION_destroyProcess, data, reply, 0);
                    reply.readException();
                } finally {
                    reply.recycle();
                    data.recycle();
                }
            }

            @Override
            public void killByTag(String tag) throws RemoteException {
                Parcel data = Parcel.obtain();
                Parcel reply = Parcel.obtain();
                try {
                    data.writeInterfaceToken(DESCRIPTOR);
                    data.writeString(tag);
                    remote.transact(TRANSACTION_killByTag, data, reply, 0);
                    reply.readException();
                } finally {
                    reply.recycle();
                    data.recycle();
                }
            }

            @Override
            public void killStaleProcesses(String rootfsPath, String filterSubstring) throws RemoteException {
                Parcel data = Parcel.obtain();
                Parcel reply = Parcel.obtain();
                try {
                    data.writeInterfaceToken(DESCRIPTOR);
                    data.writeString(rootfsPath);
                    data.writeString(filterSubstring);
                    remote.transact(TRANSACTION_killStaleProcesses, data, reply, 0);
                    reply.readException();
                } finally {
                    reply.recycle();
                    data.recycle();
                }
            }

            @Override
            public int statPath(String path) throws RemoteException {
                Parcel data = Parcel.obtain();
                Parcel reply = Parcel.obtain();
                try {
                    data.writeInterfaceToken(DESCRIPTOR);
                    data.writeString(path);
                    remote.transact(TRANSACTION_statPath, data, reply, 0);
                    reply.readException();
                    return reply.readInt();
                } finally {
                    reply.recycle();
                    data.recycle();
                }
            }

            @Override
            public String[] listDir(String path) throws RemoteException {
                Parcel data = Parcel.obtain();
                Parcel reply = Parcel.obtain();
                try {
                    data.writeInterfaceToken(DESCRIPTOR);
                    data.writeString(path);
                    remote.transact(TRANSACTION_listDir, data, reply, 0);
                    reply.readException();
                    return reply.createStringArray();
                } finally {
                    reply.recycle();
                    data.recycle();
                }
            }

            @Override
            public boolean mkdirs(String path, int mode) throws RemoteException {
                Parcel data = Parcel.obtain();
                Parcel reply = Parcel.obtain();
                try {
                    data.writeInterfaceToken(DESCRIPTOR);
                    data.writeString(path);
                    data.writeInt(mode);
                    remote.transact(TRANSACTION_mkdirs, data, reply, 0);
                    reply.readException();
                    return reply.readInt() != 0;
                } finally {
                    reply.recycle();
                    data.recycle();
                }
            }

            @Override
            public boolean deletePath(String path) throws RemoteException {
                Parcel data = Parcel.obtain();
                Parcel reply = Parcel.obtain();
                try {
                    data.writeInterfaceToken(DESCRIPTOR);
                    data.writeString(path);
                    remote.transact(TRANSACTION_deletePath, data, reply, 0);
                    reply.readException();
                    return reply.readInt() != 0;
                } finally {
                    reply.recycle();
                    data.recycle();
                }
            }

            @Override
            public byte[] readFileBytes(String path, int maxBytes) throws RemoteException {
                Parcel data = Parcel.obtain();
                Parcel reply = Parcel.obtain();
                try {
                    data.writeInterfaceToken(DESCRIPTOR);
                    data.writeString(path);
                    data.writeInt(maxBytes);
                    remote.transact(TRANSACTION_readFileBytes, data, reply, 0);
                    reply.readException();
                    return reply.createByteArray();
                } finally {
                    reply.recycle();
                    data.recycle();
                }
            }

            @Override
            public boolean writeFileBytes(String path, byte[] bytes, int mode) throws RemoteException {
                Parcel data = Parcel.obtain();
                Parcel reply = Parcel.obtain();
                try {
                    data.writeInterfaceToken(DESCRIPTOR);
                    data.writeString(path);
                    data.writeByteArray(bytes);
                    data.writeInt(mode);
                    remote.transact(TRANSACTION_writeFileBytes, data, reply, 0);
                    reply.readException();
                    return reply.readInt() != 0;
                } finally {
                    reply.recycle();
                    data.recycle();
                }
            }

            @Override
            public boolean copyFromFd(ParcelFileDescriptor srcFd, String destPath, int mode) throws RemoteException {
                Parcel data = Parcel.obtain();
                Parcel reply = Parcel.obtain();
                try {
                    data.writeInterfaceToken(DESCRIPTOR);
                    writePfd(data, srcFd);
                    data.writeString(destPath);
                    data.writeInt(mode);
                    remote.transact(TRANSACTION_copyFromFd, data, reply, 0);
                    reply.readException();
                    return reply.readInt() != 0;
                } finally {
                    reply.recycle();
                    data.recycle();
                }
            }

            @Override
            public boolean copyToFd(String srcPath, ParcelFileDescriptor dstFd) throws RemoteException {
                Parcel data = Parcel.obtain();
                Parcel reply = Parcel.obtain();
                try {
                    data.writeInterfaceToken(DESCRIPTOR);
                    data.writeString(srcPath);
                    writePfd(data, dstFd);
                    remote.transact(TRANSACTION_copyToFd, data, reply, 0);
                    reply.readException();
                    return reply.readInt() != 0;
                } finally {
                    reply.recycle();
                    data.recycle();
                }
            }

            @Override
            public boolean runInstall(String rootfsUrl, String nodeMirror, String npmRegistry,
                                      String sdPath, ParcelFileDescriptor eventPipe) throws RemoteException {
                Parcel data = Parcel.obtain();
                Parcel reply = Parcel.obtain();
                try {
                    data.writeInterfaceToken(DESCRIPTOR);
                    data.writeString(rootfsUrl);
                    data.writeString(nodeMirror);
                    data.writeString(npmRegistry);
                    data.writeString(sdPath);
                    writePfd(data, eventPipe);
                    remote.transact(TRANSACTION_runInstall, data, reply, 0);
                    reply.readException();
                    return reply.readInt() != 0;
                } finally {
                    reply.recycle();
                    data.recycle();
                }
            }

            @Override
            public void cancelInstall() throws RemoteException {
                Parcel data = Parcel.obtain();
                Parcel reply = Parcel.obtain();
                try {
                    data.writeInterfaceToken(DESCRIPTOR);
                    remote.transact(TRANSACTION_cancelInstall, data, reply, 0);
                    reply.readException();
                } finally {
                    reply.recycle();
                    data.recycle();
                }
            }

            @Override
            public boolean needsNodePtyFix() throws RemoteException {
                Parcel data = Parcel.obtain();
                Parcel reply = Parcel.obtain();
                try {
                    data.writeInterfaceToken(DESCRIPTOR);
                    remote.transact(TRANSACTION_needsNodePtyFix, data, reply, 0);
                    reply.readException();
                    return reply.readInt() != 0;
                } finally {
                    reply.recycle();
                    data.recycle();
                }
            }

            @Override
            public boolean fixNodePty(String nodeMirror, String sdPath,
                                      ParcelFileDescriptor logPipe) throws RemoteException {
                Parcel data = Parcel.obtain();
                Parcel reply = Parcel.obtain();
                try {
                    data.writeInterfaceToken(DESCRIPTOR);
                    data.writeString(nodeMirror);
                    data.writeString(sdPath);
                    writePfd(data, logPipe);
                    remote.transact(TRANSACTION_fixNodePty, data, reply, 0);
                    reply.readException();
                    return reply.readInt() != 0;
                } finally {
                    reply.recycle();
                    data.recycle();
                }
            }

            @Override
            public boolean ensureRuntimeAndOverlay(String nodeMirror, String npmRegistry, String sdPath,
                                                   boolean allowAlign, ParcelFileDescriptor logPipe) throws RemoteException {
                Parcel data = Parcel.obtain();
                Parcel reply = Parcel.obtain();
                try {
                    data.writeInterfaceToken(DESCRIPTOR);
                    data.writeString(nodeMirror);
                    data.writeString(npmRegistry);
                    data.writeString(sdPath);
                    data.writeInt(allowAlign ? 1 : 0);
                    writePfd(data, logPipe);
                    remote.transact(TRANSACTION_ensureRuntimeAndOverlay, data, reply, 0);
                    reply.readException();
                    return reply.readInt() != 0;
                } finally {
                    reply.recycle();
                    data.recycle();
                }
            }

            @Override
            public boolean ensureSshServerInstalled(String sdPath, ParcelFileDescriptor logPipe) throws RemoteException {
                Parcel data = Parcel.obtain();
                Parcel reply = Parcel.obtain();
                try {
                    data.writeInterfaceToken(DESCRIPTOR);
                    data.writeString(sdPath);
                    writePfd(data, logPipe);
                    remote.transact(TRANSACTION_ensureSshServerInstalled, data, reply, 0);
                    reply.readException();
                    return reply.readInt() != 0;
                } finally {
                    reply.recycle();
                    data.recycle();
                }
            }
        }
    }
}
