package com.akshaykadam.pixelboard.extension.gigaam.storage;

import java.util.Objects;

/** Immutable snapshot describing the local GigaAM v4 model installation and operation state. */
public final class GigaAmModelState {
    public enum Status {
        NOT_INSTALLED,
        DOWNLOADING,
        IMPORTING,
        VERIFYING,
        READY,
        ERROR
    }

    private final Status status;
    private final int progressPercent;
    private final String currentFileName;
    private final String errorMessage;
    private final long downloadedBytes;
    private final long totalBytes;

    public GigaAmModelState(
            Status status,
            int progressPercent,
            String currentFileName,
            String errorMessage,
            long downloadedBytes,
            long totalBytes) {
        this.status = status != null ? status : Status.NOT_INSTALLED;
        this.progressPercent = Math.max(0, Math.min(100, progressPercent));
        this.currentFileName = currentFileName != null ? currentFileName : "";
        this.errorMessage = errorMessage != null ? errorMessage : "";
        this.downloadedBytes = Math.max(0L, downloadedBytes);
        this.totalBytes = Math.max(0L, totalBytes);
    }

    public static GigaAmModelState notInstalled(long totalBytes) {
        return new GigaAmModelState(Status.NOT_INSTALLED, 0, "", "", 0L, totalBytes);
    }

    public static GigaAmModelState ready(long totalBytes) {
        return new GigaAmModelState(Status.READY, 100, "", "", totalBytes, totalBytes);
    }

    public static GigaAmModelState downloading(
            String currentFileName,
            long downloadedBytes,
            long totalBytes) {
        return new GigaAmModelState(
                Status.DOWNLOADING,
                computePercent(downloadedBytes, totalBytes),
                currentFileName,
                "",
                downloadedBytes,
                totalBytes);
    }

    public static GigaAmModelState importing(
            String currentFileName,
            long copiedBytes,
            long totalBytes) {
        return new GigaAmModelState(
                Status.IMPORTING,
                computePercent(copiedBytes, totalBytes),
                currentFileName,
                "",
                copiedBytes,
                totalBytes);
    }

    public static GigaAmModelState verifying(
            String currentFileName,
            long downloadedBytes,
            long totalBytes) {
        return new GigaAmModelState(
                Status.VERIFYING,
                computePercent(downloadedBytes, totalBytes),
                currentFileName,
                "",
                downloadedBytes,
                totalBytes);
    }

    public static GigaAmModelState error(
            String errorMessage,
            String currentFileName,
            long downloadedBytes,
            long totalBytes) {
        return new GigaAmModelState(
                Status.ERROR,
                computePercent(downloadedBytes, totalBytes),
                currentFileName,
                errorMessage,
                downloadedBytes,
                totalBytes);
    }

    private static int computePercent(long completedBytes, long totalBytes) {
        if (totalBytes <= 0L) {
            return 0;
        }
        long clamped = Math.max(0L, Math.min(completedBytes, totalBytes));
        if (clamped == totalBytes) {
            return 100;
        }
        return (int) Math.min(99.0, Math.floor((clamped * 100.0) / totalBytes));
    }

    public Status getStatus() {
        return status;
    }

    public int getProgressPercent() {
        return progressPercent;
    }

    public String getCurrentFileName() {
        return currentFileName;
    }

    public String getErrorMessage() {
        return errorMessage;
    }

    public long getDownloadedBytes() {
        return downloadedBytes;
    }

    public long getTotalBytes() {
        return totalBytes;
    }

    public boolean isBusy() {
        return status == Status.DOWNLOADING
                || status == Status.IMPORTING
                || status == Status.VERIFYING;
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof GigaAmModelState)) {
            return false;
        }
        GigaAmModelState that = (GigaAmModelState) other;
        return progressPercent == that.progressPercent
                && downloadedBytes == that.downloadedBytes
                && totalBytes == that.totalBytes
                && status == that.status
                && currentFileName.equals(that.currentFileName)
                && errorMessage.equals(that.errorMessage);
    }

    @Override
    public int hashCode() {
        return Objects.hash(
                status,
                progressPercent,
                currentFileName,
                errorMessage,
                downloadedBytes,
                totalBytes);
    }

    @Override
    public String toString() {
        return "GigaAmModelState{"
                + "status=" + status
                + ", progressPercent=" + progressPercent
                + ", currentFileName='" + currentFileName + '\''
                + ", downloadedBytes=" + downloadedBytes
                + ", totalBytes=" + totalBytes
                + '}';
    }
}
