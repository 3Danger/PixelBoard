package com.akshaykadam.pixelboard.extension.gigaam.runtime;

import android.view.inputmethod.InputConnection;

import org.junit.Test;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public final class GigaAmTextEditorBridgeTest {

    @Test
    public void droppedComposingEditorDoesNotDuplicateIncrementalDraftsOrFinalCommit() {
        FakeEditorState state = new FakeEditorState("", /* supportsComposing= */ false);
        InputConnection ic = state.asInputConnection();
        GigaAmTextEditorBridge bridge = new GigaAmTextEditorBridge();

        bridge.onSessionStarted(null);
        bridge.onDraftUpdated(ic, "Так.");
        assertEquals("Так.", state.text());

        bridge.onDraftUpdated(ic, "Так, можешь, пожалуйста");
        assertEquals("Так, можешь, пожалуйста", state.text());

        bridge.onDraftUpdated(ic, "Так, можешь, пожалуйста, закоммить?");
        assertEquals("Так, можешь, пожалуйста, закоммить?", state.text());

        bridge.onDraftUpdated(ic, "Так, можешь, пожалуйста, закомментить?");
        assertEquals("Так, можешь, пожалуйста, закомментить?", state.text());

        bridge.onDraftUpdated(ic, "Так, можешь, пожалуйста, закоммитить и запустить?");
        assertEquals("Так, можешь, пожалуйста, закоммитить и запустить?", state.text());

        // Final commit identical to last draft finishes cleanly in-place with zero duplication.
        bridge.onPhraseCommitted(ic, "Так, можешь, пожалуйста, закоммитить и запустить?");
        assertEquals("Так, можешь, пожалуйста, закоммитить и запустить?", state.text());
        assertFalse(bridge.hasComposing());
    }

    @Test
    public void standardComposingEditorReplacesDraftsAndCommitsDifferingFinalTextCleanly() {
        FakeEditorState state = new FakeEditorState("Привет, ", /* supportsComposing= */ true);
        InputConnection ic = state.asInputConnection();
        GigaAmTextEditorBridge bridge = new GigaAmTextEditorBridge();

        bridge.onSessionStarted(null);
        bridge.onDraftUpdated(ic, "как");
        assertEquals("Привет, как", state.text());
        assertTrue(bridge.hasComposing());

        bridge.onDraftUpdated(ic, "как дела");
        assertEquals("Привет, как дела", state.text());

        bridge.onPhraseCommitted(ic, "как дела?");
        assertEquals("Привет, как дела?", state.text());
        assertFalse(bridge.hasComposing());
    }

    @Test
    public void cancelRemovesActiveDraftOnDroppedComposingEditorWithoutTouchingPrefix() {
        FakeEditorState state = new FakeEditorState("Начало: ", /* supportsComposing= */ false);
        InputConnection ic = state.asInputConnection();
        GigaAmTextEditorBridge bridge = new GigaAmTextEditorBridge();

        bridge.onSessionStarted(null);
        bridge.onDraftUpdated(ic, "черновик речи");
        assertEquals("Начало: черновик речи", state.text());

        bridge.onSessionCancelled(ic);
        assertEquals("Начало: ", state.text());
        assertFalse(bridge.hasComposing());
    }

    @Test
    public void manualCursorJumpDoesNotDeleteUnrelatedUserText() {
        FakeEditorState state = new FakeEditorState("Начало. ", /* supportsComposing= */ false);
        InputConnection ic = state.asInputConnection();
        GigaAmTextEditorBridge bridge = new GigaAmTextEditorBridge();

        bridge.onSessionStarted(null);
        bridge.onDraftUpdated(ic, "черновик");
        assertEquals("Начало. черновик", state.text());

        // User moves cursor to index 0 manually.
        state.cursor = 0;

        bridge.onPhraseCommitted(ic, "готово ");
        assertEquals("готово Начало. черновик", state.text());
    }

    @Test
    public void consecutivePhrasesPreserveFirstAndReplaceSecondCleanly() {
        FakeEditorState state = new FakeEditorState("", /* supportsComposing= */ false);
        InputConnection ic = state.asInputConnection();
        GigaAmTextEditorBridge bridge = new GigaAmTextEditorBridge();

        bridge.onSessionStarted(null);
        bridge.onDraftUpdated(ic, "Первая");
        bridge.onPhraseCommitted(ic, "Первая фраза.");
        assertEquals("Первая фраза.", state.text());

        bridge.onDraftUpdated(ic, " Вторая");
        assertEquals("Первая фраза. Вторая", state.text());

        bridge.onDraftUpdated(ic, " Вторая фраза");
        assertEquals("Первая фраза. Вторая фраза", state.text());

        bridge.onPhraseCommitted(ic, " Вторая фраза!");
        assertEquals("Первая фраза. Вторая фраза!", state.text());
    }

    @Test
    public void duplicateDraftIsNoOp() {
        FakeEditorState state = new FakeEditorState("", /* supportsComposing= */ false);
        InputConnection ic = state.asInputConnection();
        GigaAmTextEditorBridge bridge = new GigaAmTextEditorBridge();

        bridge.onSessionStarted(null);
        bridge.onDraftUpdated(ic, "Тест");
        int writesBefore = state.writeCount;
        bridge.onDraftUpdated(ic, "Тест");
        assertEquals(writesBefore, state.writeCount);
        assertEquals("Тест", state.text());
    }

    private static final class FakeEditorState {
        final StringBuilder buffer = new StringBuilder();
        final boolean supportsComposing;
        int cursor;
        int composingStart = -1;
        int composingEnd = -1;
        int writeCount;

        FakeEditorState(String initial, boolean supportsComposing) {
            buffer.append(initial);
            this.cursor = initial.length();
            this.supportsComposing = supportsComposing;
        }

        String text() {
            return buffer.toString();
        }

        InputConnection asInputConnection() {
            return (InputConnection) Proxy.newProxyInstance(
                    InputConnection.class.getClassLoader(),
                    new Class<?>[]{InputConnection.class},
                    new InvocationHandler() {
                        @Override
                        public Object invoke(Object proxy, Method method, Object[] args) {
                            String name = method.getName();
                            if ("beginBatchEdit".equals(name) || "endBatchEdit".equals(name)) {
                                return Boolean.TRUE;
                            }
                            if ("finishComposingText".equals(name)) {
                                composingStart = -1;
                                composingEnd = -1;
                                return Boolean.TRUE;
                            }
                            if ("getTextBeforeCursor".equals(name)) {
                                int n = ((Integer) args[0]).intValue();
                                int start = Math.max(0, cursor - Math.max(0, n));
                                return buffer.substring(start, cursor);
                            }
                            if ("deleteSurroundingText".equals(name)) {
                                int before = ((Integer) args[0]).intValue();
                                int after = ((Integer) args[1]).intValue();
                                int delStart = Math.max(0, cursor - Math.max(0, before));
                                int delEnd = Math.min(buffer.length(), cursor + Math.max(0, after));
                                buffer.delete(delStart, delEnd);
                                cursor = delStart;
                                composingStart = -1;
                                composingEnd = -1;
                                return Boolean.TRUE;
                            }
                            if ("setComposingText".equals(name)) {
                                writeCount++;
                                String text = args[0] == null ? "" : args[0].toString();
                                if (supportsComposing && composingStart >= 0 && composingEnd >= composingStart) {
                                    buffer.replace(composingStart, composingEnd, text);
                                    composingEnd = composingStart + text.length();
                                    cursor = composingEnd;
                                } else {
                                    buffer.insert(cursor, text);
                                    if (supportsComposing) {
                                        composingStart = cursor;
                                        composingEnd = cursor + text.length();
                                    }
                                    cursor += text.length();
                                }
                                return Boolean.TRUE;
                            }
                            if ("commitText".equals(name)) {
                                writeCount++;
                                String text = args[0] == null ? "" : args[0].toString();
                                if (supportsComposing && composingStart >= 0 && composingEnd >= composingStart) {
                                    buffer.replace(composingStart, composingEnd, text);
                                    cursor = composingStart + text.length();
                                    composingStart = -1;
                                    composingEnd = -1;
                                } else {
                                    buffer.insert(cursor, text);
                                    cursor += text.length();
                                }
                                return Boolean.TRUE;
                            }
                            Class<?> ret = method.getReturnType();
                            if (ret == boolean.class) {
                                return Boolean.FALSE;
                            }
                            if (ret == int.class) {
                                return Integer.valueOf(0);
                            }
                            return null;
                        }
                    });
        }
    }
}
