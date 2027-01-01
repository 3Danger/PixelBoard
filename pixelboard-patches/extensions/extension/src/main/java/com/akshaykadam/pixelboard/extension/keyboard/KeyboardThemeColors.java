/**
 * PixelBoard - Gboard Enhancement Mod
 *
 * Maintained and customized by Akshay Kadam (@Akshayykadam)
 * Repository: https://github.com/Akshayykadam/PixelBoard
 * Licensed under the GNU General Public License v3.0 (GPLv3)
 */
package com.akshaykadam.pixelboard.extension.keyboard;

import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.TextView;

/**
 * Extracts active colors from Gboard's live keyboard view hierarchy so
 * mod-drawn surfaces (sunburst buttons, clipboard pills, clear popup) follow
 * the user's selected keyboard theme rather than the phone's system theme.
 */
public final class KeyboardThemeColors {
    private static final int SAMPLE_SIZE = 24;
    private static final int MIN_OPAQUE_ALPHA = 180;
    private static final int MIN_TRANSLUCENT_ALPHA = 90;
    private static final double MIN_ICON_CONTRAST = 2.4;
    public static final double MIN_TEXT_CONTRAST = 4.5;

    private static final ThreadLocal<SampleSurface> SAMPLE_SURFACE =
            new ThreadLocal<SampleSurface>() {
                @Override
                protected SampleSurface initialValue() {
                    Bitmap bitmap = Bitmap.createBitmap(
                            SAMPLE_SIZE, SAMPLE_SIZE, Bitmap.Config.ARGB_8888);
                    return new SampleSurface(bitmap, new Canvas(bitmap));
                }
            };

    private static final class SampleSurface {
        final Bitmap bitmap;
        final Canvas canvas;

        SampleSurface(Bitmap bitmap, Canvas canvas) {
            this.bitmap = bitmap;
            this.canvas = canvas;
        }
    }

    /** Marker implemented by PixelBoard's own drawables so sampling skips them. */
    public interface ModOwnedDrawable {
    }

    private KeyboardThemeColors() {
    }

    /**
     * Extracts the active keyboard background color from {@code root} (for
     * example {@code .keyboard-background}), or {@code 0} if unavailable.
     */
    public static int extractKeyboardBackgroundColor(View root) {
        if (root == null) {
            return 0;
        }
        View taggedBg = findShownViewByTag(root, ".keyboard-background");
        if (taggedBg != null) {
            int c = sampleDrawableColor(taggedBg.getBackground(), 0);
            if (alpha(c) >= MIN_OPAQUE_ALPHA) {
                return opaque(c);
            }
            if (taggedBg instanceof ImageView) {
                int imgC = sampleDrawableColor(((ImageView) taggedBg).getDrawable(), 0);
                if (alpha(imgC) >= MIN_OPAQUE_ALPHA) {
                    return opaque(imgC);
                }
            }
        }
        return findFirstOpaqueContainerBackground(root);
    }

    private static int findFirstOpaqueContainerBackground(View view) {
        if (view == null || view.getVisibility() != View.VISIBLE) {
            return 0;
        }
        String className = view.getClass().getName();
        if (className.endsWith(".SoftKeyView")) {
            return 0;
        }
        int bg = sampleDrawableColor(view.getBackground(), 0);
        if (alpha(bg) >= MIN_OPAQUE_ALPHA) {
            return opaque(bg);
        }
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                int childBg = findFirstOpaqueContainerBackground(group.getChildAt(i));
                if (childBg != 0) {
                    return childBg;
                }
            }
        }
        return 0;
    }

    /**
     * Extracts the visual keycap fill color of a key view (and its non-icon
     * container children), compositing translucent fills over {@code backdropColor}.
     */
    public static int extractKeyFillColor(View key, int backdropColor) {
        if (key == null || key.getVisibility() != View.VISIBLE) {
            return 0;
        }
        int own = sampleDrawableColor(key.getBackground(), backdropColor);
        if (alpha(own) >= MIN_TRANSLUCENT_ALPHA) {
            return opaque(composite(own, backdropColor));
        }
        if (key instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) key;
            for (int i = 0; i < group.getChildCount(); i++) {
                View child = group.getChildAt(i);
                if (child.getVisibility() != View.VISIBLE
                        || child instanceof TextView) {
                    continue;
                }
                if (child instanceof ImageView) {
                    continue;
                }
                int nested = extractKeyFillColor(child, backdropColor);
                if (nested != 0) {
                    return nested;
                }
            }
        }
        return 0;
    }

    /**
     * Extracts the foreground icon or label color from {@code key} or one of
     * its visible children, or {@code 0} if none could be determined.
     */
    public static int extractForegroundColor(View key) {
        if (key == null || key.getVisibility() != View.VISIBLE) {
            return 0;
        }
        if (key instanceof ImageView) {
            ImageView icon = (ImageView) key;
            if (icon.getDrawable() instanceof ModOwnedDrawable) {
                return 0;
            }
            ColorStateList tint = icon.getImageTintList();
            if (tint != null) {
                int c = tint.getColorForState(icon.getDrawableState(), tint.getDefaultColor());
                if (alpha(c) >= 120) {
                    return opaque(c);
                }
            }
            int drawn = sampleDrawableColor(icon.getDrawable(), 0);
            if (alpha(drawn) >= 120) {
                return opaque(drawn);
            }
            return 0;
        }
        if (key instanceof TextView) {
            int textColor = ((TextView) key).getCurrentTextColor();
            return alpha(textColor) >= 120 ? opaque(textColor) : 0;
        }
        if (key instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) key;
            for (int i = 0; i < group.getChildCount(); i++) {
                int c = extractForegroundColor(group.getChildAt(i));
                if (c != 0) {
                    return c;
                }
            }
        }
        return 0;
    }

    /**
     * Extracts the primary high-contrast foreground color from visible
     * {@code SoftKeyView} descendants inside {@code headerHolder}, falling back
     * to primary {@link TextView} labels inside {@code bodyRoot} (skipping tiny
     * hint sublabels). Never blind-scans the full decor view.
     */
    public static int extractHeaderPrimaryForeground(View headerHolder, View bodyRoot, int backdropColor) {
        int opaqueBackdrop = backdropColor != 0 ? opaque(backdropColor) : 0;
        int bestColor = 0;
        double bestContrast = -1.0;

        if (headerHolder != null) {
            int[] headerBest = new int[] {0};
            double[] headerBestContrast = new double[] {-1.0};
            collectHeaderForeground(headerHolder, opaqueBackdrop, headerBest, headerBestContrast);
            if (headerBest[0] != 0) {
                if (opaqueBackdrop == 0 || headerBestContrast[0] >= MIN_TEXT_CONTRAST) {
                    return headerBest[0];
                }
                bestColor = headerBest[0];
                bestContrast = headerBestContrast[0];
            }
        }

        if (bodyRoot != null) {
            int[] bodyBest = new int[] {bestColor};
            double[] bodyBestContrast = new double[] {bestContrast};
            collectBodyPrimaryTextForeground(bodyRoot, opaqueBackdrop, bodyBest, bodyBestContrast);
            bestColor = bodyBest[0];
        }

        return bestColor;
    }

    private static void collectHeaderForeground(
            View view, int opaqueBackdrop, int[] bestColor, double[] bestContrast) {
        if (view == null || view.getVisibility() != View.VISIBLE
                || view.getAlpha() <= 0.05f || hasModOwnedDrawable(view)) {
            return;
        }
        if (view.getClass().getName().endsWith(".SoftKeyView")) {
            if (view.getWidth() <= 0 || view.getHeight() <= 0) {
                return;
            }
            int candidate = extractForegroundColor(view);
            if (candidate != 0) {
                if (opaqueBackdrop == 0) {
                    if (bestColor[0] == 0) {
                        bestColor[0] = candidate;
                    }
                    return;
                }
                double ratio = contrastRatio(opaqueBackdrop, candidate);
                if (ratio > bestContrast[0]) {
                    bestContrast[0] = ratio;
                    bestColor[0] = candidate;
                }
            }
            return;
        }
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                collectHeaderForeground(group.getChildAt(i), opaqueBackdrop, bestColor, bestContrast);
                if (opaqueBackdrop == 0 && bestColor[0] != 0) {
                    return;
                }
            }
        }
    }

    private static void collectBodyPrimaryTextForeground(
            View view, int opaqueBackdrop, int[] bestColor, double[] bestContrast) {
        if (view == null || view.getVisibility() != View.VISIBLE
                || view.getAlpha() <= 0.05f || hasModOwnedDrawable(view)) {
            return;
        }
        if (view.getClass().getName().endsWith(".SoftKeyView")) {
            if (view.getWidth() <= 0 || view.getHeight() <= 0) {
                return;
            }
            float maxPrimarySize = findMaxPrimaryLabelTextSize(view);
            if (maxPrimarySize <= 0f) {
                return;
            }
            collectPrimaryTextLabels(view, maxPrimarySize, opaqueBackdrop, bestColor, bestContrast);
            return;
        }
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                collectBodyPrimaryTextForeground(
                        group.getChildAt(i), opaqueBackdrop, bestColor, bestContrast);
                if (opaqueBackdrop == 0 && bestColor[0] != 0) {
                    return;
                }
            }
        }
    }

    private static float findMaxPrimaryLabelTextSize(View view) {
        if (view == null || view.getVisibility() != View.VISIBLE || hasModOwnedDrawable(view)) {
            return 0f;
        }
        if (view instanceof TextView) {
            TextView tv = (TextView) view;
            return isPrimaryLabelCandidate(tv) ? tv.getTextSize() : 0f;
        }
        float maxSize = 0f;
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                float childSize = findMaxPrimaryLabelTextSize(group.getChildAt(i));
                if (childSize > maxSize) {
                    maxSize = childSize;
                }
            }
        }
        return maxSize;
    }

    private static void collectPrimaryTextLabels(
            View view, float maxPrimarySize, int opaqueBackdrop, int[] bestColor, double[] bestContrast) {
        if (view == null || view.getVisibility() != View.VISIBLE || hasModOwnedDrawable(view)) {
            return;
        }
        if (view instanceof TextView) {
            TextView tv = (TextView) view;
            if (!isPrimaryLabelCandidate(tv) || tv.getTextSize() < maxPrimarySize - 0.5f) {
                return;
            }
            int textColor = tv.getCurrentTextColor();
            if (alpha(textColor) < 120) {
                return;
            }
            int candidate = opaque(textColor);
            if (opaqueBackdrop == 0) {
                if (bestColor[0] == 0) {
                    bestColor[0] = candidate;
                }
                return;
            }
            double ratio = contrastRatio(opaqueBackdrop, candidate);
            if (ratio > bestContrast[0]) {
                bestContrast[0] = ratio;
                bestColor[0] = candidate;
            }
            return;
        }
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                collectPrimaryTextLabels(
                        group.getChildAt(i), maxPrimarySize, opaqueBackdrop, bestColor, bestContrast);
                if (opaqueBackdrop == 0 && bestColor[0] != 0) {
                    return;
                }
            }
        }
    }

    private static boolean isPrimaryLabelCandidate(TextView tv) {
        CharSequence text = tv.getText();
        if (text == null || text.length() == 0) {
            return false;
        }
        float density = 1f;
        try {
            if (tv.getResources() != null && tv.getResources().getDisplayMetrics() != null) {
                density = Math.max(1f, tv.getResources().getDisplayMetrics().density);
            }
        } catch (Throwable ignored) {
        }
        float sizeDp = tv.getTextSize() / density;
        if (sizeDp < 11f) {
            return false;
        }
        if (text.length() == 1) {
            char ch = text.charAt(0);
            if (ch >= '0' && ch <= '9') {
                return false;
            }
        }
        return true;
    }

    private static boolean hasModOwnedDrawable(View view) {
        if (view.getBackground() instanceof ModOwnedDrawable) {
            return true;
        }
        return view instanceof ImageView
                && ((ImageView) view).getDrawable() instanceof ModOwnedDrawable;
    }

    /**
     * Finds the visible {@code key_pos_ime_action} key under {@code root} and
     * returns its composited fill color, or {@code 0} if not found / transparent.
     */
    public static int extractActionAccentColor(View root, int backdropColor) {
        if (root == null) {
            return 0;
        }
        View actionKey = null;
        try {
            android.content.res.Resources res = root.getResources();
            String pkg = root.getContext() != null ? root.getContext().getPackageName() : null;
            if (res != null && pkg != null) {
                int id = res.getIdentifier("key_pos_ime_action", "id", pkg);
                if (id != 0) {
                    View candidate = root.findViewById(id);
                    if (candidate != null
                            && candidate.getVisibility() == View.VISIBLE
                            && (!root.isShown() || candidate.isShown())) {
                        actionKey = candidate;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        if (actionKey == null) {
            actionKey = findShownViewByEntryName(root, "key_pos_ime_action");
        }
        return actionKey != null ? extractKeyFillColor(actionKey, backdropColor) : 0;
    }

    private static View findShownViewByEntryName(View view, String entryName) {
        if (view == null || view.getVisibility() != View.VISIBLE) {
            return null;
        }
        int id = view.getId();
        if (id != View.NO_ID && (id >>> 24) != 0x01) {
            try {
                if (entryName.equals(view.getResources().getResourceEntryName(id))) {
                    return view;
                }
            } catch (Throwable ignored) {
            }
        }
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                View found = findShownViewByEntryName(group.getChildAt(i), entryName);
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }

    /**
     * Samples the dominant fill color at the center of {@code drawable} without
     * leaving mutated bounds behind. Returns {@code 0} for transparent or
     * PixelBoard-owned drawables.
     */
    public static int sampleDrawableColor(Drawable drawable, int backdropColor) {
        if (drawable == null || drawable instanceof ModOwnedDrawable) {
            return 0;
        }
        if (drawable instanceof ColorDrawable) {
            int c = ((ColorDrawable) drawable).getColor();
            if (alpha(c) < MIN_TRANSLUCENT_ALPHA) {
                return 0;
            }
            return composite(c, backdropColor);
        }
        Rect prevBounds = new Rect(drawable.getBounds());
        try {
            SampleSurface surface = SAMPLE_SURFACE.get();
            surface.bitmap.eraseColor(Color.TRANSPARENT);
            drawable.setBounds(0, 0, SAMPLE_SIZE, SAMPLE_SIZE);
            drawable.draw(surface.canvas);

            int center = surface.bitmap.getPixel(SAMPLE_SIZE / 2, SAMPLE_SIZE / 2);
            int pixel = alpha(center) >= MIN_TRANSLUCENT_ALPHA
                    ? center
                    : pickBestSample(surface.bitmap);
            if (alpha(pixel) < MIN_TRANSLUCENT_ALPHA) {
                return 0;
            }
            return composite(pixel, backdropColor);
        } catch (Throwable ignored) {
            return 0;
        } finally {
            try {
                drawable.setBounds(prevBounds);
            } catch (Throwable ignored) {
            }
        }
    }

    private static int pickBestSample(Bitmap bitmap) {
        int[] coords = {
                SAMPLE_SIZE / 3, SAMPLE_SIZE / 2,
                (SAMPLE_SIZE * 2) / 3, SAMPLE_SIZE / 2,
                SAMPLE_SIZE / 2, SAMPLE_SIZE / 3,
                SAMPLE_SIZE / 2, (SAMPLE_SIZE * 2) / 3,
        };
        int best = 0;
        int bestAlpha = 0;
        for (int i = 0; i < coords.length; i += 2) {
            int pixel = bitmap.getPixel(coords[i], coords[i + 1]);
            int pixelAlpha = alpha(pixel);
            if (pixelAlpha > bestAlpha) {
                bestAlpha = pixelAlpha;
                best = pixel;
            }
        }
        return best;
    }

    /** Blends {@code fromColor} toward {@code toColor} by {@code ratio} in [0, 1]. */
    public static int blendColors(int fromColor, int toColor, float ratio) {
        float t = Math.max(0f, Math.min(1f, ratio));
        float inv = 1f - t;
        int a = Math.round(alpha(fromColor) * inv + alpha(toColor) * t);
        int r = Math.round(red(fromColor) * inv + red(toColor) * t);
        int g = Math.round(green(fromColor) * inv + green(toColor) * t);
        int b = Math.round(blue(fromColor) * inv + blue(toColor) * t);
        return argb(a, r, g, b);
    }

    /**
     * Derives an elevated surface/pill color in the same hue as {@code keyboardBg}
     * by subtly shifting it toward {@code accentOrIconColor}.
     */
    public static int deriveSurfaceColor(int keyboardBg, int accentOrIconColor, float ratio) {
        int bgOpaque = opaque(keyboardBg);
        int fgOpaque = accentOrIconColor != 0
                ? opaque(accentOrIconColor)
                : (isDark(bgOpaque) ? 0xFFFFFFFF : 0xFF1F1F1F);
        return opaque(blendColors(bgOpaque, fgOpaque, ratio));
    }

    /**
     * Derives a floating menu card surface matching the active keyboard theme:
     * lifted slightly on dark/colored keyboards and kept crisp bright on light ones.
     */
    public static int deriveMenuCardColor(int keyboardBg, int iconColor) {
        int bgOpaque = opaque(keyboardBg);
        if (!isDark(bgOpaque)) {
            return opaque(blendColors(bgOpaque, 0xFFFFFFFF, 0.60f));
        }
        return deriveSurfaceColor(bgOpaque, iconColor, 0.10f);
    }

    /**
     * Ensures {@code candidateIcon} is clearly legible over {@code fillColor},
     * falling back to dark ink or crisp white when contrast is too low.
     */
    public static int ensureContrastingIcon(int fillColor, int candidateIcon) {
        int opaqueFill = opaque(fillColor);
        if (candidateIcon != 0) {
            int opaqueIcon = opaque(candidateIcon);
            if (contrastRatio(opaqueFill, opaqueIcon) >= MIN_ICON_CONTRAST) {
                return opaqueIcon;
            }
        }
        int darkInk = 0xFF1F1F1F;
        int lightInk = 0xFFFFFFFF;
        return contrastRatio(opaqueFill, darkInk) >= contrastRatio(opaqueFill, lightInk)
                ? darkInk
                : lightInk;
    }

    /**
     * Ensures {@code candidateText} achieves WCAG AA contrast ({@value #MIN_TEXT_CONTRAST}:1)
     * over {@code fillColor}, falling back to {@code #1F1F1F}/{@code #FFFFFF} and then pure
     * {@code #000000}/{@code #FFFFFF} across the mid-luminance band.
     */
    public static int ensureContrastingText(int fillColor, int candidateText) {
        int opaqueFill = opaque(fillColor);
        if (candidateText != 0) {
            int opaqueCandidate = opaque(candidateText);
            if (contrastRatio(opaqueFill, opaqueCandidate) >= MIN_TEXT_CONTRAST) {
                return opaqueCandidate;
            }
        }
        int darkInk = 0xFF1F1F1F;
        int lightInk = 0xFFFFFFFF;
        double darkContrast = contrastRatio(opaqueFill, darkInk);
        double lightContrast = contrastRatio(opaqueFill, lightInk);
        int preferredInk = darkContrast >= lightContrast ? darkInk : lightInk;
        if (Math.max(darkContrast, lightContrast) >= MIN_TEXT_CONTRAST) {
            return preferredInk;
        }
        int pureBlack = 0xFF000000;
        return contrastRatio(opaqueFill, pureBlack) >= lightContrast
                ? pureBlack
                : lightInk;
    }

    public static double contrastRatio(int colorA, int colorB) {
        double lumA = relativeLuminance(colorA);
        double lumB = relativeLuminance(colorB);
        double lighter = Math.max(lumA, lumB);
        double darker = Math.min(lumA, lumB);
        return (lighter + 0.05) / (darker + 0.05);
    }

    public static int colorDistance(int colorA, int colorB) {
        int dr = red(colorA) - red(colorB);
        int dg = green(colorA) - green(colorB);
        int db = blue(colorA) - blue(colorB);
        return (int) Math.sqrt(dr * dr + dg * dg + db * db);
    }

    public static boolean isDark(int color) {
        return relativeLuminance(color) < 0.40;
    }

    private static double relativeLuminance(int color) {
        double r = linearize(red(color) / 255.0);
        double g = linearize(green(color) / 255.0);
        double b = linearize(blue(color) / 255.0);
        return 0.2126 * r + 0.7152 * g + 0.0722 * b;
    }

    private static double linearize(double channel) {
        return channel <= 0.04045
                ? channel / 12.92
                : Math.pow((channel + 0.055) / 1.055, 2.4);
    }

    private static int composite(int foreground, int background) {
        int fgAlpha = alpha(foreground);
        if (fgAlpha >= 250 || background == 0) {
            return foreground;
        }
        float a = fgAlpha / 255f;
        float inv = 1f - a;
        int r = Math.round(red(foreground) * a + red(background) * inv);
        int g = Math.round(green(foreground) * a + green(background) * inv);
        int b = Math.round(blue(foreground) * a + blue(background) * inv);
        return argb(255, r, g, b);
    }

    private static int opaque(int color) {
        return color | 0xFF000000;
    }

    private static int alpha(int color) {
        return (color >>> 24) & 0xFF;
    }

    private static int red(int color) {
        return (color >>> 16) & 0xFF;
    }

    private static int green(int color) {
        return (color >>> 8) & 0xFF;
    }

    private static int blue(int color) {
        return color & 0xFF;
    }

    private static int argb(int a, int r, int g, int b) {
        return ((a & 0xFF) << 24) | ((r & 0xFF) << 16) | ((g & 0xFF) << 8) | (b & 0xFF);
    }

    private static View findShownViewByTag(View view, String tag) {
        if (view.getVisibility() != View.VISIBLE) {
            return null;
        }
        if (tag.equals(view.getTag())) {
            return view;
        }
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                View found = findShownViewByTag(group.getChildAt(i), tag);
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }
}
