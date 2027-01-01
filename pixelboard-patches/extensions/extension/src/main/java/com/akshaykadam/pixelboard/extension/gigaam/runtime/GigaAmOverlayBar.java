package com.akshaykadam.pixelboard.extension.gigaam.runtime;

import android.animation.ObjectAnimator;
import android.animation.ValueAnimator;
import android.app.Dialog;
import android.content.Context;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.inputmethodservice.InputMethodService;
import android.os.Looper;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.view.Window;
import android.view.animation.AccelerateDecelerateInterpolator;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.RelativeLayout;
import android.widget.TextView;

import com.akshaykadam.pixelboard.extension.R;
import com.akshaykadam.pixelboard.extension.keyboard.KeyboardThemeColors;
import com.akshaykadam.pixelboard.extension.settings.GboardSettingsText;

import java.lang.ref.WeakReference;

/**
 * Compact Rambler-style listening bar anchored over Gboard's header strip so the full
 * QWERTY keyboard stays visible underneath. Must be called strictly on the Main thread.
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
    }

    private static final String HEADER_HOLDER_ID_NAME = "keyboard_header_view_holder";
    private static final String BASE_AREA_TAG = ".keyboard-base-area";
    private static final int FALLBACK_DARK_BG = 0xFF1F2225;
    private static final int FALLBACK_LIGHT_BG = 0xFFF1F3F4;
    private static final int RECORDING_DOT_COLOR = 0xFFEA4335;
    private static final int STOP_BUTTON_COLOR = 0xFFEA4335;
    private static final int SETUP_BUTTON_DARK_COLOR = 0xFF8AB4F8;
    private static final int SETUP_BUTTON_LIGHT_COLOR = 0xFF1A73E8;
    private static final long PULSE_DURATION_MS = 650L;
    private static final int DEFAULT_BAR_HEIGHT_DP = 48;
    private static final int MIN_BAR_HEIGHT_DP = 40;

    private WeakReference<View> rootRef = new WeakReference<>(null);
    private FrameLayout containerView;
    private View dotView;
    private TextView statusView;
    private TextView setupButton;
    private TextView stopButton;
    private TextView cancelButton;
    private ObjectAnimator dotAnimator;
    private ActionListener actionListener;
    private boolean showing;

    public boolean isShowing() {
        return showing;
    }

    public boolean show(InputMethodService service, Mode mode, ActionListener listener) {
        if (Looper.myLooper() != Looper.getMainLooper() || service == null || mode == null) {
            return false;
        }
        Dialog dialog = service.getWindow();
        Window window = dialog != null ? dialog.getWindow() : null;
        View decorView = window != null ? window.peekDecorView() : null;
        if (decorView == null) {
            return false;
        }

        this.actionListener = listener;
        boolean canReuse = containerView != null
                && containerView.getParent() != null
                && containerView.isAttachedToWindow()
                && rootRef.get() == decorView;

        if (!canReuse) {
            dismissInternal(false);
            AnchorTarget target = resolveAnchor(service, decorView);
            if (target == null) {
                return false;
            }
            buildViews(service, decorView, target.host);
            target.host.addView(containerView, target.layoutParams);
            rootRef = new WeakReference<>(decorView);
        } else {
            containerView.bringToFront();
        }

        applyTheme(service, decorView);
        applyMode(service, mode);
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
        stopDotPulse();
        if (containerView != null) {
            ViewParent parent = containerView.getParent();
            if (parent instanceof ViewGroup) {
                ((ViewGroup) parent).removeView(containerView);
            }
        }
        containerView = null;
        dotView = null;
        statusView = null;
        setupButton = null;
        stopButton = null;
        cancelButton = null;
        rootRef = new WeakReference<>(null);
        showing = false;
        if (clearListener) {
            actionListener = null;
        }
    }

    private void buildViews(Context context, View decorView, ViewGroup host) {
        FrameLayout outer = new FrameLayout(context);
        outer.setClickable(true);
        outer.setFocusable(false);
        outer.setFocusableInTouchMode(false);
        outer.setElevation(dp(decorView, 8));

        LinearLayout pill = new LinearLayout(context);
        pill.setOrientation(LinearLayout.HORIZONTAL);
        pill.setGravity(Gravity.CENTER_VERTICAL);
        pill.setPadding(dp(context, 12), dp(context, 4), dp(context, 8), dp(context, 4));
        pill.setMinimumHeight(dp(context, MIN_BAR_HEIGHT_DP - 4));

        FrameLayout.LayoutParams pillParams = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER_VERTICAL);
        int hMargin = dp(context, 8);
        int vMargin = dp(context, 4);
        pillParams.setMargins(hMargin, vMargin, hMargin, vMargin);
        outer.addView(pill, pillParams);

        View dot = new View(context);
        int dotSize = dp(context, 10);
        LinearLayout.LayoutParams dotParams = new LinearLayout.LayoutParams(dotSize, dotSize);
        dotParams.setMarginEnd(dp(context, 8));
        GradientDrawable dotDrawable = new GradientDrawable();
        dotDrawable.setShape(GradientDrawable.OVAL);
        dotDrawable.setColor(RECORDING_DOT_COLOR);
        dot.setBackground(dotDrawable);
        pill.addView(dot, dotParams);

        TextView status = new TextView(context);
        status.setSingleLine(true);
        status.setEllipsize(TextUtils.TruncateAt.END);
        status.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
        status.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        status.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        status.setTextAlignment(View.TEXT_ALIGNMENT_VIEW_START);
        LinearLayout.LayoutParams statusParams = new LinearLayout.LayoutParams(
                0,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                1f);
        statusParams.setMarginEnd(dp(context, 8));
        pill.addView(status, statusParams);

        TextView setup = createPillButton(context);
        setup.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                ActionListener listener = actionListener;
                if (listener != null) {
                    listener.onSetupClicked();
                }
            }
        });
        LinearLayout.LayoutParams setupParams = buttonLayoutParams(context, 6);
        pill.addView(setup, setupParams);

        TextView stop = createPillButton(context);
        stop.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                ActionListener listener = actionListener;
                if (listener != null) {
                    listener.onStopClicked();
                }
            }
        });
        LinearLayout.LayoutParams stopParams = buttonLayoutParams(context, 6);
        pill.addView(stop, stopParams);

        TextView cancel = createPillButton(context);
        cancel.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                ActionListener listener = actionListener;
                if (listener != null) {
                    listener.onCancelClicked();
                }
            }
        });
        LinearLayout.LayoutParams cancelParams = buttonLayoutParams(context, 0);
        pill.addView(cancel, cancelParams);

        containerView = outer;
        dotView = dot;
        statusView = status;
        setupButton = setup;
        stopButton = stop;
        cancelButton = cancel;

        // Avoid touching host's focus or accessibility tree unnecessarily.
        if (host.getImportantForAccessibility() == View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS) {
            outer.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
        }
    }

    private void applyTheme(Context context, View decorView) {
        if (containerView == null || statusView == null) {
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
        boolean dark = KeyboardThemeColors.isDark(keyboardBg);
        int foreground = KeyboardThemeColors.extractForegroundColor(decorView);
        int pillColor = KeyboardThemeColors.deriveSurfaceColor(
                keyboardBg, foreground, dark ? 0.14f : 0.08f);
        int textCandidate = foreground != 0
                ? foreground
                : (dark ? 0xFFF1F3F4 : 0xFF1F1F1F);
        int textColor = KeyboardThemeColors.ensureContrastingIcon(pillColor, textCandidate);
        int strokeColor = KeyboardThemeColors.blendColors(pillColor, textColor, 0.14f);

        containerView.setBackgroundColor(keyboardBg);

        View pill = containerView.getChildAt(0);
        GradientDrawable pillBg = new GradientDrawable();
        pillBg.setShape(GradientDrawable.RECTANGLE);
        pillBg.setCornerRadius(dp(context, 20));
        pillBg.setColor(pillColor);
        pillBg.setStroke(Math.max(1, dp(context, 1)), strokeColor);
        pill.setBackground(pillBg);

        statusView.setTextColor(textColor);

        int setupBgColor = dark ? SETUP_BUTTON_DARK_COLOR : SETUP_BUTTON_LIGHT_COLOR;
        int setupTextColor = KeyboardThemeColors.ensureContrastingIcon(setupBgColor, 0);
        styleButton(context, setupButton, setupBgColor, setupTextColor, 0);

        int stopTextColor = KeyboardThemeColors.ensureContrastingIcon(STOP_BUTTON_COLOR, Color.WHITE);
        styleButton(context, stopButton, STOP_BUTTON_COLOR, stopTextColor, 0);

        int cancelBgColor = KeyboardThemeColors.blendColors(pillColor, textColor, 0.12f);
        styleButton(context, cancelButton, cancelBgColor, textColor, strokeColor);
    }

    private void applyMode(Context context, Mode mode) {
        String stopText = GboardSettingsText.get(context, R.string.gboard_patches_gigaam_overlay_stop);
        String cancelText = GboardSettingsText.get(context, R.string.gboard_patches_gigaam_overlay_cancel);
        String setupText = GboardSettingsText.get(context, R.string.gboard_patches_gigaam_overlay_setup);

        stopButton.setText(stopText);
        stopButton.setContentDescription(stopText);
        cancelButton.setText(cancelText);
        cancelButton.setContentDescription(cancelText);
        setupButton.setText(setupText);
        setupButton.setContentDescription(setupText);

        stopDotPulse();

        String statusText;
        switch (mode) {
            case LISTENING:
                statusText = GboardSettingsText.get(
                        context, R.string.gboard_patches_gigaam_overlay_listening);
                dotView.setVisibility(View.VISIBLE);
                dotView.setAlpha(1.0f);
                startDotPulse();
                stopButton.setVisibility(View.VISIBLE);
                setupButton.setVisibility(View.GONE);
                break;
            case PROCESSING:
                statusText = GboardSettingsText.get(
                        context, R.string.gboard_patches_gigaam_overlay_processing);
                dotView.setVisibility(View.VISIBLE);
                dotView.setAlpha(0.5f);
                stopButton.setVisibility(View.GONE);
                setupButton.setVisibility(View.GONE);
                break;
            case MODEL_MISSING:
                statusText = GboardSettingsText.get(
                        context, R.string.gboard_patches_gigaam_overlay_model_missing);
                dotView.setVisibility(View.GONE);
                stopButton.setVisibility(View.GONE);
                setupButton.setVisibility(View.VISIBLE);
                break;
            case NO_PERMISSION:
                statusText = GboardSettingsText.get(
                        context, R.string.gboard_patches_gigaam_overlay_no_permission);
                dotView.setVisibility(View.GONE);
                stopButton.setVisibility(View.GONE);
                setupButton.setVisibility(View.VISIBLE);
                break;
            case ERROR:
            default:
                statusText = GboardSettingsText.get(
                        context, R.string.gboard_patches_gigaam_overlay_error);
                dotView.setVisibility(View.GONE);
                stopButton.setVisibility(View.GONE);
                setupButton.setVisibility(View.GONE);
                break;
        }
        statusView.setText(statusText);
        cancelButton.setVisibility(View.VISIBLE);
    }

    private void startDotPulse() {
        if (dotView == null) {
            return;
        }
        ObjectAnimator animator = ObjectAnimator.ofFloat(dotView, View.ALPHA, 1.0f, 0.25f);
        animator.setDuration(PULSE_DURATION_MS);
        animator.setRepeatCount(ValueAnimator.INFINITE);
        animator.setRepeatMode(ValueAnimator.REVERSE);
        animator.setInterpolator(new AccelerateDecelerateInterpolator());
        animator.start();
        dotAnimator = animator;
    }

    private void stopDotPulse() {
        if (dotAnimator != null) {
            dotAnimator.cancel();
            dotAnimator.removeAllListeners();
            dotAnimator = null;
        }
    }

    private static TextView createPillButton(Context context) {
        TextView button = new TextView(context);
        button.setSingleLine(true);
        button.setGravity(Gravity.CENTER);
        button.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        button.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        button.setPadding(dp(context, 12), 0, dp(context, 12), 0);
        button.setMinHeight(dp(context, 30));
        button.setClickable(true);
        button.setFocusable(false);
        return button;
    }

    private static LinearLayout.LayoutParams buttonLayoutParams(Context context, int marginEndDp) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                dp(context, 30));
        if (marginEndDp > 0) {
            params.setMarginEnd(dp(context, marginEndDp));
        }
        return params;
    }

    private static void styleButton(
            Context context,
            TextView button,
            int fillColor,
            int textColor,
            int strokeColor) {
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.RECTANGLE);
        bg.setCornerRadius(dp(context, 15));
        bg.setColor(fillColor);
        if (strokeColor != 0) {
            bg.setStroke(Math.max(1, dp(context, 1)), strokeColor);
        }
        button.setBackground(bg);
        button.setTextColor(textColor);
    }

    private static AnchorTarget resolveAnchor(InputMethodService service, View decorView) {
        int defaultHeight = dp(service, DEFAULT_BAR_HEIGHT_DP);
        int minHeight = dp(service, MIN_BAR_HEIGHT_DP);

        View headerHolder = findHeaderHolder(service, decorView);
        boolean headerReady = headerHolder != null
                && headerHolder.getVisibility() == View.VISIBLE
                && headerHolder.isShown()
                && headerHolder.getHeight() > 0;
        if (headerReady && headerHolder instanceof FrameLayout) {
            int height = headerHolder.getHeight() >= minHeight
                    ? ViewGroup.LayoutParams.MATCH_PARENT
                    : defaultHeight;
            FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    height,
                    Gravity.TOP | Gravity.FILL_HORIZONTAL);
            return new AnchorTarget((ViewGroup) headerHolder, params);
        }
        if (headerReady && headerHolder instanceof RelativeLayout) {
            int height = headerHolder.getHeight() >= minHeight
                    ? ViewGroup.LayoutParams.MATCH_PARENT
                    : defaultHeight;
            RelativeLayout.LayoutParams params = new RelativeLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    height);
            params.addRule(RelativeLayout.ALIGN_PARENT_TOP);
            return new AnchorTarget((ViewGroup) headerHolder, params);
        }

        if (decorView instanceof FrameLayout && headerReady) {
            int height = Math.max(headerHolder.getHeight(), defaultHeight);
            int topOffset = relativeTopInDecor(headerHolder, decorView);
            if (topOffset > 0) {
                FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        height,
                        Gravity.TOP | Gravity.FILL_HORIZONTAL);
                params.topMargin = topOffset;
                return new AnchorTarget((ViewGroup) decorView, params);
            }
        }

        View baseArea = findKeyboardBaseArea(decorView);
        if (baseArea instanceof FrameLayout && baseArea.isShown() && baseArea.getHeight() > 0) {
            FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    defaultHeight,
                    Gravity.TOP | Gravity.FILL_HORIZONTAL);
            return new AnchorTarget((ViewGroup) baseArea, params);
        }
        if (decorView instanceof FrameLayout && baseArea != null && baseArea.isShown()) {
            int topOffset = relativeTopInDecor(baseArea, decorView);
            if (topOffset > 0) {
                FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        defaultHeight,
                        Gravity.TOP | Gravity.FILL_HORIZONTAL);
                params.topMargin = topOffset;
                return new AnchorTarget((ViewGroup) decorView, params);
            }
        }

        if (decorView instanceof FrameLayout) {
            View inputArea = decorView.findViewById(android.R.id.inputArea);
            int topOffset = inputArea != null ? relativeTopInDecor(inputArea, decorView) : 0;
            FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    defaultHeight,
                    topOffset > 0 ? Gravity.TOP | Gravity.FILL_HORIZONTAL : Gravity.BOTTOM | Gravity.FILL_HORIZONTAL);
            if (topOffset > 0) {
                params.topMargin = topOffset;
            }
            return new AnchorTarget((ViewGroup) decorView, params);
        }

        if (decorView instanceof ViewGroup) {
            return new AnchorTarget(
                    (ViewGroup) decorView,
                    new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, defaultHeight));
        }
        return null;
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
            // Fall through to tag/decor fallback.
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

    private static int relativeTopInDecor(View target, View decorView) {
        int[] targetLoc = new int[2];
        int[] decorLoc = new int[2];
        target.getLocationInWindow(targetLoc);
        decorView.getLocationInWindow(decorLoc);
        return targetLoc[1] - decorLoc[1];
    }

    private static int dp(View view, int value) {
        return dp(view.getContext(), value);
    }

    private static int dp(Context context, int value) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP,
                value,
                context.getResources().getDisplayMetrics()));
    }

    private static final class AnchorTarget {
        final ViewGroup host;
        final ViewGroup.LayoutParams layoutParams;

        AnchorTarget(ViewGroup host, ViewGroup.LayoutParams layoutParams) {
            this.host = host;
            this.layoutParams = layoutParams;
        }
    }
}
