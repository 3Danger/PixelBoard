package com.akshaykadam.pixelboard.extension.gigaam.runtime;

import android.text.InputType;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;

/**
 * Coordinates {@link InputConnection} composing drafts, phrase commits, cancellations,
 * and external selection resets without retaining or logging transcript text.
 *
 * <p>Many Android editors (Compose, Flutter, WebView, Telegram, and Gboard's own selection
 * observer) drop or ignore composing spans across asynchronous updates. To prevent draft
 * duplication when replacing a live hypothesis, this bridge tracks the active in-flight draft
 * transiently (cleared immediately on commit/cancel/end) and always finalizes composing,
 * verifies {@code getTextBeforeCursor}, and atomically replaces the verified span inside a
 * batch edit.</p>
 */
public final class GigaAmTextEditorBridge {
    private boolean sensitiveField;
    private boolean hasComposing;
    private String activeDraft = "";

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
        return hasComposing || !activeDraft.isEmpty();
    }

    public void onSessionStarted(EditorInfo info) {
        sensitiveField = isSensitiveField(info);
        hasComposing = false;
        activeDraft = "";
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
        if (draft.equals(activeDraft)) {
            return;
        }
        if (activeDraft.isEmpty()) {
            ic.beginBatchEdit();
            try {
                ic.setComposingText(draft, 1);
                hasComposing = true;
                activeDraft = draft;
            } finally {
                ic.endBatchEdit();
            }
            return;
        }

        // Finalize any surviving composing span first so both standard EditText and editors
        // that dropped composing spans are in the same deterministic plain-text state.
        if (hasComposing) {
            ic.finishComposingText();
            hasComposing = false;
        }
        CharSequence before = safeGetTextBeforeCursor(ic, activeDraft.length());
        if (before != null) {
            if (activeDraft.equals(before.toString())) {
                ic.beginBatchEdit();
                try {
                    if (ic.deleteSurroundingText(activeDraft.length(), 0)) {
                        ic.setComposingText(draft, 1);
                        hasComposing = true;
                        activeDraft = draft;
                    }
                } finally {
                    ic.endBatchEdit();
                }
            } else {
                // Cursor moved or user edited text externally: never delete unrelated text.
                activeDraft = "";
                ic.beginBatchEdit();
                try {
                    ic.setComposingText(draft, 1);
                    hasComposing = true;
                    activeDraft = draft;
                } finally {
                    ic.endBatchEdit();
                }
            }
            return;
        }

        // Exotic InputConnection that does not implement getTextBeforeCursor.
        ic.beginBatchEdit();
        try {
            ic.setComposingText(draft, 1);
            hasComposing = true;
            activeDraft = draft;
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
        if (activeDraft.isEmpty()) {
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
            return;
        }

        if (hasComposing) {
            ic.finishComposingText();
            hasComposing = false;
        }
        CharSequence before = safeGetTextBeforeCursor(ic, activeDraft.length());
        if (before != null && activeDraft.equals(before.toString())) {
            if (phrase.equals(activeDraft)) {
                // Already finalized in-place; no delete+reinsert needed.
                activeDraft = "";
                return;
            }
            ic.beginBatchEdit();
            try {
                ic.deleteSurroundingText(activeDraft.length(), 0);
                ic.commitText(phrase, 1);
            } finally {
                ic.endBatchEdit();
            }
            activeDraft = "";
            return;
        }

        // Cursor moved externally or getTextBeforeCursor unavailable: commit at current cursor.
        activeDraft = "";
        ic.beginBatchEdit();
        try {
            ic.commitText(phrase, 1);
        } finally {
            ic.endBatchEdit();
        }
    }

    public void onSessionCancelled(InputConnection ic) {
        if (ic == null) {
            hasComposing = false;
            activeDraft = "";
            return;
        }
        clearComposing(ic);
    }

    public void onSessionCompleted(InputConnection ic) {
        if (hasComposing && ic != null) {
            ic.finishComposingText();
        }
        hasComposing = false;
        activeDraft = "";
        sensitiveField = false;
    }

    public void onExternalSelectionChanged(InputConnection ic) {
        if (!hasComposing && activeDraft.isEmpty()) {
            return;
        }
        if (hasComposing && ic != null) {
            ic.finishComposingText();
        }
        hasComposing = false;
        activeDraft = "";
    }

    private void clearComposing(InputConnection ic) {
        if (!hasComposing && activeDraft.isEmpty()) {
            return;
        }
        if (activeDraft.isEmpty()) {
            ic.beginBatchEdit();
            try {
                ic.setComposingText("", 1);
                ic.finishComposingText();
                hasComposing = false;
            } finally {
                ic.endBatchEdit();
            }
            return;
        }
        if (hasComposing) {
            ic.finishComposingText();
            hasComposing = false;
        }
        CharSequence before = safeGetTextBeforeCursor(ic, activeDraft.length());
        if (before != null && activeDraft.equals(before.toString())) {
            ic.beginBatchEdit();
            try {
                ic.deleteSurroundingText(activeDraft.length(), 0);
            } finally {
                ic.endBatchEdit();
            }
        }
        activeDraft = "";
    }

    private static CharSequence safeGetTextBeforeCursor(InputConnection ic, int length) {
        if (ic == null || length <= 0) {
            return null;
        }
        try {
            return ic.getTextBeforeCursor(length, 0);
        } catch (Throwable ignored) {
            return null;
        }
    }
}
