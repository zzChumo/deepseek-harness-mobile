package com.dshmobile.app;

import android.os.ParcelFileDescriptor;
import android.os.RemoteException;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.concurrent.TimeUnit;

/**
 * 将远端 {@link ShizukuShellService} 托管的容器进程包装为标准 {@link Process}，
 * 复用 {@link HarnessService}、{@link TerminalActivity} 与 {@link ProotRunner} 的现有生命周期逻辑。
 */
public final class ShizukuProcess extends Process {

    private static final InputStream EMPTY_ERR = new ByteArrayInputStream(new byte[0]);
    private static final OutputStream CLOSED_OUT = new OutputStream() {
        @Override
        public void write(int b) throws IOException {
            throw new IOException("stdin not attached");
        }
    };

    private final IShizukuShellService service;
    private final int procId;
    private final ParcelFileDescriptor stdoutReadPfd;
    private final ParcelFileDescriptor stdinWritePfd;
    private final InputStream stdoutStream;
    private final OutputStream stdinStream;
    private volatile int cachedExitCode = Integer.MIN_VALUE;

    ShizukuProcess(IShizukuShellService service, int procId,
                   ParcelFileDescriptor stdoutReadPfd, ParcelFileDescriptor stdinWritePfd) {
        this.service = service;
        this.procId = procId;
        this.stdoutReadPfd = stdoutReadPfd;
        this.stdinWritePfd = stdinWritePfd;
        this.stdoutStream = new ParcelFileDescriptor.AutoCloseInputStream(stdoutReadPfd);
        this.stdinStream = stdinWritePfd == null
                ? CLOSED_OUT
                : new ParcelFileDescriptor.AutoCloseOutputStream(stdinWritePfd);
    }

    @Override
    public OutputStream getOutputStream() {
        return stdinStream;
    }

    @Override
    public InputStream getInputStream() {
        return stdoutStream;
    }

    @Override
    public InputStream getErrorStream() {
        return EMPTY_ERR;
    }

    @Override
    public int waitFor() throws InterruptedException {
        if (cachedExitCode != Integer.MIN_VALUE) return cachedExitCode;
        while (true) {
            if (Thread.interrupted()) throw new InterruptedException();
            try {
                int code = service.waitForProcess(procId, 2000L);
                if (code != Integer.MIN_VALUE) {
                    cachedExitCode = code;
                    return code;
                }
            } catch (RemoteException e) {
                cachedExitCode = -1;
                return -1;
            }
        }
    }

    @Override
    public boolean waitFor(long timeout, TimeUnit unit) throws InterruptedException {
        if (cachedExitCode != Integer.MIN_VALUE) return true;
        long deadlineNanos = System.nanoTime() + Math.max(0L, unit.toNanos(timeout));
        while (true) {
            if (Thread.interrupted()) throw new InterruptedException();
            long remMs = Math.max(1L, TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime()));
            long slice = Math.min(remMs, 2000L);
            try {
                int code = service.waitForProcess(procId, slice);
                if (code != Integer.MIN_VALUE) {
                    cachedExitCode = code;
                    return true;
                }
            } catch (RemoteException e) {
                cachedExitCode = -1;
                return true;
            }
            if (System.nanoTime() >= deadlineNanos) return false;
        }
    }

    @Override
    public int exitValue() {
        if (cachedExitCode != Integer.MIN_VALUE) return cachedExitCode;
        try {
            int code = service.waitForProcess(procId, 0L);
            if (code != Integer.MIN_VALUE) {
                cachedExitCode = code;
                return code;
            }
        } catch (RemoteException e) {
            cachedExitCode = -1;
            return -1;
        }
        throw new IllegalThreadStateException("process has not exited");
    }

    @Override
    public boolean isAlive() {
        if (cachedExitCode != Integer.MIN_VALUE) return false;
        try {
            return service.isProcessAlive(procId);
        } catch (RemoteException e) {
            return false;
        }
    }

    @Override
    public void destroy() {
        destroyInternal(false);
    }

    @Override
    public Process destroyForcibly() {
        destroyInternal(true);
        return this;
    }

    private void destroyInternal(boolean force) {
        try {
            service.destroyProcess(procId, force);
        } catch (RemoteException ignored) {
        }
        closeQuietly();
    }

    private void closeQuietly() {
        try {
            stdinStream.close();
        } catch (Exception ignored) {
        }
        try {
            if (stdinWritePfd != null) stdinWritePfd.close();
        } catch (Exception ignored) {
        }
        try {
            stdoutStream.close();
        } catch (Exception ignored) {
        }
        try {
            stdoutReadPfd.close();
        } catch (Exception ignored) {
        }
    }
}
