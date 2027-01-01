package com.akshaykadam.pixelboard.extension.gigaam.storage;

import android.content.ContentResolver;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.StatFs;
import android.provider.DocumentsContract;

import com.akshaykadam.pixelboard.extension.gigaam.core.GigaAmModelCatalog;
import com.akshaykadam.pixelboard.extension.gigaam.core.GigaAmModelCatalog.ModelFileSpec;
import com.akshaykadam.pixelboard.extension.gigaam.core.GigaAmModelCatalog.ModelProfile;
import com.akshaykadam.pixelboard.extension.gigaam.core.ModelFileVerifier;
import com.akshaykadam.pixelboard.extension.gigaam.engine.GigaAmEngineCoordinator;
import com.akshaykadam.pixelboard.extension.gigaam.engine.GigaAmRemoteEngineClient;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Manages internal storage, Range-resumable HTTP download (with fallback URLs and SHA-256
 * verification), SAF tree import via {@link DocumentsContract}, and safe deletion of
 * GigaAM v4 RNN-T + Silero VAD model files.
 */
public final class GigaAmModelManager {
    public static final String MODELS_DIR_NAME = "gigaam_v4_models";
    public static final String PART_SUFFIX = ".part";
    public static final long STORAGE_BUFFER_BYTES = 32L * 1024L * 1024L;

    private static final int BUFFER_SIZE_BYTES = 1 << 16;
    private static final long PROGRESS_STEP_BYTES = 256L * 1024L;
    private static final int CONNECT_TIMEOUT_MS = 30_000;
    private static final int READ_TIMEOUT_MS = 60_000;
    private static final int MAX_REDIRECTS = 10;
    private static final int HTTP_RANGE_NOT_SATISFIABLE = 416;
    private static final int HTTP_TEMP_REDIRECT = 307;
    private static final int HTTP_PERM_REDIRECT = 308;
    private static final long CANCEL_WAIT_SECONDS = 5L;

    private static final Pattern CONTENT_RANGE_PATTERN = Pattern.compile(
            "^bytes (\\d+)-(\\d+)/(\\d+|\\*)$",
            Pattern.CASE_INSENSITIVE);

    private static final GigaAmModelManager INSTANCE =
            new GigaAmModelManager(null, new StatFsSpaceProvider());

    public interface StateListener {
        void onStateChanged(GigaAmModelState state);
    }

    interface SpaceProvider {
        long availableBytes(File directory);
    }

    private enum AttemptStatus {
        SUCCESS,
        CANCELLED,
        RETRY_FROM_ZERO,
        NETWORK_ERROR,
        CHECKSUM_MISMATCH,
        IO_ERROR
    }

    private enum CopyStatus {
        COMPLETED,
        CANCELLED,
        OVERSIZED,
        DISK_IO_ERROR,
        STREAM_IO_ERROR
    }

    private static final class ImportEntry {
        final Uri documentUri;
        final long sizeBytes;
        final ModelFileSpec spec;

        ImportEntry(Uri documentUri, long sizeBytes, ModelFileSpec spec) {
            this.documentUri = documentUri;
            this.sizeBytes = sizeBytes;
            this.spec = spec;
        }
    }

    private final GigaAmEngineCoordinator coordinator;
    private final SpaceProvider spaceProvider;
    private final ExecutorService executor;
    private final CopyOnWriteArrayList<StateListener> listeners = new CopyOnWriteArrayList<>();

    private final Object lock = new Object();
    private volatile String activeModelId = GigaAmModelCatalog.DEFAULT_MODEL_ID;
    private volatile GigaAmModelState currentState =
            GigaAmModelState.notInstalled(GigaAmModelCatalog.TOTAL_EXPECTED_BYTES);
    private volatile boolean activeOperation;
    private volatile boolean cancelRequested;
    private Future<?> activeFuture;
    private HttpURLConnection activeConnection;

    GigaAmModelManager(GigaAmEngineCoordinator coordinator, SpaceProvider spaceProvider) {
        this.coordinator = coordinator;
        this.spaceProvider = spaceProvider;
        this.executor = Executors.newSingleThreadExecutor(new ThreadFactory() {
            @Override
            public Thread newThread(Runnable runnable) {
                Thread thread = new Thread(runnable, "gigaam-model-manager");
                thread.setDaemon(true);
                return thread;
            }
        });
    }

    public static GigaAmModelManager getInstance() {
        return INSTANCE;
    }

    public void addStateListener(StateListener listener) {
        if (listener != null) {
            listeners.addIfAbsent(listener);
        }
    }

    public void removeStateListener(StateListener listener) {
        if (listener != null) {
            listeners.remove(listener);
        }
    }

    public ModelProfile selectedProfile(Context context) {
        String modelId = GigaAmSettings.readSelectedModelId(context);
        return GigaAmModelCatalog.resolveProfileOrDefault(modelId);
    }

    public File rootModelsDir(Context context) {
        Context appContext = resolveContext(context);
        return new File(appContext.getFilesDir(), MODELS_DIR_NAME);
    }

    public File modelsDir(Context context, ModelProfile profile) {
        ModelProfile resolved = profile != null ? profile : GigaAmModelCatalog.defaultProfile();
        File root = rootModelsDir(context);
        if (resolved.getSubdirName().isEmpty()) {
            return root;
        }
        return new File(root, resolved.getSubdirName());
    }

    public File modelsDir(Context context) {
        return modelsDir(context, selectedProfile(context));
    }

    public boolean isBusy() {
        return activeOperation;
    }

    public boolean isProfileReady(Context context, ModelProfile profile) {
        if (context == null || profile == null) {
            return false;
        }
        return ModelFileVerifier.areAllFilesReady(modelsDir(context, profile), profile.getFiles());
    }

    public boolean isReady(Context context) {
        if (context == null) {
            return false;
        }
        ModelProfile profile = selectedProfile(context);
        if (activeOperation && profile.getId().equals(activeModelId)) {
            return false;
        }
        return isProfileReady(context, profile);
    }

    public GigaAmModelState getState(Context context) {
        if (context == null) {
            return currentState;
        }
        ModelProfile profile = selectedProfile(context);
        if (activeOperation && profile.getId().equals(activeModelId)) {
            return currentState;
        }
        long totalBytes = profile.getTotalExpectedBytes();
        boolean ready = ModelFileVerifier.areAllFilesReady(
                modelsDir(context, profile), profile.getFiles());
        if (ready) {
            GigaAmModelState readyState = GigaAmModelState.ready(totalBytes);
            synchronized (lock) {
                if (!activeOperation) {
                    activeModelId = profile.getId();
                    currentState = readyState;
                }
            }
            return readyState;
        }
        synchronized (lock) {
            if (activeOperation && profile.getId().equals(activeModelId)) {
                return currentState;
            }
            if (profile.getId().equals(activeModelId)
                    && currentState.getStatus() == GigaAmModelState.Status.ERROR) {
                return currentState;
            }
            GigaAmModelState notInstalled = GigaAmModelState.notInstalled(totalBytes);
            if (!activeOperation) {
                activeModelId = profile.getId();
                currentState = notInstalled;
            }
            return notInstalled;
        }
    }

    public boolean startDownload(Context context) {
        if (context == null) {
            return false;
        }
        final ModelProfile profile = selectedProfile(context);
        final File rootDir = rootModelsDir(context);
        final File dir = modelsDir(context, profile);
        final long totalBytes = profile.getTotalExpectedBytes();
        final GigaAmModelState initialState = GigaAmModelState.downloading(
                "", 0L, totalBytes);
        synchronized (lock) {
            if (activeOperation) {
                return false;
            }
            activeOperation = true;
            cancelRequested = false;
            activeModelId = profile.getId();
            currentState = initialState;
        }
        notifyListeners(initialState);
        synchronized (lock) {
            if (cancelRequested) {
                activeOperation = false;
                currentState = GigaAmModelState.notInstalled(totalBytes);
            } else {
                activeFuture = executor.submit(new Runnable() {
                    @Override
                    public void run() {
                        runDownload(rootDir, dir, profile);
                    }
                });
                return true;
            }
        }
        notifyListeners(GigaAmModelState.notInstalled(totalBytes));
        return true;
    }

    public void cancelDownload() {
        final HttpURLConnection connectionToDisconnect;
        synchronized (lock) {
            cancelRequested = true;
            connectionToDisconnect = activeConnection;
            activeConnection = null;
        }
        if (connectionToDisconnect != null) {
            // Disconnect off the caller thread to avoid NetworkOnMainThreadException.
            Thread disconnector = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        connectionToDisconnect.disconnect();
                    } catch (Throwable ignored) {
                    }
                }
            }, "gigaam-cancel-disconnect");
            disconnector.setDaemon(true);
            disconnector.start();
        }
    }

    public boolean startImportFromTreeUri(Context context, final Uri treeUri) {
        if (context == null || treeUri == null) {
            return false;
        }
        final Context appContext = resolveContext(context);
        final ModelProfile profile = selectedProfile(appContext);
        final File dir = modelsDir(appContext, profile);
        final long totalBytes = profile.getTotalExpectedBytes();
        final GigaAmModelState initialState = GigaAmModelState.importing(
                "", 0L, totalBytes);
        synchronized (lock) {
            if (activeOperation) {
                return false;
            }
            activeOperation = true;
            cancelRequested = false;
            activeModelId = profile.getId();
            currentState = initialState;
        }
        notifyListeners(initialState);
        synchronized (lock) {
            if (cancelRequested) {
                activeOperation = false;
                currentState = GigaAmModelState.notInstalled(totalBytes);
            } else {
                activeFuture = executor.submit(new Runnable() {
                    @Override
                    public void run() {
                        runImport(appContext, dir, profile, treeUri);
                    }
                });
                return true;
            }
        }
        notifyListeners(GigaAmModelState.notInstalled(totalBytes));
        return true;
    }

    public boolean deleteModels(Context context) {
        if (context == null) {
            return false;
        }
        ModelProfile profile = selectedProfile(context);
        File dir = modelsDir(context, profile);
        Future<?> runningFuture;
        synchronized (lock) {
            runningFuture = activeOperation ? activeFuture : null;
        }
        if (runningFuture != null) {
            cancelDownload();
            try {
                runningFuture.get(CANCEL_WAIT_SECONDS, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            } catch (ExecutionException ignored) {
                // Previous operation already finished with failure.
            } catch (TimeoutException e) {
                return false;
            }
        }
        synchronized (lock) {
            if (activeOperation) {
                return false;
            }
            activeOperation = true;
            cancelRequested = false;
            activeModelId = profile.getId();
        }
        final Context appContext = context.getApplicationContext() != null
                ? context.getApplicationContext()
                : context;
        try {
            if (coordinator != null) {
                coordinator.setDeleting(true);
                coordinator.unloadAllSync();
            } else {
                GigaAmRemoteEngineClient.getInstance().setDeleting(appContext, true);
                GigaAmRemoteEngineClient.getInstance().unloadAllSync(appContext);
            }
            ModelFileVerifier.deleteModelFiles(dir, profile.getFiles());
            deleteLeftoverParts(dir, profile.getFiles());
            publishState(GigaAmModelState.notInstalled(profile.getTotalExpectedBytes()));
            return true;
        } finally {
            if (coordinator != null) {
                coordinator.setDeleting(false);
            } else {
                GigaAmRemoteEngineClient.getInstance().setDeleting(appContext, false);
            }
            finishOperation();
        }
    }

    private void runDownload(File rootDir, File dir, ModelProfile profile) {
        long totalBytes = profile.getTotalExpectedBytes();
        long completedBytes = 0L;
        String currentName = "";
        List<ModelFileSpec> profileFiles = profile.getFiles();
        try {
            if (!ensureDirectory(dir)) {
                publishState(GigaAmModelState.error(
                        "Cannot create models directory", "", 0L, totalBytes));
                return;
            }
            List<ModelFileSpec> pending = new ArrayList<>();
            for (ModelFileSpec spec : profileFiles) {
                if (cancelRequested) {
                    publishState(GigaAmModelState.notInstalled(totalBytes));
                    return;
                }
                File target = new File(dir, spec.getName());
                if (isVerifiedFile(target, spec)) {
                    completedBytes += spec.getExpectedBytes();
                } else {
                    pending.add(spec);
                }
            }
            if (pending.isEmpty()) {
                publishState(GigaAmModelState.ready(totalBytes));
                return;
            }
            long requiredBytes = computeRequiredFreeBytes(dir, pending, true);
            if (spaceProvider.availableBytes(dir) < requiredBytes) {
                publishState(GigaAmModelState.error(
                        "Insufficient storage space", "", completedBytes, totalBytes));
                return;
            }

            for (ModelFileSpec spec : pending) {
                currentName = spec.getName();
                if (cancelRequested) {
                    deleteFileQuietly(partFileFor(dir, spec));
                    publishState(GigaAmModelState.notInstalled(totalBytes));
                    return;
                }
                if (!profile.isDefault() && reuseSharedVadIfVerified(rootDir, dir, spec)) {
                    completedBytes += spec.getExpectedBytes();
                    publishState(GigaAmModelState.downloading(
                            currentName, completedBytes, totalBytes));
                    continue;
                }
                AttemptStatus status = downloadFile(dir, spec, completedBytes, totalBytes);
                if (status == AttemptStatus.CANCELLED) {
                    publishState(GigaAmModelState.notInstalled(totalBytes));
                    return;
                }
                if (status != AttemptStatus.SUCCESS) {
                    publishState(GigaAmModelState.error(
                            errorMessageFor(status), currentName, completedBytes, totalBytes));
                    return;
                }
                completedBytes += spec.getExpectedBytes();
            }

            if (ModelFileVerifier.areAllFilesReady(dir, profileFiles)) {
                publishState(GigaAmModelState.ready(totalBytes));
            } else {
                publishState(GigaAmModelState.error(
                        "Model verification failed", currentName, completedBytes, totalBytes));
            }
        } catch (Exception e) {
            publishState(GigaAmModelState.error(
                    "Download failed: " + safeMessage(e), currentName, completedBytes, totalBytes));
        } finally {
            clearActiveConnection();
            finishOperation();
        }
    }

    private boolean reuseSharedVadIfVerified(File rootDir, File targetDir, ModelFileSpec spec) {
        if (!GigaAmModelCatalog.SILERO_VAD.getName().equals(spec.getName())) {
            return false;
        }
        File sourceVad = new File(rootDir, spec.getName());
        if (!isVerifiedFile(sourceVad, spec)) {
            return false;
        }
        File part = partFileFor(targetDir, spec);
        File target = new File(targetDir, spec.getName());
        try (FileInputStream input = new FileInputStream(sourceVad);
                FileOutputStream output = new FileOutputStream(part, false)) {
            byte[] buffer = new byte[BUFFER_SIZE_BYTES];
            long written = 0L;
            int read;
            while ((read = input.read(buffer)) >= 0) {
                if (cancelRequested) {
                    deleteFileQuietly(part);
                    return false;
                }
                if (read == 0) {
                    continue;
                }
                if (read > spec.getExpectedBytes() - written) {
                    deleteFileQuietly(part);
                    return false;
                }
                output.write(buffer, 0, read);
                written += read;
            }
            output.flush();
        } catch (IOException e) {
            deleteFileQuietly(part);
            return false;
        }
        try {
            return ModelFileVerifier.promotePartFile(part, target, spec);
        } catch (IOException e) {
            deleteFileQuietly(part);
            return false;
        }
    }

    private AttemptStatus downloadFile(
            File dir,
            ModelFileSpec spec,
            long completedBeforeFile,
            long totalBytes) {
        File target = new File(dir, spec.getName());
        File part = partFileFor(dir, spec);

        if (part.isFile()) {
            long existingLen = part.length();
            if (existingLen == spec.getExpectedBytes()) {
                publishState(GigaAmModelState.verifying(
                        spec.getName(), completedBeforeFile + existingLen, totalBytes));
                AttemptStatus promoted = promotePart(part, target, spec);
                if (promoted == AttemptStatus.SUCCESS || promoted == AttemptStatus.IO_ERROR) {
                    return promoted;
                }
                deleteFileQuietly(part);
            } else if (existingLen > spec.getExpectedBytes()) {
                deleteFileQuietly(part);
            }
        }

        AttemptStatus lastFailure = AttemptStatus.NETWORK_ERROR;
        List<String> candidates = spec.allCandidateUrls();
        for (String url : candidates) {
            if (cancelRequested) {
                deleteFileQuietly(part);
                return AttemptStatus.CANCELLED;
            }
            AttemptStatus outcome = downloadFromUrl(
                    url, spec, part, target, completedBeforeFile, totalBytes);
            if (outcome == AttemptStatus.SUCCESS
                    || outcome == AttemptStatus.CANCELLED
                    || outcome == AttemptStatus.IO_ERROR) {
                return outcome;
            }
            if (lastFailure != AttemptStatus.CHECKSUM_MISMATCH) {
                lastFailure = outcome;
            }
        }
        return lastFailure;
    }

    private AttemptStatus downloadFromUrl(
            String url,
            ModelFileSpec spec,
            File part,
            File target,
            long completedBeforeFile,
            long totalBytes) {
        long initialOffset = validResumeOffset(part, spec.getExpectedBytes());
        AttemptStatus first = executeHttpAttempt(
                url, spec, part, target, initialOffset, completedBeforeFile, totalBytes, true);
        if (first != AttemptStatus.RETRY_FROM_ZERO) {
            return first;
        }
        if (cancelRequested) {
            deleteFileQuietly(part);
            return AttemptStatus.CANCELLED;
        }
        deleteFileQuietly(part);
        AttemptStatus retry = executeHttpAttempt(
                url, spec, part, target, 0L, completedBeforeFile, totalBytes, false);
        return retry == AttemptStatus.RETRY_FROM_ZERO ? AttemptStatus.NETWORK_ERROR : retry;
    }

    private AttemptStatus executeHttpAttempt(
            String initialUrl,
            ModelFileSpec spec,
            File part,
            File target,
            long existingBytes,
            long completedBeforeFile,
            long totalBytes,
            boolean allowRangeRetry) {
        HttpURLConnection connection = null;
        try {
            connection = openFollowingRedirects(initialUrl, existingBytes);
            if (connection == null) {
                if (cancelRequested) {
                    deleteFileQuietly(part);
                    return AttemptStatus.CANCELLED;
                }
                return AttemptStatus.NETWORK_ERROR;
            }
            int code = connection.getResponseCode();
            if (code == HttpURLConnection.HTTP_PARTIAL) {
                String contentRange = connection.getHeaderField("Content-Range");
                if (isValidContentRange(contentRange, existingBytes, spec.getExpectedBytes())) {
                    return streamResponseAndPromote(
                            connection, spec, part, target, existingBytes, true,
                            completedBeforeFile, totalBytes);
                }
                return allowRangeRetry ? AttemptStatus.RETRY_FROM_ZERO : AttemptStatus.NETWORK_ERROR;
            }
            if (code == HttpURLConnection.HTTP_OK) {
                return streamResponseAndPromote(
                        connection, spec, part, target, 0L, false,
                        completedBeforeFile, totalBytes);
            }
            if (code == HTTP_RANGE_NOT_SATISFIABLE) {
                publishState(GigaAmModelState.verifying(
                        spec.getName(), completedBeforeFile + existingBytes, totalBytes));
                AttemptStatus promoted = promotePart(part, target, spec);
                if (promoted == AttemptStatus.SUCCESS || promoted == AttemptStatus.IO_ERROR) {
                    return promoted;
                }
                return (allowRangeRetry && existingBytes > 0L)
                        ? AttemptStatus.RETRY_FROM_ZERO
                        : AttemptStatus.NETWORK_ERROR;
            }
            return AttemptStatus.NETWORK_ERROR;
        } catch (IOException e) {
            if (cancelRequested) {
                deleteFileQuietly(part);
                return AttemptStatus.CANCELLED;
            }
            return AttemptStatus.NETWORK_ERROR;
        } finally {
            clearActiveConnection(connection);
            if (connection != null) {
                connection.disconnect();
            }
        }
    }

    private HttpURLConnection openFollowingRedirects(String initialUrl, long existingBytes)
            throws IOException {
        String currentUrl = initialUrl;
        for (int redirectCount = 0; redirectCount <= MAX_REDIRECTS; redirectCount++) {
            if (cancelRequested) {
                return null;
            }
            URL url = new URL(currentUrl);
            HttpURLConnection connection = (HttpURLConnection) url.openConnection();
            if (!registerActiveConnection(connection)) {
                connection.disconnect();
                return null;
            }
            int code;
            String location;
            try {
                connection.setInstanceFollowRedirects(false);
                connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
                connection.setReadTimeout(READ_TIMEOUT_MS);
                connection.setRequestMethod("GET");
                if (existingBytes > 0L) {
                    connection.setRequestProperty("Range", "bytes=" + existingBytes + "-");
                    connection.setRequestProperty("Accept-Encoding", "identity");
                }
                code = connection.getResponseCode();
                if (!isRedirect(code)) {
                    return connection;
                }
                location = connection.getHeaderField("Location");
            } catch (IOException | RuntimeException e) {
                clearActiveConnection(connection);
                connection.disconnect();
                throw e;
            }
            clearActiveConnection(connection);
            connection.disconnect();
            if (location == null || location.trim().isEmpty()) {
                return null;
            }
            URL nextUrl = new URL(url, location);
            if ("https".equalsIgnoreCase(url.getProtocol())
                    && !"https".equalsIgnoreCase(nextUrl.getProtocol())) {
                // Disallow HTTPS -> HTTP downgrade on redirect.
                return null;
            }
            currentUrl = nextUrl.toString();
        }
        return null;
    }

    private AttemptStatus streamResponseAndPromote(
            HttpURLConnection connection,
            ModelFileSpec spec,
            File part,
            File target,
            long startOffset,
            boolean append,
            long completedBeforeFile,
            long totalBytes) {
        CopyStatus copyStatus;
        try (InputStream input = connection.getInputStream();
                FileOutputStream output = new FileOutputStream(part, append)) {
            copyStatus = copyWithCap(
                    input, output, startOffset, spec.getExpectedBytes(),
                    completedBeforeFile, totalBytes, spec.getName(), false);
        } catch (IOException e) {
            if (cancelRequested) {
                deleteFileQuietly(part);
                return AttemptStatus.CANCELLED;
            }
            return AttemptStatus.NETWORK_ERROR;
        }

        if (copyStatus == CopyStatus.CANCELLED) {
            deleteFileQuietly(part);
            return AttemptStatus.CANCELLED;
        }
        if (copyStatus == CopyStatus.OVERSIZED) {
            deleteFileQuietly(part);
            return AttemptStatus.CHECKSUM_MISMATCH;
        }
        if (copyStatus == CopyStatus.DISK_IO_ERROR) {
            deleteFileQuietly(part);
            return AttemptStatus.IO_ERROR;
        }
        if (copyStatus == CopyStatus.STREAM_IO_ERROR) {
            return AttemptStatus.NETWORK_ERROR;
        }

        long actualLen = part.isFile() ? part.length() : 0L;
        if (actualLen < spec.getExpectedBytes()) {
            return AttemptStatus.NETWORK_ERROR;
        }
        if (actualLen > spec.getExpectedBytes()) {
            deleteFileQuietly(part);
            return AttemptStatus.CHECKSUM_MISMATCH;
        }
        publishState(GigaAmModelState.verifying(
                spec.getName(), completedBeforeFile + spec.getExpectedBytes(), totalBytes));
        AttemptStatus promoted = promotePart(part, target, spec);
        if (promoted != AttemptStatus.SUCCESS) {
            deleteFileQuietly(part);
        }
        return promoted;
    }

    private void runImport(Context appContext, File dir, ModelProfile profile, Uri treeUri) {
        long totalBytes = profile.getTotalExpectedBytes();
        long copiedBytes = 0L;
        String currentName = "";
        List<ModelFileSpec> profileFiles = profile.getFiles();
        try {
            if (!ensureDirectory(dir)) {
                publishState(GigaAmModelState.error(
                        "Cannot create models directory", "", 0L, totalBytes));
                return;
            }
            ContentResolver resolver = appContext.getContentResolver();
            List<ImportEntry> matched = queryMatchingTreeFiles(resolver, treeUri, profile);
            if (matched.isEmpty()) {
                publishState(GigaAmModelState.error(
                        "No " + profile.getShortName() + " model files found in selected folder",
                        "", 0L, totalBytes));
                return;
            }

            List<ModelFileSpec> toCopy = new ArrayList<>();
            Set<String> alreadyValid = new LinkedHashSet<>();
            for (ImportEntry entry : matched) {
                File target = new File(dir, entry.spec.getName());
                if (isVerifiedFile(target, entry.spec)) {
                    alreadyValid.add(entry.spec.getName());
                } else {
                    toCopy.add(entry.spec);
                }
            }

            long requiredBytes = computeRequiredFreeBytes(dir, toCopy, false);
            if (spaceProvider.availableBytes(dir) < requiredBytes) {
                publishState(GigaAmModelState.error(
                        "Insufficient storage space", "", 0L, totalBytes));
                return;
            }

            List<String> corrupted = new ArrayList<>();
            for (ImportEntry entry : matched) {
                if (cancelRequested) {
                    deleteFileQuietly(partFileFor(dir, entry.spec));
                    publishState(GigaAmModelState.notInstalled(totalBytes));
                    return;
                }
                currentName = entry.spec.getName();
                if (alreadyValid.contains(currentName)) {
                    copiedBytes += entry.spec.getExpectedBytes();
                    continue;
                }
                if (entry.sizeBytes > 0L && entry.sizeBytes != entry.spec.getExpectedBytes()) {
                    corrupted.add(currentName);
                    continue;
                }
                File part = partFileFor(dir, entry.spec);
                File target = new File(dir, currentName);
                boolean ok = importSingleEntry(
                        resolver, entry, part, target, copiedBytes, totalBytes);
                if (cancelRequested) {
                    deleteFileQuietly(part);
                    publishState(GigaAmModelState.notInstalled(totalBytes));
                    return;
                }
                if (ok) {
                    copiedBytes += entry.spec.getExpectedBytes();
                } else {
                    deleteFileQuietly(part);
                    corrupted.add(currentName);
                }
            }

            List<String> missing = new ArrayList<>();
            for (ModelFileSpec spec : profileFiles) {
                File target = new File(dir, spec.getName());
                if (!corrupted.contains(spec.getName())
                        && !(target.isFile() && target.length() == spec.getExpectedBytes())) {
                    missing.add(spec.getName());
                }
            }
            if (corrupted.isEmpty() && missing.isEmpty()
                    && ModelFileVerifier.areAllFilesReady(dir, profileFiles)) {
                publishState(GigaAmModelState.ready(totalBytes));
            } else {
                publishState(GigaAmModelState.error(
                        buildImportErrorMessage(missing, corrupted),
                        currentName, copiedBytes, totalBytes));
            }
        } catch (SecurityException e) {
            publishState(GigaAmModelState.error(
                    "Folder access denied", currentName, copiedBytes, totalBytes));
        } catch (Exception e) {
            publishState(GigaAmModelState.error(
                    "Import failed: " + safeMessage(e), currentName, copiedBytes, totalBytes));
        } finally {
            finishOperation();
        }
    }

    private boolean importSingleEntry(
            ContentResolver resolver,
            ImportEntry entry,
            File part,
            File target,
            long copiedBeforeFile,
            long totalBytes) {
        CopyStatus copyStatus;
        try (InputStream input = resolver.openInputStream(entry.documentUri)) {
            if (input == null) {
                return false;
            }
            try (FileOutputStream output = new FileOutputStream(part, false)) {
                copyStatus = copyWithCap(
                        input, output, 0L, entry.spec.getExpectedBytes(),
                        copiedBeforeFile, totalBytes, entry.spec.getName(), true);
            }
        } catch (IOException | SecurityException e) {
            return false;
        }
        if (copyStatus != CopyStatus.COMPLETED) {
            return false;
        }
        if (!part.isFile() || part.length() != entry.spec.getExpectedBytes()) {
            return false;
        }
        publishState(GigaAmModelState.verifying(
                entry.spec.getName(),
                copiedBeforeFile + entry.spec.getExpectedBytes(),
                totalBytes));
        try {
            return ModelFileVerifier.promotePartFile(part, target, entry.spec);
        } catch (IOException e) {
            return false;
        }
    }

    private List<ImportEntry> queryMatchingTreeFiles(
            ContentResolver resolver, Uri treeUri, ModelProfile profile) {
        String treeDocId = DocumentsContract.getTreeDocumentId(treeUri);
        Uri childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, treeDocId);
        String[] projection = {
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_SIZE,
                DocumentsContract.Document.COLUMN_MIME_TYPE
        };
        Map<String, ImportEntry> matched = new LinkedHashMap<>();
        try (Cursor cursor = resolver.query(childrenUri, projection, null, null, null)) {
            if (cursor == null) {
                return new ArrayList<>();
            }
            int idIndex = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID);
            int nameIndex = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME);
            int sizeIndex = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE);
            int mimeIndex = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE);
            if (idIndex < 0 || nameIndex < 0) {
                return new ArrayList<>();
            }
            while (cursor.moveToNext()) {
                String mimeType = mimeIndex >= 0 ? cursor.getString(mimeIndex) : null;
                if (DocumentsContract.Document.MIME_TYPE_DIR.equals(mimeType)) {
                    continue;
                }
                String docId = cursor.getString(idIndex);
                String displayName = cursor.getString(nameIndex);
                if (docId == null || displayName == null) {
                    continue;
                }
                ModelFileSpec spec = profile.findFileByName(displayName);
                if (spec == null || matched.containsKey(spec.getName())) {
                    continue;
                }
                long size = (sizeIndex >= 0 && !cursor.isNull(sizeIndex))
                        ? cursor.getLong(sizeIndex)
                        : -1L;
                Uri docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId);
                matched.put(spec.getName(), new ImportEntry(docUri, size, spec));
            }
        }
        return new ArrayList<>(matched.values());
    }

    private CopyStatus copyWithCap(
            InputStream input,
            FileOutputStream output,
            long startOffset,
            long expectedBytes,
            long completedBeforeFile,
            long totalBytes,
            String fileName,
            boolean isImport) {
        byte[] buffer = new byte[BUFFER_SIZE_BYTES];
        long written = startOffset;
        long lastPublished = startOffset;
        while (true) {
            if (cancelRequested) {
                return CopyStatus.CANCELLED;
            }
            int read;
            try {
                read = input.read(buffer);
            } catch (IOException e) {
                return cancelRequested ? CopyStatus.CANCELLED : CopyStatus.STREAM_IO_ERROR;
            }
            if (read < 0) {
                break;
            }
            if (read == 0) {
                continue;
            }
            if (read > expectedBytes - written) {
                return CopyStatus.OVERSIZED;
            }
            try {
                output.write(buffer, 0, read);
            } catch (IOException e) {
                return CopyStatus.DISK_IO_ERROR;
            }
            written += read;
            if (written - lastPublished >= PROGRESS_STEP_BYTES || written == expectedBytes) {
                lastPublished = written;
                long aggregate = completedBeforeFile + written;
                publishState(isImport
                        ? GigaAmModelState.importing(fileName, aggregate, totalBytes)
                        : GigaAmModelState.downloading(fileName, aggregate, totalBytes));
            }
        }
        try {
            output.flush();
        } catch (IOException e) {
            return CopyStatus.DISK_IO_ERROR;
        }
        return CopyStatus.COMPLETED;
    }

    static boolean isValidContentRange(
            String header,
            long existingBytes,
            long expectedSizeBytes) {
        if (header == null || existingBytes <= 0L) {
            return false;
        }
        Matcher matcher = CONTENT_RANGE_PATTERN.matcher(header.trim());
        if (!matcher.matches()) {
            return false;
        }
        try {
            long start = Long.parseLong(matcher.group(1));
            long end = Long.parseLong(matcher.group(2));
            String totalRaw = matcher.group(3);
            boolean totalOk = "*".equals(totalRaw)
                    || Long.parseLong(totalRaw) == expectedSizeBytes;
            return start == existingBytes
                    && end >= start
                    && end < expectedSizeBytes
                    && totalOk;
        } catch (NumberFormatException ignored) {
            return false;
        }
    }

    private static long computeRequiredFreeBytes(
            File dir,
            List<ModelFileSpec> pending,
            boolean creditExistingPart) {
        if (pending.isEmpty()) {
            return 0L;
        }
        long remaining = 0L;
        for (ModelFileSpec spec : pending) {
            long credit = 0L;
            if (creditExistingPart) {
                File part = partFileFor(dir, spec);
                if (part.isFile()) {
                    credit = Math.max(0L, Math.min(part.length(), spec.getExpectedBytes()));
                }
            }
            remaining += spec.getExpectedBytes() - credit;
        }
        return remaining + STORAGE_BUFFER_BYTES;
    }

    private static AttemptStatus promotePart(File part, File target, ModelFileSpec spec) {
        try {
            return ModelFileVerifier.promotePartFile(part, target, spec)
                    ? AttemptStatus.SUCCESS
                    : AttemptStatus.CHECKSUM_MISMATCH;
        } catch (IOException e) {
            return AttemptStatus.IO_ERROR;
        }
    }

    private static boolean isVerifiedFile(File target, ModelFileSpec spec) {
        if (!target.isFile() || target.length() != spec.getExpectedBytes()) {
            return false;
        }
        try {
            return ModelFileVerifier.verifyFile(target, spec);
        } catch (IOException e) {
            return false;
        }
    }

    private static long validResumeOffset(File part, long expectedSizeBytes) {
        if (!part.isFile()) {
            return 0L;
        }
        long len = part.length();
        if (len <= 0L) {
            return 0L;
        }
        if (len > expectedSizeBytes) {
            deleteFileQuietly(part);
            return 0L;
        }
        return len;
    }

    private static boolean isRedirect(int code) {
        return code == HttpURLConnection.HTTP_MOVED_PERM
                || code == HttpURLConnection.HTTP_MOVED_TEMP
                || code == HttpURLConnection.HTTP_SEE_OTHER
                || code == HTTP_TEMP_REDIRECT
                || code == HTTP_PERM_REDIRECT;
    }

    private static String errorMessageFor(AttemptStatus status) {
        switch (status) {
            case CHECKSUM_MISMATCH:
                return "Downloaded file failed SHA-256 verification";
            case IO_ERROR:
                return "Disk write error while saving model files";
            case NETWORK_ERROR:
            default:
                return "Network error while downloading model files";
        }
    }

    private static String buildImportErrorMessage(List<String> missing, List<String> corrupted) {
        StringBuilder builder = new StringBuilder("Model import incomplete");
        if (!missing.isEmpty()) {
            builder.append("; missing: ").append(joinNames(missing));
        }
        if (!corrupted.isEmpty()) {
            builder.append("; corrupted: ").append(joinNames(corrupted));
        }
        return builder.toString();
    }

    private static String joinNames(List<String> names) {
        StringBuilder builder = new StringBuilder();
        for (int i = 0; i < names.size(); i++) {
            if (i > 0) {
                builder.append(", ");
            }
            builder.append(names.get(i));
        }
        return builder.toString();
    }

    private static File partFileFor(File dir, ModelFileSpec spec) {
        return new File(dir, spec.getName() + PART_SUFFIX);
    }

    private static void deleteLeftoverParts(File dir, List<ModelFileSpec> specs) {
        if (dir == null || specs == null) {
            return;
        }
        for (ModelFileSpec spec : specs) {
            deleteFileQuietly(partFileFor(dir, spec));
        }
    }

    private static boolean ensureDirectory(File dir) {
        return dir.isDirectory() || dir.mkdirs() || dir.isDirectory();
    }

    private static void deleteFileQuietly(File file) {
        if (file == null) {
            return;
        }
        if (file.exists() && !file.isDirectory()) {
            file.delete();
        }
    }

    private static Context resolveContext(Context context) {
        Context app = context.getApplicationContext();
        return app != null ? app : context;
    }

    private static String safeMessage(Exception e) {
        String message = e.getMessage();
        return (message == null || message.trim().isEmpty())
                ? e.getClass().getSimpleName()
                : message;
    }

    private boolean registerActiveConnection(HttpURLConnection connection) {
        synchronized (lock) {
            if (cancelRequested) {
                return false;
            }
            activeConnection = connection;
            return true;
        }
    }

    private void clearActiveConnection(HttpURLConnection expected) {
        synchronized (lock) {
            if (activeConnection == expected) {
                activeConnection = null;
            }
        }
    }

    private void clearActiveConnection() {
        synchronized (lock) {
            activeConnection = null;
        }
    }

    private void publishState(GigaAmModelState state) {
        synchronized (lock) {
            currentState = state;
        }
        notifyListeners(state);
    }

    private void notifyListeners(GigaAmModelState state) {
        for (StateListener listener : listeners) {
            listener.onStateChanged(state);
        }
    }

    private void finishOperation() {
        synchronized (lock) {
            activeFuture = null;
            activeOperation = false;
        }
    }

    private static final class StatFsSpaceProvider implements SpaceProvider {
        @Override
        public long availableBytes(File directory) {
            if (!ensureDirectory(directory)) {
                return 0L;
            }
            try {
                return new StatFs(directory.getAbsolutePath()).getAvailableBytes();
            } catch (IllegalArgumentException | SecurityException ignored) {
                return 0L;
            }
        }
    }
}
