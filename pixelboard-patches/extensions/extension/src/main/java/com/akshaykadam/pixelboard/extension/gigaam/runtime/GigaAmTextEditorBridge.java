package com.akshaykadam.pixelboard.extension.gigaam.runtime;

import android.text.InputType;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;

/**
 * Coordinates {@link InputConnection} composing drafts, phrase commits, cancellations,
 * and external selection resets without retaining or logging transcript text.
 */
public final class GigaAmTextEditorBridge {
    private boolean sensitiveField;
    private boolean hasComposing;

    /** Detects password fields and editors declaring {@code IME_FLAG_NO_PERSONALIZED_LEARNING}. */
    public static boolean isSensitiveField(EditorInfo info) {
        if (info == null) {
            return false;
        }
        if ((info.imeOptions & EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING) != 0) {
            return true;
        }
        int inputClass = info.inputType & InputType.TYPE_MASK_CLASS;
        int variation = info.inputType & InputType.TYPE_MASK_VARIATION;
        if (inputClass == InputType.TYPE_CLASS_TEXT) {
            return variation == InputType.TYPE_TEXT_VARIATION_PASSWORD
                    || variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                    || variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD;
        }
        if (inputClass == InputType.TYPE_CLASS_NUMBER) {
            return variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD;
        }
        return false;
    }

    public boolean isSensitiveField() {
        return sensitiveField;
    }

    public boolean hasComposing() {
        return hasComposing;
    }

    public void onSessionStarted(EditorInfo info) {
        sensitiveField = isSensitiveField(info);
        hasComposing = false;
    }

    public void onDraftUpdated(InputConnection ic, String draft) {
        if (ic == null) {
            return;
        }
        if (draft == null || draft.isEmpty()) {
            clearComposing(ic);
            return;
        }
        if (sensitiveField) {
            // Avoid exposing partial hypotheses in composing spans on sensitive editors.
            return;
        }
        ic.beginBatchEdit();
        try {
            ic.setComposingText(draft, 1);
            hasComposing = true;
        } finally {
            ic.endBatchEdit();
        }
    }

    public void onPhraseCommitted(InputConnection ic, String phrase) {
        if (ic == null) {
            return;
        }
        if (phrase == null || phrase.isEmpty()) {
            clearComposing(ic);
            return;
        }
        ic.beginBatchEdit();
        try {
            boolean hadComposing = hasComposing;
            ic.commitText(phrase, 1);
            if (hadComposing) {
                ic.finishComposingText();
            }
            hasComposing = false;
        } finally {
            ic.endBatchEdit();
        }
    }

    public void onSessionCancelled(InputConnection ic) {
        if (ic == null) {
            hasComposing = false;
            return;
        }
        clearComposing(ic);
    }

    public void onSessionCompleted(InputConnection ic) {
        if (hasComposing && ic != null) {
            ic.finishComposingText();
        }
        hasComposing = false;
        sensitiveField = false;
    }

    public void onExternalSelectionChanged(InputConnection ic) {
        if (!hasComposing) {
            return;
        }
        if (ic != null) {
            ic.finishComposingText();
        }
        hasComposing = false;
    }

    private void clearComposing(InputConnection ic) {
        if (!hasComposing) {
            return;
        }
        ic.beginBatchEdit();
        try {
            ic.setComposingText("", 1);
            ic.finishComposingText();
            hasComposing = false;
        } finally {
            ic.endBatchEdit();
        }
    }
}
