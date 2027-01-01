package com.chavaillaz.appender.internal;

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.NANOSECONDS;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.function.ToLongFunction;

import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.Logger;
import org.apache.logging.log4j.status.StatusLogger;
import org.jspecify.annotations.Nullable;

import com.chavaillaz.appender.DeliveryHealth;
import com.chavaillaz.appender.TransmissionResult;

/**
 * Generic accumulate, batch, transmit and retry engine, knowing nothing of Log4j2 nor of the shape of an
 * element: {@link com.chavaillaz.appender.log4j.AbstractBatchLogDelivery} wires it to log documents and a
 * {@link com.chavaillaz.appender.LogDeliveryListener}.
 * <p>
 * Elements are stacked until a threshold is reached, or {@link #flush()} is called, and the batch is then
 * handed to the transport function on a virtual thread of its own, so that a slow transmission never delays
 * the next batch. At most {@code maxConcurrentTransmissions} run at once: past that, the batch goes on filling up
 * and is sent as soon as one of them ends, so that a slow transport gets bigger requests rather than falling
 * behind. The calling thread waits for one to end only once the batch is at a pending limit, or each time with a
 * threshold of one, where nothing is accumulated.
 * <p>
 * The transport returns a future, completed right away or later by an asynchronous client, with a
 * {@link TransmissionResult}, handled on a virtual thread rather than on the thread of the client completing
 * it. What failed is put back at the front of the batch, and retried once a
 * {@link BackoffPolicy} allows it: on the next flush while batching, or once the batch is at a pending limit, its
 * oldest element going first, rather than on every new element. A transmission not answered within
 * {@code transmissionTimeout} fails as well, so that a transport that stops answering cannot hold every permit for
 * good.
 * <p>
 * A request accepted in part (see {@link TransmissionResult.PartialFailure}) is a success of the transport, which
 * holds nothing off: only the elements rejected are set aside, for a delay of their own the same policy decides, and
 * the first flush once it is over sends them again, in requests of their own whose failure holds nothing off either.
 * <p>
 * Safety limits keep a struggling transport, or an element it never accepts, from growing memory or wedging
 * the pipeline: the pending batch is capped at {@code maxPendingElements}, and at {@code maxPendingBytes}
 * given an {@code elementSize} measurement. A batch reaching one of them is transmitted as if it reached the
 * threshold, or loses its oldest elements past it while transmissions are held off after a failure. What is set
 * aside counts against them too, and is discarded first, but after an element heavier than {@code maxPendingBytes}
 * on its own. Elements failing {@code maxConsecutiveFailures} times in a row are discarded, the streak counting their
 * own failures alone. Every discard is reported through {@link BatcherListener#onDropped(List, String)}. A batch
 * bigger than {@code maxRequestElements}, or {@code maxRequestBytes}, is split into chunks transmitted and retried
 * independently.
 * <p>
 * The pending batch, with the failure streaks of its elements and the trims bounding it, is a
 * {@link PendingBatch}, and what is set aside is held by {@link RejectedElements}, both guarded by a lock: this
 * class decides when they are due, dispatches their transmissions, each a {@link Transmission}, and handles their
 * results and the close. The listener is notified through a {@link ListenerNotifier}, so that none of its calls can
 * throw into the engine, and the drops {@link #add(List)} causes are reported off its thread, up to a bound past
 * which a slow listener holds it up.
 * <p>
 * Instances are created through {@link #builder()}, every setting but the transport function having a usable
 * default.
 *
 * @param <T> The type of element accumulated and transmitted
 */
public class Batcher<T> {

    /**
     * The status logger of Log4j2 rather than an application logger: an appender built on this engine is
     * normally attached to the root logger, where a diagnostic logged the ordinary way comes back as one more
     * element to transmit, whose own failure logs again, in a loop starting when the downstream system goes
     * down. Its errors show on the console, its warnings too with {@code -Dlog4j2.debug} or a {@code status}
     * attribute on the configuration, unless a {@code StatusListener} registered on it receives them.
     */
    private static final Logger log = StatusLogger.getLogger();

    /**
     * Maximum initial capacity reserved for a new batch, to avoid over-allocating for a large threshold.
     */
    private static final int MAX_INITIAL_BATCH_CAPACITY = 1_024;

    /**
     * Value of {@link #retryNotBeforeNanos} meaning no backoff is in effect, rather than {@code 0}, which
     * {@link System#nanoTime()} can return as well as any other value.
     */
    private static final long NO_BACKOFF = Long.MIN_VALUE;

    /**
     * Value of {@link #closeDeadlineNanos} meaning no deadline is in effect, for the same reason as
     * {@link #NO_BACKOFF}.
     */
    private static final long NO_DEADLINE = Long.MIN_VALUE;

    /**
     * How long {@link #acquireTransmissionPermit()} and {@link #awaitRoom()} wait at a time while no close is in
     * progress, before looking again whether one began.
     */
    private static final long PERMIT_WAIT_SLICE_NANOS = Duration.ofSeconds(1).toNanos();

    /**
     * The longest delay between two requests of {@link #probe()}, in milliseconds, unless the backoff is longer after a
     * first failure already: one element costs a failing transport little, where a full batch loses as many elements as
     * are added until its recovery is noticed.
     */
    private static final long MAX_PROBE_DELAY_MILLIS = Duration.ofSeconds(1).toMillis();

    /**
     * How many transmissions fail in a row, their elements never sent before, once the transport is taken to be down.
     * One refusing elements for what they hold only fails as many if it refuses nearly all of them, or a run of them:
     * the last request of a batch then tells it apart (see {@link #dispatch(List, boolean)}).
     */
    static final int OUTAGE_FAILURES = 100;

    /**
     * The least time between two discards past a pending limit logged as errors.
     */
    private static final long EXCESS_ERROR_INTERVAL_NANOS = Duration.ofMinutes(1).toNanos();

    /**
     * The end of the messages about such discards, for the one shown not to be taken for the only one.
     */
    private static final String EXCESS_ERROR_NOTE = ", logged as an error once a minute at most";

    /**
     * The most bytes one element counts for, 2 GiB: the most a Java array holds, so more than a request can
     * carry, and small enough that the total of a batch cannot overflow, however many elements it holds.
     */
    private static final long MAX_ELEMENT_BYTES = Integer.MAX_VALUE;

    private final int flushThreshold;

    /**
     * Whether elements are sent in batches, which go on filling up while no transmission permit is free, rather than
     * each on its own as it arrives, a threshold of one having the thread adding it wait for a permit.
     */
    private final boolean batching;

    private final int maxPendingElements;
    private final int maxRequestElements;
    private final int maxConsecutiveFailures;
    private final long maxPendingBytes;
    private final long maxRequestBytes;

    /**
     * Measures one element, or {@code null} not to track sizes, leaving both byte limits inert.
     */
    private final @Nullable ToLongFunction<T> elementSize;

    private final BackoffPolicy backoff;
    private final String elementNoun;

    /**
     * Guards {@link #pending}, {@link #setAside}, and the state deciding what happens to them, from the thread
     * accumulating elements and those handling the results of transmissions. A lock rather than the monitor of this
     * instance, those being virtual threads: on Java 21, one blocked entering a monitor keeps its carrier, so that
     * those waiting their turn could hold every carrier and stall every virtual thread of the application, where one
     * waiting for a lock unmounts.
     */
    private final ReentrantLock lock = new ReentrantLock();

    /**
     * The elements to be sent with the next transmission, swapped for an empty batch once due. Guarded by
     * {@link #lock}.
     */
    private PendingBatch<T> pending;

    /**
     * The elements the transport rejected while it accepted others of the same request, until a flush sends them
     * again. Guarded by {@link #lock}.
     */
    private final RejectedElements<T> setAside;

    /**
     * Whether the pending batch is due however few elements it holds: a flush found no transmission permit free for
     * it, or the request limits left a rest of it behind. Guarded by {@link #lock}.
     */
    private boolean flushDue;

    /**
     * The {@link System#nanoTime()} reading of the last flush no backoff held off, which made the elements set aside
     * due whose delay was over by then. Guarded by {@link #lock}.
     */
    private long lastFlushNanos = System.nanoTime();

    /**
     * The request finding out whether the transport recovered (see {@link #probe()}), until its transmission ends, or
     * {@code null} while there is none. Guarded by {@link #lock}.
     */
    private @Nullable Chunk<T> probe;

    /**
     * How many requests of {@link #probe()} failed in a row, which the delay before the next one grows with.
     */
    private final AtomicInteger failedProbes = new AtomicInteger();

    /**
     * How many transmissions of elements never sent before failed altogether since the last success, for
     * {@link #isTransportDown()}.
     */
    private final AtomicInteger failedInARow = new AtomicInteger();

    /**
     * Executor transmitting batches on virtual threads, so that transmission never blocks the thread
     * accumulating the next batch. They take neither the inheritable thread-locals nor the context class loader
     * of the thread starting them, the one closing a web application for instance, which one stuck on an
     * unresponsive transport would keep reachable for good: they run with the context class loader the engine
     * was built with (see {@link ThreadFactories}).
     */
    private final ExecutorService transmissionExecutor;

    /**
     * What every transmission shares: the transport, the executor handling their outcomes away from the threads
     * completing them, and the scheduler timing them out.
     */
    private final Transmission.Context<T> transmissions;

    /**
     * Notifies the listener, on a thread of its own for the drops the caller must not wait for, and counts the
     * elements dropped for {@link #metrics()}.
     */
    private final ListenerNotifier<T> notifier;

    /**
     * The maximum number of batches transmitted concurrently.
     */
    private final int maxConcurrentTransmissions;

    /**
     * Bounds the number of batches transmitted concurrently to {@link #maxConcurrentTransmissions}.
     */
    private final Semaphore transmissionPermits;

    /**
     * How many threads wait for a permit to send requests they took out of the batch (see
     * {@link #acquireTransmissionPermit()}).
     */
    private final AtomicInteger waitingForPermit = new AtomicInteger();

    /**
     * Signalled at the end of each transmission, for {@link #awaitRoom()}.
     */
    private final Condition transmissionEnded = lock.newCondition();

    /**
     * Elements the transport accepted, for {@link #metrics()}.
     */
    private final LongAdder transmittedElements = new LongAdder();

    /**
     * Transmission attempts that failed, in whole or in part, for {@link #metrics()}.
     */
    private final LongAdder failedTransmissions = new LongAdder();

    /**
     * The chunks taken out of the pending batch and not handled yet: waiting for a transmission permit, or in
     * flight. Whoever removes one first handles its elements: the result of its transmission, the dispatch that
     * could not start it, which puts it back, or the close, which reports it, the result of its transmission
     * being ignored after that. A chunk is registered as its batch is taken out, and removed as its elements are put
     * back or discarded, so that a close never finds elements held by a thread yet to hand them over. Guarded by
     * {@link #lock}.
     */
    private final Set<Chunk<T>> outstanding = new HashSet<>();

    /**
     * The elements discarded and not reported yet, each chunk with the reason. Whoever removes one first reports it:
     * the thread that discarded it, once it logged it and told the listener of the failure behind it, or a close
     * beginning meanwhile. Guarded by {@link #lock}.
     */
    private final Map<Chunk<T>, String> unreported = new LinkedHashMap<>();

    /**
     * Whether the last completed transmission attempt failed altogether, for {@link #health()}.
     */
    private volatile boolean lastAttemptFailed;

    /**
     * Whether a transmission attempt failed altogether since the last success, so that a failing transport is not
     * retried on every new element while batching. Never raised for elements sent apart (see
     * {@link Chunk#isApart()}).
     */
    private volatile boolean transmissionFailed;

    /**
     * The {@link System#nanoTime()} reading before which no transmission is attempted, as decided by
     * {@link #backoff} after the last failure, or {@link #NO_BACKOFF} if none is in effect.
     */
    private volatile long retryNotBeforeNanos = NO_BACKOFF;

    /**
     * The {@link System#nanoTime()} reading when the transport last accepted elements, or when this engine was
     * built while it accepted none yet, for {@link #health()}.
     */
    private volatile long lastSuccessNanos = System.nanoTime();

    /**
     * The {@link System#nanoTime()} reading when a discard past a pending limit was last logged as an error.
     */
    private final AtomicLong lastExcessErrorNanos = new AtomicLong(System.nanoTime() - EXCESS_ERROR_INTERVAL_NANOS);

    /**
     * Whether {@link #close(Duration)} was called, after which no element is accepted, since nothing would
     * transmit or report it. Raised before the close first takes {@link #lock}, so that {@link #add(List)}
     * reading it unset under the lock knows {@link #reportRemainingAsDropped()} will still see what it stacks.
     */
    private final AtomicBoolean closed = new AtomicBoolean();

    /**
     * Released once the first {@link #close(Duration)} is over, which a later one waits for rather than closing
     * again.
     */
    private final CountDownLatch closeCompleted = new CountDownLatch(1);

    /**
     * The {@link System#nanoTime()} reading past which {@link #close(Duration)} stops waiting, or
     * {@link #NO_DEADLINE}. Also bounds the wait of {@link #dispatchChunk(Chunk, boolean)} for a permit, which would
     * otherwise block the close forever while every permit is held by a transmission that never completes.
     */
    private volatile long closeDeadlineNanos = NO_DEADLINE;

    /**
     * Creates a new batching engine from the given builder.
     *
     * @param builder The builder carrying the settings to use
     */
    Batcher(BatcherBuilder<T> builder) {
        if (builder.maxConcurrentTransmissions < 1) {
            // No permit to hand out, every dispatch would block forever
            throw new IllegalArgumentException(
                    "maxConcurrentTransmissions must be at least 1, but was " + builder.maxConcurrentTransmissions);
        }
        this.flushThreshold = builder.flushThreshold;
        this.batching = builder.flushThreshold > 1;
        this.maxPendingElements = builder.maxPendingElements;
        this.maxRequestElements = builder.maxRequestElements;
        this.maxConsecutiveFailures = builder.maxConsecutiveFailures;
        this.maxPendingBytes = builder.maxPendingBytes;
        this.maxRequestBytes = builder.maxRequestBytes;
        this.elementSize = builder.elementSize;
        this.maxConcurrentTransmissions = builder.maxConcurrentTransmissions;
        this.backoff = builder.backoff;
        this.elementNoun = builder.elementNoun;
        Function<List<T>, CompletableFuture<TransmissionResult<T>>> transport =
                Objects.requireNonNull(builder.transport, "transport must not be null");
        this.pending = newPendingBatch();
        this.setAside = new RejectedElements<>(this::sizeOf);
        this.transmissionPermits = new Semaphore(builder.maxConcurrentTransmissions);
        ThreadFactory transmissionThreads = ThreadFactories.withContextClassLoader(builder.transmissionThreadFactory != null
                ? builder.transmissionThreadFactory
                : Thread.ofVirtual().name(builder.transmissionThreadPrefix, 0).inheritInheritableThreadLocals(false).factory(),
                builder.contextClassLoader);
        this.transmissionExecutor = Executors.newThreadPerTaskExecutor(transmissionThreads);
        Duration timeout = builder.transmissionTimeout;
        long timeoutMillis = timeout != null && timeout.isPositive()
                ? Math.max(1, Durations.toMillisWithinYear(timeout))
                : 0;
        String timeoutThread = builder.transmissionThreadPrefix + "timeout";
        this.transmissions = new Transmission.Context<>(transport, transmissionExecutor, timeoutMillis > 0
                // Its threads have the class loader of the transport too, whose futures they cancel
                ? new TransmissionTimeouts(timeoutMillis,
                        ThreadFactories.withContextClassLoader(Thread.ofPlatform().name(timeoutThread).daemon(true)
                                .inheritInheritableThreadLocals(false).factory(), builder.contextClassLoader),
                        ThreadFactories.withContextClassLoader(Thread.ofVirtual().name(timeoutThread)
                                .inheritInheritableThreadLocals(false).factory(), builder.contextClassLoader))
                : null, timeoutMillis, elementNoun);
        this.notifier = new ListenerNotifier<>(builder.listener, transmissionThreads, elementNoun);
    }

    /**
     * Creates a builder for a new batching engine, every setting having a usable default except
     * {@link BatcherBuilder#transport(Function)}.
     *
     * @param <T> The type of element accumulated and transmitted
     * @return A new builder
     */
    public static <T> BatcherBuilder<T> builder() {
        return new BatcherBuilder<>();
    }

    /**
     * Creates an empty batch to accumulate the next elements into, sized for the current flush threshold.
     *
     * @return The new batch
     */
    private PendingBatch<T> newPendingBatch() {
        int capacity = flushThreshold > 0 ? Math.min(flushThreshold, MAX_INITIAL_BATCH_CAPACITY) : 16;
        return new PendingBatch<>(elementSize != null ? this::sizeOf : null, capacity);
    }

    /**
     * Accumulates the given elements, triggering a transmission once the batch reaches {@code flushThreshold}
     * or one of its pending limits, unless transmissions are held off after a failure: the batch then waits for
     * the next flush, or past those limits for the end of the backoff (see {@link #probe()}), losing its oldest
     * elements until then. A transmission this triggers runs on a virtual thread of its own. With
     * {@code maxConcurrentTransmissions} in flight, the batch goes on filling up instead until one of them ends, which
     * the caller only waits for once it reached one of those limits, or if the threshold is one.
     *
     * @param elements The elements to accumulate
     * @throws NullPointerException If one of the elements is {@code null}
     */
    public void add(List<T> elements) {
        for (T element : elements) {
            // Checked before anything changes, the batch refusing a null halfway through the others
            Objects.requireNonNull(element, "elements must not contain null");
        }
        List<Chunk<T>> due = null;
        Chunk<T> discarded = null;
        Chunk<T> oversized = null;
        boolean fitting = false;
        boolean rejected;
        lock.lock();
        try {
            // Read under the lock, which close() only takes after raising it (see closed)
            rejected = closed.get();
            if (!rejected) {
                boolean pastLimit = isPastLimit();
                boolean heldBack = !pending.isEmpty();
                long bytesBefore = pending.bytes();
                pending.append(elements);
                log.trace("Stacking batch {}/{}", pending.size(), flushThreshold);
                fitting = elements.size() <= maxPendingElements
                        && (maxPendingBytes <= 0 || pending.bytes() - bytesBefore <= maxPendingBytes);
                due = sendOrTakeDue(fitting, heldBack);
                boolean interrupted = batching && !awaitRoom();
                // Unless closed during that wait, a close still sending what is over the limits, or interrupted, as the
                // worker of an appender is once its stop gives up on it: the close that follows reports what is left
                // before it returns, which this thread might not. Past a limit already, it discards all the same, or
                // a thread interrupted for good would fill the batch without bound
                if (due == null && !closed.get() && (!interrupted || pastLimit)) {
                    oversized = trimToBytes();
                    discarded = trimToCount();
                }
            }
        } finally {
            lock.unlock();
        }
        if (rejected) {
            log.warn("Discarding {} {}(s) submitted after this engine was closed", elements.size(), elementNoun);
            List<T> copy = List.copyOf(elements);
            // On the calling thread, the executor being shut down by then
            notifier.dropped(copy, "submitted after close");
            return;
        }
        // Off the calling thread where possible (see ListenerNotifier.droppedInBackground())
        if (discarded != null) {
            logExcess("Discarding {} oldest {}(s) after exceeding the maximum pending {}s of {}" + EXCESS_ERROR_NOTE,
                    discarded.size(), elementNoun, elementNoun, maxPendingElements);
            report(discarded, notifier::droppedInBackground);
        }
        if (oversized != null) {
            logOversized(oversized);
            report(oversized, notifier::droppedInBackground);
        }
        if (due != null) {
            // Added alone, an element the limits cannot hold is in the last request, which is never held off
            dispatch(due, fitting || elements.size() == 1);
        }
    }

    /**
     * Sends the pending batch if the elements just added made it due, unless a failure holds it off.
     * <p>
     * Must be called while holding {@link #lock}.
     *
     * @param fitting  Whether the pending limits can hold the elements added
     * @param heldBack Whether others were waiting before them
     * @return The chunks left for the calling thread to dispatch, or {@code null} if there are none
     */
    private @Nullable List<Chunk<T>> sendOrTakeDue(boolean fitting, boolean heldBack) {
        if (!isDue() || isHeldOff()) {
            return null;
        }
        // Not left pending until a permit is free if the limits cannot hold what was added, which would lose its oldest
        // elements to a failure meanwhile
        if (batching && fitting) {
            dispatchDue();
            return null;
        }
        return takeDue(heldBack);
    }

    /**
     * Whether the pending batch is to be sent: once it reaches the threshold, or fills up to a pending limit, which it
     * would otherwise meet by discarding its oldest elements however healthy the transport, or is due whatever its size
     * (see {@link #flushDue}).
     * <p>
     * Must be called while holding {@link #lock}.
     *
     * @return {@code true} if it is due
     */
    private boolean isDue() {
        return !pending.isEmpty() && (flushDue || pending.size() >= flushThreshold
                || filled(pending.size(), setAside.size()) >= maxPendingElements
                || (maxPendingBytes > 0 && filled(pending.bytes(), setAside.bytes()) >= maxPendingBytes));
    }

    /**
     * Whether a failure holds off what is due: until its backoff is over and, while batching, until the next flush
     * retries, or another transmission succeeds, rather than every new element.
     *
     * @return {@code true} if only a flush, or none yet, is to send anything
     */
    private boolean isHeldOff() {
        return (batching && transmissionFailed) || isBackingOff();
    }

    /**
     * How much of a pending limit is filled for the pending batch to be due: what is set aside counts, so that the
     * batch leaves rather than having it discarded, but for no more than the batch itself. The limit filled by what
     * is set aside alone, each new element would otherwise leave in a request of its own.
     *
     * @param pending  What the pending batch holds, in elements or in bytes
     * @param setAside What is set aside, in the same unit
     * @return What fills the limit, in the same unit
     */
    private static long filled(long pending, long setAside) {
        return pending + Math.min(pending, setAside);
    }

    /**
     * Discards the oldest elements in excess of {@code maxPendingElements}, what is set aside before the pending
     * batch.
     * <p>
     * Must be called while holding {@link #lock}.
     *
     * @return The elements discarded, yet to be reported, or {@code null} if none were
     */
    private @Nullable Chunk<T> trimToCount() {
        List<T> discarded = concat(setAside.trimToCount(Math.max(0, maxPendingElements) - pending.size()),
                pending.trimToCount(maxPendingElements));
        return discarded != null ? discard(discarded, "maximum pending " + elementNoun + "s exceeded") : null;
    }

    /**
     * Discards the elements heavier than {@code maxPendingBytes} on their own, then the oldest ones until the others
     * fit within it, the counterpart by size of {@link #trimToCount()}. It goes first, the latter otherwise discarding
     * the oldest elements to make room for those too heavy to stay.
     * <p>
     * Must be called while holding {@link #lock}.
     *
     * @return The elements discarded, yet to be reported, or {@code null} if none were
     */
    private @Nullable Chunk<T> trimToBytes() {
        if (maxPendingBytes <= 0) {
            return null;
        }
        List<T> heavier = concat(setAside.discardHeavierThan(maxPendingBytes),
                pending.discardHeavierThan(maxPendingBytes));
        List<T> oldest = concat(setAside.trimToBytes(maxPendingBytes - pending.bytes()),
                pending.trimToBytes(maxPendingBytes));
        List<T> discarded = concat(heavier, oldest);
        return discarded != null ? discard(discarded, "maximum pending bytes exceeded") : null;
    }

    /**
     * Joins what two trims discarded, so that it is reported at once.
     *
     * @param first  The elements the first one discarded, or {@code null} if none were
     * @param second The elements the second one discarded, or {@code null} if none were
     * @param <T>    The type of element
     * @return Both in order, as an unmodifiable list, or {@code null} if none were
     */
    private static <T> @Nullable List<T> concat(@Nullable List<T> first, @Nullable List<T> second) {
        if (first == null || second == null) {
            return first != null ? first : second;
        }
        List<T> all = new ArrayList<>(first);
        all.addAll(second);
        return Collections.unmodifiableList(all);
    }

    /**
     * Registers discarded elements, for {@link #report(Chunk, BiConsumer)} to report once the lock is released.
     * <p>
     * Must be called while holding {@link #lock}.
     *
     * @param elements The elements discarded
     * @param reason   A short, human-readable explanation of why they were discarded
     * @return The elements to report
     */
    private Chunk<T> discard(List<T> elements, String reason) {
        Chunk<T> discarded = new Chunk<>(elements, List.of());
        unreported.put(discarded, reason);
        return discarded;
    }

    /**
     * Reports discarded elements, unless a close began: it then reports them itself before it returns, where the
     * calling thread might once it returned.
     *
     * @param discarded    The elements to report
     * @param notification Notifies the listener of the elements given, with the reason
     */
    private void report(Chunk<T> discarded, BiConsumer<List<T>, String> notification) {
        String reason;
        lock.lock();
        try {
            reason = closed.get() ? null : unreported.remove(discarded);
        } finally {
            lock.unlock();
        }
        if (reason != null) {
            notification.accept(discarded.elements(), reason);
        }
    }

    /**
     * Takes the health of this engine, a signal a caller can poll, from a health indicator for instance:
     * {@link DeliveryHealth.Status#DOWN} once closed, {@link DeliveryHealth.Status#BACKING_OFF} while a backoff
     * delay holds transmissions off after a failure, and otherwise {@link DeliveryHealth.Status#RETRYING} while
     * the last completed transmission attempt failed, or rejected elements wait to be sent again, and
     * {@link DeliveryHealth.Status#UP} once neither is the case.
     *
     * @return The current health, with the time since the transport last accepted elements
     */
    public DeliveryHealth health() {
        boolean rejectedWaiting;
        lock.lock();
        try {
            rejectedWaiting = !setAside.isEmpty();
        } finally {
            lock.unlock();
        }
        DeliveryHealth.Status status;
        if (closed.get()) {
            status = DeliveryHealth.Status.DOWN;
        } else if (isBackingOff()) {
            status = DeliveryHealth.Status.BACKING_OFF;
        } else if (lastAttemptFailed || rejectedWaiting) {
            status = DeliveryHealth.Status.RETRYING;
        } else {
            status = DeliveryHealth.Status.UP;
        }
        return DeliveryHealth.of(status, Duration.ofNanos(Math.max(0, System.nanoTime() - lastSuccessNanos)));
    }

    /**
     * Whether a transmission attempt failed altogether and none succeeded since: a {@link #flush()} then retries what
     * it put back, which costs one of the {@code maxConsecutiveFailures} attempts while the transport is down. Elements
     * rejected while others were accepted, waiting for their own retry, do not count, unlike in {@link #health()}.
     *
     * @return {@code true} while the transport is failing
     */
    public boolean isFailing() {
        return transmissionFailed;
    }

    /**
     * Whether transmissions are currently held off by {@link #backoff} after a failure, meaning neither a
     * reached threshold nor a {@link #flush()} triggers one until the delay it decided has elapsed.
     *
     * @return {@code true} if a backoff delay is currently in effect
     */
    private boolean isBackingOff() {
        long notBefore = retryNotBeforeNanos;
        // The difference, not the readings, being the only way to order two System.nanoTime() values
        return notBefore != NO_BACKOFF && System.nanoTime() - notBefore < 0;
    }

    /**
     * A snapshot of this engine, for a metrics library to poll.
     *
     * @param pendingElements       Elements waiting to be transmitted or retried, those set aside, and those a thread
     *                              waits for a permit to send, included
     * @param pendingBytes          Estimated size of these elements, {@code 0} without an {@code elementSize}
     * @param transmissionsInFlight Transmissions dispatched and not completed yet
     * @param transmittedElements   Elements the transport accepted since this engine was built
     * @param failedTransmissions   Transmission attempts that failed, in whole or in part, since then
     * @param droppedElements       Elements discarded for good since then, whatever the reason
     */
    public record Metrics(int pendingElements, long pendingBytes, int transmissionsInFlight,
                          long transmittedElements, long failedTransmissions, long droppedElements) {

    }

    /**
     * Takes a snapshot of this engine: what it holds right now, and what it did since it was built.
     *
     * @return The current metrics
     */
    public Metrics metrics() {
        int pendingElements;
        long pendingSize;
        lock.lock();
        try {
            pendingElements = pending.size() + setAside.size();
            pendingSize = pending.bytes() + setAside.bytes();
            for (Chunk<T> chunk : outstanding) {
                if (!chunk.isDispatched()) {
                    pendingElements += chunk.size();
                    // Under the lock as every other measurement, which is code of the application
                    pendingSize += chunk.elements().stream().mapToLong(this::sizeOf).sum();
                }
            }
        } finally {
            lock.unlock();
        }
        int inFlight = Math.max(0, maxConcurrentTransmissions - transmissionPermits.availablePermits());
        return new Metrics(pendingElements, pendingSize, inFlight,
                transmittedElements.sum(), failedTransmissions.sum(), notifier.droppedElements());
    }

    /**
     * Sends the pending elements, a batch under its threshold included, and the elements set aside whose delay is
     * over, unless a backoff delay holds transmissions off after a failure. Meant to be called periodically, so that
     * no element waits for the next one for long, and since nothing else sends again what is set aside. With
     * {@code maxConcurrentTransmissions} in flight, they are sent as those end, which the caller only waits for if the
     * threshold is one.
     */
    public void flush() {
        flush(false);
    }

    /**
     * Sends the pending elements (see {@link #flush()}).
     *
     * @param force Whether to transmit even while a backoff delay is in effect, used by
     *              {@link #close(Duration)} since it is the last chance for those elements to be sent at all
     */
    private void flush(boolean force) {
        List<Chunk<T>> due;
        lock.lock();
        try {
            if (pending.isEmpty() && setAside.isEmpty()) {
                return;
            }
            if (!force && isBackingOff()) {
                log.debug("Holding off the transmission of {} pending {}(s) while backing off after a failure",
                        pending.size() + setAside.size(), elementNoun);
                return;
            }
            if (!pending.isEmpty()) {
                log.debug("Sending partial batch of {}/{}", pending.size(), flushThreshold);
            }
            if (batching && !force) {
                flushDue = !pending.isEmpty();
                lastFlushNanos = System.nanoTime();
                dispatchDue();
                return;
            }
            due = new ArrayList<>();
            if (!pending.isEmpty()) {
                due.addAll(takeDue(!force));
            }
            if (!setAside.isEmpty()) {
                // After the pending batch, which then never waits for a transmission permit behind them
                due.addAll(takeRejected(force));
            }
        } finally {
            lock.unlock();
        }
        dispatch(due, true);
    }

    /**
     * Sends what is due for as long as a transmission permit is free, the pending batch first. While batching, a request
     * is only taken out once it has a permit: whatever finds none stays pending, where it goes on filling up, counts
     * against the limits, and waits for a backoff beginning meanwhile, and the end of a transmission sends it. So does
     * what is due while a thread waits for a permit, which goes first (see {@link #endTransmission(Chunk)}).
     * <p>
     * Must be called while holding {@link #lock}.
     *
     * @return {@code true} if it stopped for lack of a permit, {@code false} if nothing is due any more, or if a
     *         transmission could not be started
     */
    private boolean dispatchDue() {
        while (waitingForPermit.get() == 0 && transmissionPermits.tryAcquire()) {
            if (sendNext(false, maxRequestElements) == null) {
                return false;
            }
        }
        return true;
    }

    /**
     * Sends the next request due with a transmission permit the calling thread acquired, releasing it if there is none,
     * or if its transmission could not be started, which puts its elements back.
     * <p>
     * Must be called while holding {@link #lock}.
     *
     * @param rejectedFirst Whether elements set aside go before the pending batch
     * @param maxElements   The maximum number of elements to send
     * @return The request that took the permit, or {@code null} if none did
     */
    private @Nullable Chunk<T> sendNext(boolean rejectedFirst, int maxElements) {
        boolean sent = false;
        try {
            Chunk<T> request = rejectedFirst ? nextRejected(maxElements) : nextPending(maxElements);
            if (request == null) {
                request = rejectedFirst ? nextPending(maxElements) : nextRejected(maxElements);
            }
            if (request != null) {
                outstanding.add(request);
                sent = transmit(request);
            }
            if (request != null && !sent) {
                outstanding.remove(request);
                if (request.isApart()) {
                    setAside.prepend(request, lastFlushNanos);
                } else {
                    pending.prepend(request);
                }
            }
            return sent ? request : null;
        } finally {
            if (!sent) {
                transmissionPermits.release();
            }
        }
    }

    /**
     * Takes one request out of the pending batch if it is due, within the maximum request size.
     * <p>
     * Must be called while holding {@link #lock}.
     *
     * @param maxElements The maximum number of elements to take
     * @return The chunk to send, or {@code null} if the batch is not due
     */
    private @Nullable Chunk<T> nextPending(int maxElements) {
        if (!isDue()) {
            return null;
        }
        Chunk<T> request = pending.takeRequest(maxElements, maxRequestBytes);
        // The rest of a batch that was due is due as well, however small
        flushDue = !pending.isEmpty();
        if (!flushDue) {
            pending = newPendingBatch();
        }
        return request;
    }

    /**
     * Takes one request out of the elements set aside that the last flush made due, within the maximum request size.
     * Those rejected since wait for the next one, or an element rejected without a delay would be sent again and again.
     * <p>
     * Must be called while holding {@link #lock}.
     *
     * @param maxElements The maximum number of elements to take
     * @return The chunk to send, or {@code null} if none is due
     */
    private @Nullable Chunk<T> nextRejected(int maxElements) {
        if (setAside.isEmpty()) {
            return null;
        }
        Chunk<T> request = setAside.takeDue(lastFlushNanos, maxElements, maxRequestBytes);
        return request.size() > 0 ? request.apart() : null;
    }

    /**
     * Waits until the pending batch, once due, is no longer at one of its limits, what is set aside included, rather
     * than discarding the oldest elements of a transport that is only slow, or that is given another try after a
     * failure. If the failure still holds the batch off once a permit is free, waits for the transport to answer
     * whether it recovered (see {@link #probe()}), but a second at most: one no longer answering must not keep the
     * calling thread from flushing. A close or an interruption ends the wait.
     * <p>
     * Must be called while holding {@link #lock}, released during the wait.
     *
     * @return {@code false} if the wait was interrupted
     */
    private boolean awaitRoom() {
        try {
            awaitDispatch();
            if (probe()) {
                long nanos = PERMIT_WAIT_SLICE_NANOS;
                while (probe != null && nanos > 0 && !closed.get()) {
                    nanos = transmissionEnded.awaitNanos(nanos);
                }
                if (probe == null) {
                    // If it recovered, the others may still take several requests
                    awaitDispatch();
                }
            }
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /**
     * Waits for the end of a transmission for as long as the pending batch is due and at one of its limits, and every
     * permit is taken, or about to be by a thread waiting for one.
     * <p>
     * Must be called while holding {@link #lock}, released during the wait.
     */
    private void awaitDispatch() throws InterruptedException {
        while (isDue() && isAtLimit() && !closed.get()) {
            if (waitingForPermit.get() > 0 || transmissionPermits.availablePermits() == 0) {
                if (transmissionEnded.awaitNanos(PERMIT_WAIT_SLICE_NANOS) <= 0) {
                    log.debug("Still waiting for a transmission to end, with {} pending {}(s)",
                            pending.size() + setAside.size(), elementNoun);
                }
            } else if (isHeldOff() || !dispatchDue()) {
                return;
            }
        }
    }

    /**
     * Sends the oldest pending element alone once the backoff of a failure is over, if the batch is at one of its
     * limits: it would otherwise lose its oldest elements until the next flush, however long ago the transport
     * recovered. Once that element is accepted, the end of its transmission sends the others. It goes alone since it
     * is the next one to be discarded: retrying the whole batch at the pace of the backoff, rather than of the
     * flushes, would have an outage use up the attempts of every element sooner. Without a backoff, the flushes alone
     * pace the retries.
     * <p>
     * Must be called while holding {@link #lock}.
     *
     * @return {@code true} if it was sent
     */
    private boolean probe() {
        if (probe != null || !transmissionFailed || backoff == BackoffPolicy.NO_DELAY || isBackingOff() || !isDue()
                || !isAtLimit() || closed.get() || !transmissionPermits.tryAcquire()) {
            return false;
        }
        probe = sendNext(false, 1);
        return probe != null;
    }

    /**
     * Holds off the next request of {@link #probe()} after one that failed, for a delay growing with how many did in a
     * row. It replaces the one in effect, which the failures of its element asked for: the next request mostly carries
     * another element, this one being given up on or discarded by then, and that delay would start over each time,
     * however long the transport has been failing for.
     * <p>
     * Must be called while holding {@link #lock}.
     */
    private void holdOffNextProbe() {
        long longest = Math.max(MAX_PROBE_DELAY_MILLIS, retryDelayMillis(1));
        long delayMillis = Math.min(longest, retryDelayMillis(failedProbes.incrementAndGet()));
        retryNotBeforeNanos = System.nanoTime() + MILLISECONDS.toNanos(delayMillis);
        log.debug("Holding off the next transmission for {}ms", delayMillis);
    }

    /**
     * Whether one more element would have the oldest ones discarded.
     * <p>
     * Must be called while holding {@link #lock}.
     *
     * @return {@code true} if what is pending, what is set aside included, reached one of the pending limits
     */
    private boolean isAtLimit() {
        return pending.size() + setAside.size() >= maxPendingElements
                || (maxPendingBytes > 0 && pending.bytes() + setAside.bytes() >= maxPendingBytes);
    }

    /**
     * Whether a thread waiting in {@link #awaitRoom()}, or interrupted there, left more than the pending limits allow.
     * <p>
     * Must be called while holding {@link #lock}.
     *
     * @return {@code true} if what is pending, what is set aside included, is past one of the pending limits
     */
    private boolean isPastLimit() {
        return pending.size() + setAside.size() > maxPendingElements
                || (maxPendingBytes > 0 && pending.bytes() + setAside.bytes() > maxPendingBytes);
    }

    /**
     * Ends a transmission: its permit goes to the next request due, a rejected one after one of the pending batch and
     * the other way round, so that neither kind waits for the other to run dry, or is released if there is none. It is
     * released as well for a thread already waiting for one, whose requests were taken out before what is pending came
     * (see {@link #takeDue(boolean)}), and would otherwise wait for as long as the batch fills up again.
     *
     * @param chunk The chunk that was transmitted
     */
    private void endTransmission(Chunk<T> chunk) {
        if (!batching) {
            transmissionPermits.release();
            return;
        }
        lock.lock();
        try {
            if (chunk == probe) {
                probe = null;
                if (transmissionFailed) {
                    holdOffNextProbe();
                }
            }
            if (closed.get() || isHeldOff() || waitingForPermit.get() > 0) {
                transmissionPermits.release();
            } else if (sendNext(!chunk.isApart(), maxRequestElements) != null) {
                // Its success may have ended what held off the others
                dispatchDue();
            }
            transmissionEnded.signalAll();
        } finally {
            lock.unlock();
        }
    }

    /**
     * Takes the whole pending batch out for a calling thread to wait for the permits it needs, rather than one request
     * once it has a permit (see {@link #nextPending(int)}): with a threshold of one, for more elements at once than the
     * pending limits hold, and when closing. It leaves an empty batch for the next to accumulate into, and splits this
     * one into the requests it makes, within the request limits (see {@link PendingBatch#split(int, long)}). Each is
     * registered in {@link #outstanding} before the lock is released: a close then reports those the thread
     * dispatching them still waits to transmit, on its own thread and before it returns, where that thread would
     * report them once it stops waiting, possibly after the close returned.
     * <p>
     * Must be called while holding {@link #lock}.
     *
     * @param heldBack Whether elements had to wait: with a single attempt, each then goes alone as it would have
     *                 without a backoff, one failing taking no other with it
     * @return The chunks to dispatch, in order
     */
    private List<Chunk<T>> takeDue(boolean heldBack) {
        PendingBatch<T> due = pending;
        pending = newPendingBatch();
        flushDue = false;
        boolean alone = heldBack && !batching && maxConsecutiveFailures == 1;
        List<Chunk<T>> chunks = due.split(alone ? 1 : maxRequestElements, maxRequestBytes);
        outstanding.addAll(chunks);
        return chunks;
    }

    /**
     * Takes out the elements set aside whose delay is over, to be transmitted again in requests of their own, split
     * and registered as {@link #takeDue(boolean)} does. One failing altogether is then no sign of an outage, the
     * transport possibly accepting none of its elements ever (see {@link Chunk#isApart()}).
     * <p>
     * Must be called while holding {@link #lock}.
     *
     * @param all Whether to take every element, whatever is left of its delay
     * @return The chunks to dispatch, in order
     */
    private List<Chunk<T>> takeRejected(boolean all) {
        PendingBatch<T> due = newPendingBatch();
        due.prepend(all ? setAside.takeAll() : setAside.takeDue(System.nanoTime()));
        List<Chunk<T>> chunks = due.split(maxRequestElements, maxRequestBytes).stream().map(Chunk::apart).toList();
        outstanding.addAll(chunks);
        return chunks;
    }

    /**
     * Measures one element through {@link #elementSize}, or returns {@code 0} if sizes are not tracked. A
     * negative result, or a measurement throwing, counts as weightless: a byte limit going unenforced is better
     * than losing the element over a faulty estimate. A result past {@link #MAX_ELEMENT_BYTES} counts as that
     * much, so that two huge ones cannot add up to a size under the limits, sent in one request.
     *
     * @param element The element to measure
     * @return The estimated size of the element in bytes, between {@code 0} and {@link #MAX_ELEMENT_BYTES}
     */
    private long sizeOf(T element) {
        if (elementSize == null) {
            return 0;
        }
        try {
            return Math.clamp(elementSize.applyAsLong(element), 0, MAX_ELEMENT_BYTES);
        } catch (Throwable e) {
            // Throwable: measuring a self-referencing element overflows the stack, which would escape add()
            // between appending the elements and accounting for them
            log.warn("Unhandled exception thrown while measuring a {}, counting it as empty", elementNoun, e);
            return 0;
        }
    }

    /**
     * Logs the elements a trim discarded to keep the pending batch within {@code maxPendingBytes}.
     *
     * @param oversized The elements discarded
     */
    private void logOversized(Chunk<T> oversized) {
        logExcess("Discarding {} oldest or too heavy {}(s) after exceeding the maximum pending size of {} bytes"
                        + EXCESS_ERROR_NOTE,
                oversized.size(), elementNoun, maxPendingBytes);
    }

    /**
     * Logs a discard past a pending limit as an error, which the status logger shows by default, but once a minute at
     * most, and as a warning in between: while transmissions are held off, each element added discards another one.
     *
     * @param message    The message to log
     * @param parameters The parameters of the message
     */
    private void logExcess(String message, Object... parameters) {
        long now = System.nanoTime();
        long last = lastExcessErrorNanos.get();
        boolean shown = now - last >= EXCESS_ERROR_INTERVAL_NANOS && lastExcessErrorNanos.compareAndSet(last, now);
        log.log(shown ? Level.ERROR : Level.WARN, message, parameters);
    }

    /**
     * Puts back the elements of a transmission never attempted, acquiring its permit being interrupted for instance, at
     * the front of the current batch, or of what is set aside if they are to be sent apart (see
     * {@link Chunk#isApart()}), with the failure streaks they had. The oldest elements in excess are discarded if this
     * would grow what is pending past {@code maxPendingElements} or {@code maxPendingBytes}. Does nothing once a close
     * reported them.
     *
     * @param chunk The chunk to put back
     */
    private void requeue(Chunk<T> chunk) {
        Chunk<T> discarded;
        Chunk<T> oversized;
        lock.lock();
        try {
            if (!outstanding.remove(chunk)) {
                return;
            }
            if (chunk.isApart()) {
                setAside.prepend(chunk, System.nanoTime());
            } else {
                pending.prepend(chunk);
            }
            oversized = trimToBytes();
            discarded = trimToCount();
        } finally {
            lock.unlock();
        }
        reportExcess(discarded, oversized);
    }

    /**
     * Logs and reports the elements discarded for lack of room as others were put back, on the calling thread: where a
     * transmission completed, or where a dispatch failed while closing.
     *
     * @param discarded The elements in excess of {@code maxPendingElements}, or {@code null} if there are none
     * @param oversized The elements in excess of {@code maxPendingBytes}, or {@code null} if there are none
     */
    private void reportExcess(@Nullable Chunk<T> discarded, @Nullable Chunk<T> oversized) {
        if (discarded != null) {
            logExcess("Discarding {} oldest {}(s) after exceeding the maximum pending {}s of {} while retrying"
                            + EXCESS_ERROR_NOTE,
                    discarded.size(), elementNoun, elementNoun, maxPendingElements);
            report(discarded, notifier::dropped);
        }
        if (oversized != null) {
            logOversized(oversized);
            report(oversized, notifier::dropped);
        }
    }

    /**
     * Dispatches the chunks of a batch taken out for transmission (see {@link #takeDue(boolean)}), each being handed to
     * {@link #dispatchChunk(Chunk, boolean)} independently. Those it could not hand over are put back once all were
     * tried, last first, so that they keep their order in front of the batch rather than being retried,
     * reported or trimmed newest first.
     *
     * @param due     The chunks of the batch taken out, in order
     * @param fitting Whether the pending limits can hold those before the last, to wait for the end of a backoff
     */
    private void dispatch(List<Chunk<T>> due, boolean fitting) {
        List<Chunk<T>> undispatched = new ArrayList<>();
        for (Chunk<T> chunk : due) {
            // The last request goes in any case: those before it may all be refused for what they hold, which its
            // success tells from an outage
            if (!dispatchChunk(chunk, fitting && chunk != due.getLast())) {
                undispatched.add(chunk);
            }
        }
        for (Chunk<T> chunk : undispatched.reversed()) {
            requeue(chunk);
        }
    }

    /**
     * Dispatches a single chunk for transmission on a virtual thread of its own, once a transmission permit
     * is acquired, which may block the caller where the transmission itself never does.
     *
     * @param chunk   The chunk to dispatch
     * @param fitting Whether the pending limits can hold it, to wait for the end of a backoff
     * @return {@code true} if the chunk was handed to its transmission, or reported by a close meanwhile,
     *         {@code false} if it is still to be put back, never attempted
     */
    private boolean dispatchChunk(Chunk<T> chunk, boolean fitting) {
        try {
            if (!acquireTransmissionPermit()) {
                log.warn("Unable to transmit {} {}(s) within the remaining close budget, they will be reported as dropped",
                        chunk.size(), elementNoun);
                return false;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }

        // The rest of a batch waits for a backoff beginning meanwhile, but only that of a transport that is down
        boolean heldOff = fitting && isTransportDown() && isBackingOff() && !closed.get();
        if (!heldOff && transmit(chunk)) {
            return true;
        }
        transmissionPermits.release();
        return false;
    }

    /**
     * Starts the transmission of a chunk, whose permit the calling thread holds, on a virtual thread of its own.
     *
     * @param chunk The chunk to transmit
     * @return {@code true} if its transmission started, {@code false} if it is still to be put back
     */
    private boolean transmit(Chunk<T> chunk) {
        // Before its transmission starts, so that a close reports its elements as possibly delivered. One that
        // reported the chunk already shut the executor down first, and nothing is transmitted on top of its report
        chunk.dispatched(true);
        try {
            // Created on the thread calling the transport, which its timeout interrupts
            transmissionExecutor.execute(() -> new Transmission<>(transmissions, chunk, this::handleOutcome).run());
            return true;
        } catch (Throwable e) {
            // Throwable: an Error starting the thread, the memory running out say, would keep the permit for
            // good, a few of them wedging every later dispatch, and lose the chunks still to dispatch
            chunk.dispatched(false);
            if (!(e instanceof RejectedExecutionException)) {
                log.warn("Unable to start the transmission of {} {}(s), putting them back", chunk.size(), elementNoun, e);
            }
            return false;
        }
    }

    /**
     * Acquires one transmission permit, waiting indefinitely, or until {@link #closeDeadlineNanos} while a
     * bounded {@link #close(Duration)} is in progress. The wait is taken in slices of
     * {@link #PERMIT_WAIT_SLICE_NANOS}, so that a close beginning during it still bounds it.
     *
     * @return {@code true} if a permit was acquired, {@code false} if none was free by the close deadline
     */
    private boolean acquireTransmissionPermit() throws InterruptedException {
        waitingForPermit.incrementAndGet();
        try {
            while (true) {
                long deadline = closeDeadlineNanos;
                if (deadline != NO_DEADLINE) {
                    // Still tried once the budget is spent: a zero wait does not wait, but takes a free permit
                    return transmissionPermits.tryAcquire(Math.max(0, deadline - System.nanoTime()), NANOSECONDS);
                }
                if (transmissionPermits.tryAcquire(PERMIT_WAIT_SLICE_NANOS, NANOSECONDS)) {
                    return true;
                }
            }
        } finally {
            waitingForPermit.decrementAndGet();
        }
    }

    /**
     * Handles the outcome of a transmission, unless a close reported its chunk as dropped meanwhile, and
     * releases its permit.
     *
     * @param chunk      The chunk that was transmitted
     * @param result     The result the attempt completed with, or {@code null} if it completed exceptionally or
     *                   with {@code null} itself
     * @param throwable  The exception the attempt completed with, or {@code null} if it completed normally
     * @param startNanos The {@link System#nanoTime()} reading the transmission started at
     */
    private void handleOutcome(Chunk<T> chunk, @Nullable TransmissionResult<T> result, @Nullable Throwable throwable,
                               long startNanos) {
        long durationMillis = (System.nanoTime() - startNanos) / 1_000_000;
        try {
            handleResult(chunk, normalizeResult(chunk, result, throwable), durationMillis);
        } catch (Throwable e) {
            // Defensive: a bug in handleResult(), or a result inconsistent with the chunk, degrades it to
            // a failure rather than losing it without a trace
            log.warn("Unhandled exception while processing the result of a transmitted batch of {} {}(s), treating it as a failure",
                    chunk.size(), elementNoun, e);
            onTransmissionFailure(chunk, chunk, e, durationMillis);
        } finally {
            endTransmission(chunk);
        }
    }

    /**
     * Turns what the future of the transport completed with into a {@link TransmissionResult}, an exceptional
     * completion or a {@code null} result becoming a {@link TransmissionResult.Failure}, logged along with the
     * returned ones.
     *
     * @param chunk     The chunk that was transmitted, only used to phrase the warning logged
     * @param result    The result the future completed with, or {@code null} if it completed exceptionally
     *                  or with {@code null} itself
     * @param throwable The exception the future completed with, or {@code null} if it completed normally
     * @return A non-{@code null} result
     */
    private TransmissionResult<T> normalizeResult(Chunk<T> chunk, @Nullable TransmissionResult<T> result, @Nullable Throwable throwable) {
        if (throwable != null) {
            // A future derived by the transport, through thenApply() for instance, wraps the failure
            Throwable cause = throwable instanceof CompletionException && throwable.getCause() != null
                    ? throwable.getCause() : throwable;
            return TransmissionResult.failure(cause);
        }
        if (result == null) {
            log.warn("Transport returned a null result for a batch of {} {}(s), treating it as a failure",
                    chunk.size(), elementNoun);
            return TransmissionResult.failure(null);
        }
        return result;
    }

    /**
     * Handles a transmission result, a {@link TransmissionResult.PartialFailure} failing for the elements it rejected
     * only, matched by reference.
     *
     * @param chunk          The chunk that was transmitted, with the failure streaks its elements had before
     * @param result         The (normalized) result of the attempt
     * @param durationMillis The time the transmission took, in milliseconds
     */
    private void handleResult(Chunk<T> chunk, TransmissionResult<T> result, long durationMillis) {
        switch (result) {
            case TransmissionResult.Success<T> success -> onTransmissionSuccess(chunk, durationMillis);
            case TransmissionResult.Failure<T> failure ->
                    onTransmissionFailure(chunk, chunk, failure.cause(), durationMillis);
            case TransmissionResult.PartialFailure<T> partial -> {
                Chunk.Partition<T> partition = chunk.partition(partial.rejected());
                Chunk<T> rejected = partition.rejected();
                if (partition.foreign() > 0) {
                    // A transport breaking the contract, reporting equal copies rather than the elements it was
                    // given for instance, which would otherwise be injected into the batch
                    log.warn("Transport reported {} rejected {}(s) the batch of {} does not hold, ignoring them "
                                    + "(they must be the very instances it was given)",
                            partition.foreign(), elementNoun, chunk.size());
                }
                if (rejected.size() == 0) {
                    onTransmissionSuccess(chunk, durationMillis);
                } else {
                    onTransmissionFailure(chunk, rejected, partial.cause(), durationMillis);
                }
            }
        }
    }

    /**
     * Takes a transmitted chunk out of the registry for its result to be handled, unless a close reported it.
     * <p>
     * Must be called while holding {@link #lock}, until its elements are where a close finds them.
     *
     * @param chunk The chunk that was transmitted
     * @return {@code false} if its result is to be ignored
     */
    private boolean settle(Chunk<T> chunk) {
        if (!outstanding.remove(chunk)) {
            log.debug("Ignoring the result of a transmission of {} {}(s) that closing reported as dropped already",
                    chunk.size(), elementNoun);
            return false;
        }
        return true;
    }

    /**
     * Handles a successful transmission attempt, and notifies the listener.
     *
     * @param chunk          The chunk that was transmitted
     * @param durationMillis The time the transmission took, in milliseconds
     */
    private void onTransmissionSuccess(Chunk<T> chunk, long durationMillis) {
        lock.lock();
        try {
            if (!settle(chunk)) {
                return;
            }
            recordSuccess(chunk.size());
        } finally {
            lock.unlock();
        }
        notifier.succeeded(chunk.size(), durationMillis);
    }

    /**
     * Records that the transport answered, accepting elements: clears the failure and backoff state, so the next batch
     * is transmitted at the first opportunity again.
     * <p>
     * Must be called while holding {@link #lock}.
     *
     * @param count The number of elements accepted
     */
    private void recordSuccess(int count) {
        transmittedElements.add(count);
        lastSuccessNanos = System.nanoTime();
        lastAttemptFailed = false;
        transmissionFailed = false;
        failedProbes.set(0);
        failedInARow.set(0);
        retryNotBeforeNanos = NO_BACKOFF;
    }

    /**
     * Records that the transport failed to take elements, accepting others of the same request or not.
     * <p>
     * Must be called while holding {@link #lock}.
     *
     * @param rejected The elements not accepted, with the failure streaks they had before
     */
    private void recordFailure(Chunk<T> rejected) {
        failedTransmissions.increment();
        if (!rejected.isApart()) {
            transmissionFailed = true;
            if (rejected.isFirstAttempt()) {
                failedInARow.incrementAndGet();
            }
        }
    }

    /**
     * Whether the transport seems to be down (see {@link #OUTAGE_FAILURES}), rather than refusing elements for what
     * they hold, which must not hold back all the others. These do fail in a row once sent again, together, which is
     * why only elements never sent before count.
     *
     * @return {@code true} until it accepts elements again
     */
    private boolean isTransportDown() {
        return failedInARow.get() >= OUTAGE_FAILURES;
    }

    /**
     * Handles a transmission attempt that failed, in whole or in part: discards the elements that reached
     * {@code maxConsecutiveFailures}, each counting its own failures, and puts the others back at the front of the
     * current batch, so they are retried before any newer element, holding off the next attempt for as long as
     * {@link #backoff} decides, or sets them aside for that long if they are to be sent apart (see
     * {@link Chunk#isApart()}). Only once all of that is done, at once, is the failure logged and the listener
     * notified: a close finds every element however long the listener takes.
     *
     * @param chunk          The chunk that was transmitted
     * @param rejected       Its elements that were not accepted, with the failure streaks they had before
     * @param cause          The exception responsible for the failure, or {@code null} if none was reported
     * @param durationMillis The time the transmission took, in milliseconds
     */
    private void onTransmissionFailure(Chunk<T> chunk, Chunk<T> rejected, @Nullable Throwable cause,
                                       long durationMillis) {
        int accepted = chunk.size() - rejected.size();
        Chunk.AfterFailure<T> outcome = rejected.afterFailure(maxConsecutiveFailures);
        Chunk<T> retried = outcome.retried();
        // Without the lock, the policy being code of the application. As after a first failure if there is nothing to
        // retry
        long delayMillis = retryDelayMillis(Math.max(1, outcome.highestStreak()));
        Chunk<T> givenUp = null;
        Chunk<T> discarded = null;
        Chunk<T> oversized = null;
        lock.lock();
        try {
            if (!settle(chunk)) {
                return;
            }
            if (accepted > 0) {
                recordSuccess(accepted);
            } else {
                lastAttemptFailed = true;
            }
            recordFailure(rejected);
            if (!outcome.givenUp().isEmpty()) {
                givenUp = discard(outcome.givenUp(), "maximum consecutive transmission failures exceeded");
            }
            if (retried.size() > 0) {
                if (retried.isApart()) {
                    setAside.append(retried, System.nanoTime() + MILLISECONDS.toNanos(delayMillis));
                } else {
                    pending.prepend(retried);
                    applyBackoff(delayMillis);
                }
                oversized = trimToBytes();
                discarded = trimToCount();
            } else if (!batching && isTransportDown()) {
                // Or each new element would go to it on its own, where a batch waits for the next flush
                applyBackoff(delayMillis);
            }
        } finally {
            lock.unlock();
        }

        if (accepted > 0) {
            notifier.succeeded(accepted, durationMillis);
        }
        notifier.failed(rejected.size(), cause);
        if (givenUp != null) {
            log.error("Giving up on {} {}(s) after {} consecutive failed transmission attempts, they will be discarded",
                    givenUp.size(), elementNoun, maxConsecutiveFailures, cause);
            // Directly, under the permit the transmission still holds, so that awaitPendingTransmissions()
            // waits for it too
            report(givenUp, notifier::dropped);
        }
        if (retried.size() > 0) {
            // Every attempt, a listener being otherwise the only way to learn of an outage before it costs
            // elements
            log.warn("Failed to transmit {} {}(s), {} consecutive failure(s) so far, retrying later",
                    retried.size(), elementNoun, outcome.highestStreak(), cause);
            reportExcess(discarded, oversized);
        }
    }

    /**
     * Asks {@link #backoff} how long to wait before the next attempt.
     *
     * @param consecutiveFailures The highest failure streak among the elements kept for a retry, {@code 1} if there
     *                            are none
     * @return The delay in milliseconds, {@code 0} for none
     */
    private long retryDelayMillis(int consecutiveFailures) {
        try {
            return Math.max(0, backoff.delayMillis(consecutiveFailures));
        } catch (Throwable e) {
            // Throwable: anything escaping would keep the elements from being put back
            log.warn("Unhandled exception thrown by a BackoffPolicy, retrying without backing off", e);
            return 0;
        }
    }

    /**
     * Holds off the next transmission for the given delay, only ever pushing the deadline further out: a shorter
     * delay, of another chunk failing for the first time, must not cut short a longer one.
     * <p>
     * Must be called while holding {@link #lock}.
     *
     * @param delayMillis The delay in milliseconds, {@code 0} for none
     */
    private void applyBackoff(long delayMillis) {
        if (delayMillis <= 0) {
            return;
        }

        long deadline = System.nanoTime() + MILLISECONDS.toNanos(delayMillis);
        long current = retryNotBeforeNanos;
        if (current == NO_BACKOFF || deadline - current > 0) {
            retryNotBeforeNanos = deadline;
        }
        log.debug("Holding off the next transmission for {}ms", delayMillis);
    }

    /**
     * Flushes the current batch and waits, indefinitely, for every pending transmission (including that
     * final one) to complete; prefer {@link #close(Duration)}, which bounds that wait, for a transport whose
     * future is not guaranteed to complete.
     * <p>
     * Never throws: an interruption while waiting is caught, re-flagged on the current thread, and logged.
     */
    public void close() {
        close(null);
    }

    /**
     * Flushes the current batch, along with the elements set aside whatever is left of their delay, and waits for
     * every pending transmission, those final ones included, to complete, so that the resources of the transport
     * function can be released right after. It also waits for the listener to return from the notifications of
     * elements dropped before, which run on threads of their own that the JVM exiting once closed would cut short.
     * <p>
     * What a failed request puts back meanwhile is sent again once its backoff is over, as long as that leaves it time.
     * The elements rejected out of a request accepted in part do not have the close wait for another try, and only go
     * along with such a retry.
     * <p>
     * What is left once that wait is over, put back or given up on by a failing final transmission, held by one not
     * completed in time, or by a thread still waiting to transmit it, is reported through
     * {@link BatcherListener#onDropped(List, String)} before this returns, giving a dead-letter sink a last chance
     * to save it. A transmission completing later has its result ignored, its
     * elements being possibly delivered as well as reported.
     * <p>
     * Only the first call closes: a later one waits for it to be over, within its own timeout, rather than
     * waiting again for the transmissions it gave up on.
     *
     * @param timeout The maximum time to wait for pending transmissions and notifications to complete, or
     *                {@code null} to wait indefinitely, sending nothing again, which is only safe for a
     *                transport always completing its future and a listener always returning
     */
    public void close(@Nullable Duration timeout) {
        if (closed.getAndSet(true)) {
            awaitFirstClose(timeout);
            return;
        }
        try {
            closeOnce(timeout);
        } finally {
            // Even after an Error, which would otherwise leave a later close without a timeout waiting for good
            closeCompleted.countDown();
        }
    }

    /**
     * Closes this engine, as the first call of {@link #close(Duration)} does.
     *
     * @param timeout The maximum time to wait for pending transmissions and notifications to complete, or
     *                {@code null} to wait indefinitely
     */
    private void closeOnce(@Nullable Duration timeout) {
        if (timeout != null) {
            closeDeadlineNanos = System.nanoTime() + MILLISECONDS.toNanos(Durations.toMillisWithinYear(timeout));
        }
        try {
            long failuresBefore;
            boolean completed;
            do {
                failuresBefore = failedTransmissions.sum();
                // Forced, whatever the backoff the first time, and the delay of what is set aside every time
                flush(true);
                completed = awaitPendingTransmissions(nanosUntilCloseDeadline());
                // Only after a failure: what no thread could be started for would be tried over and over
            } while (completed && failedTransmissions.sum() > failuresBefore && awaitRetry());
            if (!completed) {
                log.warn("Gave up waiting for pending transmissions to complete after {}", timeout);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("Interrupted while waiting for pending transmissions to complete");
        } finally {
            TransmissionTimeouts timeouts = transmissions.timeouts();
            if (timeouts != null) {
                // Those still in flight keep their timeout, which ends what their transport still does
                timeouts.close();
            }
            transmissionExecutor.shutdown();
            // Past it, a drop is notified on the thread dropping its elements, so that the wait misses none
            notifier.awaitDropNotifications(nanosUntilCloseDeadline());
            reportRemainingAsDropped();
        }
    }

    /**
     * Waits for the end of the backoff in effect, for a close to send again what a failure put back. What is set aside
     * is not worth a wait, the transport having refused it for what it holds.
     *
     * @return {@code false}, without waiting, if nothing was put back, if no backoff paces the retries, or if the one
     *         in effect outlasts the time left to close, always so without a deadline
     */
    private boolean awaitRetry() throws InterruptedException {
        long delayNanos;
        lock.lock();
        try {
            if (pending.isEmpty() || backoff == BackoffPolicy.NO_DELAY) {
                return false;
            }
            long notBefore = retryNotBeforeNanos;
            delayNanos = notBefore == NO_BACKOFF ? 0 : Math.max(0, notBefore - System.nanoTime());
        } finally {
            lock.unlock();
        }
        if (delayNanos >= nanosUntilCloseDeadline()) {
            return false;
        }
        NANOSECONDS.sleep(delayNanos);
        return true;
    }

    /**
     * Waits, at most the given time, for the first {@link #close(Duration)} to be over, an interruption ending
     * the wait.
     *
     * @param timeout The maximum time to wait, or {@code null} to wait indefinitely
     */
    private void awaitFirstClose(@Nullable Duration timeout) {
        try {
            if (timeout == null) {
                closeCompleted.await();
            } else if (!closeCompleted.await(Durations.toMillisWithinYear(timeout), MILLISECONDS)) {
                log.warn("Gave up waiting for the close in progress to complete after {}", timeout);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("Interrupted while waiting for the close in progress to complete");
        }
    }

    /**
     * Reports what is left once closed as dropped, on the calling thread, the executor being shut down by then: what
     * was discarded and not reported yet, what is still pending or set aside, and the chunks still registered. All of
     * it is taken out at once, as the results still arriving move elements from one to the other.
     */
    private void reportRemainingAsDropped() {
        Map<Chunk<T>, String> discarded;
        List<T> remaining;
        List<Chunk<T>> taken;
        lock.lock();
        try {
            discarded = new LinkedHashMap<>(unreported);
            unreported.clear();
            pending.prepend(setAside.takeAll());
            remaining = pending.drain();
            taken = new ArrayList<>(outstanding);
            outstanding.clear();
        } finally {
            lock.unlock();
        }
        discarded.forEach((chunk, reason) -> notifier.dropped(chunk.elements(), reason));
        if (!remaining.isEmpty()) {
            log.error("Discarding {} {}(s) still pending once closed, they were never successfully transmitted",
                    remaining.size(), elementNoun);
            notifier.dropped(remaining, "still pending when closed");
        }
        reportOutstandingAsDropped(taken);
    }

    /**
     * Reports the elements of the chunks still registered once closed as dropped, on the calling thread: those a
     * thread still waits to transmit, never attempted, rather than leaving them to that thread, and those of the
     * transmissions still in flight, rather than losing them along with a transport that never answers.
     *
     * @param taken The chunks, in any order
     */
    private void reportOutstandingAsDropped(List<Chunk<T>> taken) {
        // Oldest first, the registry keeping no order
        taken.sort(Comparator.comparingLong(Chunk::sequence));
        List<T> unsent = new ArrayList<>();
        List<T> inFlight = new ArrayList<>();
        for (Chunk<T> chunk : taken) {
            (chunk.isDispatched() ? inFlight : unsent).addAll(chunk.elements());
        }
        if (!unsent.isEmpty()) {
            log.error("Discarding {} {}(s) still waiting for a transmission slot once closed, they were never successfully transmitted",
                    unsent.size(), elementNoun);
            notifier.dropped(Collections.unmodifiableList(unsent), "still pending when closed");
        }
        if (!inFlight.isEmpty()) {
            log.error("Discarding {} {}(s) whose transmission was still in flight once closed, they may still be delivered",
                    inFlight.size(), elementNoun);
            notifier.dropped(Collections.unmodifiableList(inFlight), "still in flight when closed");
        }
    }

    /**
     * Waits, indefinitely, until every transmission dispatched so far has completed and its result was handled,
     * for a test to check what came of it: {@link #close(Duration)} bounds the same wait.
     *
     * @throws InterruptedException If the current thread is interrupted while waiting
     */
    public void awaitPendingTransmissions() throws InterruptedException {
        awaitPendingTransmissions(-1);
    }

    /**
     * The time left until {@link #closeDeadlineNanos}, bounding the waits of a close.
     *
     * @return The time left in nanoseconds, never negative, or {@code -1} to wait indefinitely while no deadline
     *         is in effect
     */
    private long nanosUntilCloseDeadline() {
        long deadline = closeDeadlineNanos;
        // Clamped at zero, a negative timeout meaning to wait indefinitely
        return deadline == NO_DEADLINE ? -1 : Math.max(0, deadline - System.nanoTime());
    }

    /**
     * Waits until every currently dispatched transmission has completed, or the given time elapses.
     *
     * @param timeoutNanos The maximum time to wait, in nanoseconds, or a negative value to wait indefinitely
     * @return {@code true} if every pending transmission completed, {@code false} if the timeout elapsed first
     */
    private boolean awaitPendingTransmissions(long timeoutNanos) throws InterruptedException {
        if (timeoutNanos < 0) {
            transmissionPermits.acquire(maxConcurrentTransmissions);
            transmissionPermits.release(maxConcurrentTransmissions);
            return true;
        }
        if (transmissionPermits.tryAcquire(maxConcurrentTransmissions, timeoutNanos, NANOSECONDS)) {
            transmissionPermits.release(maxConcurrentTransmissions);
            return true;
        }
        return false;
    }

}
