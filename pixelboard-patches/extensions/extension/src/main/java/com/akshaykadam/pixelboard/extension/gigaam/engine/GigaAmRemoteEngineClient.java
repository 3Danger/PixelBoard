package com.akshaykadam.pixelboard.extension.gigaam.engine;

import android.annotation.TargetApi;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Build;
import android.os.DeadObjectException;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.os.ParcelFileDescriptor;
import android.os.RemoteException;
import android.os.SharedMemory;
import android.os.SystemClock;
import android.system.ErrnoException;
import android.system.OsConstants;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Collections;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Lightweight Binder client running in Gboard's main {@code LatinIME} process that delegates
 * all ONNX inference and model lifecycle operations to {@link GigaAmInferenceService} in the
 * isolated {@code :gigaam} process.
 */
public final class GigaAmRemoteEngineClient {
    /** Predicate checked while waiting for bind or before retrying a failed IPC call. */
    public interface CancellationCheck {
        boolean isCancelled();
    }

    private static final class BinderTarget {
        final ServiceConnection connection;
        final IBinder binder;

        BinderTarget(ServiceConnection connection, IBinder binder) {
            this.connection = connection;
            this.binder = binder;
        }
    }

    private static final long BIND_TIMEOUT_MS = 8_000L;
    private static final long EXISTING_BIND_WAIT_MS = 2_000L;
    private static final long WAIT_POLL_MS = 50L;
    private static final int MAX_ATTEMPTS = 2;
    private static final int PIPE_CHUNK_BYTES = 16 * 1024;

    private static final GigaAmRemoteEngineClient INSTANCE = new GigaAmRemoteEngineClient();

    private final ExecutorService controlExecutor;
    private final AtomicBoolean localDeleting = new AtomicBoolean(false);
    private final AtomicLong nextRequestId = new AtomicLong(1L);
    private final Set<Long> inFlightRequests =
            Collections.newSetFromMap(new ConcurrentHashMap<Long, Boolean>());

    // Leaf lock: never held across bindService, unbindService, linkToDeath, unlinkToDeath, or transact.
    private final Object connLock = new Object();
    private IBinder remoteBinder;
    private IBinder.DeathRecipient deathRecipient;
    private ServiceConnection activeConnection;
    private boolean bindingInFlight;
    private Context boundContext;

    private GigaAmRemoteEngineClient() {
        this.controlExecutor = Executors.newSingleThreadExecutor(new ThreadFactory() {
            @Override
            public Thread newThread(Runnable runnable) {
                Thread thread = new Thread(runnable, "gigaam-ipc-control");
                thread.setDaemon(true);
                return thread;
            }
        });
    }

    public static GigaAmRemoteEngineClient getInstance() {
        return INSTANCE;
    }

    public void preWarmAsync(Context context, final File modelsDir) {
        if (localDeleting.get()) {
            return;
        }
        final Context appContext = toAppContext(context);
        if (appContext == null || modelsDir == null) {
            return;
        }
        final String modelsDirPath = modelsDir.getAbsolutePath();
        controlExecutor.submit(new Runnable() {
            @Override
            public void run() {
                if (localDeleting.get()) {
                    return;
                }
                try {
                    sendPreWarmWithRetry(appContext, modelsDirPath);
                } catch (Throwable ignored) {
                    // Best-effort pre-warm must never crash the keyboard.
                }
            }
        });
    }

    public float evaluateVad(
            Context context,
            File modelsDir,
            float[] frame512,
            boolean resetFirst,
            CancellationCheck check) throws Exception {
        throwIfDeleting();
        Context appContext = toAppContext(context);
        if (appContext == null) {
            throw new IOException("Context is null");
        }
        if (modelsDir == null) {
            throw new IOException("Models directory is null");
        }
        if (frame512 == null) {
            throw new IOException("VAD frame is null");
        }
        String modelsDirPath = modelsDir.getAbsolutePath();
        for (int attempt = 0; attempt < MAX_ATTEMPTS; attempt++) {
            throwIfDeleting();
            throwIfCancelled(check);
            BinderTarget target = ensureConnected(appContext, BIND_TIMEOUT_MS, check);
            try {
                return transactEvaluateVad(target.binder, modelsDirPath, frame512, resetFirst);
            } catch (DeadObjectException e) {
                detachConnection(target.connection, target.binder);
                if (attempt + 1 >= MAX_ATTEMPTS) {
                    throw e;
                }
            }
        }
        throw new IOException("VAD IPC failed after retry");
    }

    public String transcribe(
            Context context,
            File modelsDir,
            float[] samples,
            CancellationCheck check) throws Exception {
        throwIfDeleting();
        if (samples == null || samples.length == 0) {
            return "";
        }
        if (samples.length > GigaAmInferenceProtocol.MAX_SAMPLES) {
            throw new IllegalArgumentException(
                    "Audio exceeds MAX_SAMPLES: " + samples.length);
        }
        Context appContext = toAppContext(context);
        if (appContext == null) {
            throw new IOException("Context is null");
        }
        if (modelsDir == null) {
            throw new IOException("Models directory is null");
        }
        String modelsDirPath = modelsDir.getAbsolutePath();
        for (int attempt = 0; attempt < MAX_ATTEMPTS; attempt++) {
            throwIfDeleting();
            throwIfCancelled(check);
            BinderTarget target = ensureConnected(appContext, BIND_TIMEOUT_MS, check);
            try {
                return transactTranscribe(target.binder, modelsDirPath, samples);
            } catch (DeadObjectException e) {
                detachConnection(target.connection, target.binder);
                if (attempt + 1 >= MAX_ATTEMPTS) {
                    throw e;
                }
            }
        }
        throw new IOException("Transcribe IPC failed after retry");
    }

    public void cancelInFlight() {
        if (!isBoundOrBinding() || inFlightRequests.isEmpty()) {
            return;
        }
        controlExecutor.submit(new Runnable() {
            @Override
            public void run() {
                BinderTarget target = getExistingTarget(0L);
                if (target == null) {
                    return;
                }
                Parcel data = Parcel.obtain();
                try {
                    data.writeInterfaceToken(GigaAmInferenceProtocol.DESCRIPTOR);
                    data.writeLong(0L);
                    target.binder.transact(
                            GigaAmInferenceProtocol.TX_CANCEL, data, null, IBinder.FLAG_ONEWAY);
                } catch (Throwable ignored) {
                    // Best-effort one-way cancellation.
                } finally {
                    data.recycle();
                }
            }
        });
    }

    public void onImeHidden(Context context, final int idleUnloadMinutes) {
        if (!isBoundOrBinding()) {
            return;
        }
        controlExecutor.submit(new Runnable() {
            @Override
            public void run() {
                BinderTarget target = null;
                try {
                    target = getExistingTarget(EXISTING_BIND_WAIT_MS);
                    if (target != null) {
                        sendOneIntTransaction(
                                target.binder,
                                GigaAmInferenceProtocol.TX_ON_IME_HIDDEN,
                                idleUnloadMinutes);
                    }
                } catch (Throwable ignored) {
                    // Best-effort lifecycle notification.
                } finally {
                    if (idleUnloadMinutes <= 0 && target != null) {
                        detachConnection(target.connection, target.binder);
                    }
                }
            }
        });
    }

    public void onTrimMemory(Context context) {
        if (!isBoundOrBinding()) {
            return;
        }
        controlExecutor.submit(new Runnable() {
            @Override
            public void run() {
                BinderTarget target = null;
                try {
                    target = getExistingTarget(EXISTING_BIND_WAIT_MS);
                    if (target != null) {
                        sendEmptyTransaction(
                                target.binder, GigaAmInferenceProtocol.TX_ON_TRIM_MEMORY);
                    }
                } catch (Throwable ignored) {
                    // Best-effort memory trim notification.
                } finally {
                    if (target != null) {
                        detachConnection(target.connection, target.binder);
                    }
                }
            }
        });
    }

    public void setDeleting(Context context, final boolean deleting) {
        localDeleting.set(deleting);
        if (!isBoundOrBinding()) {
            return;
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            controlExecutor.submit(new Runnable() {
                @Override
                public void run() {
                    sendSetDeletingBestEffort(deleting);
                }
            });
        } else {
            sendSetDeletingBestEffort(deleting);
        }
    }

    public void unloadAllSync(Context context) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            throw new IllegalStateException("unloadAllSync must not be called on main thread");
        }
        if (!isBoundOrBinding()) {
            return;
        }
        BinderTarget target = null;
        try {
            target = getExistingTarget(EXISTING_BIND_WAIT_MS);
            if (target != null) {
                sendEmptyTransaction(target.binder, GigaAmInferenceProtocol.TX_UNLOAD_ALL_SYNC);
            }
        } catch (Throwable ignored) {
            // Best-effort unload before deleting model files.
        } finally {
            // Keep the binding alive while localDeleting is true so setDeleting(false) can
            // deliver TX_SET_DELETING(0) before unbinding.
            if (target != null && !localDeleting.get()) {
                detachConnection(target.connection, target.binder);
            }
        }
    }

    private void sendPreWarmWithRetry(Context appContext, String modelsDirPath)
            throws Exception {
        for (int attempt = 0; attempt < MAX_ATTEMPTS; attempt++) {
            if (localDeleting.get()) {
                return;
            }
            BinderTarget target = ensureConnected(appContext, BIND_TIMEOUT_MS, null);
            if (localDeleting.get()) {
                return;
            }
            try {
                sendOneStringTransaction(
                        target.binder, GigaAmInferenceProtocol.TX_PREWARM, modelsDirPath);
                return;
            } catch (DeadObjectException e) {
                detachConnection(target.connection, target.binder);
                if (attempt + 1 >= MAX_ATTEMPTS) {
                    throw e;
                }
            }
        }
    }

    private void sendSetDeletingBestEffort(boolean deleting) {
        BinderTarget target = null;
        try {
            target = getExistingTarget(EXISTING_BIND_WAIT_MS);
            if (target != null) {
                sendOneIntTransaction(
                        target.binder,
                        GigaAmInferenceProtocol.TX_SET_DELETING,
                        deleting ? 1 : 0);
            }
        } catch (Throwable ignored) {
            // Best-effort deletion guard notification.
        } finally {
            if (!deleting && target != null) {
                detachConnection(target.connection, target.binder);
            }
        }
    }

    private float transactEvaluateVad(
            IBinder binder,
            String modelsDirPath,
            float[] frame512,
            boolean resetFirst) throws RemoteException, IOException {
        long requestId = nextRequestId.getAndIncrement();
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        inFlightRequests.add(requestId);
        try {
            data.writeInterfaceToken(GigaAmInferenceProtocol.DESCRIPTOR);
            data.writeLong(requestId);
            data.writeString(modelsDirPath);
            data.writeFloatArray(frame512);
            data.writeInt(resetFirst ? 1 : 0);
            binder.transact(GigaAmInferenceProtocol.TX_EVALUATE_VAD, data, reply, 0);
            reply.readException();
            int status = reply.readInt();
            if (status == GigaAmInferenceProtocol.STATUS_OK) {
                return reply.readFloat();
            }
            String err = reply.readString();
            if (status == GigaAmInferenceProtocol.STATUS_CANCELLED) {
                throw new CancellationException(err != null ? err : "VAD cancelled");
            }
            throw new IOException(err != null ? err : "VAD inference failed");
        } finally {
            inFlightRequests.remove(requestId);
            data.recycle();
            reply.recycle();
        }
    }

    private String transactTranscribe(
            IBinder binder,
            String modelsDirPath,
            final float[] samples) throws RemoteException, ErrnoException, IOException {
        long requestId = nextRequestId.getAndIncrement();
        int sampleCount = samples.length;
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        inFlightRequests.add(requestId);
        try {
            if (sampleCount <= GigaAmInferenceProtocol.MAX_INLINE_FLOATS) {
                data.writeInterfaceToken(GigaAmInferenceProtocol.DESCRIPTOR);
                data.writeLong(requestId);
                data.writeString(modelsDirPath);
                data.writeInt(sampleCount);
                data.writeInt(GigaAmInferenceProtocol.TRANSPORT_INLINE);
                data.writeFloatArray(samples);
                binder.transact(GigaAmInferenceProtocol.TX_TRANSCRIBE, data, reply, 0);
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                SharedMemoryTransport.transact(
                        binder, requestId, modelsDirPath, samples, sampleCount, data, reply);
            } else {
                transactTranscribePipe(
                        binder, requestId, modelsDirPath, samples, sampleCount, data, reply);
            }
            reply.readException();
            int status = reply.readInt();
            if (status == GigaAmInferenceProtocol.STATUS_OK) {
                String text = reply.readString();
                return text != null ? text : "";
            }
            String err = reply.readString();
            if (status == GigaAmInferenceProtocol.STATUS_CANCELLED) {
                throw new CancellationException(err != null ? err : "Transcription cancelled");
            }
            throw new IOException(err != null ? err : "Transcription failed");
        } finally {
            inFlightRequests.remove(requestId);
            data.recycle();
            reply.recycle();
        }
    }

    private static void transactTranscribePipe(
            IBinder binder,
            long requestId,
            String modelsDirPath,
            final float[] samples,
            int sampleCount,
            Parcel data,
            Parcel reply) throws RemoteException, IOException {
        ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createPipe();
        final ParcelFileDescriptor readEnd = pipe[0];
        final ParcelFileDescriptor writeEnd = pipe[1];
        boolean writerStarted = false;
        try {
            Thread writer = new Thread(new Runnable() {
                @Override
                public void run() {
                    writeFloatsToPipe(writeEnd, samples);
                }
            }, "gigaam-pcm-pipe");
            writer.setDaemon(true);
            writer.start();
            writerStarted = true;
            data.writeInterfaceToken(GigaAmInferenceProtocol.DESCRIPTOR);
            data.writeLong(requestId);
            data.writeString(modelsDirPath);
            data.writeInt(sampleCount);
            data.writeInt(GigaAmInferenceProtocol.TRANSPORT_PIPE);
            data.writeParcelable(readEnd, 0);
            binder.transact(GigaAmInferenceProtocol.TX_TRANSCRIBE, data, reply, 0);
        } finally {
            closeQuietly(readEnd);
            if (!writerStarted) {
                closeQuietly(writeEnd);
            }
        }
    }

    private static void writeFloatsToPipe(ParcelFileDescriptor writeEnd, float[] samples) {
        ByteBuffer buffer = ByteBuffer.allocate(PIPE_CHUNK_BYTES).order(ByteOrder.LITTLE_ENDIAN);
        byte[] bytes = buffer.array();
        try (ParcelFileDescriptor.AutoCloseOutputStream out =
                new ParcelFileDescriptor.AutoCloseOutputStream(writeEnd)) {
            int offset = 0;
            while (offset < samples.length) {
                buffer.clear();
                int floatsInChunk = Math.min(samples.length - offset, PIPE_CHUNK_BYTES / 4);
                for (int i = 0; i < floatsInChunk; i++) {
                    buffer.putFloat(samples[offset + i]);
                }
                out.write(bytes, 0, floatsInChunk * 4);
                offset += floatsInChunk;
            }
            out.flush();
        } catch (IOException ignored) {
            // Remote reader may close early on cancellation or error.
        }
    }

    private static void sendEmptyTransaction(IBinder binder, int code) throws RemoteException {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(GigaAmInferenceProtocol.DESCRIPTOR);
            binder.transact(code, data, reply, 0);
            reply.readException();
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    private static void sendOneIntTransaction(IBinder binder, int code, int value)
            throws RemoteException {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(GigaAmInferenceProtocol.DESCRIPTOR);
            data.writeInt(value);
            binder.transact(code, data, reply, 0);
            reply.readException();
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    private static void sendOneStringTransaction(IBinder binder, int code, String value)
            throws RemoteException {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(GigaAmInferenceProtocol.DESCRIPTOR);
            data.writeString(value);
            binder.transact(code, data, reply, 0);
            reply.readException();
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    private boolean isBoundOrBinding() {
        synchronized (connLock) {
            return (remoteBinder != null && remoteBinder.isBinderAlive())
                    || bindingInFlight
                    || activeConnection != null;
        }
    }

    private BinderTarget getExistingTarget(long waitIfBindingMs) {
        long deadlineMs = SystemClock.elapsedRealtime() + waitIfBindingMs;
        ServiceConnection deadConn = null;
        IBinder deadBinder = null;
        synchronized (connLock) {
            while (true) {
                if (remoteBinder != null) {
                    if (remoteBinder.isBinderAlive() && activeConnection != null) {
                        return new BinderTarget(activeConnection, remoteBinder);
                    }
                    deadConn = activeConnection;
                    deadBinder = remoteBinder;
                    break;
                }
                if (!bindingInFlight || activeConnection == null) {
                    return null;
                }
                long remainingMs = deadlineMs - SystemClock.elapsedRealtime();
                if (remainingMs <= 0L) {
                    return null;
                }
                try {
                    connLock.wait(Math.min(WAIT_POLL_MS, remainingMs));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return null;
                }
            }
        }
        detachConnection(deadConn, deadBinder);
        return null;
    }

    private BinderTarget ensureConnected(
            Context appContext,
            long timeoutMs,
            CancellationCheck check) throws IOException {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            throw new IllegalStateException(
                    "GigaAmRemoteEngineClient IPC must not be called on Main thread");
        }
        long deadlineMs = SystemClock.elapsedRealtime() + timeoutMs;
        ServiceConnection initiatedConnection = null;
        ServiceConnection waitedConnection = null;
        while (true) {
            if (check != null && check.isCancelled()) {
                detachIfStillBinding(initiatedConnection);
                throw new CancellationException("GigaAM IPC cancelled");
            }
            ServiceConnection connToBind = null;
            ServiceConnection deadConn = null;
            IBinder deadBinder = null;
            synchronized (connLock) {
                if (remoteBinder != null) {
                    if (remoteBinder.isBinderAlive() && activeConnection != null) {
                        return new BinderTarget(activeConnection, remoteBinder);
                    }
                    deadConn = activeConnection;
                    deadBinder = remoteBinder;
                } else if (activeConnection == null && !bindingInFlight) {
                    connToBind = createServiceConnection();
                    activeConnection = connToBind;
                    bindingInFlight = true;
                    boundContext = appContext;
                    initiatedConnection = connToBind;
                    waitedConnection = connToBind;
                } else {
                    waitedConnection = activeConnection;
                }
            }
            if (deadBinder != null) {
                detachConnection(deadConn, deadBinder);
                continue;
            }
            if (connToBind != null) {
                Intent intent = new Intent(appContext, GigaAmInferenceService.class);
                boolean bound;
                try {
                    bound = appContext.bindService(intent, connToBind, Context.BIND_AUTO_CREATE);
                } catch (RuntimeException e) {
                    detachConnection(connToBind, null);
                    throw new IOException("Failed to bind GigaAmInferenceService", e);
                }
                if (!bound) {
                    detachConnection(connToBind, null);
                    throw new IOException("bindService returned false for GigaAmInferenceService");
                }
            }
            long remainingMs = deadlineMs - SystemClock.elapsedRealtime();
            if (remainingMs <= 0L) {
                synchronized (connLock) {
                    if (remoteBinder != null && remoteBinder.isBinderAlive() && activeConnection != null) {
                        return new BinderTarget(activeConnection, remoteBinder);
                    }
                }
                detachIfStillBinding(
                        initiatedConnection != null ? initiatedConnection : waitedConnection);
                throw new IOException("Timed out waiting for GigaAmInferenceService");
            }
            synchronized (connLock) {
                if (remoteBinder != null && remoteBinder.isBinderAlive() && activeConnection != null) {
                    return new BinderTarget(activeConnection, remoteBinder);
                }
                long waitMs = Math.min(WAIT_POLL_MS, remainingMs);
                if (waitMs > 0L) {
                    try {
                        connLock.wait(waitMs);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        detachIfStillBinding(initiatedConnection);
                        CancellationException cancelled =
                                new CancellationException("Interrupted while binding :gigaam");
                        cancelled.initCause(e);
                        throw cancelled;
                    }
                }
            }
        }
    }

    private ServiceConnection createServiceConnection() {
        return new ServiceConnection() {
            @Override
            public void onServiceConnected(ComponentName name, final IBinder service) {
                final ServiceConnection self = this;
                if (service == null) {
                    detachConnection(self, null);
                    return;
                }
                final IBinder.DeathRecipient recipient = new IBinder.DeathRecipient() {
                    @Override
                    public void binderDied() {
                        detachConnection(self, service);
                    }
                };
                try {
                    service.linkToDeath(recipient, 0);
                } catch (RemoteException e) {
                    detachConnection(self, null);
                    return;
                }
                boolean shouldUnlink = false;
                synchronized (connLock) {
                    if (activeConnection != self) {
                        shouldUnlink = true;
                    } else {
                        remoteBinder = service;
                        deathRecipient = recipient;
                        bindingInFlight = false;
                        connLock.notifyAll();
                    }
                }
                if (shouldUnlink) {
                    try {
                        service.unlinkToDeath(recipient, 0);
                    } catch (Throwable ignored) {
                        // Already dead or detached.
                    }
                }
            }

            @Override
            public void onServiceDisconnected(ComponentName name) {
                detachConnection(this, null);
            }

            @Override
            public void onBindingDied(ComponentName name) {
                detachConnection(this, null);
            }

            @Override
            public void onNullBinding(ComponentName name) {
                detachConnection(this, null);
            }
        };
    }

    private void detachIfStillBinding(ServiceConnection expectedConn) {
        if (expectedConn == null) {
            return;
        }
        ServiceConnection connToUnbind;
        Context ctxToUnbind;
        synchronized (connLock) {
            if (activeConnection != expectedConn || remoteBinder != null) {
                return;
            }
            connToUnbind = activeConnection;
            ctxToUnbind = boundContext;
            activeConnection = null;
            boundContext = null;
            bindingInFlight = false;
            connLock.notifyAll();
        }
        if (connToUnbind != null && ctxToUnbind != null) {
            try {
                ctxToUnbind.unbindService(connToUnbind);
            } catch (Throwable ignored) {
                // Best-effort unbind (service may already be unbound).
            }
        }
    }

    private void detachConnection(ServiceConnection expectedConn, IBinder expectedBinder) {
        ServiceConnection connToUnbind;
        Context ctxToUnbind;
        IBinder binderToUnlink;
        IBinder.DeathRecipient recipientToUnlink;
        synchronized (connLock) {
            if (expectedConn != null && activeConnection != expectedConn) {
                return;
            }
            if (expectedBinder != null && remoteBinder != expectedBinder) {
                return;
            }
            connToUnbind = activeConnection;
            ctxToUnbind = boundContext;
            binderToUnlink = remoteBinder;
            recipientToUnlink = deathRecipient;
            activeConnection = null;
            boundContext = null;
            remoteBinder = null;
            deathRecipient = null;
            bindingInFlight = false;
            connLock.notifyAll();
        }
        if (binderToUnlink != null && recipientToUnlink != null) {
            try {
                binderToUnlink.unlinkToDeath(recipientToUnlink, 0);
            } catch (Throwable ignored) {
                // Best-effort unlink.
            }
        }
        if (connToUnbind != null && ctxToUnbind != null) {
            try {
                ctxToUnbind.unbindService(connToUnbind);
            } catch (Throwable ignored) {
                // Best-effort unbind (service may already be unbound).
            }
        }
    }

    private void throwIfDeleting() {
        if (localDeleting.get()) {
            throw new IllegalStateException("GigaAM models are being deleted");
        }
    }

    private static void throwIfCancelled(CancellationCheck check) {
        if (check != null && check.isCancelled()) {
            throw new CancellationException("GigaAM IPC cancelled");
        }
    }

    private static Context toAppContext(Context context) {
        if (context == null) {
            return null;
        }
        Context app = context.getApplicationContext();
        return app != null ? app : context;
    }

    private static void closeQuietly(ParcelFileDescriptor pfd) {
        if (pfd != null) {
            try {
                pfd.close();
            } catch (IOException ignored) {
                // Best-effort close.
            }
        }
    }

    /** Isolated inner class so {@link SharedMemory} is only verified on API 27+. */
    @TargetApi(Build.VERSION_CODES.O_MR1)
    private static final class SharedMemoryTransport {
        private SharedMemoryTransport() {
        }

        static void transact(
                IBinder binder,
                long requestId,
                String modelsDirPath,
                float[] samples,
                int sampleCount,
                Parcel data,
                Parcel reply) throws RemoteException, ErrnoException, IOException {
            int byteLength = sampleCount * 4;
            SharedMemory shm = SharedMemory.create("gigaam_pcm", byteLength);
            ByteBuffer buffer = null;
            try {
                buffer = shm.mapReadWrite();
                buffer.order(ByteOrder.nativeOrder()).asFloatBuffer().put(samples, 0, sampleCount);
                SharedMemory.unmap(buffer);
                buffer = null;
                shm.setProtect(OsConstants.PROT_READ);
                data.writeInterfaceToken(GigaAmInferenceProtocol.DESCRIPTOR);
                data.writeLong(requestId);
                data.writeString(modelsDirPath);
                data.writeInt(sampleCount);
                data.writeInt(GigaAmInferenceProtocol.TRANSPORT_SHARED_MEMORY);
                data.writeParcelable(shm, 0);
                binder.transact(GigaAmInferenceProtocol.TX_TRANSCRIBE, data, reply, 0);
            } finally {
                if (buffer != null) {
                    SharedMemory.unmap(buffer);
                }
                shm.close();
            }
        }
    }
}
