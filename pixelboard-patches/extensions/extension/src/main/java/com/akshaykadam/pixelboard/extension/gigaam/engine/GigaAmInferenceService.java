package com.akshaykadam.pixelboard.extension.gigaam.engine;

import android.annotation.TargetApi;
import android.app.Service;
import android.content.ComponentCallbacks2;
import android.content.Intent;
import android.os.Binder;
import android.os.Build;
import android.os.IBinder;
import android.os.Parcel;
import android.os.ParcelFileDescriptor;
import android.os.RemoteException;
import android.os.SharedMemory;
import android.system.ErrnoException;

import java.io.EOFException;
import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Private bound service hosting ONNX Runtime inference in the isolated {@code :gigaam} process
 * so Gboard's main {@code LatinIME} process stays well inside its memory budget.
 * Never logs recognized transcript text.
 */
public final class GigaAmInferenceService extends Service {
    private final IBinder binder = new InferenceBinder();
    private final ConcurrentHashMap<Long, AtomicBoolean> activeRequests = new ConcurrentHashMap<>();
    private final AtomicBoolean destroyed = new AtomicBoolean(false);

    @Override
    public IBinder onBind(Intent intent) {
        return binder;
    }

    @Override
    public void onTrimMemory(int level) {
        if (level != ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) {
            GigaAmEngineCoordinator.getInstance().onTrimMemory();
        }
        super.onTrimMemory(level);
    }

    @Override
    public void onDestroy() {
        destroyed.set(true);
        cancelAllActiveRequests();
        activeRequests.clear();
        GigaAmEngineCoordinator coordinator = GigaAmEngineCoordinator.getInstance();
        coordinator.setDeleting(false);
        coordinator.onTrimMemory();
        super.onDestroy();
    }

    private void cancelAllActiveRequests() {
        for (AtomicBoolean flag : activeRequests.values()) {
            flag.set(true);
        }
    }

    private File validateModelsDir(String modelsDirPath) {
        if (modelsDirPath == null || modelsDirPath.isEmpty()) {
            throw new IllegalArgumentException("modelsDirPath is empty");
        }
        File filesDir = getFilesDir();
        if (filesDir == null) {
            throw new IllegalArgumentException("App files directory is unavailable");
        }
        File candidate = new File(modelsDirPath);
        try {
            String filesCanonical = filesDir.getCanonicalPath();
            String candidateCanonical = candidate.getCanonicalPath();
            if (!candidateCanonical.equals(filesCanonical)
                    && !candidateCanonical.startsWith(filesCanonical + File.separator)) {
                throw new IllegalArgumentException("Invalid modelsDir path");
            }
            return new File(candidateCanonical);
        } catch (IOException e) {
            throw new IllegalArgumentException("Invalid modelsDir path", e);
        }
    }

    private AtomicBoolean registerRequest(long requestId) {
        final AtomicBoolean cancelled = new AtomicBoolean(destroyed.get());
        if (requestId != 0L) {
            activeRequests.put(requestId, cancelled);
            if (destroyed.get()) {
                cancelled.set(true);
            }
        }
        return cancelled;
    }

    private void unregisterRequest(long requestId, AtomicBoolean cancelled) {
        if (requestId != 0L) {
            activeRequests.remove(requestId, cancelled);
        }
    }

    private static float[] readTranscribeSamples(Parcel data, int sampleCount, int transportMode)
            throws IOException, ErrnoException {
        switch (transportMode) {
            case GigaAmInferenceProtocol.TRANSPORT_INLINE: {
                float[] inline = data.createFloatArray();
                if (inline == null) {
                    throw new IllegalArgumentException("Inline audio payload is null");
                }
                if (inline.length != sampleCount) {
                    Arrays.fill(inline, 0f);
                    throw new IllegalArgumentException("Inline sample count mismatch");
                }
                return inline;
            }
            case GigaAmInferenceProtocol.TRANSPORT_SHARED_MEMORY: {
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O_MR1) {
                    throw new UnsupportedOperationException("SharedMemory requires API 27+");
                }
                return readSharedMemorySamples(data, sampleCount);
            }
            case GigaAmInferenceProtocol.TRANSPORT_PIPE: {
                return readPipeSamples(data, sampleCount);
            }
            default:
                throw new IllegalArgumentException("Unsupported transport mode: " + transportMode);
        }
    }

    @TargetApi(Build.VERSION_CODES.O_MR1)
    private static float[] readSharedMemorySamples(Parcel data, int sampleCount)
            throws ErrnoException {
        SharedMemory shm = data.readParcelable(SharedMemory.class.getClassLoader());
        if (shm == null) {
            throw new IllegalArgumentException("SharedMemory payload is null");
        }
        ByteBuffer buffer = null;
        float[] samples = null;
        try {
            int expectedBytes = sampleCount * Float.BYTES;
            if (shm.getSize() < expectedBytes) {
                throw new IllegalArgumentException("SharedMemory smaller than expected");
            }
            buffer = shm.mapReadOnly();
            if (buffer.remaining() < expectedBytes) {
                throw new IllegalArgumentException("Mapped SharedMemory smaller than expected");
            }
            samples = new float[sampleCount];
            if (sampleCount > 0) {
                buffer.order(ByteOrder.nativeOrder()).asFloatBuffer().get(samples, 0, sampleCount);
            }
            return samples;
        } catch (Throwable t) {
            if (samples != null) {
                Arrays.fill(samples, 0f);
            }
            throw t;
        } finally {
            if (buffer != null) {
                SharedMemory.unmap(buffer);
            }
            shm.close();
        }
    }

    private static float[] readPipeSamples(Parcel data, int sampleCount) throws IOException {
        ParcelFileDescriptor pfd =
                data.readParcelable(ParcelFileDescriptor.class.getClassLoader());
        if (pfd == null) {
            throw new IllegalArgumentException("Pipe ParcelFileDescriptor is null");
        }
        int totalBytes = sampleCount * Float.BYTES;
        byte[] bytes = new byte[totalBytes];
        float[] samples = null;
        try (ParcelFileDescriptor.AutoCloseInputStream in =
                new ParcelFileDescriptor.AutoCloseInputStream(pfd)) {
            int offset = 0;
            while (offset < totalBytes) {
                int read = in.read(bytes, offset, totalBytes - offset);
                if (read < 0) {
                    throw new EOFException("Unexpected end of audio pipe stream");
                }
                offset += read;
            }
            samples = new float[sampleCount];
            if (sampleCount > 0) {
                ByteBuffer.wrap(bytes)
                        .order(ByteOrder.LITTLE_ENDIAN)
                        .asFloatBuffer()
                        .get(samples, 0, sampleCount);
            }
            return samples;
        } catch (Throwable t) {
            if (samples != null) {
                Arrays.fill(samples, 0f);
            }
            throw t;
        } finally {
            Arrays.fill(bytes, (byte) 0);
        }
    }

    private final class InferenceBinder extends Binder {
        @Override
        protected boolean onTransact(int code, Parcel data, Parcel reply, int flags)
                throws RemoteException {
            if (Binder.getCallingUid() != android.os.Process.myUid()) {
                throw new SecurityException("Unauthorized caller UID");
            }
            switch (code) {
                case IBinder.INTERFACE_TRANSACTION:
                    if (reply != null) {
                        reply.writeString(GigaAmInferenceProtocol.DESCRIPTOR);
                    }
                    return true;
                case GigaAmInferenceProtocol.TX_PREWARM:
                    handlePreWarm(data, reply);
                    return true;
                case GigaAmInferenceProtocol.TX_EVALUATE_VAD:
                    handleEvaluateVad(data, reply);
                    return true;
                case GigaAmInferenceProtocol.TX_TRANSCRIBE:
                    handleTranscribe(data, reply);
                    return true;
                case GigaAmInferenceProtocol.TX_ON_IME_HIDDEN:
                    handleOnImeHidden(data, reply);
                    return true;
                case GigaAmInferenceProtocol.TX_ON_TRIM_MEMORY:
                    handleOnTrimMemory(data, reply);
                    return true;
                case GigaAmInferenceProtocol.TX_UNLOAD_ALL_SYNC:
                    handleUnloadAllSync(data, reply);
                    return true;
                case GigaAmInferenceProtocol.TX_SET_DELETING:
                    handleSetDeleting(data, reply);
                    return true;
                case GigaAmInferenceProtocol.TX_CANCEL:
                    handleCancel(data, reply);
                    return true;
                default:
                    return super.onTransact(code, data, reply, flags);
            }
        }

        private void handlePreWarm(Parcel data, Parcel reply) {
            data.enforceInterface(GigaAmInferenceProtocol.DESCRIPTOR);
            String modelsDirPath = data.readString();
            if (modelsDirPath != null && !modelsDirPath.isEmpty()) {
                try {
                    File modelsDir = validateModelsDir(modelsDirPath);
                    GigaAmEngineCoordinator.getInstance().preWarmAsync(modelsDir);
                } catch (IllegalArgumentException ignored) {
                    // Best-effort pre-warm ignores invalid model directory paths.
                }
            }
            if (reply != null) {
                reply.writeNoException();
            }
        }

        private void handleEvaluateVad(Parcel data, Parcel reply) {
            data.enforceInterface(GigaAmInferenceProtocol.DESCRIPTOR);
            final long requestId = data.readLong();
            String modelsDirPath = data.readString();
            float[] frame512 = data.createFloatArray();
            boolean resetFirst = data.readInt() != 0;
            final AtomicBoolean cancelled = registerRequest(requestId);
            try {
                File modelsDir = validateModelsDir(modelsDirPath);
                if (frame512 == null) {
                    throw new IllegalArgumentException("frame512 is null");
                }
                float prob = GigaAmEngineCoordinator.getInstance().evaluateVad(
                        modelsDir,
                        frame512,
                        resetFirst,
                        new GigaAmEngineCoordinator.CancellationCheck() {
                            @Override
                            public boolean isCancelled() {
                                return cancelled.get();
                            }
                        });
                if (reply != null) {
                    reply.writeNoException();
                    reply.writeInt(GigaAmInferenceProtocol.STATUS_OK);
                    reply.writeFloat(prob);
                }
            } catch (CancellationException e) {
                writeStatusReply(
                        reply,
                        GigaAmInferenceProtocol.STATUS_CANCELLED,
                        e.getMessage() != null ? e.getMessage() : "Cancelled");
            } catch (Throwable t) {
                writeStatusReply(
                        reply,
                        GigaAmInferenceProtocol.STATUS_ERROR,
                        t.getClass().getSimpleName());
            } finally {
                unregisterRequest(requestId, cancelled);
                if (frame512 != null) {
                    Arrays.fill(frame512, 0f);
                }
            }
        }

        private void handleTranscribe(Parcel data, Parcel reply) {
            data.enforceInterface(GigaAmInferenceProtocol.DESCRIPTOR);
            final long requestId = data.readLong();
            String modelsDirPath = data.readString();
            int sampleCount = data.readInt();
            int transportMode = data.readInt();
            final AtomicBoolean cancelled = registerRequest(requestId);
            float[] samples = null;
            try {
                File modelsDir = validateModelsDir(modelsDirPath);
                if (sampleCount < 0 || sampleCount > GigaAmInferenceProtocol.MAX_SAMPLES) {
                    throw new IllegalArgumentException("Invalid sampleCount: " + sampleCount);
                }
                samples = readTranscribeSamples(data, sampleCount, transportMode);
                String transcript = GigaAmEngineCoordinator.getInstance().transcribe(
                        modelsDir,
                        samples,
                        new GigaAmEngineCoordinator.CancellationCheck() {
                            @Override
                            public boolean isCancelled() {
                                return cancelled.get();
                            }
                        });
                writeStatusReply(
                        reply,
                        GigaAmInferenceProtocol.STATUS_OK,
                        transcript != null ? transcript : "");
            } catch (CancellationException e) {
                writeStatusReply(
                        reply,
                        GigaAmInferenceProtocol.STATUS_CANCELLED,
                        e.getMessage() != null ? e.getMessage() : "Cancelled");
            } catch (Throwable t) {
                writeStatusReply(
                        reply,
                        GigaAmInferenceProtocol.STATUS_ERROR,
                        t.getClass().getSimpleName());
            } finally {
                unregisterRequest(requestId, cancelled);
                if (samples != null) {
                    Arrays.fill(samples, 0f);
                }
            }
        }

        private void handleOnImeHidden(Parcel data, Parcel reply) {
            data.enforceInterface(GigaAmInferenceProtocol.DESCRIPTOR);
            int idleUnloadMinutes = data.readInt();
            GigaAmEngineCoordinator.getInstance().onImeHidden(idleUnloadMinutes);
            if (reply != null) {
                reply.writeNoException();
            }
        }

        private void handleOnTrimMemory(Parcel data, Parcel reply) {
            data.enforceInterface(GigaAmInferenceProtocol.DESCRIPTOR);
            GigaAmEngineCoordinator.getInstance().onTrimMemory();
            if (reply != null) {
                reply.writeNoException();
            }
        }

        private void handleUnloadAllSync(Parcel data, Parcel reply) {
            data.enforceInterface(GigaAmInferenceProtocol.DESCRIPTOR);
            GigaAmEngineCoordinator.getInstance().unloadAllSync();
            if (reply != null) {
                reply.writeNoException();
            }
        }

        private void handleSetDeleting(Parcel data, Parcel reply) {
            data.enforceInterface(GigaAmInferenceProtocol.DESCRIPTOR);
            boolean deleting = data.readInt() != 0;
            GigaAmEngineCoordinator.getInstance().setDeleting(deleting);
            if (reply != null) {
                reply.writeNoException();
            }
        }

        private void handleCancel(Parcel data, Parcel reply) {
            data.enforceInterface(GigaAmInferenceProtocol.DESCRIPTOR);
            long requestId = data.readLong();
            if (requestId == 0L) {
                cancelAllActiveRequests();
            } else {
                AtomicBoolean flag = activeRequests.get(requestId);
                if (flag != null) {
                    flag.set(true);
                }
            }
            if (reply != null) {
                reply.writeNoException();
            }
        }

        private void writeStatusReply(Parcel reply, int status, String payload) {
            if (reply == null) {
                return;
            }
            reply.writeNoException();
            reply.writeInt(status);
            reply.writeString(payload);
        }
    }
}
