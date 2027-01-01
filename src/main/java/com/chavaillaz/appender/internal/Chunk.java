package com.chavaillaz.appender.internal;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Elements taken out of the pending batch of a {@link Batcher} together, with the failure streak each of
 * them has so far: a request handed to the transport, or what a failed one puts back. Compared by identity,
 * since two requests may carry equal elements.
 *
 * @param <T> The type of element
 */
final class Chunk<T> {

    /**
     * An element held.
     *
     * @param element        The element
     * @param bytes          Its estimated size in bytes, measured once as it comes in, in {@code [0, 2 GiB]} so that no
     *                       total overflows, {@code 0} while sizes are not tracked
     * @param streak         The number of consecutive failed attempts it has so far
     * @param notBeforeNanos The {@link System#nanoTime()} reading before which it is not sent again, for an element set
     *                       aside only
     * @param <T>            The type of element
     */
    record Entry<T>(T element, long bytes, int streak, long notBeforeNanos) {

        boolean isDue(long nowNanos) {
            // The difference, not the readings, being the only way to order two System.nanoTime() values
            return nowNanos - notBeforeNanos >= 0;
        }

        Entry<T> failedOnceMore() {
            return new Entry<>(element, bytes, streak + 1, notBeforeNanos);
        }

        Entry<T> heldUntil(long notBeforeNanos) {
            return new Entry<>(element, bytes, streak, notBeforeNanos);
        }

    }

    private final List<Entry<T>> entries;
    private final boolean apart;

    /**
     * Whether a transmission was started for this chunk, its elements being possibly delivered from then on.
     */
    private volatile boolean dispatched;

    /**
     * Creates a chunk of the given elements.
     *
     * @param entries The elements, in order, with their size and their failure streak
     */
    Chunk(List<Entry<T>> entries) {
        this(entries, false);
    }

    private Chunk(List<Entry<T>> entries, boolean apart) {
        this.entries = entries;
        this.apart = apart;
    }

    /**
     * The elements of this chunk, with their size and their failure streak.
     *
     * @return The elements held, in order
     */
    List<Entry<T>> entries() {
        return entries;
    }

    /**
     * The elements of this chunk.
     *
     * @return The elements, in order, as an unmodifiable list: what the transport is handed is what gets retried or
     *         reported if it fails
     */
    List<T> elements() {
        return entries.stream().map(Entry::element).toList();
    }

    /**
     * The estimated size of the elements of this chunk.
     *
     * @return The estimated size in bytes
     */
    long bytes() {
        return entries.stream().mapToLong(Entry::bytes).sum();
    }

    /**
     * Whether the transport rejected these elements while it accepted others, which has them sent again in requests
     * of their own: a failure of theirs is no sign that the transport is down.
     *
     * @return {@code true} for elements sent, or to send, apart from the pending batch
     */
    boolean isApart() {
        return apart;
    }

    /**
     * The same elements with their failure streaks, to send apart from the pending batch (see {@link #isApart()}).
     *
     * @return The chunk to send
     */
    Chunk<T> apart() {
        return new Chunk<>(entries, true);
    }

    /**
     * Whether none of these elements failed before.
     *
     * @return {@code false} if one of them is sent again
     */
    boolean isFirstAttempt() {
        return entries.stream().allMatch(entry -> entry.streak() == 0);
    }

    /**
     * The number of elements of this chunk.
     *
     * @return The number of elements
     */
    int size() {
        return entries.size();
    }

    /**
     * Whether a transmission was started for this chunk.
     *
     * @return {@code true} once its elements may have reached the transport
     */
    boolean isDispatched() {
        return dispatched;
    }

    /**
     * Records whether a transmission was started for this chunk.
     *
     * @param dispatched {@code true} as its transmission starts, {@code false} if it failed to
     */
    void dispatched(boolean dispatched) {
        this.dispatched = dispatched;
    }

    /**
     * The elements of a dispatched chunk that a
     * {@link com.chavaillaz.appender.TransmissionResult.PartialFailure} reported as rejected.
     *
     * @param rejected The elements reported as rejected, in their original order, with the failure streaks
     *                 they had before this attempt, to send apart once others were accepted
     * @param foreign  How many of the instances reported as rejected the chunk does not hold, ignored
     * @param <T>      The type of element
     */
    record Rejection<T>(Chunk<T> rejected, int foreign) {

    }

    /**
     * Picks the elements of this chunk that are in {@code rejected}, matched by reference rather than
     * {@code equals()} (see {@link com.chavaillaz.appender.TransmissionResult}). Driven by this chunk, so that the
     * result only holds elements of the chunk, each as many times as the chunk does, however many times
     * {@code rejected} names it.
     *
     * @param rejected The elements the transport reported as rejected
     * @return The elements of this chunk rejected
     */
    Rejection<T> rejection(List<T> rejected) {
        Set<T> rejectedIdentity = Collections.newSetFromMap(new IdentityHashMap<>(rejected.size()));
        rejectedIdentity.addAll(rejected);
        List<Entry<T>> held = entries.stream().filter(entry -> rejectedIdentity.contains(entry.element())).toList();
        held.forEach(entry -> rejectedIdentity.remove(entry.element()));
        return new Rejection<>(new Chunk<>(held, apart || held.size() < size()), rejectedIdentity.size());
    }

    /**
     * The elements of a chunk that failed to be transmitted, split by the failure streak each of them reached
     * with that attempt.
     *
     * @param givenUp       The elements that reached the maximum number of consecutive failures, in their
     *                      original order
     * @param retried       The other elements, in their original order, with the failure streaks they reached,
     *                      to send apart if this chunk was
     * @param highestStreak The highest failure streak among the elements retried, {@code 0} if there are none
     * @param <T>           The type of element
     */
    record AfterFailure<T>(Chunk<T> givenUp, Chunk<T> retried, int highestStreak) {

    }

    /**
     * Counts one more failure for each element of this chunk, each counting its own failures, and splits it into
     * the elements reaching {@code maxFailures} in a row, given up on, and those kept for a retry.
     *
     * @param maxFailures The number of consecutive failures an element is given up on at, a non-positive value
     *                    never giving up on any
     * @return This chunk, split into the elements given up on and those retried
     */
    AfterFailure<T> afterFailure(int maxFailures) {
        Map<Boolean, List<Entry<T>>> failed = entries.stream().map(Entry::failedOnceMore)
                .collect(Collectors.partitioningBy(entry -> maxFailures > 0 && entry.streak() >= maxFailures));
        List<Entry<T>> retried = failed.get(false);
        return new AfterFailure<>(new Chunk<>(failed.get(true)), new Chunk<>(retried, apart),
                retried.stream().mapToInt(Entry::streak).max().orElse(0));
    }

}
