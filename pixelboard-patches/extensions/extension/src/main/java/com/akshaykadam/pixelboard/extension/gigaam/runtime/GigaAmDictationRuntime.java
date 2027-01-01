package com.akshaykadam.pixelboard.extension.gigaam.runtime;

import android.Manifest;
import android.content.ComponentCallbacks2;
import android.content.Context;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.inputmethodservice.InputMethodService;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.inputmethod.EditorInfo;

import com.akshaykadam.pixelboard.extension.gigaam.core.StreamingConfig;
import com.akshaykadam.pixelboard.extension.gigaam.engine.GigaAmRemoteEngineClient;
import com.akshaykadam.pixelboard.extension.gigaam.settings.GigaAmVoiceSettingsRuntime;
import com.akshaykadam.pixelboard.extension.gigaam.storage.GigaAmModelManager;
import com.akshaykadam.pixelboard.extension.gigaam.storage.GigaAmSettings;
import com.akshaykadam.pixelboard.extension.gigaam.streaming.AndroidGigaAmAudioCapture;
import com.akshaykadam.pixelboard.extension.gigaam.streaming.GigaAmStreamingSession;
import com.akshaykadam.pixelboard.extension.keyboard.GboardAiVoiceSettingsGroupFeature;

import java.io.File;
import java.lang.ref.WeakReference;
import java.lang.reflect.Method;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Static runtime ABI entrypoints hooked from Gboard's IME service and soft-key dispatch
 * to drive offline GigaAM v4 RNN-T streaming dictation with a compact top overlay bar.
 */
public final class GigaAmDictationRuntime {
    private static final String TAG = "GigaAmRuntime";

    private static final int KEYCODE_LAUNCH_VOICE_IME = -10042;
    private static final int KEYCODE_STOP_VOICE_IME = -10066;
    private static final int KEYCODE_LAUNCH_JETSON_IME = -10217;
    private static final int KEYCODE_PUSH_TO_RAMBLE_DOWN = -10224;
    private static final int KEYCODE_PUSH_TO_RAMBLE_UP = -10225;

    private static final long ERROR_AUTO_DISMISS_MS = 3_000L;
    private static final long POST_DISMISS_VOICE_DEBOUNCE_MS = 200L;

    static final String AI_VOICE_GROUP_FEATURE_CLASS =
            GboardAiVoiceSettingsGroupFeature.class.getName();
    static final String GIGAAM_SETTINGS_FEATURE_CLASS =
            "com.akshaykadam.pixelboard.extension.gigaam.settings.GigaAmVoiceSettingsFeature";

    private enum SessionState {
        IDLE,
        LISTENING,
        PROCESSING
    }

    private static final Handler MAIN_HANDLER = new Handler(Looper.getMainLooper());
    private static final GigaAmTextEditorBridge EDITOR_BRIDGE = new GigaAmTextEditorBridge();
    private static final GigaAmOverlayBar OVERLAY_BAR = new GigaAmOverlayBar();

    private static final Object MEMORY_CALLBACK_LOCK = new Object();
    private static final AtomicInteger pendingAudioLevelBits = new AtomicInteger(0);
    private static final AtomicLong pendingAudioLevelGeneration = new AtomicLong(0L);
    private static final AtomicBoolean audioLevelPostScheduled = new AtomicBoolean(false);
    private static final Runnable APPLY_AUDIO_LEVEL_RUNNABLE = new Runnable() {
        @Override
        public void run() {
            audioLevelPostScheduled.set(false);
            if (sessionState != SessionState.LISTENING || !overlayVisibleFlag) {
                return;
            }
            if (pendingAudioLevelGeneration.get() != activeSessionGeneration.get()) {
                return;
            }
            OVERLAY_BAR.onAudioLevel(Float.intBitsToFloat(pendingAudioLevelBits.get()));
        }
    };

    private static volatile WeakReference<InputMethodService> serviceRef = new WeakReference<>(null);
    private static volatile WeakReference<Context> appContextRef = new WeakReference<>(null);
    private static volatile boolean sessionActiveFlag;
    private static volatile boolean overlayVisibleFlag;
    private static volatile long lastOverlayDismissElapsedMs;
    private static volatile ComponentCallbacks2 registeredMemoryCallback;
    private static volatile Context registeredMemoryContext;

    private static final AtomicLong activeSessionGeneration = new AtomicLong(0L);

    // Accessed strictly on Main thread.
    private static SessionState sessionState = SessionState.IDLE;
    private static GigaAmStreamingSession activeSession;
    private static long overlayGeneration;
    private static EditorInfo currentEditorInfo;
    private static Runnable pendingAutoDismiss;

    private GigaAmDictationRuntime() {
    }

    public static boolean isOverlayVisible() {
        return overlayVisibleFlag && OVERLAY_BAR.isShowing();
    }

    public static void onServiceCreated(InputMethodService service) {
        rememberService(service);
        registerMemoryCallback(service);
    }

    public static void onStartInputView(
            final InputMethodService service,
            final EditorInfo info,
            final boolean restarting) {
        rememberService(service);
        runOnMain(new Runnable() {
            @Override
            public void run() {
                if (!restarting) {
                    cancelActiveSessionAndDismiss();
                }
                currentEditorInfo = info;
            }
        });
        Context context = service != null ? service : resolveAnyContext();
        if (context != null
                && GigaAmSettings.isGigaAmSelected(context)
                && GigaAmModelManager.getInstance().isReady(context)) {
            File modelsDir = GigaAmModelManager.getInstance().modelsDir(context);
            GigaAmRemoteEngineClient.getInstance().preWarmAsync(context, modelsDir);
        }
    }

    public static void onFinishInputView(
            final InputMethodService service,
            final boolean finishingInput) {
        final Context context = service != null ? service : resolveAnyContext();
        runOnMain(new Runnable() {
            @Override
            public void run() {
                currentEditorInfo = null;
                cancelActiveSessionAndDismiss();
            }
        });
        if (context != null) {
            GigaAmRemoteEngineClient.getInstance().onImeHidden(
                    context, GigaAmSettings.readIdleUnloadMinutes(context));
        }
    }

    public static void onFinishInput(final InputMethodService service) {
        runOnMain(new Runnable() {
            @Override
            public void run() {
                currentEditorInfo = null;
                cancelActiveSessionAndDismiss();
            }
        });
    }

    public static void onUpdateSelection(
            final InputMethodService service,
            final int oldSelStart,
            final int oldSelEnd,
            final int newSelStart,
            final int newSelEnd,
            final int candidatesStart,
            final int candidatesEnd) {
        if (!sessionActiveFlag) {
            return;
        }
        runOnMain(new Runnable() {
            @Override
            public void run() {
                if (!EDITOR_BRIDGE.hasComposing()) {
                    return;
                }
                // Only detach immediately when the user creates a non-empty text selection.
                // Editors like Compose/Flutter/WebView frequently report candidatesStart == -1
                // after setComposingText(); GigaAmTextEditorBridge safely verifies text before
                // the cursor on every update/commit so collapsed cursor jumps never delete
                // unrelated user text.
                if (newSelStart != newSelEnd) {
                    InputMethodService target = service != null ? service : serviceRef.get();
                    EDITOR_BRIDGE.onExternalSelectionChanged(
                            target != null ? target.getCurrentInputConnection() : null);
                }
            }
        });
    }

    public static void onTrimMemory(final InputMethodService service, final int level) {
        if (level == ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) {
            return;
        }
        // Invalidate in-flight engine calls synchronously before triggering trim unload.
        activeSessionGeneration.incrementAndGet();
        runOnMain(new Runnable() {
            @Override
            public void run() {
                cancelActiveSessionAndDismiss();
            }
        });
        Context context = service != null ? service : resolveAnyContext();
        if (context != null) {
            GigaAmRemoteEngineClient.getInstance().onTrimMemory(context);
        }
    }

    public static void onDestroy(final InputMethodService service) {
        final Context context = service != null ? service : resolveAnyContext();
        unregisterMemoryCallback(service);
        runOnMain(new Runnable() {
            @Override
            public void run() {
                currentEditorInfo = null;
                cancelActiveSessionAndDismiss();
                if (service != null && serviceRef.get() == service) {
                    serviceRef = new WeakReference<>(null);
                }
            }
        });
        if (context != null) {
            GigaAmRemoteEngineClient.getInstance().onImeHidden(
                    context, GigaAmSettings.readIdleUnloadMinutes(context));
        }
    }

    public static boolean interceptKeyEvent(final int keyCode) {
        if (!isVoiceKeyCode(keyCode)) {
            return false;
        }
        Context context = resolveAnyContext();
        boolean selected = GigaAmSettings.isGigaAmSelected(context);
        if (keyCode == KEYCODE_STOP_VOICE_IME) {
            if (!sessionActiveFlag && !overlayVisibleFlag) {
                return false;
            }
            runOnMain(new Runnable() {
                @Override
                public void run() {
                    if (activeSession != null && sessionState == SessionState.LISTENING) {
                        stopActiveSession();
                    } else if (activeSession == null && OVERLAY_BAR.isShowing()) {
                        dismissOverlay();
                    }
                }
            });
            return true;
        }
        if (!selected) {
            return false;
        }
        if ((keyCode == KEYCODE_LAUNCH_VOICE_IME
                        || keyCode == KEYCODE_LAUNCH_JETSON_IME
                        || keyCode == KEYCODE_PUSH_TO_RAMBLE_DOWN)
                && !sessionActiveFlag
                && !overlayVisibleFlag) {
            long lastDismiss = lastOverlayDismissElapsedMs;
            if (lastDismiss > 0L
                    && (SystemClock.elapsedRealtime() - lastDismiss) < POST_DISMISS_VOICE_DEBOUNCE_MS) {
                return true;
            }
        }
        runOnMain(new Runnable() {
            @Override
            public void run() {
                handleSelectedVoiceKeyOnMain(keyCode);
            }
        });
        return true;
    }

    public static boolean shouldSuppressRambler(Context context) {
        return GigaAmSettings.isGigaAmSelected(context);
    }

    public static void openGigaAmSettings(Context context) {
        Context target = context != null ? context : resolveAnyContext();
        GigaAmVoiceSettingsRuntime.openGigaAmSettings(target);
    }

    private static void handleSelectedVoiceKeyOnMain(int keyCode) {
        if (keyCode == KEYCODE_PUSH_TO_RAMBLE_UP) {
            if (sessionState == SessionState.LISTENING) {
                stopActiveSession();
            }
            return;
        }
        if (keyCode == KEYCODE_PUSH_TO_RAMBLE_DOWN) {
            if (sessionState == SessionState.IDLE) {
                startDictationOnMain();
            }
            return;
        }
        // Toggle behavior for LAUNCH_VOICE_IME (-10042) and LAUNCH_JETSON_IME (-10217).
        if (sessionState == SessionState.IDLE) {
            startDictationOnMain();
        } else if (sessionState == SessionState.LISTENING) {
            stopActiveSession();
        }
    }

    private static void startDictationOnMain() {
        final InputMethodService service = serviceRef.get();
        if (service == null) {
            return;
        }
        cancelPendingAutoDismiss();

        if (!hasRecordAudioPermission(service)) {
            showOverlay(service, GigaAmOverlayBar.Mode.NO_PERMISSION, false);
            return;
        }
        if (!GigaAmModelManager.getInstance().isReady(service)) {
            showOverlay(service, GigaAmOverlayBar.Mode.MODEL_MISSING, false);
            return;
        }

        final Context appContext = service.getApplicationContext() != null
                ? service.getApplicationContext()
                : service;
        final File modelsDir = GigaAmModelManager.getInstance().modelsDir(service);
        EditorInfo info = currentEditorInfo != null
                ? currentEditorInfo
                : service.getCurrentInputEditorInfo();
        EDITOR_BRIDGE.onSessionStarted(info);

        final long sessionGeneration = activeSessionGeneration.incrementAndGet();
        final AtomicReference<GigaAmStreamingSession> sessionRef = new AtomicReference<>();
        final GigaAmRemoteEngineClient.CancellationCheck cancellationCheck =
                new GigaAmRemoteEngineClient.CancellationCheck() {
                    @Override
                    public boolean isCancelled() {
                        GigaAmStreamingSession current = sessionRef.get();
                        return sessionGeneration != activeSessionGeneration.get()
                                || (current != null && current.isCancelled());
                    }
                };
        GigaAmStreamingSession.EngineBridge engineBridge =
                new GigaAmStreamingSession.EngineBridge() {
                    @Override
                    public float evaluateVad(float[] frame512, boolean resetFirst) throws Exception {
                        return GigaAmRemoteEngineClient.getInstance().evaluateVad(
                                appContext, modelsDir, frame512, resetFirst, cancellationCheck);
                    }

                    @Override
                    public String transcribe(float[] samples) throws Exception {
                        return GigaAmRemoteEngineClient.getInstance().transcribe(
                                appContext, modelsDir, samples, cancellationCheck);
                    }
                };
        GigaAmStreamingSession.SessionListener listener =
                new GigaAmStreamingSession.SessionListener() {
                    @Override
                    public void onDraftUpdated(final String draft) {
                        MAIN_HANDLER.post(new Runnable() {
                            @Override
                            public void run() {
                                if (sessionGeneration != activeSessionGeneration.get()) {
                                    return;
                                }
                                InputMethodService target = serviceRef.get();
                                if (target != null) {
                                    EDITOR_BRIDGE.onDraftUpdated(
                                            target.getCurrentInputConnection(), draft);
                                }
                            }
                        });
                    }

                    @Override
                    public void onPhraseCommitted(final String phrase) {
                        MAIN_HANDLER.post(new Runnable() {
                            @Override
                            public void run() {
                                if (sessionGeneration != activeSessionGeneration.get()) {
                                    return;
                                }
                                InputMethodService target = serviceRef.get();
                                if (target != null) {
                                    EDITOR_BRIDGE.onPhraseCommitted(
                                            target.getCurrentInputConnection(), phrase);
                                }
                            }
                        });
                    }

                    @Override
                    public void onCompleted() {
                        MAIN_HANDLER.post(new Runnable() {
                            @Override
                            public void run() {
                                if (sessionGeneration != activeSessionGeneration.get()) {
                                    return;
                                }
                                InputMethodService target = serviceRef.get();
                                EDITOR_BRIDGE.onSessionCompleted(
                                        target != null ? target.getCurrentInputConnection() : null);
                                clearActiveSessionState();
                                dismissOverlay(true);
                            }
                        });
                    }

                    @Override
                    public void onFailed(final GigaAmStreamingSession.FailureReason reason) {
                        MAIN_HANDLER.post(new Runnable() {
                            @Override
                            public void run() {
                                if (sessionGeneration != activeSessionGeneration.get()) {
                                    return;
                                }
                                InputMethodService target = serviceRef.get();
                                EDITOR_BRIDGE.onSessionCancelled(
                                        target != null ? target.getCurrentInputConnection() : null);
                                clearActiveSessionState();
                                if (target == null) {
                                    dismissOverlay();
                                    return;
                                }
                                if (reason == GigaAmStreamingSession.FailureReason.PERMISSION_DENIED) {
                                    showOverlay(target, GigaAmOverlayBar.Mode.NO_PERMISSION, false);
                                } else {
                                    showOverlay(target, GigaAmOverlayBar.Mode.ERROR, true);
                                }
                            }
                        });
                    }
                };

        GigaAmStreamingSession.AudioLevelListener audioLevelListener =
                new GigaAmStreamingSession.AudioLevelListener() {
                    @Override
                    public void onAudioLevel(float level01) {
                        if (sessionGeneration != activeSessionGeneration.get()) {
                            return;
                        }
                        pendingAudioLevelBits.set(Float.floatToRawIntBits(level01));
                        pendingAudioLevelGeneration.set(sessionGeneration);
                        if (audioLevelPostScheduled.compareAndSet(false, true)) {
                            MAIN_HANDLER.post(APPLY_AUDIO_LEVEL_RUNNABLE);
                        }
                    }
                };
        AndroidGigaAmAudioCapture capture = new AndroidGigaAmAudioCapture(service);
        GigaAmStreamingSession session = new GigaAmStreamingSession(
                capture, engineBridge, new StreamingConfig(), listener, audioLevelListener);
        sessionRef.set(session);
        activeSession = session;
        sessionState = SessionState.LISTENING;
        sessionActiveFlag = true;
        showOverlay(service, GigaAmOverlayBar.Mode.LISTENING, false);
        session.start();
    }

    private static void stopActiveSession() {
        if (activeSession == null || sessionState != SessionState.LISTENING) {
            return;
        }
        sessionState = SessionState.PROCESSING;
        resetAudioLevelOnMain();
        InputMethodService service = serviceRef.get();
        if (service != null) {
            showOverlay(service, GigaAmOverlayBar.Mode.PROCESSING, false);
        }
        activeSession.stop();
    }

    private static void cancelActiveSessionAndDismiss() {
        cancelActiveSessionAndDismiss(false);
    }

    private static void cancelActiveSessionAndDismiss(boolean recordDebounce) {
        activeSessionGeneration.incrementAndGet();
        GigaAmStreamingSession session = activeSession;
        clearActiveSessionState();
        if (session != null) {
            session.cancel();
            GigaAmRemoteEngineClient.getInstance().cancelInFlight();
        }
        InputMethodService service = serviceRef.get();
        EDITOR_BRIDGE.onSessionCancelled(
                service != null ? service.getCurrentInputConnection() : null);
        dismissOverlay(recordDebounce);
    }

    private static void clearActiveSessionState() {
        activeSession = null;
        sessionState = SessionState.IDLE;
        sessionActiveFlag = false;
        resetAudioLevelOnMain();
    }

    private static void showOverlay(
            final InputMethodService service,
            GigaAmOverlayBar.Mode mode,
            boolean autoDismiss) {
        cancelPendingAutoDismiss();
        final long currentOverlayGen = ++overlayGeneration;
        boolean shown = OVERLAY_BAR.show(service, mode, new GigaAmOverlayBar.ActionListener() {
            @Override
            public void onStopClicked() {
                stopActiveSession();
            }

            @Override
            public void onCancelClicked() {
                cancelActiveSessionAndDismiss(true);
            }

            @Override
            public void onSetupClicked() {
                dismissOverlay();
                InputMethodService target = serviceRef.get();
                openGigaAmSettings(target != null ? target : service);
            }

            @Override
            public void onDetachedUnexpectedly() {
                overlayVisibleFlag = false;
                if (activeSession != null || sessionActiveFlag) {
                    cancelActiveSessionAndDismiss(false);
                } else {
                    cancelPendingAutoDismiss();
                    resetAudioLevelOnMain();
                }
            }
        });
        overlayVisibleFlag = shown;
        if (shown && autoDismiss) {
            Runnable dismissTask = new Runnable() {
                @Override
                public void run() {
                    if (currentOverlayGen == overlayGeneration) {
                        dismissOverlay();
                    }
                }
            };
            pendingAutoDismiss = dismissTask;
            MAIN_HANDLER.postDelayed(dismissTask, ERROR_AUTO_DISMISS_MS);
        }
    }

    private static void dismissOverlay() {
        dismissOverlay(false);
    }

    private static void dismissOverlay(boolean recordDebounce) {
        cancelPendingAutoDismiss();
        overlayGeneration++;
        boolean wasVisible = overlayVisibleFlag || OVERLAY_BAR.isShowing();
        resetAudioLevelOnMain();
        OVERLAY_BAR.dismiss();
        if (recordDebounce && wasVisible) {
            lastOverlayDismissElapsedMs = SystemClock.elapsedRealtime();
        }
        overlayVisibleFlag = false;
    }

    private static void resetAudioLevelOnMain() {
        MAIN_HANDLER.removeCallbacks(APPLY_AUDIO_LEVEL_RUNNABLE);
        audioLevelPostScheduled.set(false);
        pendingAudioLevelGeneration.set(0L);
        pendingAudioLevelBits.set(0);
        OVERLAY_BAR.onAudioLevel(0f);
    }

    private static void cancelPendingAutoDismiss() {
        if (pendingAutoDismiss != null) {
            MAIN_HANDLER.removeCallbacks(pendingAutoDismiss);
            pendingAutoDismiss = null;
        }
    }

    private static boolean isVoiceKeyCode(int keyCode) {
        return keyCode == KEYCODE_LAUNCH_VOICE_IME
                || keyCode == KEYCODE_STOP_VOICE_IME
                || keyCode == KEYCODE_LAUNCH_JETSON_IME
                || keyCode == KEYCODE_PUSH_TO_RAMBLE_DOWN
                || keyCode == KEYCODE_PUSH_TO_RAMBLE_UP;
    }

    private static boolean hasRecordAudioPermission(Context context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            return true;
        }
        return context.checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                == PackageManager.PERMISSION_GRANTED;
    }

    private static void rememberService(InputMethodService service) {
        if (service == null) {
            return;
        }
        serviceRef = new WeakReference<>(service);
        Context appContext = service.getApplicationContext();
        appContextRef = new WeakReference<>(appContext != null ? appContext : service);
    }

    private static void registerMemoryCallback(InputMethodService service) {
        if (service == null) {
            return;
        }
        Context appContext = service.getApplicationContext();
        final Context targetContext = appContext != null ? appContext : service;
        synchronized (MEMORY_CALLBACK_LOCK) {
            if (registeredMemoryCallback != null && registeredMemoryContext == targetContext) {
                return;
            }
            unregisterMemoryCallbackLocked();
            ComponentCallbacks2 callback = new ComponentCallbacks2() {
                @Override
                public void onTrimMemory(int level) {
                    GigaAmDictationRuntime.onTrimMemory(serviceRef.get(), level);
                }

                @Override
                public void onConfigurationChanged(Configuration newConfig) {
                    // No-op.
                }

                @Override
                public void onLowMemory() {
                    GigaAmDictationRuntime.onTrimMemory(
                            serviceRef.get(), ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL);
                }
            };
            try {
                targetContext.registerComponentCallbacks(callback);
                registeredMemoryContext = targetContext;
                registeredMemoryCallback = callback;
            } catch (Throwable ignored) {
                // Best-effort registration; bytecode hook remains active where present.
            }
        }
    }

    private static void unregisterMemoryCallback(InputMethodService service) {
        synchronized (MEMORY_CALLBACK_LOCK) {
            InputMethodService currentService = serviceRef.get();
            if (service != null && currentService != null && currentService != service) {
                return;
            }
            unregisterMemoryCallbackLocked();
        }
    }

    private static void unregisterMemoryCallbackLocked() {
        ComponentCallbacks2 callback = registeredMemoryCallback;
        Context context = registeredMemoryContext;
        registeredMemoryCallback = null;
        registeredMemoryContext = null;
        if (callback != null && context != null) {
            try {
                context.unregisterComponentCallbacks(callback);
            } catch (Throwable ignored) {
                // Best-effort cleanup.
            }
        }
    }

    private static Context resolveAnyContext() {
        InputMethodService service = serviceRef.get();
        if (service != null) {
            return service;
        }
        Context appContext = appContextRef.get();
        if (appContext != null) {
            return appContext;
        }
        Context reflected = reflectedContext("android.app.ActivityThread", "currentApplication");
        if (reflected == null) {
            reflected = reflectedContext("android.app.AppGlobals", "getInitialApplication");
        }
        if (reflected != null) {
            appContextRef = new WeakReference<>(reflected);
        }
        return reflected;
    }

    private static Context reflectedContext(String className, String methodName) {
        try {
            Class<?> owner = Class.forName(className);
            Method method = owner.getMethod(methodName);
            Object value = method.invoke(null);
            if (value instanceof Context) {
                Context ctx = (Context) value;
                Context app = ctx.getApplicationContext();
                return app != null ? app : ctx;
            }
        } catch (Throwable ignored) {
            // Best-effort fallback when invoked before service lifecycle hook.
        }
        return null;
    }

    private static void runOnMain(Runnable runnable) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            runnable.run();
        } else {
            MAIN_HANDLER.post(runnable);
        }
    }
}
