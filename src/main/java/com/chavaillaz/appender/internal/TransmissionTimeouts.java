package com.chavaillaz.appender.internal;

import static java.util.concurrent.TimeUnit.MILLISECONDS;

import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;

import org.apache.logging.log4j.Logger;
import org.apache.logging.log4j.status.StatusLogger;
import org.jspecify.annotations.Nullable;

/**
 * Times the transmissions of an engine out, on a platform thread of its own: the transports to time out may well be
 * what keeps every virtual thread from running, each waiting inside {@code synchronized} code holding a carrier
 * thread on Java 21 to 23.
 * <p>
 * For the same reason, that thread waits for no lock the transmissions take, as it would with a
 * {@link java.util.concurrent.ScheduledThreadPoolExecutor}: queued behind a virtual thread that no carrier is left to
 * run, it would wait for good, and so would they.
 * <p>
 * The thread starts with the first transmission, and ends once this is closed. The transmissions a close gave up on
 * are still timed out, which ends what their transport does. Those whose transport returned, which hold no thread
 * while they wait for their answer, are left to a virtual thread each, a servlet container reporting a platform
 * thread that outlives its application as a leak. Those whose transport is still being called keep the thread until
 * that call is over, or timed out: they may be what keeps the virtual threads from running.
 */
final class TransmissionTimeouts {

    /**
     * The status logger of Log4j2 rather than an application logger, which would feed these diagnostics back
     * into the appender they are about (see {@link Batcher}).
     */
    private static final Logger log = StatusLogger.getLogger();

    /**
     * The timeouts of the transmissions in flight, the first to elapse first, since they all take as long.
     */
    private final Queue<Timeout> pending = new ConcurrentLinkedQueue<>();

    private final ThreadFactory threadFactory;

    private final ThreadFactory virtualThreadFactory;

    private final long timeoutNanos;

    /**
     * Whether a thread runs the timeouts, or is being started to.
     */
    private final AtomicBoolean running = new AtomicBoolean();

    /**
     * The thread running the timeouts, {@code null} until it started.
     */
    private final AtomicReference<@Nullable Thread> thread = new AtomicReference<>();

    /**
     * Whether {@link #thread} found nothing in flight, and waits to be woken up rather than for a timeout.
     */
    private volatile boolean idle;

    private volatile boolean closed;

    /**
     * Creates the timeouts of an engine.
     *
     * @param timeoutMillis        How long a transmission waits for its answer, in milliseconds
     * @param threadFactory        Creates the thread running them, a platform thread
     * @param virtualThreadFactory Creates the virtual threads running those left once closed
     */
    TransmissionTimeouts(long timeoutMillis, ThreadFactory threadFactory, ThreadFactory virtualThreadFactory) {
        this.timeoutNanos = MILLISECONDS.toNanos(timeoutMillis);
        this.threadFactory = threadFactory;
        this.virtualThreadFactory = virtualThreadFactory;
    }

    /**
     * Starts the timeout of a transmission, even once closed: a transmission may only get to run then.
     *
     * @param action What to do once it elapsed, unless cancelled before
     * @return The timeout, to cancel once the transmission is answered
     */
    Timeout start(Runnable action) {
        Timeout timeout = new Timeout(action);
        pending.add(timeout);
        if (running.compareAndSet(false, true)) {
            try {
                threadFactory.newThread(this::run).start();
            } catch (Throwable e) {
                // Throwable: an Error, the system being out of threads for instance. Left to the next transmission
                running.set(false);
                pending.remove(timeout);
                throw e;
            }
        } else if (idle) {
            LockSupport.unpark(thread.get());
        }
        return timeout;
    }

    /**
     * Ends the thread, once no transport is being called any more.
     */
    void close() {
        closed = true;
        LockSupport.unpark(thread.get());
    }

    /**
     * Runs the timeouts elapsing, until closed with none left.
     */
    private void run() {
        thread.set(Thread.currentThread());
        do {
            try {
                while (!closed || !pending.isEmpty()) {
                    // Whatever an action did, an interrupted thread never waiting again
                    Thread.interrupted();
                    if (closed) {
                        leaveToVirtualThreads();
                    }
                    Timeout next = pending.peek();
                    if (next == null) {
                        awaitTransmission();
                    } else {
                        awaitTimeout(next);
                    }
                }
            } finally {
                // Even after an Error, for the next transmission to start another thread
                running.set(false);
            }
            // Unless one was added since, relying on this thread
        } while (!pending.isEmpty() && running.compareAndSet(false, true));
    }

    /**
     * Waits until a transmission starts, or this is closed.
     */
    private void awaitTransmission() {
        // First, so that one starting from here on wakes this thread up, where one started before is seen here
        idle = true;
        if (pending.isEmpty() && !closed) {
            LockSupport.park(this);
        }
        idle = false;
    }

    /**
     * Waits until the given timeout elapses, then runs it unless it was cancelled or left to a virtual thread
     * meanwhile.
     *
     * @param timeout The first timeout to elapse
     */
    private void awaitTimeout(Timeout timeout) {
        long remainingNanos = timeout.remainingNanos();
        if (remainingNanos > 0) {
            LockSupport.parkNanos(this, remainingNanos);
        } else if (pending.remove(timeout)) {
            timeout.elapse();
        }
    }

    /**
     * Starts a virtual thread for each timeout left whose transport returned. The timeout stays with the calling
     * thread until that one runs and takes it over, since no carrier may be left to run it.
     */
    private void leaveToVirtualThreads() {
        for (Timeout timeout : pending) {
            if (timeout.transportReturned && timeout.successor.get() == null) {
                try {
                    Thread successor = virtualThreadFactory.newThread(() -> takeOver(timeout));
                    timeout.successor.set(successor);
                    successor.start();
                } catch (Throwable e) {
                    // Throwable: an Error, the memory running out for instance. This thread goes on with it then
                    log.warn("Unable to leave the timeout of a transmission to a virtual thread", e);
                }
            }
        }
    }

    /**
     * Takes a timeout over from the platform thread, which ends unless others need it, and waits until it elapses or
     * is cancelled.
     *
     * @param timeout The timeout to run on the calling thread, one of its own
     */
    private void takeOver(Timeout timeout) {
        if (!pending.remove(timeout)) {
            return;
        }
        LockSupport.unpark(thread.get());
        long remainingNanos = timeout.remainingNanos();
        while (remainingNanos > 0 && timeout.action.get() != null) {
            LockSupport.parkNanos(this, remainingNanos);
            remainingNanos = timeout.remainingNanos();
        }
        timeout.elapse();
    }

    /**
     * The timeout of a transmission.
     */
    final class Timeout {

        /**
         * What to do once it elapsed, {@code null} once cancelled: it holds on to the elements of the transmission,
         * and the thread waiting for this timeout holds on to it until then.
         */
        private final AtomicReference<@Nullable Runnable> action;

        private final long deadlineNanos = System.nanoTime() + timeoutNanos;

        /**
         * Whether the transport returned, the transmission holding no thread from there on.
         */
        private volatile boolean transportReturned;

        /**
         * The virtual thread taking this timeout over once closed, {@code null} until one was created.
         */
        private final AtomicReference<@Nullable Thread> successor = new AtomicReference<>();

        private Timeout(Runnable action) {
            this.action = new AtomicReference<>(action);
        }

        /**
         * Tells that the transport returned the future of its answer, without waiting for it.
         */
        void transportReturned() {
            transportReturned = true;
            if (closed) {
                LockSupport.unpark(thread.get());
            }
        }

        /**
         * Cancels this timeout, the transmission being over.
         */
        void cancel() {
            action.set(null);
            pending.remove(this);
            if (closed) {
                LockSupport.unpark(thread.get());
                LockSupport.unpark(successor.get());
            }
        }

        private long remainingNanos() {
            return deadlineNanos - System.nanoTime();
        }

        /**
         * Runs the action of this timeout, unless it was cancelled.
         */
        private void elapse() {
            Runnable elapsed = action.get();
            if (elapsed != null) {
                try {
                    elapsed.run();
                } catch (Throwable e) {
                    // Throwable: the memory running out for instance, which must not end the thread timing the others out
                    log.warn("Unhandled exception while timing a transmission out", e);
                }
            }
        }

    }

}
