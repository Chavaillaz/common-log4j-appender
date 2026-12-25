package com.chavaillaz.appender.internal;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@DisplayName("Transmission timeouts")
class TransmissionTimeoutsTest {

    /**
     * The threads created by {@link #threadFactory}, in order.
     */
    private final List<Thread> threads = new CopyOnWriteArrayList<>();

    private final ThreadFactory threadFactory = task -> {
        Thread thread = new Thread(task, "timeouts-test");
        thread.setDaemon(true);
        threads.add(thread);
        return thread;
    };

    /**
     * The threads created by {@link #virtualThreadFactory}, in order.
     */
    private final List<Thread> virtualThreads = new CopyOnWriteArrayList<>();

    private final ThreadFactory virtualThreadFactory = task -> {
        Thread thread = Thread.ofVirtual().unstarted(task);
        virtualThreads.add(thread);
        return thread;
    };

    private final TransmissionTimeouts timeouts = new TransmissionTimeouts(20, threadFactory, virtualThreadFactory);

    @AfterEach
    void tearDown() {
        timeouts.close();
    }

    @Test
    @DisplayName("Runs each timeout once it elapsed, in order, except those cancelled before")
    void testRunsTheTimeoutsNotCancelled() throws Exception {
        // given
        var elapsed = new CopyOnWriteArrayList<String>();
        var cancelled = new CountDownLatch(1);
        var last = new CountDownLatch(1);
        long start = System.nanoTime();

        // when: the first one leaves the time to cancel the next, and the last one tells that all had their turn
        timeouts.start(() -> {
            elapsed.add("first");
            assertThatCode(cancelled::await).doesNotThrowAnyException();
        });
        TransmissionTimeouts.Timeout answered = timeouts.start(() -> elapsed.add("answered"));
        timeouts.start(() -> elapsed.add("second"));
        timeouts.start(last::countDown);
        answered.cancel();
        cancelled.countDown();

        // then
        assertThat(last.await(10, SECONDS)).as("The last timeout should have elapsed").isTrue();
        assertThat(System.nanoTime() - start).isGreaterThanOrEqualTo(20_000_000);
        assertThat(elapsed).containsExactly("first", "second");
    }

    @Test
    @DisplayName("Starts its thread with the first timeout, and ends it once closed with no transport being called")
    void testThreadLivesWithTheTimeouts() throws Exception {
        // given
        var timeouts = new TransmissionTimeouts(3_600_000, threadFactory, virtualThreadFactory);
        assertThat(threads).isEmpty();
        TransmissionTimeouts.Timeout answered = timeouts.start(() -> {
            // Never elapses
        });
        TransmissionTimeouts.Timeout abandoned = timeouts.start(() -> {
            // Never elapses
        });
        answered.cancel();

        // when
        timeouts.close();

        // then: it stays for the transport still being called, and no longer
        assertThat(threads).hasSize(1);
        assertThat(threads.getFirst().isAlive()).isTrue();

        // when
        abandoned.cancel();

        // then
        assertThat(threads.getFirst().join(Duration.ofSeconds(10))).as("The thread should have ended").isTrue();
        assertThat(threads).hasSize(1);
        assertThat(virtualThreads).isEmpty();
    }

    @ParameterizedTest(name = "Transport returned before the close: {0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("Leaves to a virtual thread the timeout of a transmission whose transport returned, once closed")
    void testTimeoutIsLeftToAVirtualThread(boolean returnedBefore) throws Exception {
        // given
        var timeouts = new TransmissionTimeouts(3_600_000, threadFactory, virtualThreadFactory);
        TransmissionTimeouts.Timeout abandoned = timeouts.start(() -> {
            // Never elapses
        });
        List<Runnable> steps = List.of(abandoned::transportReturned, timeouts::close);

        // when
        (returnedBefore ? steps : steps.reversed()).forEach(Runnable::run);

        // then: that one waits instead, until the transmission is answered
        assertThat(threads.getFirst().join(Duration.ofSeconds(10))).as("The thread should have ended").isTrue();
        assertThat(virtualThreads).hasSize(1);
        // Either state, the first updates of Java 21 telling WAITING of a virtual thread parked for a time as well
        awaitState(virtualThreads.getFirst(), Thread.State.TIMED_WAITING, Thread.State.WAITING);

        // when
        abandoned.cancel();

        // then
        assertThat(virtualThreads.getFirst().join(Duration.ofSeconds(10))).as("The virtual thread should have ended").isTrue();
    }

    @Test
    @DisplayName("Still runs the timeout of a transmission whose transport returned, once closed")
    void testTimeoutLeftToAVirtualThreadElapses() throws Exception {
        // given
        var elapsed = new CountDownLatch(1);

        // when
        timeouts.start(elapsed::countDown).transportReturned();
        timeouts.close();

        // then
        assertThat(elapsed.await(10, SECONDS)).as("The timeout should have elapsed").isTrue();
        assertThat(threads.getFirst().join(Duration.ofSeconds(10))).as("The thread should have ended").isTrue();
    }

    @ParameterizedTest(name = "Virtual thread failing to start: {0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("Runs the timeouts left on its own thread as long as no virtual thread runs")
    void testTimeoutElapsesWithoutAVirtualThread(boolean failing) throws Exception {
        // given: no carrier thread left to run the virtual thread, or no memory to start it
        var timeouts = new TransmissionTimeouts(20, threadFactory, task -> new Thread(task) {
            @Override
            public void start() {
                if (failing) {
                    throw new OutOfMemoryError("Expected by the test");
                }
            }
        });
        var elapsed = new CopyOnWriteArrayList<Thread>();
        TransmissionTimeouts.Timeout abandoned = timeouts.start(() -> elapsed.add(Thread.currentThread()));

        // when
        abandoned.transportReturned();
        timeouts.close();

        // then
        assertThat(threads.getFirst().join(Duration.ofSeconds(10))).as("The thread should have ended").isTrue();
        assertThat(elapsed).containsExactly(threads.getFirst());
    }

    @Test
    @DisplayName("Runs the timeout of a transmission that only gets to run once closed")
    void testTimeoutStartedOnceClosed() throws Exception {
        // given
        timeouts.start(() -> {
            // Nothing to do
        });
        timeouts.close();
        assertThat(threads.getFirst().join(Duration.ofSeconds(10))).as("The thread should have ended").isTrue();
        var elapsed = new CountDownLatch(1);

        // when
        timeouts.start(elapsed::countDown);

        // then: on a thread of its own, which ends with it
        assertThat(elapsed.await(10, SECONDS)).as("The timeout should have elapsed").isTrue();
        assertThat(threads).hasSize(2);
        assertThat(threads.getLast().join(Duration.ofSeconds(10))).as("The thread should have ended").isTrue();
    }

    @Test
    @DisplayName("Wakes its thread up for a transmission starting while none is in flight")
    void testIdleThreadIsWokenUp() throws Exception {
        // given: a thread left with no timeout to wait for
        timeouts.start(() -> {
            // Never elapses
        }).cancel();
        awaitState(threads.getFirst(), Thread.State.WAITING);
        var elapsed = new CountDownLatch(1);

        // when
        timeouts.start(elapsed::countDown);

        // then
        assertThat(elapsed.await(10, SECONDS)).as("The timeout should have elapsed").isTrue();
        assertThat(threads).hasSize(1);
    }

    @ParameterizedTest(name = "Answered: {0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("Ends its thread, once closed, as soon as the last transport being called returns, or its transmission is answered")
    void testThreadEndsOnceTheLastTransportReturns(boolean answered) throws Exception {
        // given: a thread waiting for the timeout of a transmission that only got to run once closed
        var timeouts = new TransmissionTimeouts(3_600_000, threadFactory, virtualThreadFactory);
        timeouts.close();
        TransmissionTimeouts.Timeout abandoned = timeouts.start(() -> {
            // Never elapses
        });
        awaitState(threads.getFirst(), Thread.State.TIMED_WAITING);

        // when
        if (answered) {
            abandoned.cancel();
        } else {
            abandoned.transportReturned();
        }

        // then: a transport that returned leaves its timeout to a virtual thread
        assertThat(threads.getFirst().join(Duration.ofSeconds(10))).as("The thread should have ended").isTrue();
        assertThat(virtualThreads).hasSize(answered ? 0 : 1);
        abandoned.cancel();
    }

    @Test
    @DisplayName("Goes on after a timeout that fails, or leaves its thread interrupted")
    void testSurvivesWhatATimeoutDoes() throws Exception {
        // given
        var elapsed = new CountDownLatch(1);

        // when
        timeouts.start(() -> {
            throw new StackOverflowError("Expected by the test");
        });
        timeouts.start(() -> Thread.currentThread().interrupt());
        timeouts.start(elapsed::countDown);

        // then
        assertThat(elapsed.await(10, SECONDS)).as("The last timeout should have elapsed").isTrue();
        assertThat(threads).hasSize(1);
        assertThat(threads.getFirst().isInterrupted()).as("An interrupted thread would never wait again").isFalse();
    }

    @Test
    @DisplayName("Starts its thread with a later timeout when it could not with the first one")
    void testThreadIsStartedAgainAfterAFailure() throws Exception {
        // given: a system out of threads for a while
        var exhausted = new AtomicBoolean(true);
        var timeouts = new TransmissionTimeouts(20, task -> {
            if (exhausted.getAndSet(false)) {
                throw new OutOfMemoryError("Expected by the test");
            }
            return threadFactory.newThread(task);
        }, virtualThreadFactory);
        var elapsed = new CopyOnWriteArrayList<String>();
        var last = new CountDownLatch(1);
        assertThatThrownBy(() -> timeouts.start(() -> elapsed.add("failed to start")))
                .isInstanceOf(OutOfMemoryError.class);

        // when
        timeouts.start(last::countDown);

        // then
        assertThat(last.await(10, SECONDS)).as("The timeout should have elapsed").isTrue();
        assertThat(elapsed).isEmpty();
        timeouts.close();
    }

    private static void awaitState(Thread thread, Thread.State... states) throws InterruptedException {
        long deadlineNanos = System.nanoTime() + SECONDS.toNanos(10);
        while (!List.of(states).contains(thread.getState())) {
            assertThat(System.nanoTime()).as("The thread should be " + List.of(states)).isLessThan(deadlineNanos);
            Thread.sleep(1);
        }
    }

}
