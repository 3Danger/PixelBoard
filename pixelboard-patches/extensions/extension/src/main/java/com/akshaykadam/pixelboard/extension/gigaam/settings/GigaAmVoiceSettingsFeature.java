package com.akshaykadam.pixelboard.extension.gigaam.settings;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import com.akshaykadam.pixelboard.extension.R;
import com.akshaykadam.pixelboard.extension.advancedvoice.GboardAdvancedVoiceSettings;
import com.akshaykadam.pixelboard.extension.gigaam.core.GigaAmModelCatalog;
import com.akshaykadam.pixelboard.extension.gigaam.core.GigaAmModelCatalog.ModelFileSpec;
import com.akshaykadam.pixelboard.extension.gigaam.core.GigaAmModelCatalog.ModelProfile;
import com.akshaykadam.pixelboard.extension.gigaam.engine.GigaAmRemoteEngineClient;
import com.akshaykadam.pixelboard.extension.gigaam.storage.GigaAmModelManager;
import com.akshaykadam.pixelboard.extension.gigaam.storage.GigaAmModelState;
import com.akshaykadam.pixelboard.extension.gigaam.storage.GigaAmSettings;
import com.akshaykadam.pixelboard.extension.rambler.GboardRamblerSettings;
import com.akshaykadam.pixelboard.extension.settings.GboardPatchesSettings;
import com.akshaykadam.pixelboard.extension.settings.GboardPatchesSettingsContract;
import com.akshaykadam.pixelboard.extension.settings.GboardSettingsText;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * PixelBoard settings screen for offline GigaAM v4 RNN-T voice dictation, local model
 * import/download/deletion, microphone permission, and RAM idle-unload timeout.
 */
public final class GigaAmVoiceSettingsFeature
        implements GboardPatchesSettingsContract.Feature {
    private static final String TAG = "PixelBoardGigaAm";
    private static final long BUSY_REFRESH_INTERVAL_MS = 700L;

    private final String entryTitle;
    private final String entrySummary;
    private final String headerBadge;
    private final String headerSummary;
    private final String sectionModeTitle;
    private final String sectionModelTitle;
    private final String sectionMemoryTitle;

    public GigaAmVoiceSettingsFeature(Context context) {
        entryTitle = GboardSettingsText.get(context, R.string.gboard_patches_gigaam_title);
        entrySummary = GboardSettingsText.get(context, R.string.gboard_patches_gigaam_summary);
        headerBadge = GboardSettingsText.get(context, R.string.gboard_patches_header_badge);
        headerSummary = GboardSettingsText.get(
                context, R.string.gboard_patches_gigaam_header_summary);
        sectionModeTitle = GboardSettingsText.get(
                context, R.string.gboard_patches_gigaam_section_mode);
        sectionModelTitle = GboardSettingsText.get(
                context, R.string.gboard_patches_gigaam_section_model);
        sectionMemoryTitle = GboardSettingsText.get(
                context, R.string.gboard_patches_gigaam_section_memory);
    }

    @Override
    public String getEntryTitle() {
        return entryTitle;
    }

    @Override
    public String getEntrySummary() {
        return entrySummary;
    }

    @Override
    public boolean isAvailable(Context context) {
        return true;
    }

    @Override
    public GboardPatchesSettingsContract.Screen buildScreen(
            GboardPatchesSettingsContract.FeatureHost host) {
        if (host == null || host.getContext() == null) {
            return new GboardPatchesSettingsContract.Screen(
                    getEntryTitle(),
                    headerBadge,
                    getEntryTitle(),
                    "",
                    Collections.emptyList());
        }
        Context context = host.getContext();
        GigaAmModelManager modelManager = GigaAmModelManager.getInstance();
        ModelProfile selectedProfile = modelManager.selectedProfile(context);
        boolean selected = GigaAmSettings.isGigaAmSelected(context);
        int idleUnloadMinutes = GigaAmSettings.readIdleUnloadMinutes(context);
        GigaAmModelState modelState = modelManager.getState(context);
        boolean busy = modelManager.isBusy() || modelState.isBusy();
        boolean micGranted = hasRecordAudioPermission(context);

        List<GboardPatchesSettingsContract.StatusBlock> statusBlocks =
                buildStatusBlocks(context, modelState, selectedProfile);
        List<GboardPatchesSettingsContract.Row> modeRows =
                buildModeRows(host, context, selected, micGranted);
        List<GboardPatchesSettingsContract.Row> modelRows =
                buildModelRows(host, context, selectedProfile, modelState, busy);
        List<GboardPatchesSettingsContract.Row> memoryRows =
                buildMemoryRows(host, context, idleUnloadMinutes);

        GboardPatchesSettingsContract.RefreshPolicy refreshPolicy = busy
                ? GboardPatchesSettingsContract.RefreshPolicy.fullScreen(BUSY_REFRESH_INTERVAL_MS)
                : GboardPatchesSettingsContract.RefreshPolicy.none();

        return new GboardPatchesSettingsContract.Screen(
                getEntryTitle(),
                headerBadge,
                getEntryTitle(),
                headerSummary,
                statusBlocks,
                Arrays.asList(
                        new GboardPatchesSettingsContract.Section(sectionModeTitle, modeRows),
                        new GboardPatchesSettingsContract.Section(sectionModelTitle, modelRows),
                        new GboardPatchesSettingsContract.Section(sectionMemoryTitle, memoryRows)),
                refreshPolicy,
                GboardPatchesSettingsContract.PanelStyle.FLAT);
    }

    private List<GboardPatchesSettingsContract.StatusBlock> buildStatusBlocks(
            Context context,
            GigaAmModelState modelState,
            ModelProfile selectedProfile) {
        List<GboardPatchesSettingsContract.StatusBlock> blocks =
                new ArrayList<GboardPatchesSettingsContract.StatusBlock>();
        GigaAmModelState.Status status = modelState.getStatus();
        if (status == GigaAmModelState.Status.NOT_INSTALLED) {
            blocks.add(new GboardPatchesSettingsContract.StatusBlock(
                    GboardSettingsText.get(
                            context, R.string.gboard_patches_gigaam_model_status_banner_missing_title),
                    GboardSettingsText.get(
                            context,
                            R.string.gboard_patches_gigaam_model_status_banner_missing_summary),
                    GboardPatchesSettingsContract.StatusTone.WARNING));
        } else if (status == GigaAmModelState.Status.ERROR) {
            blocks.add(new GboardPatchesSettingsContract.StatusBlock(
                    GboardSettingsText.get(
                            context, R.string.gboard_patches_gigaam_model_status_banner_error_title),
                    formatModelStatus(context, modelState, selectedProfile),
                    GboardPatchesSettingsContract.StatusTone.WARNING));
        } else if (modelState.isBusy()) {
            blocks.add(new GboardPatchesSettingsContract.StatusBlock(
                    GboardSettingsText.get(
                            context, R.string.gboard_patches_gigaam_model_status_banner_busy_title),
                    formatModelStatus(context, modelState, selectedProfile),
                    GboardPatchesSettingsContract.StatusTone.INFO));
        }
        return blocks;
    }

    private List<GboardPatchesSettingsContract.Row> buildModeRows(
            GboardPatchesSettingsContract.FeatureHost host,
            Context context,
            boolean selected,
            boolean micGranted) {
        List<GboardPatchesSettingsContract.Row> rows =
                new ArrayList<GboardPatchesSettingsContract.Row>();
        rows.add(new GboardPatchesSettingsContract.ToggleRow(
                GboardSettingsText.get(context, R.string.gboard_patches_gigaam_enable_title),
                GboardSettingsText.get(context, R.string.gboard_patches_gigaam_enable_summary),
                true,
                selected,
                value -> saveGigaAmSelected(host, context, value)));
        if (!micGranted) {
            rows.add(new GboardPatchesSettingsContract.CommandRow(
                    GboardSettingsText.get(context, R.string.gboard_patches_gigaam_mic_grant_title),
                    GboardSettingsText.get(
                            context, R.string.gboard_patches_gigaam_mic_grant_summary),
                    true,
                    () -> GboardPatchesSettingsContract.requestRuntimePermission(
                            host,
                            Manifest.permission.RECORD_AUDIO,
                            granted -> refreshSafely(host))));
        } else {
            rows.add(new GboardPatchesSettingsContract.DetailRow(
                    GboardSettingsText.get(
                            context, R.string.gboard_patches_gigaam_mic_granted_title),
                    GboardSettingsText.get(
                            context, R.string.gboard_patches_gigaam_mic_granted_summary),
                    true));
        }
        return rows;
    }

    private List<GboardPatchesSettingsContract.Row> buildModelRows(
            GboardPatchesSettingsContract.FeatureHost host,
            Context context,
            ModelProfile selectedProfile,
            GigaAmModelState modelState,
            boolean busy) {
        List<GboardPatchesSettingsContract.Row> rows =
                new ArrayList<GboardPatchesSettingsContract.Row>();
        GigaAmModelState.Status status = modelState.getStatus();
        String sizeLabel = formatBytesHuman(selectedProfile.getTotalExpectedBytes());

        rows.add(new GboardPatchesSettingsContract.CommandRow(
                GboardSettingsText.get(context, R.string.gboard_patches_gigaam_model_select_title),
                selectedProfile.getDisplayName() + " \u00B7 " + sizeLabel,
                !busy,
                () -> showModelPickerDialog(host, context, selectedProfile)));

        rows.add(new GboardPatchesSettingsContract.DetailRow(
                GboardSettingsText.get(context, R.string.gboard_patches_gigaam_model_status_title),
                formatModelStatus(context, modelState, selectedProfile),
                true));

        rows.add(new GboardPatchesSettingsContract.CommandRow(
                GboardSettingsText.get(context, R.string.gboard_patches_gigaam_import_title),
                GboardSettingsText.format(
                        context,
                        R.string.gboard_patches_gigaam_import_summary_model,
                        selectedProfile.getShortName()),
                !busy,
                () -> GboardPatchesSettingsContract.openDocumentTree(
                        host,
                        null,
                        uriStr -> handleImportTreeSelected(host, context, uriStr))));

        if (status == GigaAmModelState.Status.DOWNLOADING) {
            rows.add(new GboardPatchesSettingsContract.CommandRow(
                    GboardSettingsText.get(
                            context, R.string.gboard_patches_gigaam_cancel_download_title),
                    GboardSettingsText.get(
                            context, R.string.gboard_patches_gigaam_cancel_download_summary),
                    true,
                    () -> handleCancelDownload(host)));
        } else if (status != GigaAmModelState.Status.READY) {
            rows.add(new GboardPatchesSettingsContract.CommandRow(
                    GboardSettingsText.get(context, R.string.gboard_patches_gigaam_download_title),
                    GboardSettingsText.format(
                            context,
                            R.string.gboard_patches_gigaam_download_summary_sized,
                            selectedProfile.getShortName(),
                            sizeLabel),
                    !busy,
                    () -> handleStartDownload(host, context)));
        }

        boolean canDelete = !busy
                && (status == GigaAmModelState.Status.READY
                || status == GigaAmModelState.Status.ERROR
                || hasAnyLocalModelFile(context, selectedProfile));
        rows.add(new GboardPatchesSettingsContract.CommandRow(
                GboardSettingsText.get(context, R.string.gboard_patches_gigaam_delete_title),
                GboardSettingsText.format(
                        context,
                        R.string.gboard_patches_gigaam_delete_summary_sized,
                        sizeLabel),
                canDelete,
                () -> handleDeleteModels(host, context)));
        return rows;
    }

    private List<GboardPatchesSettingsContract.Row> buildMemoryRows(
            GboardPatchesSettingsContract.FeatureHost host,
            Context context,
            int idleUnloadMinutes) {
        List<GboardPatchesSettingsContract.Row> rows =
                new ArrayList<GboardPatchesSettingsContract.Row>();
        rows.add(new GboardPatchesSettingsContract.CommandRow(
                GboardSettingsText.get(context, R.string.gboard_patches_gigaam_idle_unload_title),
                formatIdleUnloadLabel(context, idleUnloadMinutes),
                true,
                () -> showIdleUnloadDialog(host, context, idleUnloadMinutes)));
        return rows;
    }

    private void saveGigaAmSelected(
            GboardPatchesSettingsContract.FeatureHost host,
            Context context,
            boolean enabled) {
        try {
            GigaAmSettings.setGigaAmSelected(context, enabled);
            if (enabled) {
                try {
                    GboardAdvancedVoiceSettings.writeEnabled(
                            GboardPatchesSettings.preferences(context), true);
                } catch (Throwable ignored) {
                }
                GboardRamblerSettings.writeRamblerEnabled(context, false);
            }
        } catch (Throwable t) {
            Log.w(TAG, "Failed to update GigaAM selection preference", t);
        }
        refreshSafely(host);
    }

    private void handleImportTreeSelected(
            GboardPatchesSettingsContract.FeatureHost host,
            Context context,
            String uriStr) {
        if (uriStr == null || uriStr.trim().isEmpty()) {
            return;
        }
        try {
            boolean started = GigaAmModelManager.getInstance()
                    .startImportFromTreeUri(context, Uri.parse(uriStr));
            if (!started) {
                showMessageSafely(
                        host,
                        GboardSettingsText.get(
                                context, R.string.gboard_patches_gigaam_start_failed));
            }
        } catch (Throwable t) {
            Log.w(TAG, "Failed to start GigaAM SAF import", t);
        }
        refreshSafely(host);
    }

    private void handleStartDownload(
            GboardPatchesSettingsContract.FeatureHost host,
            Context context) {
        try {
            boolean started = GigaAmModelManager.getInstance().startDownload(context);
            if (!started) {
                showMessageSafely(
                        host,
                        GboardSettingsText.get(
                                context, R.string.gboard_patches_gigaam_start_failed));
            }
        } catch (Throwable t) {
            Log.w(TAG, "Failed to start GigaAM model download", t);
        }
        refreshSafely(host);
    }

    private void handleCancelDownload(GboardPatchesSettingsContract.FeatureHost host) {
        try {
            GigaAmModelManager.getInstance().cancelDownload();
        } catch (Throwable t) {
            Log.w(TAG, "Failed to cancel GigaAM model download", t);
        }
        refreshSafely(host);
    }

    private void handleDeleteModels(
            GboardPatchesSettingsContract.FeatureHost host,
            Context context) {
        final Context appContext = context.getApplicationContext() != null
                ? context.getApplicationContext()
                : context;
        final String deleteFailedMessage = GboardSettingsText.get(
                context, R.string.gboard_patches_gigaam_delete_failed);
        Thread worker = new Thread(() -> {
            boolean deleted = false;
            try {
                deleted = GigaAmModelManager.getInstance().deleteModels(appContext);
            } catch (Throwable t) {
                Log.w(TAG, "Failed to delete GigaAM local models", t);
            }
            if (!deleted) {
                showMessageSafely(host, deleteFailedMessage);
            }
            refreshSafely(host);
        }, "gigaam-settings-delete");
        worker.setDaemon(true);
        worker.start();
        refreshSafely(host);
    }

    private void showModelPickerDialog(
            GboardPatchesSettingsContract.FeatureHost host,
            Context context,
            ModelProfile currentProfile) {
        List<ModelProfile> profiles = GigaAmModelCatalog.allProfiles();
        GigaAmModelManager modelManager = GigaAmModelManager.getInstance();
        String installedBadge = GboardSettingsText.get(
                context, R.string.gboard_patches_gigaam_model_installed_badge);
        String[] labels = new String[profiles.size()];
        String[] values = new String[profiles.size()];
        for (int i = 0; i < profiles.size(); i++) {
            ModelProfile profile = profiles.get(i);
            boolean installed = modelManager.isProfileReady(context, profile);
            String prefix = installed ? "\u2713 " : "";
            String installedSuffix = installed ? " \u00B7 " + installedBadge : "";
            String line1 = prefix
                    + profile.getDisplayName()
                    + " \u00B7 "
                    + formatBytesHuman(profile.getTotalExpectedBytes())
                    + installedSuffix;
            String description = profile.getDescription();
            labels[i] = (description != null && !description.isEmpty())
                    ? (line1 + "\n" + description)
                    : line1;
            values[i] = profile.getId();
        }
        GboardPatchesSettingsContract.showChoiceDialog(
                host,
                GboardSettingsText.get(
                        context, R.string.gboard_patches_gigaam_model_select_dialog_title),
                labels,
                values,
                currentProfile.getId(),
                null,
                null,
                value -> saveSelectedModel(host, context, value));
    }

    private void saveSelectedModel(
            GboardPatchesSettingsContract.FeatureHost host,
            Context context,
            String modelId) {
        if (modelId == null || modelId.trim().isEmpty()) {
            return;
        }
        if (GigaAmModelManager.getInstance().isBusy()) {
            return;
        }
        try {
            String currentId = GigaAmSettings.readSelectedModelId(context);
            ModelProfile next = GigaAmModelCatalog.findProfile(modelId.trim());
            if (next == null || next.getId().equals(currentId)) {
                return;
            }
            GigaAmSettings.writeSelectedModelId(context, next.getId());
            Context appContext = context.getApplicationContext() != null
                    ? context.getApplicationContext()
                    : context;
            GigaAmRemoteEngineClient.getInstance().onTrimMemory(appContext);
        } catch (Throwable t) {
            Log.w(TAG, "Failed to update selected GigaAM model", t);
        }
        refreshSafely(host);
    }

    private void showIdleUnloadDialog(
            GboardPatchesSettingsContract.FeatureHost host,
            Context context,
            int currentMinutes) {
        int[] options = GigaAmSettings.ALLOWED_IDLE_UNLOAD_MINUTES;
        String[] labels = new String[options.length];
        String[] values = new String[options.length];
        for (int i = 0; i < options.length; i++) {
            labels[i] = formatIdleUnloadLabel(context, options[i]);
            values[i] = Integer.toString(options[i]);
        }
        GboardPatchesSettingsContract.showChoiceDialog(
                host,
                GboardSettingsText.get(context, R.string.gboard_patches_gigaam_idle_unload_title),
                labels,
                values,
                Integer.toString(currentMinutes),
                null,
                null,
                value -> saveIdleUnloadMinutes(host, context, value));
    }

    private void saveIdleUnloadMinutes(
            GboardPatchesSettingsContract.FeatureHost host,
            Context context,
            String rawValue) {
        if (rawValue == null) {
            return;
        }
        try {
            int minutes = Integer.parseInt(rawValue.trim());
            GigaAmSettings.writeIdleUnloadMinutes(context, minutes);
        } catch (NumberFormatException ignored) {
            return;
        } catch (Throwable t) {
            Log.w(TAG, "Failed to save GigaAM idle unload preference", t);
        }
        refreshSafely(host);
    }

    static String formatModelStatus(Context context, GigaAmModelState state) {
        return formatModelStatus(
                context, state, GigaAmModelManager.getInstance().selectedProfile(context));
    }

    static String formatModelStatus(
            Context context,
            GigaAmModelState state,
            ModelProfile profile) {
        if (state == null) {
            return GboardSettingsText.get(
                    context, R.string.gboard_patches_gigaam_model_status_missing);
        }
        int percent = state.getProgressPercent();
        String fileName = state.getCurrentFileName();
        boolean hasFile = fileName != null && !fileName.trim().isEmpty();
        switch (state.getStatus()) {
            case READY:
                if (profile != null) {
                    return GboardSettingsText.format(
                            context,
                            R.string.gboard_patches_gigaam_model_status_ready_files,
                            profile.getFiles().size(),
                            formatBytesHuman(profile.getTotalExpectedBytes()));
                }
                return GboardSettingsText.get(
                        context, R.string.gboard_patches_gigaam_model_status_ready);
            case DOWNLOADING:
                return hasFile
                        ? GboardSettingsText.format(
                                context,
                                R.string.gboard_patches_gigaam_model_status_downloading_file,
                                percent,
                                fileName)
                        : GboardSettingsText.format(
                                context,
                                R.string.gboard_patches_gigaam_model_status_downloading,
                                percent);
            case IMPORTING:
                return hasFile
                        ? GboardSettingsText.format(
                                context,
                                R.string.gboard_patches_gigaam_model_status_importing_file,
                                percent,
                                fileName)
                        : GboardSettingsText.format(
                                context,
                                R.string.gboard_patches_gigaam_model_status_importing,
                                percent);
            case VERIFYING:
                return hasFile
                        ? GboardSettingsText.format(
                                context,
                                R.string.gboard_patches_gigaam_model_status_verifying_file,
                                percent,
                                fileName)
                        : GboardSettingsText.format(
                                context,
                                R.string.gboard_patches_gigaam_model_status_verifying,
                                percent);
            case ERROR:
                String error = state.getErrorMessage();
                return (error != null && !error.trim().isEmpty())
                        ? GboardSettingsText.format(
                                context,
                                R.string.gboard_patches_gigaam_model_status_error,
                                error)
                        : GboardSettingsText.get(
                                context, R.string.gboard_patches_gigaam_model_status_error_generic);
            case NOT_INSTALLED:
            default:
                return GboardSettingsText.get(
                        context, R.string.gboard_patches_gigaam_model_status_missing);
        }
    }

    static String formatIdleUnloadLabel(Context context, int minutes) {
        if (minutes <= 0) {
            return GboardSettingsText.get(
                    context, R.string.gboard_patches_gigaam_idle_immediate);
        }
        return GboardSettingsText.format(
                context, R.string.gboard_patches_gigaam_idle_minutes, minutes);
    }

    static String formatBytesHuman(long bytes) {
        long clamped = Math.max(0L, bytes);
        if (clamped == 0L) {
            return "0 MB";
        }
        long gbBytes = 1024L * 1024L * 1024L;
        if (clamped >= gbBytes) {
            return String.format(Locale.US, "%.2f GB", clamped / (double) gbBytes);
        }
        long mb = Math.max(1L, Math.round(clamped / (1024.0 * 1024.0)));
        return mb + " MB";
    }

    private static boolean hasRecordAudioPermission(Context context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            return true;
        }
        try {
            return context.checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                    == PackageManager.PERMISSION_GRANTED;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean hasAnyLocalModelFile(Context context, ModelProfile profile) {
        if (context == null || profile == null) {
            return false;
        }
        try {
            File dir = GigaAmModelManager.getInstance().modelsDir(context, profile);
            if (!dir.isDirectory()) {
                return false;
            }
            for (ModelFileSpec spec : profile.getFiles()) {
                if (new File(dir, spec.getName()).isFile()
                        || new File(dir, spec.getName() + GigaAmModelManager.PART_SUFFIX).isFile()) {
                    return true;
                }
            }
            return false;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static void showMessageSafely(
            GboardPatchesSettingsContract.FeatureHost host,
            String message) {
        try {
            GboardPatchesSettingsContract.showMessage(host, message);
        } catch (Throwable ignored) {
        }
    }

    private static void refreshSafely(GboardPatchesSettingsContract.FeatureHost host) {
        if (host == null) {
            return;
        }
        try {
            Looper mainLooper = Looper.getMainLooper();
            if (mainLooper != null && Looper.myLooper() != mainLooper) {
                new Handler(mainLooper).post(() -> {
                    try {
                        GboardPatchesSettingsContract.refresh(host);
                    } catch (Throwable ignored) {
                    }
                });
                return;
            }
            GboardPatchesSettingsContract.refresh(host);
        } catch (Throwable ignored) {
        }
    }
}
