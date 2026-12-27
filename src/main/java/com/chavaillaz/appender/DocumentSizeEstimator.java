package com.chavaillaz.appender;

import java.util.Collection;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.function.LongSupplier;

import org.jspecify.annotations.Nullable;

/**
 * Approximates how many bytes a document takes on the wire, so that the delivery pipeline can bound what it
 * holds and what it puts in one request by size (see {@link DeliveryOptions#maxPendingBytes()} and
 * {@link DeliveryOptions#maxRequestBytes()}).
 * <p>
 * It approximates the size of a compact UTF-8 JSON rendering of the document, the right order of magnitude for
 * any JSON transport, where serializing every document to measure it would cost more than the limits save. A
 * transport knowing its own encoding overrides
 * {@link com.chavaillaz.appender.log4j.AbstractBatchLogDelivery#estimateDocumentSize(Map)} instead.
 * <p>
 * {@code null}, {@link Boolean}, {@link Number}, {@link Map}, {@link Collection} and array values count as their
 * JSON counterpart, the latter three recursively, and anything else as a JSON string of its
 * {@link String#valueOf(Object)} rendering, as {@link DeadLetterListener} writes them. Escaping is not
 * counted, and nesting is followed to a bounded depth, past which a value counts as zero. A value the document
 * holds several times is counted each time, as zero within itself, but measured again only where it is nested less, so
 * that the time taken grows with the number of values, however they refer to each other.
 */
public final class DocumentSizeEstimator {

    /**
     * Bytes added by the braces surrounding a JSON object, or the brackets surrounding an array.
     */
    private static final int CONTAINER_OVERHEAD = 2;

    /**
     * Bytes added around each entry of a JSON object: the two quotes around the key, the colon separating it
     * from its value, and the comma separating the entry from the next one.
     */
    private static final int ENTRY_OVERHEAD = 4;

    /**
     * Bytes added after each element of a JSON array: the comma separating it from the next one.
     */
    private static final int ELEMENT_OVERHEAD = 1;

    /**
     * Bytes added by the two quotes surrounding a JSON string.
     */
    private static final int STRING_OVERHEAD = 2;

    /**
     * Bytes taken by a JSON {@code null}.
     */
    private static final int NULL_LENGTH = 4;

    /**
     * Maximum nesting depth followed before a value stops being counted, so that a structure nested too deep
     * does not recurse until the stack runs out. Far deeper than any log document has reason to be.
     */
    private static final int MAX_DEPTH = 16;

    /**
     * The most the values a value holds count for together, 2 GiB, so that the total cannot overflow however many
     * times they are held.
     */
    private static final long MAX_NESTED_SIZE = Integer.MAX_VALUE;

    /**
     * The size of each value holding others met in the document. Created for the first one, most documents having none.
     */
    private @Nullable Map<Object, NestedSize> nestedSizes;

    private DocumentSizeEstimator() {
        // One per document, for estimate() alone
    }

    /**
     * Estimates the encoded size of the given document.
     *
     * @param document The document to measure, or {@code null}
     * @return The estimated size in bytes, never negative
     */
    public static long estimate(@Nullable Map<String, Object> document) {
        return document == null ? 0 : new DocumentSizeEstimator().estimateObject(document, 0);
    }

    /**
     * Estimates the encoded size of a single value, of whatever type.
     *
     * @param value The value to measure
     * @param depth The nesting depth this value sits at
     * @return The estimated size in bytes
     */
    private long estimateValue(@Nullable Object value, int depth) {
        if (depth > MAX_DEPTH) {
            return 0;
        }
        return switch (value) {
            case null -> NULL_LENGTH;
            case Boolean bool -> bool ? 4 : 5;
            case Number number -> String.valueOf(number).length();
            case CharSequence text -> utf8Length(text) + STRING_OVERHEAD;
            case Map<?, ?> map -> estimateNested(map, depth, () -> estimateObject(map, depth));
            case Collection<?> collection -> estimateNested(collection, depth, () -> estimateArray(collection, depth));
            case Object array when array.getClass().isArray() ->
                    estimateNested(array, depth, () -> estimateArray(JsonWriter.elementsOf(array), depth));
            default -> utf8Length(String.valueOf(value)) + STRING_OVERHEAD;
        };
    }

    /**
     * Estimates the encoded size of a value holding others, unless it was met already where it is nested no deeper:
     * following every reference between values holding each other, down to {@link #MAX_DEPTH}, would take a time
     * growing with a power of their number.
     *
     * @param value    The value to measure, told apart from others by identity
     * @param depth    The nesting depth this value sits at
     * @param estimate Estimates its size
     * @return The estimated size in bytes, {@code 0} while it is being measured
     */
    private long estimateNested(Object value, int depth, LongSupplier estimate) {
        if (nestedSizes == null) {
            nestedSizes = new IdentityHashMap<>();
        }
        NestedSize known = nestedSizes.get(value);
        if (known != null && known.depth() <= depth) {
            return known.bytes();
        }
        nestedSizes.put(value, new NestedSize(depth, 0));
        long bytes = Math.min(estimate.getAsLong(), MAX_NESTED_SIZE);
        nestedSizes.put(value, new NestedSize(depth, bytes));
        return bytes;
    }

    /**
     * Estimates the encoded size of a JSON object.
     *
     * @param map   The entries of the object
     * @param depth The nesting depth this object sits at
     * @return The estimated size in bytes
     */
    private long estimateObject(Map<?, ?> map, int depth) {
        long size = CONTAINER_OVERHEAD;
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            size += utf8Length(String.valueOf(entry.getKey())) + ENTRY_OVERHEAD;
            size += estimateValue(entry.getValue(), depth + 1);
        }
        return size;
    }

    /**
     * Estimates the encoded size of a JSON array.
     *
     * @param elements The elements of the array
     * @param depth    The nesting depth this array sits at
     * @return The estimated size in bytes
     */
    private long estimateArray(Collection<?> elements, int depth) {
        long size = CONTAINER_OVERHEAD;
        for (Object element : elements) {
            size += estimateValue(element, depth + 1) + ELEMENT_OVERHEAD;
        }
        return size;
    }

    /**
     * Counts how many bytes the given text takes once encoded as UTF-8, without allocating the encoded form.
     *
     * @param value The text to measure
     * @return The number of bytes its UTF-8 encoding would take
     */
    static long utf8Length(CharSequence value) {
        long length = 0;
        for (int i = 0; i < value.length(); i++) {
            char character = value.charAt(i);
            if (character < 0x80) {
                length += 1;
            } else if (character < 0x800) {
                length += 2;
            } else if (Character.isHighSurrogate(character) && i + 1 < value.length()
                    && Character.isLowSurrogate(value.charAt(i + 1))) {
                // A valid surrogate pair is one code point encoded as four bytes, not two characters of
                // three bytes each, so the low half is consumed here rather than counted on its own.
                length += 4;
                i++;
            } else {
                length += 3;
            }
        }
        return length;
    }

    /**
     * The size of a value holding others.
     *
     * @param depth The nesting depth it was measured at, the parts nested too deep from there being left out
     * @param bytes The estimated size in bytes, {@code 0} while it is being measured
     */
    private record NestedSize(int depth, long bytes) {

    }

}
