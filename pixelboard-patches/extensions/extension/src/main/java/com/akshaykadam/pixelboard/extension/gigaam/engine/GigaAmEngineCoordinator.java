package com.akshaykadam.pixelboard.extension.gigaam.engine;

import com.akshaykadam.pixelboard.extension.gigaam.core.GigaAmModelCatalog;

import java.io.File;
import java.io.IOException;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Thread-safe singleton coordinator managing at most one {@link GigaAmV4RnntEngine}
 * and one {@link SileroVadEngine} in memory on a dedicated single-thread inference executor.
 */
public final class GigaAmEngineCoordinator {
    /** Predicate checked before cancelling pending unloads or loading ONNX sessions. */
    public interface CancellationCheck {
        boolean isCancelled();
    }

    private static final CancellationCheck NEVER_CANCELLED = new CancellationCheck() {
        @Override
        public boolean isCancelled() {
            return false;
        }
    };

    private static final GigaAmEngineCoordinator INSTANCE =
            new GigaAmEngineCoordinator(new DefaultEngineFactory());

    private final EngineFactory engineFactory;
    private final ExecutorService inferenceExecutor;
    private final ScheduledExecutorService timerExecutor;
    private final AtomicReference<Thread> inferenceThreadRef = new AtomicReference<>();

    // Leaf lock: never held while submitting blocking work, awaiting futures, or running ONNX code.
    private final Object stateLock = new Object();
    private boolean deleting;
    private boolean pendingTrimUnload;
    private long idleGeneration;
    private long immediateGeneration;
    private ScheduledFuture<?> idleUnloadFuture;
    private Future<?> preWarmFuture;
    private Future<?> immediateUnloadFuture;

    // Accessed exclusively on inferenceExecutor.
    private AsrHandle activeAsr;
    private String activeAsrDirPath;
    private VadHandle activeVad;
    private String activeVadFilePath;

    GigaAmEngineCoordinator(EngineFactory engineFactory) {
        this.engineFactory = engineFactory;
        this.inferenceExecutor = Executors.newSingleThreadExecutor(new ThreadFactory() {
            @Override
            public Thread newThread(Runnable runnable) {
                Thread thread = new Thread(runnable, "gigaam-inference");
                thread.setDaemon(true);
                inferenceThreadRef.set(thread);
                return thread;
            }
        });
        this.timerExecutor = Executors.newSingleThreadScheduledExecutor(new ThreadFactory() {
            @Override
            public Thread newThread(Runnable runnable) {
                Thread thread = new Thread(runnable, "gigaam-idle-timer");
                thread.setDaemon(true);
                return thread;
            }
        });
    }

    public static GigaAmEngineCoordinator getInstance() {
        return INSTANCE;
    }

    public void preWarmAsync(final File modelsDir) {
        if (modelsDir == null) {
            return;
        }
        final long generation = resetForIfNotDeleting();
        if (generation < 0L) {
            return;
        }
        Future<?> future = inferenceExecutor.submit(new Runnable() {
            @Override
            public void run() {
                try {
                    if (isDeletingOrStaleTrim(generation)) {
                        return;
                    }
                    try {
                        ensureAsr(modelsDir);
                    } catch (Exception ignored) {
                        // Best-effort pre-warm must not crash the keyboard.
                        return;
                    }
                    if (isDeletingOrStaleTrim(generation)) {
                        return;
                    }
                    try {
                        ensureVad(vadFileFor(modelsDir));
                    } catch (Exception ignored) {
                        // Best-effort VAD pre-warm; lazy load will retry during dictation.
                    }
                } finally {
                    finishWithTrimCheck();
                }
            }
        });
        registerPreWarmFuture(generation, future);
    }

    public float evaluateVad(final File modelsDir, final float[] frame512, final boolean resetFirst)
            throws Exception {
        return evaluateVad(modelsDir, frame512, resetFirst, NEVER_CANCELLED);
    }

    public float evaluateVad(
            final File modelsDir,
            final float[] frame512,
            final boolean resetFirst,
            CancellationCheck cancellationCheck) throws Exception {
        if (modelsDir == null) {
            throw new IllegalArgumentException("modelsDir must not be null");
        }
        final CancellationCheck check =
                cancellationCheck != null ? cancellationCheck : NEVER_CANCELLED;
        ensureNotCancelled(check);
        if (isDeleting()) {
            throw new IllegalStateException("GigaAM models are being deleted");
        }
        resetForActivity();
        return runOnInferenceThread(new Callable<Float>() {
            @Override
            public Float call() throws Exception {
                try {
                    ensureNotCancelled(check);
                    ensureNotDeleting();
                    VadHandle vad = ensureVad(vadFileFor(modelsDir));
                    if (resetFirst) {
                        vad.reset();
                    }
                    return vad.speechProbability(frame512);
                } finally {
                    finishWithTrimCheck();
                }
            }
        });
    }

    public String transcribe(final File modelsDir, final float[] samples) throws Exception {
        return transcribe(modelsDir, samples, NEVER_CANCELLED);
    }

    public String transcribe(
            final File modelsDir,
            final float[] samples,
            CancellationCheck cancellationCheck) throws Exception {
        if (modelsDir == null) {
            throw new IllegalArgumentException("modelsDir must not be null");
        }
        final CancellationCheck check =
                cancellationCheck != null ? cancellationCheck : NEVER_CANCELLED;
        ensureNotCancelled(check);
        if (isDeleting()) {
            throw new IllegalStateException("GigaAM models are being deleted");
        }
        resetForActivity();
        return runOnInferenceThread(new Callable<String>() {
            @Override
            public String call() throws Exception {
                try {
                    ensureNotCancelled(check);
                    ensureNotDeleting();
                    AsrHandle asr = ensureAsr(modelsDir);
                    return asr.transcribe(samples);
                } finally {
                    finishWithTrimCheck();
                }
            }
        });
    }

    public void onImeHidden(int idleUnloadMinutes) {
        if (idleUnloadMinutes <= 0) {
            long generation = resetFor(true);
            submitImmediateUnload(generation);
            return;
        }
        final long generation = prepareIdleUnload();
        if (generation < 0L) {
            return;
        }
        ScheduledFuture<?> scheduled = timerExecutor.schedule(new Runnable() {
            @Override
            public void run() {
                inferenceExecutor.submit(new Runnable() {
                    @Override
                    public void run() {
                        if (shouldCloseForIdle(generation)) {
                            closeAll();
                        }
                    }
                });
            }
        }, idleUnloadMinutes, TimeUnit.MINUTES);
        registerIdleFuture(generation, scheduled);
    }

    public void onTrimMemory() {
        long generation = resetFor(true);
        submitImmediateUnload(generation);
    }

    public void unloadAllSync() {
        resetFor(false);
        if (Thread.currentThread() == inferenceThreadRef.get()) {
            closeAll();
            return;
        }
        Future<?> future = inferenceExecutor.submit(new Runnable() {
            @Override
            public void run() {
                consumePendingTrimUnload();
                closeAll();
            }
        });
        awaitUnchecked(future);
    }

    public void setDeleting(boolean deleting) {
        Future<?> preWarmToCancel = null;
        synchronized (stateLock) {
            this.deleting = deleting;
            if (deleting) {
                preWarmToCancel = preWarmFuture;
                preWarmFuture = null;
                immediateGeneration += 1L;
            }
        }
        if (preWarmToCancel != null) {
            preWarmToCancel.cancel(false);
        }
    }

    private <T> T runOnInferenceThread(Callable<T> callable) throws Exception {
        if (Thread.currentThread() == inferenceThreadRef.get()) {
            return callable.call();
        }
        Future<T> future = inferenceExecutor.submit(callable);
        try {
            return future.get();
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof Exception) {
                throw (Exception) cause;
            }
            if (cause instanceof Error) {
                throw (Error) cause;
            }
            throw e;
        }
    }

    private void awaitUnchecked(Future<?> future) {
        try {
            future.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException ignored) {
            // Engine close failures are already suppressed in closeQuietly.
        }
    }

    private AsrHandle ensureAsr(File modelsDir) throws Exception {
        ensureNotDeleting();
        String canonicalDir = canonicalPath(modelsDir);
        if (activeAsr != null && canonicalDir.equals(activeAsrDirPath)) {
            return activeAsr;
        }
        closeQuietly(takeActiveAsr());
        AsrHandle created = engineFactory.createAsr(modelsDir);
        activeAsr = created;
        activeAsrDirPath = canonicalDir;
        return created;
    }

    private VadHandle ensureVad(File vadFile) throws Exception {
        ensureNotDeleting();
        String canonicalFile = canonicalPath(vadFile);
        if (activeVad != null && canonicalFile.equals(activeVadFilePath)) {
            return activeVad;
        }
        closeQuietly(takeActiveVad());
        VadHandle created = engineFactory.createVad(vadFile);
        activeVad = created;
        activeVadFilePath = canonicalFile;
        return created;
    }

    private void finishWithTrimCheck() {
        if (consumePendingTrimUnload()) {
            closeAll();
        }
    }

    private void closeAll() {
        AsrHandle asrToClose = takeActiveAsr();
        VadHandle vadToClose = takeActiveVad();
        try {
            closeQuietly(asrToClose);
        } finally {
            closeQuietly(vadToClose);
        }
    }

    private AsrHandle takeActiveAsr() {
        AsrHandle current = activeAsr;
        activeAsr = null;
        activeAsrDirPath = null;
        return current;
    }

    private VadHandle takeActiveVad() {
        VadHandle current = activeVad;
        activeVad = null;
        activeVadFilePath = null;
        return current;
    }

    private void submitImmediateUnload(final long generation) {
        Future<?> future = inferenceExecutor.submit(new Runnable() {
            @Override
            public void run() {
                if (shouldCloseForImmediate(generation)) {
                    closeAll();
                }
            }
        });
        registerImmediateFuture(generation, future);
    }

    private boolean isDeleting() {
        synchronized (stateLock) {
            return deleting;
        }
    }

    private void ensureNotDeleting() {
        if (isDeleting()) {
            throw new IllegalStateException("GigaAM models are being deleted");
        }
    }

    private static void ensureNotCancelled(CancellationCheck check) {
        if (check.isCancelled()) {
            throw new CancellationException("GigaAM inference cancelled");
        }
    }

    private boolean isDeletingOrStaleTrim(long generation) {
        synchronized (stateLock) {
            return deleting || pendingTrimUnload || immediateGeneration != generation;
        }
    }

    private void resetForActivity() {
        resetFor(false);
    }

    private long resetForIfNotDeleting() {
        Future<?> idleToCancel;
        Future<?> immediateToCancel;
        Future<?> preWarmToCancel;
        long generation;
        synchronized (stateLock) {
            if (deleting) {
                return -1L;
            }
            idleToCancel = idleUnloadFuture;
            immediateToCancel = immediateUnloadFuture;
            preWarmToCancel = preWarmFuture;
            idleUnloadFuture = null;
            immediateUnloadFuture = null;
            preWarmFuture = null;
            pendingTrimUnload = false;
            idleGeneration += 1L;
            immediateGeneration += 1L;
            generation = immediateGeneration;
        }
        cancelQuietly(idleToCancel);
        cancelQuietly(immediateToCancel);
        cancelQuietly(preWarmToCancel);
        return generation;
    }

    private long resetFor(boolean setPendingTrim) {
        Future<?> idleToCancel;
        Future<?> immediateToCancel;
        Future<?> preWarmToCancel;
        long generation;
        synchronized (stateLock) {
            idleToCancel = idleUnloadFuture;
            immediateToCancel = immediateUnloadFuture;
            preWarmToCancel = preWarmFuture;
            idleUnloadFuture = null;
            immediateUnloadFuture = null;
            preWarmFuture = null;
            pendingTrimUnload = setPendingTrim;
            idleGeneration += 1L;
            immediateGeneration += 1L;
            generation = immediateGeneration;
        }
        cancelQuietly(idleToCancel);
        cancelQuietly(immediateToCancel);
        cancelQuietly(preWarmToCancel);
        return generation;
    }

    private long prepareIdleUnload() {
        ScheduledFuture<?> oldIdle;
        long generation;
        synchronized (stateLock) {
            oldIdle = idleUnloadFuture;
            idleUnloadFuture = null;
            idleGeneration += 1L;
            generation = pendingTrimUnload ? -1L : idleGeneration;
        }
        cancelQuietly(oldIdle);
        return generation;
    }

    private void registerPreWarmFuture(long generation, Future<?> future) {
        boolean cancelNow;
        synchronized (stateLock) {
            if (immediateGeneration == generation && !deleting) {
                preWarmFuture = future;
                cancelNow = false;
            } else {
                cancelNow = true;
            }
        }
        if (cancelNow) {
            future.cancel(false);
        }
    }

    private void registerImmediateFuture(long generation, Future<?> future) {
        boolean cancelNow;
        synchronized (stateLock) {
            if (immediateGeneration == generation) {
                immediateUnloadFuture = future;
                cancelNow = false;
            } else {
                cancelNow = true;
            }
        }
        if (cancelNow) {
            future.cancel(false);
        }
    }

    private void registerIdleFuture(long generation, ScheduledFuture<?> future) {
        boolean cancelNow;
        synchronized (stateLock) {
            if (idleGeneration == generation && !pendingTrimUnload) {
                idleUnloadFuture = future;
                cancelNow = false;
            } else {
                cancelNow = true;
            }
        }
        if (cancelNow) {
            future.cancel(false);
        }
    }

    private boolean consumePendingTrimUnload() {
        synchronized (stateLock) {
            boolean pending = pendingTrimUnload;
            pendingTrimUnload = false;
            return pending;
        }
    }

    private boolean shouldCloseForImmediate(long generation) {
        synchronized (stateLock) {
            if (pendingTrimUnload && immediateGeneration == generation) {
                immediateUnloadFuture = null;
                pendingTrimUnload = false;
                return true;
            }
            return false;
        }
    }

    private boolean shouldCloseForIdle(long generation) {
        synchronized (stateLock) {
            if (idleGeneration == generation) {
                idleUnloadFuture = null;
                pendingTrimUnload = false;
                return true;
            }
            return false;
        }
    }

    private static File vadFileFor(File modelsDir) {
        File direct = new File(modelsDir, GigaAmModelCatalog.SILERO_VAD.getName());
        if (direct.isFile()) {
            return direct;
        }
        File parent = modelsDir.getParentFile();
        if (parent != null) {
            File shared = new File(parent, GigaAmModelCatalog.SILERO_VAD.getName());
            if (shared.isFile()) {
                return shared;
            }
        }
        return direct;
    }

    private static String canonicalPath(File file) {
        try {
            return file.getCanonicalPath();
        } catch (IOException ignored) {
            return file.getAbsolutePath();
        }
    }

    private static void cancelQuietly(Future<?> future) {
        if (future != null) {
            future.cancel(false);
        }
    }

    private static void closeQuietly(AutoCloseable closeable) {
        if (closeable == null) {
            return;
        }
        try {
            closeable.close();
        } catch (Exception ignored) {
            // Suppress native close failures so the paired engine is still released.
        }
    }

    interface AsrHandle extends AutoCloseable {
        String transcribe(float[] samples) throws Exception;
    }

    interface VadHandle extends AutoCloseable {
        float speechProbability(float[] frame512) throws Exception;

        void reset();
    }

    interface EngineFactory {
        AsrHandle createAsr(File modelsDir) throws Exception;

        VadHandle createVad(File vadFile) throws Exception;
    }

    private static final class DefaultEngineFactory implements EngineFactory {
        @Override
        public AsrHandle createAsr(File modelsDir) throws Exception {
            final GigaAmAsrEngine engine = GigaAmAsrEngineFactory.create(modelsDir);
            return new AsrHandle() {
                @Override
                public String transcribe(float[] samples) throws Exception {
                    return engine.transcribe(samples);
                }

                @Override
                public void close() throws Exception {
                    engine.close();
                }
            };
        }

        @Override
        public VadHandle createVad(File vadFile) throws Exception {
            final SileroVadEngine engine = new SileroVadEngine(vadFile);
            return new VadHandle() {
                @Override
                public float speechProbability(float[] frame512) throws Exception {
                    return engine.speechProbability(frame512);
                }

                @Override
                public void reset() {
                    engine.reset();
                }

                @Override
                public void close() throws Exception {
                    engine.close();
                }
            };
        }
    }
}
