package com.akshaykadam.pixelboard.extension.advancedvoice;

/** Resolves the one effective voice backend selected by the Patches settings. */
public enum GboardVoiceInputMode {
    STANDARD,
    ADVANCED,
    RAMBLER,
    GIGAAM_V4;

    public static GboardVoiceInputMode resolve(boolean enhancedVoiceEnabled,
            String selectedBackend) {
        if (!enhancedVoiceEnabled) {
            return STANDARD;
        }
        if (GboardAdvancedVoiceSettings.BACKEND_RAMBLER.equals(selectedBackend)) {
            return RAMBLER;
        }
        return ADVANCED;
    }

    /**
     * Resolves the effective voice input mode including the offline GigaAM v4 selection.
     * Master switch off always resolves to {@link #STANDARD}.
     */
    public static GboardVoiceInputMode resolve(boolean enhancedVoiceEnabled,
            String selectedBackend,
            boolean gigaAmSelected) {
        if (!enhancedVoiceEnabled) {
            return STANDARD;
        }
        if (gigaAmSelected) {
            return GIGAAM_V4;
        }
        return resolve(true, selectedBackend);
    }
}
