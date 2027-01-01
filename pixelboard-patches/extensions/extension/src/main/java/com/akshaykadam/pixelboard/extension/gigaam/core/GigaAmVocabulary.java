package com.akshaykadam.pixelboard.extension.gigaam.core;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Immutable GigaAM v4 RNN-T vocabulary mapping contiguous token indices {@code 0..size-1}
 * (preserving {@code lastIndex}, e.g. {@code Ь} at index {@code 1023}) to text pieces.
 *
 * <p>For GigaAM v4 RNN-T, {@code blankId} defaults to {@code size} ({@code 1024}),
 * and negative padding ({@code -1}) or out-of-range IDs are ignored by {@link #renderRnnt}.
 */
public final class GigaAmVocabulary {
    public static final String WORD_SEPARATOR = "\u2581";
    public static final String BLANK_TOKEN = "<blk>";
    public static final String UNK_TOKEN = "<unk>";
    public static final int DEFAULT_RNNT_BLANK_ID = 1024;

    private final List<String> tokens;
    private final int blankId;

    public GigaAmVocabulary(List<String> tokens) {
        this(tokens, tokens == null ? -1 : tokens.size());
    }

    public GigaAmVocabulary(List<String> tokens, int blankId) {
        if (tokens == null || tokens.isEmpty()) {
            throw new IllegalArgumentException("Vocabulary must not be empty");
        }
        if (blankId < 0) {
            throw new IllegalArgumentException("blankId must be non-negative: " + blankId);
        }
        this.tokens = Collections.unmodifiableList(new ArrayList<String>(tokens));
        this.blankId = blankId;
    }

    public int size() {
        return tokens.size();
    }

    public int getLastIndex() {
        return tokens.size() - 1;
    }

    public int getBlankId() {
        return blankId;
    }

    public String tokenAt(int tokenId) {
        return tokens.get(tokenId);
    }

    /**
     * Renders RNN-T token IDs while preserving {@code lastIndex} (e.g. {@code Ь} at 1023),
     * skipping {@code blankId}, {@code <unk>}, {@code <blk>}, negative padding, and out-of-range IDs.
     */
    public String renderRnnt(int[] tokenIds) {
        if (tokenIds == null || tokenIds.length == 0) {
            return "";
        }
        StringBuilder builder = new StringBuilder();
        int count = tokens.size();
        for (int tokenId : tokenIds) {
            if (tokenId < 0 || tokenId >= count || tokenId == blankId) {
                continue;
            }
            String token = tokens.get(tokenId);
            if (isSpecialToken(token)) {
                continue;
            }
            builder.append(token);
        }
        return builder.toString().replace(WORD_SEPARATOR, " ").trim();
    }

    /**
     * List overload of {@link #renderRnnt(int[])}.
     */
    public String renderRnnt(List<Integer> tokenIds) {
        if (tokenIds == null || tokenIds.isEmpty()) {
            return "";
        }
        StringBuilder builder = new StringBuilder();
        int count = tokens.size();
        for (Integer boxed : tokenIds) {
            if (boxed == null) {
                continue;
            }
            int tokenId = boxed.intValue();
            if (tokenId < 0 || tokenId >= count || tokenId == blankId) {
                continue;
            }
            String token = tokens.get(tokenId);
            if (isSpecialToken(token)) {
                continue;
            }
            builder.append(token);
        }
        return builder.toString().replace(WORD_SEPARATOR, " ").trim();
    }

    /**
     * Greedy CTC collapse: collapses consecutive identical frame token IDs (updating
     * {@code prevTokenId} on every frame including blanks), then skips {@code blankId},
     * out-of-range IDs, {@code <unk>}, and {@code <blk>}.
     */
    public String renderCtc(int[] frameTokenIds) {
        if (frameTokenIds == null || frameTokenIds.length == 0) {
            return "";
        }
        StringBuilder builder = new StringBuilder();
        int count = tokens.size();
        int prevTokenId = Integer.MIN_VALUE;
        for (int tokenId : frameTokenIds) {
            if (tokenId == prevTokenId) {
                continue;
            }
            prevTokenId = tokenId;
            if (tokenId < 0 || tokenId >= count || tokenId == blankId) {
                continue;
            }
            String token = tokens.get(tokenId);
            if (isSpecialToken(token)) {
                continue;
            }
            builder.append(token);
        }
        return builder.toString().replace(WORD_SEPARATOR, " ").trim();
    }

    private static boolean isSpecialToken(String token) {
        return UNK_TOKEN.equals(token) || BLANK_TOKEN.equals(token);
    }

    public static GigaAmVocabulary parse(String content) {
        if (content == null) {
            throw new IllegalArgumentException("Vocabulary content must not be null");
        }
        try (BufferedReader reader = new BufferedReader(new StringReader(content))) {
            return parseReader(reader);
        } catch (IOException unexpected) {
            throw new IllegalStateException("Unexpected IOException reading String", unexpected);
        }
    }

    public static GigaAmVocabulary fromFile(File file) throws IOException {
        if (file == null) {
            throw new IllegalArgumentException("Vocabulary file must not be null");
        }
        try (InputStream stream = new FileInputStream(file)) {
            return fromInputStream(stream);
        }
    }

    public static GigaAmVocabulary fromInputStream(InputStream inputStream) throws IOException {
        if (inputStream == null) {
            throw new IllegalArgumentException("Vocabulary stream must not be null");
        }
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(inputStream, StandardCharsets.UTF_8)
        )) {
            return parseReader(reader);
        }
    }

    private static GigaAmVocabulary parseReader(BufferedReader reader) throws IOException {
        List<String> parsed = new ArrayList<String>();
        int detectedBlankId = -1;
        String rawLine;
        while ((rawLine = reader.readLine()) != null) {
            String line = stripTrailingCr(rawLine);
            if (isBlank(line)) {
                continue;
            }
            int expectedIndex = parsed.size();
            String token = parseEntry(line, expectedIndex);
            if (BLANK_TOKEN.equals(token) && detectedBlankId < 0) {
                detectedBlankId = expectedIndex;
            }
            parsed.add(token);
        }
        int blankId = detectedBlankId >= 0 ? detectedBlankId : parsed.size();
        return new GigaAmVocabulary(parsed, blankId);
    }

    private static String parseEntry(String line, int expectedIndex) {
        int separator = line.lastIndexOf(' ');
        if (separator <= 0) {
            throw new IllegalArgumentException(
                    "Invalid vocabulary entry at position " + expectedIndex
                            + ": missing token/index separator"
            );
        }
        String indexText = line.substring(separator + 1);
        Integer parsedIndex = parseStrictInt(indexText);
        if (parsedIndex == null) {
            throw new IllegalArgumentException(
                    "Invalid vocabulary entry at position " + expectedIndex
                            + ": index is not an integer"
            );
        }
        if (parsedIndex.intValue() != expectedIndex) {
            throw new IllegalArgumentException(
                    "Vocabulary index mismatch at position " + expectedIndex
                            + ": declared " + parsedIndex
            );
        }
        return line.substring(0, separator);
    }

    private static Integer parseStrictInt(String text) {
        if (text.isEmpty()) {
            return null;
        }
        try {
            return Integer.valueOf(Integer.parseInt(text, 10));
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private static String stripTrailingCr(String value) {
        if (!value.isEmpty() && value.charAt(value.length() - 1) == '\r') {
            return value.substring(0, value.length() - 1);
        }
        return value;
    }

    private static boolean isBlank(String value) {
        for (int i = 0; i < value.length(); i++) {
            if (!Character.isWhitespace(value.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    @Override
    public String toString() {
        return "GigaAmVocabulary(size=" + tokens.size() + ", blankId=" + blankId + ")";
    }
}
