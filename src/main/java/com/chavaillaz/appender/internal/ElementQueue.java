package com.chavaillaz.appender.internal;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;

import com.chavaillaz.appender.internal.Chunk.Entry;

/**
 * Elements a {@link Batcher} holds until they are sent, oldest first: those it accumulates, and those a transport
 * rejected while it accepted others of the same request, each waiting for its own delay. Not thread-safe: the batcher
 * guards both with a lock.
 * <p>
 * What a failed transmission puts back goes in front of every newer element, and the trims discard from the front, the
 * oldest elements first.
 *
 * @param <T> The type of element held
 */
final class ElementQueue<T> {

    /**
     * The elements, oldest first. A ring buffer, both trims discarding from its front and {@link #prepend(Chunk)}
     * putting elements back there, in constant time per element where a list shifts every element it keeps: once at its
     * cap, the batch is trimmed on every addition.
     */
    private final ArrayDeque<Entry<T>> entries;

    /**
     * Estimated total size of the elements, kept up to date rather than summed on demand, which would make every
     * addition walk the whole queue.
     */
    private long bytes;

    /**
     * The most an element added so far weighs, for {@link #discardHeavierThan(long)} to go through the queue only once
     * a heavier one was added.
     */
    private long heaviest;

    /**
     * Creates an empty queue.
     *
     * @param initialCapacity The number of elements to reserve room for
     */
    ElementQueue(int initialCapacity) {
        this.entries = new ArrayDeque<>(initialCapacity);
    }

    /**
     * The number of elements held.
     *
     * @return The number of elements
     */
    int size() {
        return entries.size();
    }

    /**
     * Whether no element is held.
     *
     * @return {@code true} if there is none
     */
    boolean isEmpty() {
        return entries.isEmpty();
    }

    /**
     * The estimated size of the elements held.
     *
     * @return The estimated size in bytes, never negative
     */
    long bytes() {
        return bytes;
    }

    /**
     * Adds elements after every other.
     *
     * @param added The elements to add, in order
     */
    void append(List<Entry<T>> added) {
        entries.addAll(added);
        count(added);
    }

    /**
     * Puts the elements of a chunk back in front of every other, in their order, so that they are sent again before any
     * newer element.
     *
     * @param chunk The chunk to put back
     */
    void prepend(Chunk<T> chunk) {
        chunk.entries().reversed().forEach(entries::addFirst);
        count(chunk.entries());
    }

    private void count(List<Entry<T>> added) {
        for (Entry<T> entry : added) {
            bytes += entry.bytes();
            heaviest = Math.max(heaviest, entry.bytes());
        }
    }

    /**
     * Takes the oldest elements matching a condition out for one request, which ends before whichever of them would
     * push it past one of the given limits, keeping the others in their order. An element heavier than the limit goes
     * alone.
     *
     * @param condition The condition on the elements to take
     * @param maxCount  The maximum number of elements to take, or a non-positive value for no such limit
     * @param maxBytes  The maximum estimated size to take, or a non-positive value for no such limit
     * @return The elements taken, in order, none if no element matches
     */
    Chunk<T> take(Predicate<Entry<T>> condition, int maxCount, long maxBytes) {
        List<Entry<T>> taken = new ArrayList<>();
        List<Entry<T>> kept = new ArrayList<>();
        long takenBytes = 0;
        while (!entries.isEmpty()) {
            Entry<T> entry = entries.getFirst();
            if (!condition.test(entry)) {
                kept.add(entry);
            } else if (taken.isEmpty() || ((maxCount <= 0 || taken.size() < maxCount)
                    && (maxBytes <= 0 || takenBytes + entry.bytes() <= maxBytes))) {
                taken.add(entry);
                takenBytes += entry.bytes();
            } else {
                break;
            }
            entries.removeFirst();
        }
        kept.reversed().forEach(entries::addFirst);
        bytes -= takenBytes;
        return new Chunk<>(taken);
    }

    /**
     * Takes every element out.
     *
     * @return The elements, in order
     */
    Chunk<T> takeAll() {
        return take(entry -> true, 0, 0);
    }

    /**
     * Discards the elements heavier than the given size on their own, wherever they are: {@link #trim(int, long)} would
     * discard every older one along with them, the others not fitting until they are gone.
     *
     * @param maxBytes The maximum estimated size of an element
     * @return The elements discarded, oldest first, none if there were none
     */
    Chunk<T> discardHeavierThan(long maxBytes) {
        if (heaviest <= maxBytes) {
            return new Chunk<>(List.of());
        }
        heaviest = maxBytes;
        return take(entry -> entry.bytes() > maxBytes, 0, 0);
    }

    /**
     * Discards the oldest elements until the others fit within both limits.
     *
     * @param maxCount The maximum number of elements to keep, a negative value counting as zero
     * @param maxBytes The maximum estimated size to keep, a negative value counting as zero
     * @return The elements discarded, oldest first, none if they all fit
     */
    Chunk<T> trim(int maxCount, long maxBytes) {
        List<Entry<T>> discarded = new ArrayList<>();
        while (entries.size() > Math.max(0, maxCount) || bytes > Math.max(0, maxBytes)) {
            Entry<T> oldest = entries.removeFirst();
            bytes -= oldest.bytes();
            discarded.add(oldest);
        }
        return new Chunk<>(discarded);
    }

}
