package com.akshaykadam.pixelboard.extension.gigaam;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import com.akshaykadam.pixelboard.extension.keyboard.KeyboardThemeColors;

import org.junit.Test;

public class GigaAmThemeContrastTest {

    @Test
    public void ensureContrastingTextRejectsDimCandidateOnDarkBluePill() {
        int pillFill = 0xFF19224D;
        int dimCandidate = 0xFF69729D;

        assertTrue(KeyboardThemeColors.contrastRatio(pillFill, dimCandidate)
                < KeyboardThemeColors.MIN_TEXT_CONTRAST);

        int resolved = KeyboardThemeColors.ensureContrastingText(pillFill, dimCandidate);
        assertEquals(0xFFFFFFFF, resolved);
        assertTrue(KeyboardThemeColors.contrastRatio(pillFill, resolved) >= 14.0);
    }

    @Test
    public void ensureContrastingTextReturnsDarkInkOnLightThemes() {
        int whiteFill = 0xFFFFFFFF;
        int lightGrayFill = 0xFFF1F3F4;

        int onWhite = KeyboardThemeColors.ensureContrastingText(whiteFill, 0xFFAAAAAA);
        assertEquals(0xFF1F1F1F, onWhite);
        assertTrue(KeyboardThemeColors.contrastRatio(whiteFill, onWhite) >= 14.0);

        int onLightGray = KeyboardThemeColors.ensureContrastingText(lightGrayFill, 0);
        assertEquals(0xFF1F1F1F, onLightGray);
        assertTrue(KeyboardThemeColors.contrastRatio(lightGrayFill, onLightGray) >= 14.0);
    }

    @Test
    public void ensureContrastingTextMeetsWcagAaAcrossMidLuminanceGrays() {
        int[] midGrays = {
            0xFF757575, 0xFF767676, 0xFF777777, 0xFF7D7D7D,
            0xFF808080, 0xFF838383, 0xFF858585, 0xFF868686,
        };
        for (int gray : midGrays) {
            int resolvedNoCandidate = KeyboardThemeColors.ensureContrastingText(gray, 0);
            double ratioNoCandidate = KeyboardThemeColors.contrastRatio(gray, resolvedNoCandidate);
            assertTrue(
                    "Expected >= 4.5:1 on 0x" + Integer.toHexString(gray)
                            + " but got " + ratioNoCandidate + " for 0x"
                            + Integer.toHexString(resolvedNoCandidate),
                    ratioNoCandidate >= KeyboardThemeColors.MIN_TEXT_CONTRAST);

            int resolvedSameCandidate = KeyboardThemeColors.ensureContrastingText(gray, gray);
            double ratioSameCandidate = KeyboardThemeColors.contrastRatio(gray, resolvedSameCandidate);
            assertTrue(
                    "Expected >= 4.5:1 on 0x" + Integer.toHexString(gray)
                            + " with same candidate, got " + ratioSameCandidate,
                    ratioSameCandidate >= KeyboardThemeColors.MIN_TEXT_CONTRAST);
        }
    }

    @Test
    public void ensureContrastingTextKeepsHighContrastCandidate() {
        int pillFill = 0xFF19224D;
        int goodCandidate = 0xFFDEE9FF;

        assertTrue(KeyboardThemeColors.contrastRatio(pillFill, goodCandidate)
                >= KeyboardThemeColors.MIN_TEXT_CONTRAST);
        assertEquals(goodCandidate, KeyboardThemeColors.ensureContrastingText(pillFill, goodCandidate));
    }

    @Test
    public void ensureContrastingTextNormalizesTranslucentFillAndCandidate() {
        int translucentFill = 0x8019224D;
        int translucentGoodCandidate = 0x80DEE9FF;
        int dimCandidate = 0xFF69729D;

        int resolvedGood = KeyboardThemeColors.ensureContrastingText(
                translucentFill, translucentGoodCandidate);
        assertEquals(0xFFDEE9FF, resolvedGood);
        assertEquals(0xFF, (resolvedGood >>> 24) & 0xFF);
        assertTrue(KeyboardThemeColors.contrastRatio(translucentFill | 0xFF000000, resolvedGood)
                >= KeyboardThemeColors.MIN_TEXT_CONTRAST);

        int resolvedDim = KeyboardThemeColors.ensureContrastingText(
                translucentFill, dimCandidate);
        assertEquals(0xFFFFFFFF, resolvedDim);
        assertEquals(0xFF, (resolvedDim >>> 24) & 0xFF);
        assertTrue(KeyboardThemeColors.contrastRatio(translucentFill | 0xFF000000, resolvedDim)
                >= 14.0);

        int resolvedNoCandidate = KeyboardThemeColors.ensureContrastingText(translucentFill, 0);
        assertEquals(0xFFFFFFFF, resolvedNoCandidate);
        assertEquals(0xFF, (resolvedNoCandidate >>> 24) & 0xFF);
    }
}
