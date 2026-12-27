package com.chavaillaz.appender.internal;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.Predicate;
import java.util.function.ToLongFunction;

import org.jspecify.annotations.Nullable;

/**
 * The elements a transport rejected while it accepted others of the same request, which a {@link Batcher} sets aside
 * until the delay of each is over: the transport answering, nothing else has to wait for it. Not thread-safe: the
 * batcher guards it with the same lock as its {@link PendingBatch}.
 * <p>
 * They are kept in the order they were rejected, both trims discarding from the front, those waiting for the longest
 * first.
 *
 * @param <T> The type of element
 */
final class RejectedElements<T> {

    /**
     * An element set aside.
     *
     * @param element        The element
     * @param streak         The number of consecutive failed attempts it has so far
     * @param bytes          Its estimated size in bytes, measured once
     * @param notBeforeNanos The {@link System#nanoTime()} reading before which it is not sent again
     * @param <T>            The type of element
     */
    private record Rejected<T>(T element, int streak, long bytes, long notBeforeNanos) {

    }

    /**
     * Measures one element, never throwing nor returning a size outside {@code [0, 2 GiB]}, so that no total
     * overflows.
     */
    private final ToLongFunction<T> sizeOf;

    /**
     * The elements set aside, those waiting for the longest first.
     */
    private final ArrayDeque<Rejected<T>> elements = new ArrayDeque<>();

    /**
     * Estimated total size of the elements.
     */
    private long bytes;

    /**
     * Creates the holder, with no element set aside.
     *
     * @param sizeOf Measures one element, never throwing nor returning a size outside {@code [0, 2 GiB]}
     */
    RejectedElements(ToLongFunction<T> sizeOf) {
        this.sizeOf = sizeOf;
    }

    /**
     * The number of elements set aside.
     *
     * @return The number of elements
     */
    int size() {
        return elements.size();
    }

    /**
     * Whether no element is set aside.
     *
     * @return {@code true} if there is none
     */
    boolean isEmpty() {
        return elements.isEmpty();
    }

    /**
     * The estimated size of the elements set aside.
     *
     * @return The estimated size in bytes, never negative
     */
    long bytes() {
        return bytes;
    }

    /**
     * Sets the elements of a chunk aside behind the others, with their failure streaks.
     *
     * @param chunk          The elements rejected
     * @param notBeforeNanos The {@link System#nanoTime()} reading before which they are not sent again
     */
    void append(Chunk<T> chunk, long notBeforeNanos) {
        rejected(chunk, notBeforeNanos).forEach(elements::addLast);
    }

    /**
     * Puts the elements of a chunk taken out but never sent back in front of the others, in their order and with
     * their failure streaks.
     *
     * @param chunk          The chunk to put back
     * @param notBeforeNanos The {@link System#nanoTime()} reading before which they are not sent again
     */
    void prepend(Chunk<T> chunk, long notBeforeNanos) {
        rejected(chunk, notBeforeNanos).reversed().forEach(elements::addFirst);
    }

    /**
     * Makes the entries of the elements of a chunk, counting their size in.
     *
     * @param chunk          The elements to set aside
     * @param notBeforeNanos The {@link System#nanoTime()} reading before which they are not sent again
     * @return One entry per element, in order
     */
    private List<Rejected<T>> rejected(Chunk<T> chunk, long notBeforeNanos) {
        FailureRun.Streaks streaks = new FailureRun.Streaks(chunk.runs());
        List<Rejected<T>> rejected = new ArrayList<>(chunk.size());
        for (T element : chunk.elements()) {
            long size = sizeOf.applyAsLong(element);
            rejected.add(new Rejected<>(element, streaks.next(), size, notBeforeNanos));
            bytes += size;
        }
        return rejected;
    }

    /**
     * Takes out the elements whose delay is over.
     *
     * @param nowNanos The current {@link System#nanoTime()} reading
     * @return The elements to send again, with their failure streaks, none if every delay is still running
     */
    Chunk<T> takeDue(long nowNanos) {
        return takeDue(nowNanos, 0, 0);
    }

    /**
     * Takes out the elements whose delay is over for one request, which ends before whichever of them would push it
     * past one of the given limits.
     *
     * @param nowNanos The current {@link System#nanoTime()} reading
     * @param maxCount The maximum number of elements to take, or a non-positive value for no such limit
     * @param maxBytes The maximum estimated size to take, or a non-positive value for no such limit
     * @return The elements to send again, with their failure streaks, none if every delay is still running
     */
    Chunk<T> takeDue(long nowNanos, int maxCount, long maxBytes) {
        // The difference, not the readings, being the only way to order two System.nanoTime() values
        return take(rejected -> nowNanos - rejected.notBeforeNanos() >= 0, maxCount, maxBytes);
    }

    /**
     * Takes out every element, whatever is left of its delay, as a close does.
     *
     * @return The elements, with their failure streaks
     */
    Chunk<T> takeAll() {
        return take(rejected -> true, 0, 0);
    }

    /**
     * Discards the elements heavier than the given size on their own (see
     * {@link PendingBatch#discardHeavierThan(long)}).
     *
     * @param maxBytes The maximum estimated size of an element
     * @return The elements discarded, as an unmodifiable list, or {@code null} if there were none
     */
    @Nullable List<T> discardHeavierThan(long maxBytes) {
        if (bytes <= maxBytes) {
            return null;
        }
        List<T> heavier = take(rejected -> rejected.bytes() > maxBytes, 0, 0).elements();
        return heavier.isEmpty() ? null : heavier;
    }

    /**
     * Discards the elements waiting for the longest in excess of the given count.
     *
     * @param maxCount The maximum number of elements to keep, a negative value counting as zero
     * @return The elements discarded, as an unmodifiable list, or {@code null} if none were
     */
    @Nullable List<T> trimToCount(int maxCount) {
        return trim(maxCount, Long.MAX_VALUE);
    }

    /**
     * Discards the elements waiting for the longest until the estimated size of the others fits within the given
     * one.
     *
     * @param maxBytes The maximum estimated size to keep, a negative value counting as zero
     * @return The elements discarded, as an unmodifiable list, or {@code null} if none were
     */
    @Nullable List<T> trimToBytes(long maxBytes) {
        return trim(Integer.MAX_VALUE, maxBytes);
    }

    /**
     * Discards the elements waiting for the longest until the others fit within both limits.
     *
     * @param maxCount The maximum number of elements to keep, a negative value counting as zero
     * @param maxBytes The maximum estimated size to keep, a negative value counting as zero
     * @return The elements discarded, as an unmodifiable list, or {@code null} if none were
     */
    private @Nullable List<T> trim(int maxCount, long maxBytes) {
        List<T> discarded = null;
        while (elements.size() > Math.max(0, maxCount) || bytes > Math.max(0, maxBytes)) {
            Rejected<T> oldest = elements.removeFirst();
            bytes -= oldest.bytes();
            if (discarded == null) {
                discarded = new ArrayList<>();
            }
            discarded.add(oldest.element());
        }
        return discarded != null ? Collections.unmodifiableList(discarded) : null;
    }

    /**
     * Takes out the elements matching the given condition, until one of them would push what is taken past one of the
     * given limits, keeping the others in their order.
     *
     * @param condition The condition on the elements to take out
     * @param maxCount  The maximum number of elements to take, or a non-positive value for no such limit
     * @param maxBytes  The maximum estimated size to take, or a non-positive value for no such limit
     * @return The elements taken out, with their failure streaks
     */
    private Chunk<T> take(Predicate<Rejected<T>> condition, int maxCount, long maxBytes) {
        List<T> taken = new ArrayList<>();
        List<FailureRun> runs = new ArrayList<>();
        long takenBytes = 0;
        boolean full = false;
        // One full turn of the ring buffer, which puts what it keeps back behind the others, in the same order
        for (int left = elements.size(); left > 0; left--) {
            Rejected<T> rejected = elements.removeFirst();
            boolean matching = !full && condition.test(rejected);
            // Never full before the first element, so that one heavier than the limit goes out alone
            full = full || (matching && !taken.isEmpty() && ((maxCount > 0 && taken.size() >= maxCount)
                    || (maxBytes > 0 && takenBytes + rejected.bytes() > maxBytes)));
            if (matching && !full) {
                taken.add(rejected.element());
                FailureRun.append(runs, rejected.streak(), 1);
                takenBytes += rejected.bytes();
            } else {
                elements.addLast(rejected);
            }
        }
        bytes -= takenBytes;
        return new Chunk<>(taken, runs);
    }

}
