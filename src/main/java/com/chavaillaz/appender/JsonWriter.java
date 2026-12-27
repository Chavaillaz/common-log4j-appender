package com.chavaillaz.appender;

import java.lang.reflect.Array;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import org.apache.logging.log4j.Logger;
import org.apache.logging.log4j.status.StatusLogger;
import org.jspecify.annotations.Nullable;

/**
 * Writes the documents {@link DeadLetterListener} hands over as JSON, without any dependency: see its class
 * documentation for what is supported, and for how a value that cannot be written is replaced, so that no value
 * leaves a line a parser cannot read. {@link DocumentSizeEstimator} approximates the size of what it writes.
 */
final class JsonWriter {

    /**
     * The status logger of Log4j2 rather than an application logger, which would feed these diagnostics back
     * into the appender they are about (see {@link com.chavaillaz.appender.internal.Batcher}).
     */
    private static final Logger log = StatusLogger.getLogger();

    /**
     * The grammar of a JSON number (RFC 8259), telling a {@link Number} rendering as one apart from
     * {@link Double#NaN}, an infinity, or a custom subclass rendering as something else.
     */
    private static final Pattern JSON_NUMBER = Pattern.compile("-?(0|[1-9]\\d*)(\\.\\d+)?([eE][-+]?\\d+)?");

    /**
     * Maximum nesting depth written before a value is replaced by {@link #TRUNCATED_MARKER}, so that a
     * structure nested too deep does not recurse until the stack runs out. The depth
     * {@link DocumentSizeEstimator} stops measuring at, though the wrapped document starts one level deeper.
     */
    private static final int MAX_DEPTH = 16;

    /**
     * Written in place of a value nested deeper than {@link #MAX_DEPTH}, so that a truncated document says so.
     */
    private static final String TRUNCATED_MARKER = "<truncated: maximum nesting depth of " + MAX_DEPTH + " reached>";

    /**
     * Written in place of a value {@link #writeNested(StringBuilder, Object, int, Runnable)} does not write again.
     */
    private static final String REPEATED_MARKER = "<truncated: repeats an earlier part of the document>";

    /**
     * The nesting depth of the values holding others that are being written, or that were written with one of the
     * markers above in them.
     */
    private final Map<Object, Integer> writtenDepths = new IdentityHashMap<>();

    /**
     * How many markers were written so far.
     */
    private int markers;

    private JsonWriter() {
        // One per document, for toJson() alone
    }

    /**
     * Serializes the given value as a JSON string (see the class documentation for what is supported).
     *
     * @param value The value to serialize
     * @return The JSON representation of the value
     */
    static String toJson(Object value) {
        StringBuilder builder = new StringBuilder();
        new JsonWriter().writeJson(builder, value, 0);
        return builder.toString();
    }

    /**
     * Lists the elements of an array, primitive ones boxed, so that it is measured and written as the JSON
     * array a serializer turns it into, rather than as the identity hash {@link String#valueOf(Object)}
     * renders it as.
     *
     * @param array The array, of objects or of primitives
     * @return Its elements, in order
     */
    static List<?> elementsOf(Object array) {
        if (array instanceof Object[] objects) {
            return Arrays.asList(objects);
        }
        int length = Array.getLength(array);
        List<Object> elements = new ArrayList<>(length);
        for (int i = 0; i < length; i++) {
            elements.add(Array.get(array, i));
        }
        return elements;
    }

    /**
     * Writes the given value, or a string naming why it could not be written in its place: rendering runs
     * application code (a {@code toString()}, the iteration of a custom collection), and one value failing must
     * not cost the rest of its document.
     *
     * @param builder The builder to append to
     * @param value   The value to write
     * @param depth   The nesting depth this value sits at
     */
    private void writeJson(StringBuilder builder, @Nullable Object value, int depth) {
        if (depth > MAX_DEPTH) {
            // Cut rather than followed, a document nested too deep recursing until the stack runs out
            markers++;
            writeJsonString(builder, TRUNCATED_MARKER);
            return;
        }
        int start = builder.length();
        try {
            switch (value) {
                case null -> builder.append("null");
                case Boolean bool -> builder.append(bool);
                case Number number -> writeJsonNumber(builder, number);
                case Map<?, ?> map -> writeNested(builder, map, depth, () -> writeJsonObject(builder, map, depth));
                case Collection<?> collection ->
                        writeNested(builder, collection, depth, () -> writeJsonArray(builder, collection, depth));
                case Object array when array.getClass().isArray() ->
                        writeNested(builder, array, depth, () -> writeJsonArray(builder, elementsOf(array), depth));
                default -> writeJsonString(builder, String.valueOf(value));
            }
        } catch (Throwable e) {
            // Throwable, a value whose own toString() recurses overflowing the stack whatever MAX_DEPTH says.
            // Only the class name is used, the toString() of this exception being application code too
            builder.setLength(start);
            String failure = e.getClass().getName();
            log.warn("Unable to render a value of a dropped document as JSON ({}), saving a placeholder in its place", failure);
            writeJsonString(builder, "<unrenderable: " + failure + ">");
        }
    }

    /**
     * Writes a value holding others, unless it is being written already, or was with a marker in it, where it is nested
     * no deeper: following every reference between values holding each other, down to {@link #MAX_DEPTH}, would write a
     * text growing with a power of their number. Any other is written in full wherever the document holds it. What was
     * written of a collection that then failed counts too, although its text is gone: writing it again would bring that
     * growth back.
     *
     * @param builder The builder to append to
     * @param value   The value to write, told apart from others by identity
     * @param depth   The nesting depth this value sits at
     * @param writing Writes it
     */
    private void writeNested(StringBuilder builder, Object value, int depth, Runnable writing) {
        Integer writtenDepth = writtenDepths.get(value);
        if (writtenDepth != null && writtenDepth <= depth) {
            markers++;
            writeJsonString(builder, REPEATED_MARKER);
            return;
        }
        // Again if it was nested deeper, where more of it may have been cut
        writtenDepths.put(value, depth);
        int markersBefore = markers;
        try {
            writing.run();
        } finally {
            if (markers == markersBefore) {
                writtenDepths.remove(value);
            }
        }
    }

    /**
     * Writes the given number as a JSON number, or as a JSON string when its rendering is not one JSON
     * accepts: {@link Double#NaN} and the infinities render as bare words, and a custom {@link Number} as
     * anything, either of which would leave a line no parser can read.
     *
     * @param builder The builder to append to
     * @param number  The number to write
     */
    private static void writeJsonNumber(StringBuilder builder, Number number) {
        String rendered = String.valueOf(number);
        if (JSON_NUMBER.matcher(rendered).matches()) {
            builder.append(rendered);
        } else {
            writeJsonString(builder, rendered);
        }
    }

    private void writeJsonObject(StringBuilder builder, Map<?, ?> map, int depth) {
        builder.append('{');
        boolean first = true;
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            if (!first) {
                builder.append(',');
            }
            first = false;
            writeJsonString(builder, String.valueOf(entry.getKey()));
            builder.append(':');
            writeJson(builder, entry.getValue(), depth + 1);
        }
        builder.append('}');
    }

    private void writeJsonArray(StringBuilder builder, Collection<?> elements, int depth) {
        builder.append('[');
        boolean first = true;
        for (Object element : elements) {
            if (!first) {
                builder.append(',');
            }
            first = false;
            writeJson(builder, element, depth + 1);
        }
        builder.append(']');
    }

    /**
     * Writes the given string as a JSON string literal, escaping the quote, the backslash and the control
     * characters.
     * <p>
     * Half of a surrogate pair without its other half is escaped too, as JSON allows for any code unit: it is
     * not a character, and UTF-8, having no encoding for it, would write a question mark in its place.
     *
     * @param builder The builder to append to
     * @param value   The string to write
     */
    private static void writeJsonString(StringBuilder builder, String value) {
        builder.append('"');
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"' -> builder.append("\\\"");
                case '\\' -> builder.append("\\\\");
                case '\n' -> builder.append("\\n");
                case '\r' -> builder.append("\\r");
                case '\t' -> builder.append("\\t");
                default -> {
                    if (c < 0x20 || isLoneSurrogate(value, i)) {
                        builder.append(String.format("\\u%04x", (int) c));
                    } else {
                        builder.append(c);
                    }
                }
            }
        }
        builder.append('"');
    }

    /**
     * Whether the character at the given index is half of a surrogate pair whose other half is missing.
     *
     * @param value The string to inspect
     * @param index The index of the character to check
     * @return {@code true} if it is a surrogate not paired with a neighbor
     */
    private static boolean isLoneSurrogate(String value, int index) {
        char c = value.charAt(index);
        if (Character.isHighSurrogate(c)) {
            return index + 1 == value.length() || !Character.isLowSurrogate(value.charAt(index + 1));
        }
        if (Character.isLowSurrogate(c)) {
            return index == 0 || !Character.isHighSurrogate(value.charAt(index - 1));
        }
        return false;
    }

}
