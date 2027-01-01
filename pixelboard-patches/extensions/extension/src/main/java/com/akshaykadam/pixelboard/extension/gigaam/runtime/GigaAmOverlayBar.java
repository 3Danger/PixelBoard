package com.akshaykadam.pixelboard.extension.gigaam.runtime;

import android.animation.Animator;
import android.animation.AnimatorSet;
import android.animation.ObjectAnimator;
import android.animation.ValueAnimator;
import android.app.Dialog;
import android.content.Context;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Outline;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.RadialGradient;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.inputmethodservice.InputMethodService;
import android.os.Build;
import android.os.Looper;
import android.os.SystemClock;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.view.ViewParent;
import android.view.ViewTreeObserver;
import android.view.Window;
import android.view.animation.LinearInterpolator;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.akshaykadam.pixelboard.extension.R;
import com.akshaykadam.pixelboard.extension.keyboard.KeyboardThemeColors;
import com.akshaykadam.pixelboard.extension.keyboard.M3ExpressiveMotion;
import com.akshaykadam.pixelboard.extension.settings.GboardSettingsText;

import java.lang.ref.WeakReference;

/**
 * Rambler-style voice dictation header bar anchored strictly outside Gboard's
 * {@code KeyboardViewHolder} / {@code SoftKeyboardView} hierarchy so touch dispatch
 * and accessibility stay isolated while the QWERTY keyboard remains visible underneath.
 * All public methods must be called on the Main thread.
 */
public final class GigaAmOverlayBar {
    public enum Mode {
        LISTENING,
        PROCESSING,
        MODEL_MISSING,
        NO_PERMISSION,
        ERROR
    }

    public interface ActionListener {
        void onStopClicked();

        void onCancelClicked();

        void onSetupClicked();

        void onDetachedUnexpectedly();
    }

    private static final String HEADER_HOLDER_ID_NAME = "keyboard_header_view_holder";
    private static final String BASE_AREA_TAG = ".keyboard-base-area";

    private static final int FALLBACK_DARK_BG = 0xFF1F2225;
    private static final int FALLBACK_LIGHT_BG = 0xFFF1F3F4;
    private static final int ACCENT_DARK_FALLBACK = 0xFF8AB4F8;
    private static final int ACCENT_LIGHT_FALLBACK = 0xFF1A73E8;

    private static final int DEFAULT_BAR_HEIGHT_DP = 48;
    private static final int COMPACT_HEADER_THRESHOLD_DP = 44;
    private static final int ULTRA_COMPACT_THRESHOLD_DP = 36;
    private static final int PILL_CORNER_RADIUS_DP = 22;

    private static final long AMBIENT_CYCLE_DURATION_MS = 10000L;
    private static final float AUDIO_ATTACK_RATE = 18.0f;
    private static final float AUDIO_RELEASE_RATE = 6.5f;
    private static final float LISTENING_PHASE_SPEED = 2.4f;
    private static final float PROCESSING_PHASE_SPEED = 1.6f;

    private static final int[] AURORA_COLORS = new int[] {
            0xFF4285F4, // Google Blue
            0xFF9B72CB, // APDS Violet
            0xFFD96570, // APDS Coral/Pink
            0xFF34A853, // Google Mint/Green
            0xFF4285F4  // Seamless loop wrap
    };
    private static final float[] AURORA_STOPS = new float[] {
            0.0f, 0.25f, 0.50f, 0.75f, 1.0f
    };

    private static final int[] SHIMMER_COLORS = new int[] {
            0x004285F4,
            0xFF4285F4,
            0xFF9B72CB,
            0xFFD96570,
            0xFF34A853,
            0x0034A853
    };
    private static final float[] SHIMMER_STOPS = new float[] {
            0.0f, 0.18f, 0.42f, 0.64f, 0.84f, 1.0f
    };

    private static final int MOTE_COUNT = 7;
    private static final float[] MOTE_BASE_X = {0.16f, 0.28f, 0.41f, 0.53f, 0.65f, 0.77f, 0.86f};
    private static final float[] MOTE_BASE_Y = {0.68f, 0.34f, 0.74f, 0.28f, 0.70f, 0.36f, 0.64f};
    private static final float[] MOTE_SPEED = {0.72f, 1.10f, 0.86f, 1.24f, 0.90f, 1.06f, 0.76f};
    private static final float[] MOTE_PHASE = {0.0f, 1.3f, 2.5f, 3.7f, 4.9f, 0.8f, 2.1f};
    private static final float[] MOTE_RADIUS_DP = {1.4f, 1.1f, 1.6f, 1.0f, 1.5f, 1.2f, 1.3f};
    private static final int[] MOTE_COLORS = {
            0xFF4285F4, 0xFF9B72CB, 0xFFD96570, 0xFF34A853,
            0xFF4285F4, 0xFF9B72CB, 0xFFD96570
    };

    private final int[] headerLoc = new int[2];
    private final int[] hostLoc = new int[2];

    private WeakReference<View> rootRef = new WeakReference<>(null);
    private WeakReference<ViewGroup> hostRef = new WeakReference<>(null);
    private WeakReference<View> headerRef = new WeakReference<>(null);
    private WeakReference<ViewTreeObserver> preDrawObserverRef = new WeakReference<>(null);

    private FrameLayout containerView;
    private FrameLayout pillContainer;
    private RamblerAuroraBackgroundView auroraView;
    private LinearLayout contentRow;
    private ImageButton cancelButton;
    private TextView statusView;
    private FrameLayout rightSlot;
    private FrameLayout listeningGroup;
    private VoiceHaloView voiceHaloView;
    private ImageButton stopButton;
    private ProcessingDotsView processingDotsView;
    private TextView setupButton;

    private CloseIconDrawable closeIconDrawable;
    private CheckIconDrawable checkIconDrawable;

    private ValueAnimator ambientAnimator;
    private AnimatorSet entranceAnimator;

    private boolean isDecorFallbackHost;
    private boolean listenersAttached;
    private boolean syncPosted;
    private boolean hasSavedHeaderA11y;
    private int savedHeaderA11y = View.IMPORTANT_FOR_ACCESSIBILITY_AUTO;

    private int lastAnchorLeft = Integer.MIN_VALUE;
    private int lastAnchorTop = Integer.MIN_VALUE;
    private int lastAnchorWidth = Integer.MIN_VALUE;
    private int lastAnchorHeight = Integer.MIN_VALUE;
    private int lastAppliedMetricsHeight = -1;

    private boolean animationsEnabled = true;
    private boolean darkTheme = true;
    private int accentColor = ACCENT_DARK_FALLBACK;
    private int accentIconColor = 0xFF1F1F1F;
    private int pillColor = 0xFF333639;
    private int textColor = 0xFFFFFFFF;
    private int strokeColor = 0x20FFFFFF;

    private Mode currentMode;
    private float targetAudioLevel;
    private float smoothedDisplayLevel;
    private float animPhase;
    private long lastFrameTimeMs;

    private ActionListener actionListener;
    private volatile boolean showing;
    private boolean internalDismissInProgress;

    private final View.OnLayoutChangeListener anchorLayoutListener =
            new View.OnLayoutChangeListener() {
                @Override
                public void onLayoutChange(
                        View v,
                        int left,
                        int top,
                        int right,
                        int bottom,
                        int oldLeft,
                        int oldTop,
                        int oldRight,
                        int oldBottom) {
                    ViewGroup host = hostRef.get();
                    View header = headerRef.get();
                    if (containerView == null || host == null) {
                        return;
                    }
                    boolean inLayout = host.isInLayout()
                            || (header != null && header.isInLayout());
                    if (inLayout) {
                        if (!syncPosted) {
                            syncPosted = true;
                            containerView.post(deferredSyncRunnable);
                        }
                    } else {
                        syncAnchorBounds();
                    }
                }
            };

    private final Runnable deferredSyncRunnable = new Runnable() {
        @Override
        public void run() {
            syncPosted = false;
            if (containerView != null && containerView.isAttachedToWindow()) {
                syncAnchorBounds();
            }
        }
    };

    private final ViewTreeObserver.OnPreDrawListener decorPreDrawListener =
            new ViewTreeObserver.OnPreDrawListener() {
                @Override
                public boolean onPreDraw() {
                    if (containerView != null && isDecorFallbackHost) {
                        syncAnchorBounds();
                    }
                    return true;
                }
            };

    private final View.OnAttachStateChangeListener containerAttachListener =
            new View.OnAttachStateChangeListener() {
                @Override
                public void onViewAttachedToWindow(View v) {
                    if (v != containerView) {
                        return;
                    }
                    attachAnchorListeners();
                    syncAnchorBounds();
                }

                @Override
                public void onViewDetachedFromWindow(View v) {
                    if (v != containerView) {
                        return;
                    }
                    boolean unexpected = !internalDismissInProgress;
                    ActionListener listener = unexpected ? actionListener : null;
                    cleanupResources(true);
                    if (unexpected && listener != null) {
                        listener.onDetachedUnexpectedly();
                    }
                }
            };

    public boolean isShowing() {
        return showing;
    }

    /**
     * Feeds normalized voice RMS level in {@code [0, 1]} to drive the Rambler aurora
     * bloom and checkmark concentric halo. Safe to call at ~50Hz on the Main thread.
     */
    public void onAudioLevel(float level01) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            return;
        }
        if (!Float.isFinite(level01)) {
            return;
        }
        targetAudioLevel = clamp01(level01);
    }

    public boolean show(InputMethodService service, Mode mode, ActionListener listener) {
        if (Looper.myLooper() != Looper.getMainLooper() || service == null || mode == null) {
            return false;
        }
        Dialog dialog;
        Window window;
        View decorView;
        try {
            dialog = service.getWindow();
            window = dialog != null ? dialog.getWindow() : null;
            decorView = window != null ? window.peekDecorView() : null;
        } catch (RuntimeException ignored) {
            return false;
        }
        if (decorView == null) {
            return false;
        }

        animationsEnabled = M3ExpressiveMotion.shouldAnimate(service);

        View baseArea = findKeyboardBaseArea(decorView);
        View headerHolder = findHeaderHolder(service, decorView);
        HostResolution hostRes = resolveHost(decorView, baseArea);
        if (hostRes == null) {
            return false;
        }
        actionListener = listener;

        boolean canReuse = containerView != null
                && containerView.getParent() == hostRes.host
                && containerView.isAttachedToWindow()
                && rootRef.get() == decorView
                && headerRef.get() == headerHolder;

        if (!canReuse) {
            dismissInternal(false);
            rootRef = new WeakReference<>(decorView);
            hostRef = new WeakReference<>(hostRes.host);
            headerRef = new WeakReference<>(headerHolder);
            isDecorFallbackHost = hostRes.isDecorFallback;
            resetAnchorCache();

            buildViews(service, hostRes.host);
            applyTheme(service, decorView, headerHolder, hostRes.baseArea);
            applyMode(service, mode);
            isolateHeaderAccessibility(headerHolder);

            FrameLayout.LayoutParams initialParams = createInitialLayoutParams(hostRes.host, headerHolder);
            containerView.addOnAttachStateChangeListener(containerAttachListener);
            try {
                hostRes.host.addView(containerView, initialParams);
            } catch (RuntimeException ignored) {
                cleanupResources(true);
                return false;
            }
            if (containerView != null && containerView.isAttachedToWindow()) {
                attachAnchorListeners();
            }
            syncAnchorBounds();
            if (animationsEnabled) {
                playEntranceAnimation();
            }
        } else {
            isDecorFallbackHost = hostRes.isDecorFallback;
            containerView.bringToFront();
            syncAnchorBounds();
            applyTheme(service, decorView, headerHolder, hostRes.baseArea);
            applyMode(service, mode);
        }

        showing = true;
        return true;
    }

    public void dismiss() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            return;
        }
        dismissInternal(true);
    }

    private void dismissInternal(boolean clearListener) {
        FrameLayout oldContainer = containerView;
        internalDismissInProgress = true;
        try {
            cleanupResources(clearListener);
            if (oldContainer != null) {
                try {
                    ViewParent parent = oldContainer.getParent();
                    if (parent instanceof ViewGroup) {
                        ((ViewGroup) parent).removeView(oldContainer);
                    }
                } catch (RuntimeException ignored) {
                    // Ignore detach races during window teardown.
                }
            }
        } finally {
            internalDismissInProgress = false;
        }
    }

    private void cleanupResources(boolean clearListener) {
        stopAmbientLoop();
        stopEntranceAnimation();
        if (containerView != null) {
            containerView.removeCallbacks(deferredSyncRunnable);
            containerView.removeOnAttachStateChangeListener(containerAttachListener);
        }
        syncPosted = false;
        detachAnchorListeners();
        restoreHeaderAccessibility();

        containerView = null;
        pillContainer = null;
        auroraView = null;
        contentRow = null;
        cancelButton = null;
        statusView = null;
        rightSlot = null;
        listeningGroup = null;
        voiceHaloView = null;
        stopButton = null;
        processingDotsView = null;
        setupButton = null;
        closeIconDrawable = null;
        checkIconDrawable = null;

        rootRef = new WeakReference<>(null);
        hostRef = new WeakReference<>(null);
        headerRef = new WeakReference<>(null);
        isDecorFallbackHost = false;
        currentMode = null;
        targetAudioLevel = 0f;
        smoothedDisplayLevel = 0f;
        animPhase = 0f;
        lastFrameTimeMs = 0L;
        resetAnchorCache();
        showing = false;
        if (clearListener) {
            actionListener = null;
        }
    }

    private void resetAnchorCache() {
        lastAnchorLeft = Integer.MIN_VALUE;
        lastAnchorTop = Integer.MIN_VALUE;
        lastAnchorWidth = Integer.MIN_VALUE;
        lastAnchorHeight = Integer.MIN_VALUE;
        lastAppliedMetricsHeight = -1;
    }

    private void buildViews(Context context, ViewGroup host) {
        FrameLayout outer = new FrameLayout(context);
        outer.setClickable(true);
        outer.setFocusable(false);
        outer.setFocusableInTouchMode(false);
        outer.setOnTouchListener(new View.OnTouchListener() {
            @Override
            public boolean onTouch(View v, MotionEvent event) {
                // Strictly consume every touch that did not hit an active control.
                return true;
            }
        });
        outer.setElevation(dpF(context, 8f));
        if (host.getImportantForAccessibility()
                == View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS) {
            outer.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
        }

        FrameLayout pill = new FrameLayout(context);
        pill.setClickable(false);
        pill.setFocusable(false);
        pill.setClipToOutline(true);
        final float maxCornerRadius = dpF(context, PILL_CORNER_RADIUS_DP);
        pill.setOutlineProvider(new ViewOutlineProvider() {
            @Override
            public void getOutline(View view, Outline outline) {
                int w = view.getWidth();
                int h = view.getHeight();
                if (w <= 0 || h <= 0) {
                    outline.setEmpty();
                    return;
                }
                float r = Math.min(maxCornerRadius, Math.min(w, h) * 0.5f);
                outline.setRoundRect(0, 0, w, h, r);
            }
        });
        FrameLayout.LayoutParams pillParams = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT);
        int hMargin = dp(context, 8);
        int vMargin = dp(context, 4);
        pillParams.setMargins(hMargin, vMargin, hMargin, vMargin);
        outer.addView(pill, pillParams);

        RamblerAuroraBackgroundView aurora = new RamblerAuroraBackgroundView(context, maxCornerRadius);
        aurora.setClickable(false);
        aurora.setFocusable(false);
        pill.addView(aurora, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));

        LinearLayout row = new LinearLayout(context);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setClickable(false);
        row.setFocusable(false);
        row.setClipChildren(false);
        row.setClipToPadding(false);
        int rowPadH = dp(context, 4);
        row.setPadding(rowPadH, 0, rowPadH, 0);
        pill.addView(row, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));

        // Left slot: always-visible Close (X) icon button.
        int controlSize = dp(context, 36);
        ImageButton cancel = new ImageButton(context);
        cancel.setScaleType(ImageView.ScaleType.CENTER);
        cancel.setPadding(0, 0, 0, 0);
        cancel.setClickable(true);
        cancel.setFocusable(false);
        CloseIconDrawable closeDrawable = new CloseIconDrawable(dpF(context, 20f), dpF(context, 2.0f));
        cancel.setImageDrawable(closeDrawable);
        cancel.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                ActionListener listener = actionListener;
                if (listener != null) {
                    listener.onCancelClicked();
                }
            }
        });
        LinearLayout.LayoutParams cancelParams = new LinearLayout.LayoutParams(controlSize, controlSize);
        cancelParams.gravity = Gravity.CENTER_VERTICAL;
        row.addView(cancel, cancelParams);

        // Center slot: auto-sized status text.
        TextView status = new TextView(context);
        status.setSingleLine(true);
        status.setEllipsize(TextUtils.TruncateAt.END);
        status.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
        status.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        status.setGravity(Gravity.CENTER);
        status.setTextAlignment(View.TEXT_ALIGNMENT_CENTER);
        status.setClickable(false);
        status.setFocusable(false);
        status.setIncludeFontPadding(false);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            status.setAutoSizeTextTypeUniformWithConfiguration(
                    11, 14, 1, TypedValue.COMPLEX_UNIT_SP);
        }
        LinearLayout.LayoutParams statusParams = new LinearLayout.LayoutParams(
                0,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                1f);
        statusParams.gravity = Gravity.CENTER_VERTICAL;
        int statusMargin = dp(context, 4);
        statusParams.setMarginStart(statusMargin);
        statusParams.setMarginEnd(statusMargin);
        row.addView(status, statusParams);

        // Right slot: mode-specific Rambler control.
        FrameLayout right = new FrameLayout(context);
        right.setMinimumWidth(controlSize);
        right.setClickable(false);
        right.setFocusable(false);
        right.setClipChildren(false);
        right.setClipToPadding(false);
        LinearLayout.LayoutParams rightParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.MATCH_PARENT);
        rightParams.gravity = Gravity.CENTER_VERTICAL;
        row.addView(right, rightParams);

        // Listening control: Rambler accent checkmark capsule + voice-reactive concentric halo.
        FrameLayout listenWrap = new FrameLayout(context);
        listenWrap.setClickable(false);
        listenWrap.setFocusable(false);
        listenWrap.setClipChildren(false);
        listenWrap.setClipToPadding(false);
        int haloWrapW = dp(context, 54);
        FrameLayout.LayoutParams listenWrapParams = new FrameLayout.LayoutParams(
                haloWrapW,
                ViewGroup.LayoutParams.MATCH_PARENT,
                Gravity.CENTER_VERTICAL | Gravity.END);
        right.addView(listenWrap, listenWrapParams);

        VoiceHaloView halo = new VoiceHaloView(context);
        halo.setClickable(false);
        halo.setFocusable(false);
        listenWrap.addView(halo, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));

        ImageButton stop = new ImageButton(context);
        stop.setScaleType(ImageView.ScaleType.CENTER);
        stop.setPadding(0, 0, 0, 0);
        stop.setClickable(true);
        stop.setFocusable(false);
        CheckIconDrawable checkDrawable = new CheckIconDrawable(dpF(context, 20f), dpF(context, 2.3f));
        stop.setImageDrawable(checkDrawable);
        stop.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                ActionListener listener = actionListener;
                if (listener != null) {
                    listener.onStopClicked();
                }
            }
        });
        FrameLayout.LayoutParams stopParams = new FrameLayout.LayoutParams(
                dp(context, 42),
                dp(context, 30),
                Gravity.CENTER);
        listenWrap.addView(stop, stopParams);

        // Processing control: calm zero-alloc 3-dot breathing indicator.
        ProcessingDotsView dots = new ProcessingDotsView(context);
        dots.setClickable(false);
        dots.setFocusable(false);
        FrameLayout.LayoutParams dotsParams = new FrameLayout.LayoutParams(
                dp(context, 44),
                ViewGroup.LayoutParams.MATCH_PARENT,
                Gravity.CENTER_VERTICAL | Gravity.END);
        right.addView(dots, dotsParams);

        // Setup control for MODEL_MISSING / NO_PERMISSION.
        TextView setup = new TextView(context);
        setup.setSingleLine(true);
        setup.setGravity(Gravity.CENTER);
        setup.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        setup.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        setup.setPadding(dp(context, 12), 0, dp(context, 12), 0);
        setup.setClickable(true);
        setup.setFocusable(false);
        setup.setIncludeFontPadding(false);
        setup.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                ActionListener listener = actionListener;
                if (listener != null) {
                    listener.onSetupClicked();
                }
            }
        });
        FrameLayout.LayoutParams setupParams = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                dp(context, 32),
                Gravity.CENTER_VERTICAL | Gravity.END);
        right.addView(setup, setupParams);

        containerView = outer;
        pillContainer = pill;
        auroraView = aurora;
        contentRow = row;
        cancelButton = cancel;
        statusView = status;
        rightSlot = right;
        listeningGroup = listenWrap;
        voiceHaloView = halo;
        stopButton = stop;
        processingDotsView = dots;
        setupButton = setup;
        closeIconDrawable = closeDrawable;
        checkIconDrawable = checkDrawable;
    }

    private FrameLayout.LayoutParams createInitialLayoutParams(ViewGroup host, View headerHolder) {
        if (headerHolder != null) {
            boolean ready = isHeaderReady(headerHolder);
            if (!ready) {
                containerView.setVisibility(View.INVISIBLE);
                return new FrameLayout.LayoutParams(0, 0, Gravity.TOP | Gravity.LEFT);
            }
            headerHolder.getLocationInWindow(headerLoc);
            host.getLocationInWindow(hostLoc);
            int left = (headerLoc[0] - hostLoc[0]) - host.getPaddingLeft();
            int top = (headerLoc[1] - hostLoc[1]) - host.getPaddingTop();
            int width = headerHolder.getWidth();
            int height = headerHolder.getHeight();
            lastAnchorLeft = left;
            lastAnchorTop = top;
            lastAnchorWidth = width;
            lastAnchorHeight = height;
            applyCompactMetrics(height);
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                    width, height, Gravity.TOP | Gravity.LEFT);
            lp.leftMargin = left;
            lp.topMargin = top;
            containerView.setVisibility(View.VISIBLE);
            return lp;
        }
        // headerHolder absent entirely: fall back safely to inputArea / host.
        int fallbackHeight = dp(host, DEFAULT_BAR_HEIGHT_DP);
        int width = Math.max(0, host.getWidth() - host.getPaddingLeft() - host.getPaddingRight());
        if (width <= 0) {
            containerView.setVisibility(View.INVISIBLE);
            return new FrameLayout.LayoutParams(0, 0, Gravity.TOP | Gravity.LEFT);
        }
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                width, fallbackHeight, Gravity.TOP | Gravity.LEFT);
        lastAnchorLeft = 0;
        lastAnchorTop = 0;
        lastAnchorWidth = width;
        lastAnchorHeight = fallbackHeight;
        applyCompactMetrics(fallbackHeight);
        containerView.setVisibility(View.VISIBLE);
        return lp;
    }

    private void syncAnchorBounds() {
        FrameLayout container = containerView;
        ViewGroup host = hostRef.get();
        if (container == null || host == null) {
            return;
        }
        View header = headerRef.get();
        int left;
        int top;
        int width;
        int height;

        if (header != null) {
            if (!isHeaderReady(header)) {
                if (container.getVisibility() != View.INVISIBLE) {
                    container.setVisibility(View.INVISIBLE);
                }
                return;
            }
            header.getLocationInWindow(headerLoc);
            host.getLocationInWindow(hostLoc);
            left = (headerLoc[0] - hostLoc[0]) - host.getPaddingLeft();
            top = (headerLoc[1] - hostLoc[1]) - host.getPaddingTop();
            width = header.getWidth();
            height = header.getHeight();
        } else {
            View decor = rootRef.get();
            View inputArea = decor != null ? decor.findViewById(android.R.id.inputArea) : null;
            int defaultHeight = dp(host, DEFAULT_BAR_HEIGHT_DP);
            if (inputArea != null && inputArea.isShown()
                    && inputArea.getWidth() > 0 && inputArea.getHeight() > 0) {
                inputArea.getLocationInWindow(headerLoc);
                host.getLocationInWindow(hostLoc);
                left = (headerLoc[0] - hostLoc[0]) - host.getPaddingLeft();
                top = (headerLoc[1] - hostLoc[1]) - host.getPaddingTop();
                width = inputArea.getWidth();
                height = Math.min(defaultHeight, inputArea.getHeight());
            } else {
                width = Math.max(0, host.getWidth() - host.getPaddingLeft() - host.getPaddingRight());
                if (width <= 0) {
                    if (container.getVisibility() != View.INVISIBLE) {
                        container.setVisibility(View.INVISIBLE);
                    }
                    return;
                }
                left = 0;
                top = 0;
                height = defaultHeight;
            }
        }

        boolean changed = left != lastAnchorLeft
                || top != lastAnchorTop
                || width != lastAnchorWidth
                || height != lastAnchorHeight;
        if (changed) {
            ViewGroup.LayoutParams rawLp = container.getLayoutParams();
            if (rawLp instanceof FrameLayout.LayoutParams) {
                FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) rawLp;
                lp.width = width;
                lp.height = height;
                lp.gravity = Gravity.TOP | Gravity.LEFT;
                lp.leftMargin = left;
                lp.topMargin = top;
                container.setLayoutParams(lp);
            } else if (rawLp != null) {
                rawLp.width = width;
                rawLp.height = height;
                container.setLayoutParams(rawLp);
            }
            lastAnchorLeft = left;
            lastAnchorTop = top;
            lastAnchorWidth = width;
            lastAnchorHeight = height;
        }

        if (height != lastAppliedMetricsHeight) {
            applyCompactMetrics(height);
        }
        if (container.getVisibility() != View.VISIBLE) {
            container.setVisibility(View.VISIBLE);
        }
    }

    private void applyCompactMetrics(int barHeightPx) {
        if (pillContainer == null || cancelButton == null || stopButton == null
                || setupButton == null || listeningGroup == null || contentRow == null) {
            return;
        }
        lastAppliedMetricsHeight = barHeightPx;
        Context context = pillContainer.getContext();

        int compactThreshold = dp(context, COMPACT_HEADER_THRESHOLD_DP);
        int ultraCompactThreshold = dp(context, ULTRA_COMPACT_THRESHOLD_DP);
        boolean compact = barHeightPx > 0 && barHeightPx < compactThreshold;
        boolean ultraCompact = barHeightPx > 0 && barHeightPx < ultraCompactThreshold;

        int hMargin = dp(context, ultraCompact ? 6 : 8);
        int vMargin = ultraCompact ? dp(context, 1) : (compact ? dp(context, 2) : dp(context, 4));
        ViewGroup.LayoutParams pillRaw = pillContainer.getLayoutParams();
        if (pillRaw instanceof FrameLayout.LayoutParams) {
            FrameLayout.LayoutParams pillLp = (FrameLayout.LayoutParams) pillRaw;
            if (pillLp.leftMargin != hMargin || pillLp.topMargin != vMargin
                    || pillLp.rightMargin != hMargin || pillLp.bottomMargin != vMargin) {
                pillLp.setMargins(hMargin, vMargin, hMargin, vMargin);
                pillContainer.setLayoutParams(pillLp);
            }
        }

        int pillHeight = Math.max(dp(context, 24), barHeightPx - vMargin * 2);
        int rowPadH = dp(context, compact ? 3 : 4);
        contentRow.setPadding(rowPadH, 0, rowPadH, 0);

        int cancelSize = Math.min(dp(context, 36), Math.max(dp(context, 24), pillHeight - dp(context, 2)));
        LinearLayout.LayoutParams cancelLp = (LinearLayout.LayoutParams) cancelButton.getLayoutParams();
        if (cancelLp.width != cancelSize || cancelLp.height != cancelSize) {
            cancelLp.width = cancelSize;
            cancelLp.height = cancelSize;
            cancelButton.setLayoutParams(cancelLp);
        }
        rightSlot.setMinimumWidth(cancelSize);

        if (closeIconDrawable != null) {
            float iconSize = dpF(context, ultraCompact ? 17f : (compact ? 18.5f : 20f));
            if (closeIconDrawable.setIconSize(iconSize, dpF(context, ultraCompact ? 1.8f : 2.0f))) {
                cancelButton.setImageDrawable(null);
                cancelButton.setImageDrawable(closeIconDrawable);
                cancelButton.requestLayout();
                cancelButton.invalidate();
            }
        }

        int stopH = Math.min(dp(context, 30), Math.max(dp(context, 24), pillHeight - dp(context, 8)));
        int stopW = compact ? Math.max(dp(context, 34), Math.round(stopH * 1.25f)) : dp(context, 42);
        FrameLayout.LayoutParams stopLp = (FrameLayout.LayoutParams) stopButton.getLayoutParams();
        if (stopLp.width != stopW || stopLp.height != stopH) {
            stopLp.width = stopW;
            stopLp.height = stopH;
            stopButton.setLayoutParams(stopLp);
        }
        if (checkIconDrawable != null) {
            float checkSize = dpF(context, ultraCompact ? 16f : (compact ? 18f : 20f));
            if (checkIconDrawable.setIconSize(checkSize, dpF(context, ultraCompact ? 2.0f : 2.3f))) {
                stopButton.setImageDrawable(null);
                stopButton.setImageDrawable(checkIconDrawable);
                stopButton.requestLayout();
                stopButton.invalidate();
            }
        }

        int listenWrapW = stopW + dp(context, compact ? 10 : 12);
        ViewGroup.LayoutParams wrapRaw = listeningGroup.getLayoutParams();
        if (wrapRaw.width != listenWrapW) {
            wrapRaw.width = listenWrapW;
            listeningGroup.setLayoutParams(wrapRaw);
        }
        voiceHaloView.setButtonBounds(stopW, stopH);

        int setupH = Math.min(dp(context, 32), Math.max(dp(context, 24), pillHeight - dp(context, 6)));
        ViewGroup.LayoutParams setupRaw = setupButton.getLayoutParams();
        if (setupRaw.height != setupH) {
            setupRaw.height = setupH;
            setupButton.setLayoutParams(setupRaw);
        }

        processingDotsView.setDotRadius(dpF(context, ultraCompact ? 2.3f : (compact ? 2.6f : 3.0f)));
        applyButtonBackgrounds(context, stopH, setupH);
        pillContainer.invalidateOutline();
    }

    private void applyTheme(Context context, View decorView, View headerHolder, View baseArea) {
        if (containerView == null || auroraView == null || statusView == null) {
            return;
        }
        int keyboardBg = KeyboardThemeColors.extractKeyboardBackgroundColor(decorView);
        if (keyboardBg == 0) {
            int nightMask = context.getResources().getConfiguration().uiMode
                    & Configuration.UI_MODE_NIGHT_MASK;
            keyboardBg = nightMask == Configuration.UI_MODE_NIGHT_YES
                    ? FALLBACK_DARK_BG
                    : FALLBACK_LIGHT_BG;
        }
        darkTheme = KeyboardThemeColors.isDark(keyboardBg);

        View bodyRoot = baseArea != null ? baseArea : decorView;
        int foreground = KeyboardThemeColors.extractHeaderPrimaryForeground(
                headerHolder, bodyRoot, keyboardBg);

        int extractedAccent = KeyboardThemeColors.extractActionAccentColor(decorView, keyboardBg);
        accentColor = extractedAccent != 0
                ? (extractedAccent | 0xFF000000)
                : (darkTheme ? ACCENT_DARK_FALLBACK : ACCENT_LIGHT_FALLBACK);

        pillColor = darkTheme
                ? (KeyboardThemeColors.blendColors(keyboardBg | 0xFF000000, 0xFFFFFFFF, 0.12f) | 0xFF000000)
                : KeyboardThemeColors.deriveMenuCardColor(keyboardBg, foreground);

        textColor = KeyboardThemeColors.ensureContrastingText(pillColor, foreground);
        accentIconColor = KeyboardThemeColors.ensureContrastingText(accentColor, 0);
        strokeColor = KeyboardThemeColors.blendColors(pillColor, textColor, 0.12f);

        int indicatorColor = KeyboardThemeColors.contrastRatio(pillColor, accentColor) >= 2.4
                ? accentColor
                : textColor;

        containerView.setBackground(new OwnedColorDrawable(keyboardBg | 0xFF000000));
        auroraView.setTheme(pillColor, strokeColor, darkTheme);
        statusView.setTextColor(textColor);

        if (closeIconDrawable != null) {
            closeIconDrawable.setColor(textColor);
        }
        int cancelRippleColor = withAlpha(textColor, darkTheme ? 0.18f : 0.14f);
        cancelButton.setBackground(new OwnedRippleDrawable(
                ColorStateList.valueOf(cancelRippleColor), null, createOvalMask()));

        if (checkIconDrawable != null) {
            checkIconDrawable.setColor(accentIconColor);
        }
        voiceHaloView.setColor(indicatorColor);
        processingDotsView.setColor(indicatorColor);
        setupButton.setTextColor(accentIconColor);

        int stopH = stopButton.getLayoutParams() != null && stopButton.getLayoutParams().height > 0
                ? stopButton.getLayoutParams().height
                : dp(context, 30);
        int setupH = setupButton.getLayoutParams() != null && setupButton.getLayoutParams().height > 0
                ? setupButton.getLayoutParams().height
                : dp(context, 32);
        applyButtonBackgrounds(context, stopH, setupH);
    }

    private void applyButtonBackgrounds(Context context, int stopHeightPx, int setupHeightPx) {
        if (stopButton == null || setupButton == null) {
            return;
        }
        int rippleColor = withAlpha(accentIconColor, 0.22f);
        ColorStateList rippleList = ColorStateList.valueOf(rippleColor);

        boolean lowContrastAccent = KeyboardThemeColors.contrastRatio(pillColor, accentColor) < 2.2;
        int strokeW = lowContrastAccent ? Math.max(1, dp(context, 1)) : 0;
        int borderColor = lowContrastAccent
                ? KeyboardThemeColors.blendColors(pillColor, textColor, 0.32f)
                : 0;

        OwnedPillDrawable stopFill = new OwnedPillDrawable(accentColor, stopHeightPx * 0.5f);
        if (lowContrastAccent) {
            stopFill.setStroke(strokeW, borderColor);
        }
        OwnedPillDrawable stopMask = new OwnedPillDrawable(Color.WHITE, stopHeightPx * 0.5f);
        stopButton.setBackground(new OwnedRippleDrawable(rippleList, stopFill, stopMask));

        OwnedPillDrawable setupFill = new OwnedPillDrawable(accentColor, setupHeightPx * 0.5f);
        if (lowContrastAccent) {
            setupFill.setStroke(strokeW, borderColor);
        }
        OwnedPillDrawable setupMask = new OwnedPillDrawable(Color.WHITE, setupHeightPx * 0.5f);
        setupButton.setBackground(new OwnedRippleDrawable(rippleList, setupFill, setupMask));
    }

    private void applyMode(Context context, Mode mode) {
        String stopText = GboardSettingsText.get(context, R.string.gboard_patches_gigaam_overlay_stop);
        String cancelText = GboardSettingsText.get(context, R.string.gboard_patches_gigaam_overlay_cancel);
        String setupText = GboardSettingsText.get(context, R.string.gboard_patches_gigaam_overlay_setup);

        cancelButton.setContentDescription(cancelText);
        cancelButton.setVisibility(View.VISIBLE);
        stopButton.setContentDescription(stopText);
        setupButton.setText(setupText);
        setupButton.setContentDescription(setupText);

        currentMode = mode;
        auroraView.setMode(mode);

        String statusText;
        boolean needAmbientLoop = false;
        switch (mode) {
            case LISTENING:
                statusText = GboardSettingsText.get(
                        context, R.string.gboard_patches_gigaam_overlay_listening);
                rightSlot.setVisibility(View.VISIBLE);
                listeningGroup.setVisibility(View.VISIBLE);
                processingDotsView.setVisibility(View.GONE);
                setupButton.setVisibility(View.GONE);
                needAmbientLoop = true;
                break;
            case PROCESSING:
                statusText = GboardSettingsText.get(
                        context, R.string.gboard_patches_gigaam_overlay_processing);
                rightSlot.setVisibility(View.VISIBLE);
                listeningGroup.setVisibility(View.GONE);
                processingDotsView.setVisibility(View.VISIBLE);
                setupButton.setVisibility(View.GONE);
                targetAudioLevel = 0f;
                smoothedDisplayLevel = 0f;
                needAmbientLoop = true;
                break;
            case MODEL_MISSING:
                statusText = GboardSettingsText.get(
                        context, R.string.gboard_patches_gigaam_overlay_model_missing);
                rightSlot.setVisibility(View.VISIBLE);
                listeningGroup.setVisibility(View.GONE);
                processingDotsView.setVisibility(View.GONE);
                setupButton.setVisibility(View.VISIBLE);
                break;
            case NO_PERMISSION:
                statusText = GboardSettingsText.get(
                        context, R.string.gboard_patches_gigaam_overlay_no_permission);
                rightSlot.setVisibility(View.VISIBLE);
                listeningGroup.setVisibility(View.GONE);
                processingDotsView.setVisibility(View.GONE);
                setupButton.setVisibility(View.VISIBLE);
                break;
            case ERROR:
            default:
                statusText = GboardSettingsText.get(
                        context, R.string.gboard_patches_gigaam_overlay_error);
                rightSlot.setVisibility(View.INVISIBLE);
                listeningGroup.setVisibility(View.GONE);
                processingDotsView.setVisibility(View.GONE);
                setupButton.setVisibility(View.GONE);
                break;
        }
        statusView.setText(statusText);

        if (needAmbientLoop && animationsEnabled) {
            startAmbientLoop();
        } else {
            stopAmbientLoop();
            auroraView.updateFrame(0f, 0f);
            voiceHaloView.updateFrame(0f, 0f);
            processingDotsView.updateFrame(0f);
        }
    }

    private void startAmbientLoop() {
        if (ambientAnimator != null && ambientAnimator.isRunning()) {
            return;
        }
        stopAmbientLoop();
        lastFrameTimeMs = SystemClock.uptimeMillis();
        ValueAnimator animator = ValueAnimator.ofFloat(0f, 1f);
        animator.setDuration(AMBIENT_CYCLE_DURATION_MS);
        animator.setRepeatCount(ValueAnimator.INFINITE);
        animator.setRepeatMode(ValueAnimator.RESTART);
        animator.setInterpolator(new LinearInterpolator());
        animator.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
            @Override
            public void onAnimationUpdate(ValueAnimator animation) {
                onAmbientTick();
            }
        });
        animator.start();
        ambientAnimator = animator;
    }

    private void onAmbientTick() {
        if (auroraView == null || currentMode == null) {
            return;
        }
        long now = SystemClock.uptimeMillis();
        float dt = lastFrameTimeMs > 0L ? (now - lastFrameTimeMs) / 1000f : 0.016f;
        lastFrameTimeMs = now;
        if (dt < 0.001f) {
            dt = 0.001f;
        } else if (dt > 0.050f) {
            dt = 0.050f;
        }

        if (currentMode == Mode.LISTENING) {
            float rate = targetAudioLevel > smoothedDisplayLevel
                    ? AUDIO_ATTACK_RATE
                    : AUDIO_RELEASE_RATE;
            float blend = Math.min(1f, rate * dt);
            smoothedDisplayLevel += (targetAudioLevel - smoothedDisplayLevel) * blend;
            if (smoothedDisplayLevel < 0.002f && targetAudioLevel == 0f) {
                smoothedDisplayLevel = 0f;
            }
            animPhase += dt * LISTENING_PHASE_SPEED;
            auroraView.updateFrame(animPhase, smoothedDisplayLevel);
            voiceHaloView.updateFrame(animPhase, smoothedDisplayLevel);
        } else if (currentMode == Mode.PROCESSING) {
            animPhase += dt * PROCESSING_PHASE_SPEED;
            auroraView.updateFrame(animPhase, 0f);
            processingDotsView.updateFrame(animPhase);
        }
    }

    private void stopAmbientLoop() {
        if (ambientAnimator != null) {
            ambientAnimator.cancel();
            ambientAnimator.removeAllUpdateListeners();
            ambientAnimator.removeAllListeners();
            ambientAnimator = null;
        }
        lastFrameTimeMs = 0L;
    }

    private void playEntranceAnimation() {
        stopEntranceAnimation();
        if (pillContainer == null) {
            return;
        }
        float slideY = dpF(pillContainer.getContext(), 6f);
        pillContainer.setAlpha(0f);
        pillContainer.setTranslationY(slideY);
        pillContainer.setScaleY(0.90f);

        ObjectAnimator alphaAnim = ObjectAnimator.ofFloat(pillContainer, View.ALPHA, 0f, 1f);
        alphaAnim.setDuration(M3ExpressiveMotion.DURATION_EFFECTS_FAST_MS);
        alphaAnim.setInterpolator(M3ExpressiveMotion.effectsFast());

        ObjectAnimator translateAnim = ObjectAnimator.ofFloat(
                pillContainer, View.TRANSLATION_Y, slideY, 0f);
        translateAnim.setDuration(M3ExpressiveMotion.DURATION_FAST_SPATIAL_MS);
        translateAnim.setInterpolator(M3ExpressiveMotion.spatialFast());

        ObjectAnimator scaleYAnim = ObjectAnimator.ofFloat(pillContainer, View.SCALE_Y, 0.90f, 1f);
        scaleYAnim.setDuration(M3ExpressiveMotion.DURATION_FAST_SPATIAL_MS);
        scaleYAnim.setInterpolator(M3ExpressiveMotion.spatialFast());

        AnimatorSet set = new AnimatorSet();
        set.playTogether(alphaAnim, translateAnim, scaleYAnim);
        set.addListener(new Animator.AnimatorListener() {
            @Override
            public void onAnimationStart(Animator animation) {
            }

            @Override
            public void onAnimationEnd(Animator animation) {
                if (entranceAnimator == animation) {
                    entranceAnimator = null;
                }
            }

            @Override
            public void onAnimationCancel(Animator animation) {
                if (pillContainer != null) {
                    pillContainer.setAlpha(1f);
                    pillContainer.setTranslationY(0f);
                    pillContainer.setScaleY(1f);
                }
                if (entranceAnimator == animation) {
                    entranceAnimator = null;
                }
            }

            @Override
            public void onAnimationRepeat(Animator animation) {
            }
        });
        entranceAnimator = set;
        set.start();
    }

    private void stopEntranceAnimation() {
        if (entranceAnimator != null) {
            AnimatorSet set = entranceAnimator;
            entranceAnimator = null;
            set.cancel();
            set.removeAllListeners();
        }
    }

    private void attachAnchorListeners() {
        if (listenersAttached) {
            return;
        }
        ViewGroup host = hostRef.get();
        View header = headerRef.get();
        if (host != null) {
            host.addOnLayoutChangeListener(anchorLayoutListener);
        }
        if (header != null && header != host) {
            header.addOnLayoutChangeListener(anchorLayoutListener);
        }
        if (isDecorFallbackHost && host != null) {
            ViewTreeObserver observer = host.getViewTreeObserver();
            if (observer != null && observer.isAlive()) {
                observer.addOnPreDrawListener(decorPreDrawListener);
                preDrawObserverRef = new WeakReference<>(observer);
            }
        }
        listenersAttached = true;
    }

    private void detachAnchorListeners() {
        ViewGroup host = hostRef.get();
        View header = headerRef.get();
        if (host != null) {
            host.removeOnLayoutChangeListener(anchorLayoutListener);
        }
        if (header != null) {
            header.removeOnLayoutChangeListener(anchorLayoutListener);
        }
        ViewTreeObserver observer = preDrawObserverRef.get();
        if (observer != null && observer.isAlive()) {
            observer.removeOnPreDrawListener(decorPreDrawListener);
        }
        preDrawObserverRef = new WeakReference<>(null);
        listenersAttached = false;
    }

    private void isolateHeaderAccessibility(View headerHolder) {
        if (headerHolder == null || hasSavedHeaderA11y) {
            return;
        }
        savedHeaderA11y = headerHolder.getImportantForAccessibility();
        hasSavedHeaderA11y = true;
        headerHolder.setImportantForAccessibility(
                View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
    }

    private void restoreHeaderAccessibility() {
        if (!hasSavedHeaderA11y) {
            return;
        }
        View header = headerRef.get();
        if (header != null) {
            try {
                header.setImportantForAccessibility(savedHeaderA11y);
            } catch (RuntimeException ignored) {
            }
        }
        hasSavedHeaderA11y = false;
    }

    private static HostResolution resolveHost(View decorView, View baseArea) {
        if (baseArea instanceof FrameLayout && baseArea.isShown()) {
            return new HostResolution((ViewGroup) baseArea, baseArea, false);
        }
        if (decorView instanceof FrameLayout) {
            return new HostResolution((ViewGroup) decorView, baseArea, true);
        }
        if (decorView instanceof ViewGroup) {
            return new HostResolution((ViewGroup) decorView, baseArea, true);
        }
        return null;
    }

    private static boolean isHeaderReady(View header) {
        return header.getVisibility() == View.VISIBLE
                && header.isShown()
                && header.getWidth() > 0
                && header.getHeight() > 0;
    }

    private static View findHeaderHolder(InputMethodService service, View decorView) {
        try {
            int holderId = service.getResources().getIdentifier(
                    HEADER_HOLDER_ID_NAME, "id", service.getPackageName());
            if (holderId != 0) {
                View found = decorView.findViewById(holderId);
                if (found != null) {
                    return found;
                }
            }
        } catch (RuntimeException ignored) {
            // Fall through safely.
        }
        return null;
    }

    private static View findKeyboardBaseArea(View view) {
        if (view == null) {
            return null;
        }
        Object tag = view.getTag();
        if (BASE_AREA_TAG.equals(tag)
                || (tag instanceof String && ((String) tag).startsWith(BASE_AREA_TAG + "."))) {
            return view;
        }
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                View found = findKeyboardBaseArea(group.getChildAt(i));
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }

    private static OwnedPillDrawable createOvalMask() {
        OwnedPillDrawable mask = new OwnedPillDrawable(Color.WHITE, 0f);
        mask.setShape(GradientDrawable.OVAL);
        return mask;
    }

    private static int withAlpha(int color, float alpha01) {
        int a = Math.max(0, Math.min(255, Math.round(clamp01(alpha01) * 255f)));
        return (color & 0x00FFFFFF) | (a << 24);
    }

    private static float clamp01(float value) {
        if (value <= 0f) {
            return 0f;
        }
        if (value >= 1f) {
            return 1f;
        }
        return value;
    }

    private static int dp(View view, int value) {
        return dp(view.getContext(), value);
    }

    private static int dp(Context context, int value) {
        return Math.round(dpF(context, value));
    }

    private static float dpF(Context context, float value) {
        return TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP,
                value,
                context.getResources().getDisplayMetrics());
    }

    private static final class HostResolution {
        final ViewGroup host;
        final View baseArea;
        final boolean isDecorFallback;

        HostResolution(ViewGroup host, View baseArea, boolean isDecorFallback) {
            this.host = host;
            this.baseArea = baseArea;
            this.isDecorFallback = isDecorFallback;
        }
    }

    /** Marker-tagged solid color background so PixelBoard's theme sampler ignores it. */
    private static final class OwnedColorDrawable extends ColorDrawable
            implements KeyboardThemeColors.ModOwnedDrawable {
        OwnedColorDrawable(int color) {
            super(color);
        }
    }

    /** Marker-tagged rounded pill drawable so PixelBoard's theme sampler ignores it. */
    private static final class OwnedPillDrawable extends GradientDrawable
            implements KeyboardThemeColors.ModOwnedDrawable {
        OwnedPillDrawable(int fillColor, float cornerRadiusPx) {
            super();
            setShape(RECTANGLE);
            setColor(fillColor);
            if (cornerRadiusPx > 0f) {
                setCornerRadius(cornerRadiusPx);
            }
        }
    }

    /** Marker-tagged ripple drawable so PixelBoard's theme sampler ignores it. */
    private static final class OwnedRippleDrawable extends RippleDrawable
            implements KeyboardThemeColors.ModOwnedDrawable {
        OwnedRippleDrawable(ColorStateList color, Drawable content, Drawable mask) {
            super(color, content, mask);
        }
    }

    /** Crisp rounded-cap vector {@code X} icon drawable, zero allocations in {@code draw()}. */
    private static final class CloseIconDrawable extends Drawable
            implements KeyboardThemeColors.ModOwnedDrawable {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private float sizePx;

        CloseIconDrawable(float sizePx, float strokePx) {
            this.sizePx = sizePx;
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeJoin(Paint.Join.ROUND);
            paint.setStrokeWidth(strokePx);
            paint.setColor(Color.WHITE);
        }

        void setColor(int color) {
            if (paint.getColor() != color) {
                paint.setColor(color);
                invalidateSelf();
            }
        }

        boolean setIconSize(float newSizePx, float newStrokePx) {
            if (Math.abs(sizePx - newSizePx) > 0.2f
                    || Math.abs(paint.getStrokeWidth() - newStrokePx) > 0.1f) {
                sizePx = newSizePx;
                paint.setStrokeWidth(newStrokePx);
                invalidateSelf();
                return true;
            }
            return false;
        }

        @Override
        public int getIntrinsicWidth() {
            return Math.round(sizePx);
        }

        @Override
        public int getIntrinsicHeight() {
            return Math.round(sizePx);
        }

        @Override
        public void draw(Canvas canvas) {
            Rect b = getBounds();
            if (b.isEmpty()) {
                return;
            }
            float cx = b.exactCenterX();
            float cy = b.exactCenterY();
            float half = Math.min(sizePx, Math.min(b.width(), b.height())) * 0.27f;
            canvas.drawLine(cx - half, cy - half, cx + half, cy + half, paint);
            canvas.drawLine(cx + half, cy - half, cx - half, cy + half, paint);
        }

        @Override
        public void setAlpha(int alpha) {
            paint.setAlpha(alpha);
        }

        @Override
        public void setColorFilter(ColorFilter colorFilter) {
            paint.setColorFilter(colorFilter);
        }

        @Override
        @SuppressWarnings("deprecation")
        public int getOpacity() {
            return PixelFormat.TRANSLUCENT;
        }
    }

    /** Crisp rounded-cap vector checkmark {@code ✓} icon drawable, zero allocations in {@code draw()}. */
    private static final class CheckIconDrawable extends Drawable
            implements KeyboardThemeColors.ModOwnedDrawable {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path = new Path();
        private float sizePx;

        CheckIconDrawable(float sizePx, float strokePx) {
            this.sizePx = sizePx;
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeJoin(Paint.Join.ROUND);
            paint.setStrokeWidth(strokePx);
            paint.setColor(Color.WHITE);
        }

        void setColor(int color) {
            if (paint.getColor() != color) {
                paint.setColor(color);
                invalidateSelf();
            }
        }

        boolean setIconSize(float newSizePx, float newStrokePx) {
            if (Math.abs(sizePx - newSizePx) > 0.2f
                    || Math.abs(paint.getStrokeWidth() - newStrokePx) > 0.1f) {
                sizePx = newSizePx;
                paint.setStrokeWidth(newStrokePx);
                invalidateSelf();
                return true;
            }
            return false;
        }

        @Override
        public int getIntrinsicWidth() {
            return Math.round(sizePx);
        }

        @Override
        public int getIntrinsicHeight() {
            return Math.round(sizePx);
        }

        @Override
        public void draw(Canvas canvas) {
            Rect b = getBounds();
            if (b.isEmpty()) {
                return;
            }
            float cx = b.exactCenterX();
            float cy = b.exactCenterY();
            float s = Math.min(sizePx, Math.min(b.width(), b.height()));
            path.reset();
            path.moveTo(cx - s * 0.28f, cy + s * 0.02f);
            path.lineTo(cx - s * 0.06f, cy + s * 0.24f);
            path.lineTo(cx + s * 0.30f, cy - s * 0.18f);
            canvas.drawPath(path, paint);
        }

        @Override
        public void setAlpha(int alpha) {
            paint.setAlpha(alpha);
        }

        @Override
        public void setColorFilter(ColorFilter colorFilter) {
            paint.setColorFilter(colorFilter);
        }

        @Override
        @SuppressWarnings("deprecation")
        public int getOpacity() {
            return PixelFormat.TRANSLUCENT;
        }
    }

    /**
     * Zero-allocation Rambler 22dp-rounded pill background featuring the signature 4-color
     * Google/APDS aurora wave, dual drifting radial spotlights, twinkling motes during
     * {@link Mode#LISTENING}, and smooth feathered shimmer sweep during {@link Mode#PROCESSING}.
     */
    private static final class RamblerAuroraBackgroundView extends View {
        private static final int WAVE_SEGMENTS = 24;

        private final float maxCornerRadiusPx;
        private final float strokeWidthPx;
        private final float density;

        private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint auroraPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint crestPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint shimmerPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint spotPaint1 = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint spotPaint2 = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint motePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint borderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

        private final RectF pillRect = new RectF();
        private final RectF borderRect = new RectF();
        private final Path clipPath = new Path();
        private final Path wavePath = new Path();
        private final Path crestPath = new Path();
        private final Matrix shaderMatrix = new Matrix();

        private LinearGradient auroraGradient;
        private LinearGradient shimmerGradient;
        private RadialGradient spotGradient1;
        private RadialGradient spotGradient2;

        private Mode mode = Mode.LISTENING;
        private boolean dark = true;
        private float phase;
        private float audioLevel;

        RamblerAuroraBackgroundView(Context context, float maxCornerRadiusPx) {
            super(context);
            this.maxCornerRadiusPx = maxCornerRadiusPx;
            this.density = context.getResources().getDisplayMetrics().density;
            this.strokeWidthPx = Math.max(1f, density);

            fillPaint.setStyle(Paint.Style.FILL);
            auroraPaint.setStyle(Paint.Style.FILL);
            crestPaint.setStyle(Paint.Style.STROKE);
            crestPaint.setStrokeWidth(Math.max(1.2f, density * 1.5f));
            crestPaint.setStrokeCap(Paint.Cap.ROUND);
            shimmerPaint.setStyle(Paint.Style.FILL);
            spotPaint1.setStyle(Paint.Style.FILL);
            spotPaint2.setStyle(Paint.Style.FILL);
            motePaint.setStyle(Paint.Style.FILL);
            borderPaint.setStyle(Paint.Style.STROKE);
            borderPaint.setStrokeWidth(strokeWidthPx);

            // Unit-radius radial gradients reused via Matrix scale + translate in onDraw().
            spotGradient1 = new RadialGradient(
                    0f, 0f, 1f,
                    new int[] {0xFF4285F4, 0x809B72CB, 0x009B72CB},
                    new float[] {0f, 0.52f, 1f},
                    Shader.TileMode.CLAMP);
            spotGradient2 = new RadialGradient(
                    0f, 0f, 1f,
                    new int[] {0xFFD96570, 0x8034A853, 0x0034A853},
                    new float[] {0f, 0.55f, 1f},
                    Shader.TileMode.CLAMP);
            spotPaint1.setShader(spotGradient1);
            spotPaint2.setShader(spotGradient2);
        }

        void setTheme(int pillColor, int strokeColor, boolean dark) {
            this.dark = dark;
            fillPaint.setColor(pillColor | 0xFF000000);
            borderPaint.setColor(strokeColor);
            invalidate();
        }

        void setMode(Mode mode) {
            if (this.mode != mode) {
                this.mode = mode;
                invalidate();
            }
        }

        void updateFrame(float phase, float audioLevel) {
            this.phase = phase;
            this.audioLevel = clamp01(audioLevel);
            invalidate();
        }

        @Override
        protected void onSizeChanged(int w, int h, int oldw, int oldh) {
            super.onSizeChanged(w, h, oldw, oldh);
            if (w <= 0 || h <= 0) {
                return;
            }
            float radius = Math.min(maxCornerRadiusPx, Math.min(w, h) * 0.5f);
            pillRect.set(0f, 0f, w, h);
            float halfStroke = strokeWidthPx * 0.5f;
            borderRect.set(halfStroke, halfStroke, w - halfStroke, h - halfStroke);
            clipPath.reset();
            clipPath.addRoundRect(pillRect, radius, radius, Path.Direction.CW);

            auroraGradient = new LinearGradient(
                    0f, 0f, Math.max(1f, w * 1.35f), 0f,
                    AURORA_COLORS, AURORA_STOPS, Shader.TileMode.MIRROR);
            auroraPaint.setShader(auroraGradient);
            crestPaint.setShader(auroraGradient);

            shimmerGradient = new LinearGradient(
                    0f, 0f, Math.max(1f, w * 1.55f), 0f,
                    SHIMMER_COLORS, SHIMMER_STOPS, Shader.TileMode.CLAMP);
            shimmerPaint.setShader(shimmerGradient);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            int w = getWidth();
            int h = getHeight();
            if (w <= 0 || h <= 0) {
                return;
            }
            float radius = Math.min(maxCornerRadiusPx, Math.min(w, h) * 0.5f);
            float halfStroke = strokeWidthPx * 0.5f;

            canvas.drawRoundRect(pillRect, radius, radius, fillPaint);

            if (mode == Mode.LISTENING || mode == Mode.PROCESSING) {
                ViewParent parent = getParent();
                boolean parentClipsToOutline =
                        parent instanceof View && ((View) parent).getClipToOutline();
                if (parentClipsToOutline) {
                    if (mode == Mode.LISTENING) {
                        drawListeningAurora(canvas, w, h);
                    } else {
                        drawProcessingShimmer(canvas, w, h);
                    }
                } else {
                    int saveCount = canvas.save();
                    canvas.clipPath(clipPath);
                    if (mode == Mode.LISTENING) {
                        drawListeningAurora(canvas, w, h);
                    } else {
                        drawProcessingShimmer(canvas, w, h);
                    }
                    canvas.restoreToCount(saveCount);
                }
            }

            canvas.drawRoundRect(
                    borderRect,
                    Math.max(0f, radius - halfStroke),
                    Math.max(0f, radius - halfStroke),
                    borderPaint);
        }

        private void drawListeningAurora(Canvas canvas, int w, int h) {
            float energy = audioLevel;
            float breath = 0.5f + 0.5f * (float) Math.sin(phase * 1.4f);
            float amp = Math.min(1f, 0.22f + 0.10f * breath + 0.68f * energy);

            // Dual drifting radial glow spotlights hugging the bottom/sides.
            float s1Cx = w * (0.27f + 0.17f * (float) Math.sin(phase * 0.55f));
            float s1Cy = h * (0.90f - 0.18f * energy);
            float s1Rx = Math.max(1f, w * (0.34f + 0.10f * energy));
            float s1Ry = Math.max(1f, h * (0.76f + 0.26f * energy));
            shaderMatrix.setScale(s1Rx, s1Ry);
            shaderMatrix.postTranslate(s1Cx, s1Cy);
            spotGradient1.setLocalMatrix(shaderMatrix);
            spotPaint1.setAlpha(Math.round(255f * (dark ? 0.26f : 0.15f) * (0.55f + 0.45f * amp)));
            canvas.drawRect(pillRect, spotPaint1);

            float s2Cx = w * (0.73f + 0.17f * (float) Math.cos(phase * 0.48f));
            float s2Cy = h * (0.92f - 0.16f * energy);
            float s2Rx = Math.max(1f, w * (0.32f + 0.10f * energy));
            float s2Ry = Math.max(1f, h * (0.72f + 0.24f * energy));
            shaderMatrix.setScale(s2Rx, s2Ry);
            shaderMatrix.postTranslate(s2Cx, s2Cy);
            spotGradient2.setLocalMatrix(shaderMatrix);
            spotPaint2.setAlpha(Math.round(255f * (dark ? 0.24f : 0.14f) * (0.55f + 0.45f * amp)));
            canvas.drawRect(pillRect, spotPaint2);

            // Signature scrolling 4-color Aurora ribbon along the bottom edge.
            if (auroraGradient != null) {
                float tx = (phase * w * 0.42f) % (w * 2.7f);
                shaderMatrix.setTranslate(-tx, 0f);
                auroraGradient.setLocalMatrix(shaderMatrix);

                float baseRise = h * (0.14f + 0.08f * amp + 0.08f * energy);
                float waveAmp = h * (0.032f + 0.033f * energy + 0.010f * breath);
                buildWavePaths(w, h, baseRise, waveAmp, phase);

                auroraPaint.setAlpha(Math.round(255f * (dark ? 0.36f : 0.22f) * (0.55f + 0.45f * amp)));
                canvas.drawPath(wavePath, auroraPaint);

                crestPaint.setAlpha(Math.round(255f * (dark ? 0.62f : 0.36f) * (0.50f + 0.50f * amp)));
                canvas.drawPath(crestPath, crestPaint);
            }

            // Subtle twinkling light motes reacting softly to voice energy.
            float moteMaxAlpha = dark ? 0.45f : 0.28f;
            float moteMinAlpha = dark ? 0.14f : 0.08f;
            for (int i = 0; i < MOTE_COUNT; i++) {
                float twinkle = 0.5f + 0.5f * (float) Math.sin(phase * MOTE_SPEED[i] * 2.0f + MOTE_PHASE[i]);
                float x = w * MOTE_BASE_X[i] + (float) Math.cos(phase * 0.6f + MOTE_PHASE[i]) * density * 3f;
                float y = h * MOTE_BASE_Y[i] + (float) Math.sin(phase * 0.9f + MOTE_PHASE[i]) * density * 2.5f;
                float r = MOTE_RADIUS_DP[i] * density * (0.75f + 0.45f * energy + 0.20f * twinkle);
                float alpha = (moteMinAlpha + (moteMaxAlpha - moteMinAlpha) * twinkle) * (0.45f + 0.55f * energy);
                motePaint.setColor(MOTE_COLORS[i]);
                motePaint.setAlpha(Math.round(255f * clamp01(alpha)));
                canvas.drawCircle(x, y, r, motePaint);
            }
        }

        private void drawProcessingShimmer(Canvas canvas, int w, int h) {
            float breath = 0.5f + 0.5f * (float) Math.sin(phase * 1.15f);

            // Smooth horizontal feathered 4-color shimmer sweep.
            if (shimmerGradient != null) {
                float sweep = (phase * 0.52f) % 1.0f;
                float shimmerX = (-1.55f + sweep * 2.55f) * w;
                shaderMatrix.setTranslate(shimmerX, 0f);
                shimmerGradient.setLocalMatrix(shaderMatrix);
                shimmerPaint.setAlpha(Math.round(255f * (dark ? 0.28f : 0.18f)));
                canvas.drawRect(pillRect, shimmerPaint);
            }

            // Gentle calm aurora ribbon along bottom.
            if (auroraGradient != null) {
                float tx = (phase * w * 0.28f) % (w * 2.7f);
                shaderMatrix.setTranslate(-tx, 0f);
                auroraGradient.setLocalMatrix(shaderMatrix);

                float baseRise = h * (0.14f + 0.05f * breath);
                float waveAmp = h * (0.028f + 0.014f * breath);
                buildWavePaths(w, h, baseRise, waveAmp, phase * 0.7f);

                auroraPaint.setAlpha(Math.round(255f * (dark ? 0.26f : 0.16f)));
                canvas.drawPath(wavePath, auroraPaint);

                crestPaint.setAlpha(Math.round(255f * (dark ? 0.44f : 0.26f)));
                canvas.drawPath(crestPath, crestPaint);
            }
        }

        private void buildWavePaths(int w, int h, float baseRise, float waveAmp, float t) {
            wavePath.reset();
            crestPath.reset();
            float step = w / (float) WAVE_SEGMENTS;
            for (int i = 0; i <= WAVE_SEGMENTS; i++) {
                float x = i * step;
                float norm = i / (float) WAVE_SEGMENTS;
                // Dual-harmonic gentle envelope fading cleanly near left/right caps.
                float env = 0.55f + 0.45f * (float) Math.sin(norm * Math.PI);
                float yOffset = ((float) Math.sin(norm * 6.283185f * 1.4f + t * 2.1f) * 0.65f
                        + (float) Math.cos(norm * 6.283185f * 2.6f - t * 1.6f) * 0.35f) * waveAmp * env;
                float y = h - Math.max(density * 1.5f, baseRise * env + yOffset);
                if (i == 0) {
                    wavePath.moveTo(x, h);
                    wavePath.lineTo(x, y);
                    crestPath.moveTo(x, y);
                } else {
                    wavePath.lineTo(x, y);
                    crestPath.lineTo(x, y);
                }
            }
            wavePath.lineTo(w, h);
            wavePath.close();
        }
    }

    /**
     * Zero-allocation concentric pulse halo drawn behind the Rambler checkmark button
     * in {@link Mode#LISTENING}, combining a soft idle breath with RMS-driven expansion.
     */
    private static final class VoiceHaloView extends View {
        private final float density;
        private final Paint innerPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint outerPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF haloRect = new RectF();

        private float buttonW;
        private float buttonH;
        private float phase;
        private float audioLevel;

        VoiceHaloView(Context context) {
            super(context);
            this.density = context.getResources().getDisplayMetrics().density;
            innerPaint.setStyle(Paint.Style.FILL);
            outerPaint.setStyle(Paint.Style.STROKE);
            outerPaint.setStrokeWidth(Math.max(1f, density * 1.4f));
        }

        void setColor(int color) {
            innerPaint.setColor(color);
            outerPaint.setColor(color);
            invalidate();
        }

        void setButtonBounds(float widthPx, float heightPx) {
            if (Math.abs(buttonW - widthPx) > 0.5f || Math.abs(buttonH - heightPx) > 0.5f) {
                buttonW = widthPx;
                buttonH = heightPx;
                invalidate();
            }
        }

        void updateFrame(float phase, float audioLevel) {
            this.phase = phase;
            this.audioLevel = clamp01(audioLevel);
            invalidate();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            int w = getWidth();
            int h = getHeight();
            if (w <= 0 || h <= 0 || buttonW <= 0f || buttonH <= 0f) {
                return;
            }
            float cx = w * 0.5f;
            float cy = h * 0.5f;
            float halfW = buttonW * 0.5f;
            float halfH = buttonH * 0.5f;
            float breath = 0.5f + 0.5f * (float) Math.sin(phase * 1.7f);
            float energy = audioLevel;

            float strokeW = outerPaint.getStrokeWidth();
            float availH = Math.max(0f, (w - buttonW) * 0.5f - strokeW);
            float availV = Math.max(0f, (h - buttonH) * 0.5f - strokeW);
            float maxExpandH = Math.min(density * 4.0f, availH);
            float maxExpandV = Math.min(density * 2.5f, availV);
            if (maxExpandH <= 0.25f || maxExpandV <= 0.25f) {
                return;
            }

            // Inner soft glow halo bounded strictly inside pill/halo clearance.
            float innerT = clamp01(0.28f + 0.56f * energy + 0.16f * breath);
            float inHalfW = halfW + maxExpandH * 0.85f * innerT;
            float inHalfH = halfH + maxExpandV * 0.85f * innerT;
            haloRect.set(cx - inHalfW, cy - inHalfH, cx + inHalfW, cy + inHalfH);
            innerPaint.setAlpha(Math.round(255f * (0.16f + 0.26f * energy + 0.08f * breath)));
            canvas.drawRoundRect(haloRect, inHalfH, inHalfH, innerPaint);

            // Outer concentric echo ring radiating smoothly within available bounds.
            float cycle = (phase * 0.62f) % 1f;
            float outerScale = cycle * (0.45f + 0.55f * energy);
            float outHalfW = halfW + maxExpandH * outerScale;
            float outHalfH = halfH + maxExpandV * outerScale;
            haloRect.set(cx - outHalfW, cy - outHalfH, cx + outHalfW, cy + outHalfH);
            float outerAlpha = (1f - cycle) * (0.18f + 0.34f * energy);
            outerPaint.setAlpha(Math.round(255f * clamp01(outerAlpha)));
            canvas.drawRoundRect(haloRect, outHalfH, outHalfH, outerPaint);
        }
    }

    /** Zero-allocation 3-dot wave breathing indicator shown during {@link Mode#PROCESSING}. */
    private static final class ProcessingDotsView extends View {
        private final float density;
        private final Paint dotPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private float dotRadiusPx;
        private float phase;

        ProcessingDotsView(Context context) {
            super(context);
            this.density = context.getResources().getDisplayMetrics().density;
            this.dotRadiusPx = density * 3.0f;
            dotPaint.setStyle(Paint.Style.FILL);
        }

        void setColor(int color) {
            dotPaint.setColor(color);
            invalidate();
        }

        void setDotRadius(float radiusPx) {
            if (Math.abs(dotRadiusPx - radiusPx) > 0.2f) {
                dotRadiusPx = radiusPx;
                invalidate();
            }
        }

        void updateFrame(float phase) {
            this.phase = phase;
            invalidate();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            int w = getWidth();
            int h = getHeight();
            if (w <= 0 || h <= 0) {
                return;
            }
            float cx = w * 0.5f;
            float cy = h * 0.5f;
            float spacing = dotRadiusPx * 2.9f;
            float bounce = density * 2.0f;

            for (int i = -1; i <= 1; i++) {
                float t = 0.5f + 0.5f * (float) Math.sin(phase * 3.4f - (i + 1) * 0.9f);
                float r = dotRadiusPx * (0.72f + 0.36f * t);
                float y = cy + (0.5f - t) * bounce;
                dotPaint.setAlpha(Math.round(255f * (0.40f + 0.60f * t)));
                canvas.drawCircle(cx + i * spacing, y, r, dotPaint);
            }
        }
    }
}
