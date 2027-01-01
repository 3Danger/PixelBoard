package com.akshaykadam.pixelboard.extension.gigaam.streaming;

import java.io.Closeable;

/**
 * Pure-Java abstraction for exclusive audio focus acquisition and 16 kHz mono PCM-16 capture.
 */
public interface GigaAmAudioCapturePort {
    FocusHandle requestExclusiveFocus();

    Session openSession(int sampleRate) throws CaptureException;

    /** Idempotent handle for releasing acquired audio focus. */
    interface FocusHandle extends Closeable {
        @Override
        void close();
    }

    /** Idempotent handle for reading PCM-16 samples and releasing capture hardware safely. */
    interface Session extends Closeable {
        /**
         * Reads up to {@code sizeInShorts} samples into {@code destination} at
         * {@code offsetInShorts}. Returns {@code -1} when stopped/closed, {@code 0} when no
         * samples are currently available, or the positive sample count read.
         */
        int read(short[] destination, int offsetInShorts, int sizeInShorts) throws CaptureException;

        /** Unblocks any active {@link #read(short[], int, int)} call without releasing hardware. */
        void stop();

        @Override
        void close();
    }

    /** Structured capture error carrying a privacy-safe failure reason. */
    final class CaptureException extends Exception {
        public enum Reason {
            PERMISSION_DENIED,
            DEVICE_BUSY,
            INIT_FAILED,
            READ_FAILED
        }

        private static final long serialVersionUID = 1L;
        private final Reason reason;

        public CaptureException(Reason reason, String message) {
            super(message);
            this.reason = reason != null ? reason : Reason.INIT_FAILED;
        }

        public CaptureException(Reason reason, String message, Throwable cause) {
            super(message, cause);
            this.reason = reason != null ? reason : Reason.INIT_FAILED;
        }

        public Reason getReason() {
            return reason;
        }
    }
}
