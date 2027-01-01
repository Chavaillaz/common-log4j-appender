package com.chavaillaz.appender.internal;

import static com.chavaillaz.appender.internal.Batcher.OUTAGE_FAILURES;
import static java.util.concurrent.CompletableFuture.completedFuture;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNoException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.lang.ref.WeakReference;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.status.StatusData;
import org.apache.logging.log4j.status.StatusListener;
import org.apache.logging.log4j.status.StatusLogger;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.chavaillaz.appender.DeliveryHealth;
import com.chavaillaz.appender.TransmissionResult;

/**
 * Focused tests proving {@link Batcher} is genuinely generic and transport-agnostic: unlike
 * {@link com.chavaillaz.appender.log4j.AbstractBatchLogDeliveryTest}, which exhaustively covers this same
 * accumulate/backpressure/retry behavior through the {@code Map<String,Object>}/Log4j2-flavored facade,
 * this class exercises {@link Batcher} directly, with a non-document element type and no Log4j2 concept in
 * sight, plus the {@link TransmissionResult} contract (including {@link TransmissionResult.PartialFailure} and a
 * transport completing asynchronously).
 */
@DisplayName("Batcher")
class BatcherTest {

    @Nested
    @DisplayName("When built")
    class Construction {

        @Test
        @DisplayName("Rejects a non-positive maximum number of concurrent transmissions at construction")
        void testRejectsNonPositiveMaxConcurrentTransmissions() {
            assertThatThrownBy(() -> Batcher.<String>builder()
                    .maxConcurrentTransmissions(0)
                    .transport(elements -> completedFuture(TransmissionResult.success()))
                    .build()).isInstanceOf(IllegalArgumentException.class);
        }

        @Test
        @DisplayName("Rejects a missing transport function at construction")
        void testRejectsMissingTransport() {
            assertThatThrownBy(() -> Batcher.builder().build()).isInstanceOf(NullPointerException.class);
        }

    }

    @Nested
    @DisplayName("Accumulating elements")
    class Accumulation {

        @Test
        @DisplayName("Rejects a null element before accumulating any of the elements given with it")
        void testRejectsNullElements() throws Exception {
            // given
            var transmitted = new CopyOnWriteArrayList<List<String>>();
            Batcher<String> batcher = batcher(2, elements -> {
                transmitted.add(elements);
                return completedFuture(TransmissionResult.success());
            }, BatcherListener.noop());

            // when
            assertThatThrownBy(() -> batcher.add(Arrays.asList("a", null))).isInstanceOf(NullPointerException.class);
            batcher.add(List.of("b", "c"));
            batcher.awaitPendingTransmissions();

            // then: nothing of the rejected call was kept, the batch stacking none of the elements before the null
            assertThat(transmitted).containsExactly(List.of("b", "c"));
        }

        @Test
        @DisplayName("Accumulates elements of an arbitrary type and transmits once the threshold is reached")
        void testAccumulatesAndTransmitsGenericElements() throws Exception {
            // given: a Batcher<String>, proving it has no dependency on any document/log4j type
            var transmitted = new CopyOnWriteArrayList<List<String>>();
            Batcher<String> batcher = batcher(2, elements -> {
                transmitted.add(elements);
                return completedFuture(TransmissionResult.success());
            }, BatcherListener.noop());

            // when
            batcher.add(List.of("a"));
            batcher.add(List.of("b"));
            batcher.awaitPendingTransmissions();

            // then: threshold of 2 was reached by "a" + "b"
            assertThat(transmitted).hasSize(1);
            assertThat(transmitted.get(0)).containsExactly("a", "b");

            // when: "c" alone is below the threshold, so it stays pending until explicitly flushed
            batcher.add(List.of("c"));
            batcher.awaitPendingTransmissions();
            assertThat(transmitted).hasSize(1);
            batcher.flush();
            batcher.awaitPendingTransmissions();

            // then
            assertThat(transmitted).hasSize(2);
            assertThat(transmitted.get(1)).containsExactly("c");
        }

        @Test
        @DisplayName("Never hands the transport an empty request, however low the flush threshold")
        void testNeverTransmitsAnEmptyBatch() throws Exception {
            // given: a non-positive threshold (allowed, meaning "no batching"), a pending cap keeping nothing
            // waiting, and a first attempt failing, which holds the next ones off for a minute
            var transmitted = new CopyOnWriteArrayList<List<String>>();
            var dropped = new CopyOnWriteArrayList<String>();
            Batcher<String> batcher = Batcher.<String>builder()
                    .flushThreshold(0)
                    .maxPendingElements(0)
                    .backoff(consecutiveFailures -> 60_000L)
                    .transport(elements -> {
                        transmitted.add(elements);
                        return completedFuture(TransmissionResult.failure(null));
                    })
                    .listener(new BatcherListener<>() {
                        @Override
                        public void onDropped(List<String> elements, String reason) {
                            dropped.addAll(elements);
                        }
                    })
                    .build();
            batcher.add(List.of("a"));
            batcher.awaitPendingTransmissions();

            // when: the next element is discarded on the way in, leaving nothing to send
            batcher.add(List.of("b"));
            batcher.awaitPendingTransmissions();

            // then: both were reported as discarded, and nothing was sent on behalf of the emptied batch
            awaitDropped(dropped, 2);
            assertThat(dropped).containsExactly("a", "b");
            assertThat(transmitted).containsExactly(List.of("a"));
        }

    }

    @Nested
    @DisplayName("When a transmission fails")
    class TransmissionFailure {

        @Test
        @DisplayName("Retries the batch on the next flush when a transmission fails")
        void testRetriesOnFailure() throws Exception {
            // given
            var attempts = new AtomicInteger();
            var succeed = new AtomicInteger(-1); // becomes true only once this many attempts have been made
            Batcher<String> batcher = batcher(1,
                    elements -> completedFuture(attempts.incrementAndGet() > succeed.get()
                            ? TransmissionResult.success()
                            : TransmissionResult.failure(null)),
                    BatcherListener.noop());
            succeed.set(1);

            // when
            batcher.add(List.of("poison"));
            batcher.awaitPendingTransmissions();
            batcher.flush(); // no-op: nothing pending yet, "poison" itself is still mid-retry cycle
            batcher.awaitPendingTransmissions();

            // then: the first attempt failed and was requeued, the second (triggered by the explicit flush
            // above, since threshold 1 alone would otherwise not retry a failing batch on every new element)
            // succeeded
            assertThat(attempts.get()).isEqualTo(2);
        }

        @Test
        @DisplayName("Reports dropped elements through the listener once MaxConsecutiveFailures is exceeded")
        void testGivesUpAfterMaxConsecutiveFailures() throws Exception {
            // given
            var dropped = new CopyOnWriteArrayList<String>();
            BatcherListener<String> listener = new BatcherListener<>() {
                @Override
                public void onDropped(List<String> elements, String reason) {
                    dropped.addAll(elements);
                }
            };
            int maxConsecutiveFailures = 2;
            Batcher<String> batcher = Batcher.<String>builder()
                    .flushThreshold(10)
                    .maxPendingElements(10)
                    .maxConsecutiveFailures(maxConsecutiveFailures)
                    .transport(elements -> completedFuture(TransmissionResult.failure(null)))
                    .listener(listener)
                    .build();
            batcher.add(List.of("poison"));

            // when: retried (via flush(), since the flush threshold of 10 is never reached on its own) until
            // the limit of consecutive failures is reached
            for (int i = 0; i < maxConsecutiveFailures; i++) {
                batcher.flush();
                batcher.awaitPendingTransmissions();
            }

            // then
            assertThat(dropped).containsExactly("poison");
        }

        @Test
        @DisplayName("Holds off retrying while the backoff policy says to wait, then retries once it elapses")
        void testBackoffHoldsOffRetries() throws Exception {
            // given
            var attempts = new AtomicInteger();
            Batcher<String> batcher = Batcher.<String>builder()
                    .flushThreshold(10)
                    .maxConsecutiveFailures(0)
                    .backoff(consecutiveFailures -> 200)
                    .transport(elements -> {
                        attempts.incrementAndGet();
                        return completedFuture(TransmissionResult.failure(null));
                    })
                    .listener(BatcherListener.noop())
                    .build();
            batcher.add(List.of("a"));

            // when: a first attempt fails
            batcher.flush();
            batcher.awaitPendingTransmissions();

            // then: the next flush is held off rather than immediately hammering the failing transport again
            assertThat(attempts.get()).isEqualTo(1);
            assertThat(batcher.health().status()).isEqualTo(DeliveryHealth.Status.BACKING_OFF);
            batcher.flush();
            batcher.awaitPendingTransmissions();
            assertThat(attempts.get()).as("The retry should have been held off by the backoff").isEqualTo(1);

            // when: the backoff elapses
            awaitBackoffElapsed(batcher);
            batcher.flush();
            batcher.awaitPendingTransmissions();

            // then: retrying resumes on its own, without any further prompting
            assertThat(attempts.get()).isEqualTo(2);
        }

        @Test
        @DisplayName("Backs off without batching once a hundred requests failed in a row, with nothing to retry")
        void testBacksOffWithNothingToRetry() throws Exception {
            // given: a transport that is down, and a single attempt per element
            var attempts = new AtomicInteger();
            Batcher<String> batcher = sendingOneByOne(failingFirst(Integer.MAX_VALUE, attempts))
                    .maxRequestElements(0)
                    .maxConsecutiveFailures(1)
                    .build();

            // when
            for (String element : elements(OUTAGE_FAILURES + 5)) {
                batcher.add(List.of(element));
                batcher.awaitPendingTransmissions();
            }

            // then: the last ones wait
            assertThat(attempts).hasValue(OUTAGE_FAILURES);
            assertThat(batcher.metrics().pendingElements()).isEqualTo(5);
            assertThat(batcher.health().status()).isEqualTo(DeliveryHealth.Status.BACKING_OFF);

            // when
            batcher.close();

            // then: they went in one last request
            assertThat(attempts).hasValue(OUTAGE_FAILURES + 1);
        }

        @ParameterizedTest(name = "by a flush: {0}")
        @ValueSource(booleans = {true, false})
        @DisplayName("Sends each element held back alone with a single attempt, one failing taking no other with it")
        void testSendsElementsHeldBackAloneWithASingleAttempt(boolean flushed) throws Exception {
            // given: a transport that is down, but for a transmission still in flight
            var slowAnswer = new CompletableFuture<TransmissionResult<String>>();
            var transmitted = new CopyOnWriteArrayList<List<String>>();
            Batcher<String> batcher = sendingOneByOne(elements -> {
                        transmitted.add(elements);
                        return elements.contains("slow")
                                ? slowAnswer
                                : completedFuture(TransmissionResult.failure(null));
                    })
                    .maxRequestElements(0)
                    .maxConcurrentTransmissions(2)
                    .maxConsecutiveFailures(1)
                    .build();
            batcher.add(List.of("slow"));
            elements(OUTAGE_FAILURES).forEach(element -> batcher.add(List.of(element)));
            awaitStatus(batcher, DeliveryHealth.Status.BACKING_OFF);
            batcher.add(List.of("a"));
            batcher.add(List.of("b"));

            // when: its success ends the backoff
            slowAnswer.complete(TransmissionResult.success());
            batcher.awaitPendingTransmissions();
            if (flushed) {
                batcher.flush();
            } else {
                batcher.add(List.of("c"));
            }
            batcher.awaitPendingTransmissions();

            // then
            assertThat(transmitted).contains(List.of("a"), List.of("b"));

            // when: others are added together, none waiting before them
            batcher.add(List.of("d", "e"));
            batcher.awaitPendingTransmissions();

            // then
            assertThat(transmitted).contains(List.of("d", "e"));
        }

        @Test
        @DisplayName("Sends more elements than may be pending with the batch while batching, with a single attempt too")
        void testSendsALargeListWithTheBatchWithASingleAttempt() throws Exception {
            // given: a batch under its threshold
            var transmitted = new CopyOnWriteArrayList<List<String>>();
            Batcher<String> batcher = sendingOneByOne(rejectingPoison(transmitted))
                    .flushThreshold(3)
                    .maxPendingElements(3)
                    .maxRequestElements(0)
                    .maxConsecutiveFailures(1)
                    .build();
            batcher.add(List.of("a"));

            // when
            batcher.add(List.of("b", "c", "d", "e"));
            batcher.awaitPendingTransmissions();

            // then
            assertThat(transmitted).containsExactly(List.of("a", "b", "c", "d", "e"));
        }

        @Test
        @DisplayName("Sends at each flush while batching, whatever failed before with nothing left to retry")
        void testSendsAtEachFlushWithNothingToRetry() throws Exception {
            // given: a transport that is down, and a single attempt per element
            var attempts = new AtomicInteger();
            Batcher<String> batcher = sendingOneByOne(failingFirst(Integer.MAX_VALUE, attempts))
                    .flushThreshold(2)
                    .maxConsecutiveFailures(1)
                    .build();

            // when
            for (String element : elements(OUTAGE_FAILURES + 1)) {
                batcher.add(List.of(element));
                batcher.flush();
                batcher.awaitPendingTransmissions();
            }

            // then
            assertThat(attempts).hasValue(OUTAGE_FAILURES + 1);
        }

        @Test
        @DisplayName("Holds off the requests left of a batch once a hundred failed in a row")
        void testHoldsOffTheRestOfABatchOnceDown() throws Exception {
            // given: a transport that is down
            var attempts = new AtomicInteger();
            Batcher<String> batcher = sendingOneByOne(failingFirst(Integer.MAX_VALUE, attempts)).build();

            // when
            batcher.add(elements(OUTAGE_FAILURES + 10));
            batcher.awaitPendingTransmissions();

            // then: the others wait for the backoff but for the last, none of their attempts being spent
            assertThat(attempts).hasValue(OUTAGE_FAILURES + 1);
            assertThat(batcher.metrics().pendingElements()).isEqualTo(OUTAGE_FAILURES + 10);

            // when
            batcher.close();

            // then: each was sent a last time, whatever the backoff
            assertThat(attempts).hasValue(OUTAGE_FAILURES + 1 + OUTAGE_FAILURES + 10);
        }

        @Test
        @DisplayName("Sends the last request of a batch whatever failed before it, which tells a run of refused ones")
        void testSendsTheNewestElementsOnceDown() throws Exception {
            // given: more elements refused in a row than tell an outage
            var transmitted = new CopyOnWriteArrayList<List<String>>();
            Batcher<String> batcher = sendingOneByOne(rejectingPoison(transmitted)).build();
            List<String> refused = elements(OUTAGE_FAILURES + 10).stream().map("poison "::concat).toList();

            // when
            batcher.add(Stream.concat(refused.stream(), Stream.of("a")).toList());
            batcher.awaitPendingTransmissions();

            // then
            assertThat(transmitted).hasSize(OUTAGE_FAILURES + 1).endsWith(List.of("a"));

            // when: the others are no longer held off
            batcher.add(List.of("b"));
            batcher.awaitPendingTransmissions();

            // then
            assertThat(transmitted).hasSize(OUTAGE_FAILURES + 1 + refused.size() + 1).endsWith(List.of("b"));
        }

        @Test
        @DisplayName("Sends the requests behind those refused, however many of them are refused again in a row")
        void testSendsTheRequestsBehindThoseRefused() throws Exception {
            // given: twice nearly as many refused as tell an outage, one accepted in between, and a backoff starting
            // as they are refused again
            var transmitted = new CopyOnWriteArrayList<List<String>>();
            Batcher<String> batcher = sendingOneByOne(rejectingPoison(transmitted))
                    .backoff(consecutiveFailures -> consecutiveFailures == 1 ? 0 : 60_000)
                    .build();
            List<String> refused = elements(OUTAGE_FAILURES - 1).stream().map("poison "::concat).toList();
            batcher.add(Stream.of(refused, List.of("a"), refused).flatMap(List::stream).toList());
            batcher.awaitPendingTransmissions();
            assertThat(batcher.metrics().pendingElements()).isEqualTo(2 * refused.size());

            // when
            batcher.add(List.of("b", "c"));
            batcher.awaitPendingTransmissions();

            // then
            assertThat(transmitted).endsWith(List.of("b"), List.of("c"));
            assertThat(batcher.metrics().pendingElements()).isEqualTo(2 * refused.size());
        }

        @Test
        @DisplayName("Holds off no request of more elements than may be pending, which would discard them")
        void testSendsEveryRequestOfMoreThanMayBePending() throws Exception {
            // given: a transport down for as many requests as elements may be pending
            var attempts = new AtomicInteger();
            var dropped = new CopyOnWriteArrayList<String>();
            Batcher<String> batcher = sendingOneByOne(failingFirst(OUTAGE_FAILURES, attempts))
                    .maxPendingElements(OUTAGE_FAILURES)
                    .listener(recordingDrops(dropped, new ArrayList<>()))
                    .build();

            // when
            batcher.add(elements(OUTAGE_FAILURES + 2));
            batcher.awaitPendingTransmissions();

            // then: those that failed wait for their retry
            assertThat(attempts).hasValue(OUTAGE_FAILURES + 2);
            assertThat(batcher.metrics().pendingElements()).isEqualTo(OUTAGE_FAILURES);
            assertThat(dropped).isEmpty();
        }

        @Test
        @DisplayName("Holds off the elements waiting although the one added is heavier than the maximum pending size")
        void testHoldsOffTheElementsWaitingBeforeAHeavyOne() throws Exception {
            // given: a transport that is down, and elements that failed once, no backoff holding them off yet
            var attempts = new AtomicInteger();
            var delayMillis = new AtomicLong();
            Batcher<String> batcher = sendingOneByOne(failingFirst(Integer.MAX_VALUE, attempts))
                    .elementSize(element -> element.equals("heavy") ? 1_001 : 1)
                    .maxPendingBytes(1_000L)
                    .backoff(consecutiveFailures -> delayMillis.get())
                    .build();
            batcher.add(elements(OUTAGE_FAILURES));
            batcher.awaitPendingTransmissions();
            delayMillis.set(60_000);

            // when
            batcher.add(List.of("heavy"));
            batcher.awaitPendingTransmissions();

            // then: the oldest one went, whose failure starts the backoff, and the one added, but none in between
            assertThat(attempts).hasValue(OUTAGE_FAILURES + 2);
            assertThat(batcher.metrics().pendingElements()).isEqualTo(OUTAGE_FAILURES);
        }

        private static List<String> elements(int count) {
            return IntStream.range(0, count).mapToObj(Integer::toString).toList();
        }

        /**
         * A transport failing its first requests, and accepting those after them.
         */
        private static Function<List<String>, CompletableFuture<TransmissionResult<String>>> failingFirst(
                int failures, AtomicInteger attempts) {
            return elements -> completedFuture(attempts.incrementAndGet() <= failures
                    ? TransmissionResult.failure(null) : TransmissionResult.success());
        }

        /**
         * Settings sending each element in a request of its own, one after the other, with a backoff outlasting the
         * test.
         */
        private static BatcherBuilder<String> sendingOneByOne(
                Function<List<String>, CompletableFuture<TransmissionResult<String>>> transport) {
            return Batcher.<String>builder()
                    .flushThreshold(1)
                    .maxRequestElements(1)
                    .maxConcurrentTransmissions(1)
                    .backoff(consecutiveFailures -> consecutiveFailures * 60_000L)
                    .transport(transport);
        }

        @Test
        @DisplayName("Ends the backoff of a failure once a transmission still in flight succeeds")
        void testSuccessEndsTheBackoff() throws Exception {
            // given: two transmissions in flight, each answered once told to, and a backoff far longer than this
            // test
            var slowAnswer = new CompletableFuture<TransmissionResult<String>>();
            var failingAnswer = new CompletableFuture<TransmissionResult<String>>();
            var attempts = new CopyOnWriteArrayList<List<String>>();
            Batcher<String> batcher = Batcher.<String>builder()
                    .flushThreshold(1)
                    .maxConsecutiveFailures(0)
                    .backoff(consecutiveFailures -> 60_000)
                    .transport(elements -> {
                        attempts.add(elements);
                        if (elements.contains("slow")) {
                            return slowAnswer;
                        }
                        return attempts.size() <= 2 ? failingAnswer : completedFuture(TransmissionResult.success());
                    })
                    .build();
            batcher.add(List.of("slow"));
            batcher.add(List.of("fails"));

            // when: one fails, which holds transmissions off for a minute
            failingAnswer.complete(TransmissionResult.failure(null));
            awaitStatus(batcher, DeliveryHealth.Status.BACKING_OFF);

            // and: the other one, sent before that failure, succeeds
            slowAnswer.complete(TransmissionResult.success());
            batcher.awaitPendingTransmissions();
            batcher.flush();
            batcher.awaitPendingTransmissions();

            // then: the transport answering again, the failed element went out with that flush rather than a
            // minute later
            assertThat(attempts).containsExactlyInAnyOrder(List.of("slow"), List.of("fails"), List.of("fails"));
            assertThat(batcher.health().status()).isEqualTo(DeliveryHealth.Status.UP);
        }

        @Test
        @DisplayName("Keeps the longest backoff when a later failure asks for a shorter one")
        void testShorterBackoffDoesNotCutALongerOneShort() throws Exception {
            // given: two transmissions in flight, each answered once told to, and a policy asking for a minute
            // after the first failure it is told of, and for a millisecond after the next
            var firstAnswer = new CompletableFuture<TransmissionResult<String>>();
            var secondAnswer = new CompletableFuture<TransmissionResult<String>>();
            var attempts = new CopyOnWriteArrayList<List<String>>();
            var delaysAsked = new AtomicInteger();
            Batcher<String> batcher = Batcher.<String>builder()
                    .flushThreshold(1)
                    .maxConsecutiveFailures(0)
                    .backoff(consecutiveFailures -> delaysAsked.incrementAndGet() == 1 ? 60_000 : 1)
                    .transport(elements -> {
                        attempts.add(elements);
                        if (elements.equals(List.of("a"))) {
                            return firstAnswer;
                        }
                        return elements.equals(List.of("b")) ? secondAnswer : completedFuture(TransmissionResult.failure(null));
                    })
                    .build();
            batcher.add(List.of("a"));
            batcher.add(List.of("b"));

            // when: both fail, one after the other, and the millisecond of the second failure elapses
            firstAnswer.complete(TransmissionResult.failure(null));
            awaitStatus(batcher, DeliveryHealth.Status.BACKING_OFF);
            secondAnswer.complete(TransmissionResult.failure(null));
            batcher.awaitPendingTransmissions();
            Thread.sleep(50);
            batcher.flush();
            batcher.awaitPendingTransmissions();

            // then: the minute of the first one still holds transmissions off, a chunk failing for the first time
            // not ending the backoff of one that failed many times
            assertThat(delaysAsked).hasValue(2);
            assertThat(batcher.health().status()).isEqualTo(DeliveryHealth.Status.BACKING_OFF);
            assertThat(attempts).containsExactlyInAnyOrder(List.of("a"), List.of("b"));
        }

        @Test
        @DisplayName("Asks the backoff policy for a delay matching the consecutive failures of its elements")
        void testBackoffPolicyIsAskedForTheFailureStreak() throws Exception {
            // given: a policy recording the number of consecutive failures it is asked a delay for, and holding
            // nothing off
            var failuresAsked = new CopyOnWriteArrayList<Integer>();
            Batcher<String> batcher = Batcher.<String>builder()
                    .flushThreshold(10)
                    .maxConsecutiveFailures(0)
                    .backoff(consecutiveFailures -> {
                        failuresAsked.add(consecutiveFailures);
                        return 0;
                    })
                    .transport(elements -> completedFuture(TransmissionResult.failure(null)))
                    .build();
            batcher.add(List.of("a"));

            // when: an element fails three times in a row
            for (int i = 0; i < 3; i++) {
                batcher.flush();
                batcher.awaitPendingTransmissions();
            }

            // then: asked for each of them in turn, which is what lets a policy grow its delay as an outage lasts
            assertThat(failuresAsked).containsExactly(1, 2, 3);

            // when: an element that never failed joins it, and both fail
            batcher.add(List.of("b"));
            batcher.flush();
            batcher.awaitPendingTransmissions();

            // then: asked for the longest streak among them, rather than starting over with the newcomer
            assertThat(failuresAsked).containsExactly(1, 2, 3, 4);
        }

        @Test
        @DisplayName("Retries the elements of a transport returning no future, as a failure without cause")
        void testTransportReturningNoFutureIsAFailure() throws Exception {
            assertRetriedAfterFailureWithoutCause(null);
        }

        @Test
        @DisplayName("Retries the elements of a future completed without result, as a failure without cause")
        void testFutureCompletedWithoutResultIsAFailure() throws Exception {
            assertRetriedAfterFailureWithoutCause(completedFuture(null));
        }

        @Test
        @DisplayName("Reports the cause of a failure a future derived by the transport wraps, rather than its wrapper")
        void testWrappedFailureIsReportedWithItsCause() throws Exception {
            // given: a transport deriving its future from the one of a client, through thenApply(), whose failure
            // then completes it with a CompletionException wrapping the actual cause
            var cause = new IOException("connection refused");
            var failures = new CopyOnWriteArrayList<Throwable>();
            Batcher<String> batcher = batcher(1,
                    elements -> CompletableFuture.<String>failedFuture(cause).thenApply(response -> TransmissionResult.success()),
                    new BatcherListener<>() {
                        @Override
                        public void onFailed(int count, @Nullable Throwable failure) {
                            failures.add(failure);
                        }
                    });

            // when
            batcher.add(List.of("a"));
            batcher.awaitPendingTransmissions();

            // then: the listener, and the logs, name what went wrong rather than the future machinery
            assertThat(failures).singleElement().isSameAs(cause);
        }

        @Test
        @DisplayName("Never charges a failure streak to elements the requeue that carried it kept none of")
        void testFailureStreakIsNotInheritedByUntaintedElements() throws Exception {
            // given: a pending cap of three and a limit of two consecutive failures, the shape a sustained
            // outage settles into -- the batch sitting at its cap, so each retry cycle trims away exactly the
            // elements it just put back
            var dropped = new CopyOnWriteArrayList<String>();
            Batcher<String> batcher = Batcher.<String>builder()
                    .flushThreshold(Integer.MAX_VALUE)
                    .maxPendingElements(3)
                    .maxConsecutiveFailures(2)
                    .transport(elements -> completedFuture(TransmissionResult.failure(null)))
                    .listener(new BatcherListener<>() {
                        @Override
                        public void onDropped(List<String> elements, String reason) {
                            dropped.addAll(elements);
                        }
                    })
                    .build();

            // when: three elements fill the batch, which sends them, fail once and are put back, carrying a
            // streak of one
            batcher.add(List.of("old-1", "old-2", "old-3"));
            batcher.awaitPendingTransmissions();

            // and: three newer ones, held off until the next flush, push every one of them out of the batch, then
            // fail once themselves
            batcher.add(List.of("new-1", "new-2", "new-3"));
            awaitDropped(dropped, 3);
            batcher.flush();
            batcher.awaitPendingTransmissions();

            // then: only the elements that really did fail twice were given up on. The newer ones have a single
            // failure of their own, and used to be discarded alongside them on a streak they never earned
            assertThat(dropped).containsExactly("old-1", "old-2", "old-3");
        }

        @Test
        @DisplayName("Counts the failures of an element joining a failed one from its own first attempt")
        void testFailureStreakIsNotInheritedByElementsJoiningTheBatch() throws Exception {
            // given: two consecutive failures allowed, and a transport failing every attempt
            var dropped = new CopyOnWriteArrayList<String>();
            Batcher<String> batcher = Batcher.<String>builder()
                    .flushThreshold(Integer.MAX_VALUE)
                    .maxConsecutiveFailures(2)
                    .transport(elements -> completedFuture(TransmissionResult.failure(null)))
                    .listener(new BatcherListener<>() {
                        @Override
                        public void onDropped(List<String> elements, String reason) {
                            dropped.addAll(elements);
                        }
                    })
                    .build();

            // when: an element fails once, then a newer one joins it and both fail together
            batcher.add(List.of("old"));
            batcher.flush();
            batcher.awaitPendingTransmissions();
            batcher.add(List.of("new"));
            batcher.flush();
            batcher.awaitPendingTransmissions();

            // then: only the element that failed twice was given up on. The newer one failed once, and used to
            // be discarded along with it, after a single attempt, on the streak of the batch it joined
            assertThat(dropped).containsExactly("old");

            // when: the newer one fails a second time
            batcher.flush();
            batcher.awaitPendingTransmissions();

            // then: it is given up on in turn
            assertThat(dropped).containsExactly("old", "new");
        }

        @Test
        @DisplayName("Keeps the failure streak of each element across the requests a batch is split into")
        void testFailureStreaksFollowTheirElementsIntoChunks() throws Exception {
            // given: requests of two elements at most, three consecutive failures allowed, and a transport
            // rejecting everything but "fresh-1"
            var dropped = new CopyOnWriteArrayList<String>();
            Batcher<String> batcher = Batcher.<String>builder()
                    .flushThreshold(Integer.MAX_VALUE)
                    .maxRequestElements(2)
                    .maxConsecutiveFailures(3)
                    .transport(elements -> {
                        List<String> rejected = elements.stream().filter(element -> !element.equals("fresh-1")).toList();
                        return completedFuture(rejected.isEmpty()
                                ? TransmissionResult.success()
                                : TransmissionResult.partialFailure(rejected, null));
                    })
                    .listener(new BatcherListener<>() {
                        @Override
                        public void onDropped(List<String> elements, String reason) {
                            dropped.addAll(elements);
                        }
                    })
                    .build();

            // when: three elements fail twice, then three newer ones join them, the batch of six being split in
            // requests mixing both, which fail once more
            batcher.add(List.of("old-1", "old-2", "old-3"));
            for (int i = 0; i < 2; i++) {
                batcher.flush();
                batcher.awaitPendingTransmissions();
            }
            batcher.add(List.of("fresh-1", "fresh-2", "fresh-3"));
            batcher.flush();
            batcher.awaitPendingTransmissions();

            // then: only the three that failed three times were given up on, whichever request carried them
            assertThat(Set.copyOf(dropped)).isEqualTo(Set.of("old-1", "old-2", "old-3"));

            // when: the two newer ones still rejected fail twice more
            for (int i = 0; i < 2; i++) {
                batcher.flush();
                batcher.awaitPendingTransmissions();
            }

            // then: they are given up on in turn, the accepted one never being
            assertThat(Set.copyOf(dropped)).isEqualTo(Set.of("old-1", "old-2", "old-3", "fresh-2", "fresh-3"));
            assertThat(dropped).hasSize(5);
        }

        @ParameterizedTest(name = "of {0} elements, or {1} bytes")
        @CsvSource({"4, 1000", "1000, 40"})
        @DisplayName("Retries a batch at a pending limit once the backoff is over, its oldest element first, rather than discarding from it")
        void testFullBatchIsRetriedOnceTheBackoffIsOver(int maxPendingElements, long maxPendingBytes) throws Exception {
            // given: a batch of four elements at most, whose first request fails, and a transport answering again
            // from the next one on
            var attempts = new CopyOnWriteArrayList<List<String>>();
            var dropped = new CopyOnWriteArrayList<String>();
            Batcher<String> batcher = Batcher.<String>builder()
                    .flushThreshold(2)
                    .maxPendingElements(maxPendingElements)
                    .elementSize(element -> 10)
                    .maxPendingBytes(maxPendingBytes)
                    .backoff(consecutiveFailures -> 1)
                    .transport(elements -> {
                        attempts.add(elements);
                        return completedFuture(attempts.size() == 1
                                ? TransmissionResult.failure(null)
                                : TransmissionResult.success());
                    })
                    .listener(recordingDrops(dropped, new CopyOnWriteArrayList<>()))
                    .build();
            batcher.add(List.of("a", "b"));
            batcher.awaitPendingTransmissions();
            awaitBackoffElapsed(batcher);

            // when: past the threshold, but not at its limit yet
            batcher.add(List.of("c"));
            batcher.awaitPendingTransmissions();

            // then: the next flush is left to retry, one request failing for every new element otherwise
            assertThat(attempts).containsExactly(List.of("a", "b"));

            // when: one more element fills the batch, and another one follows
            batcher.add(List.of("d"));
            batcher.awaitPendingTransmissions();
            batcher.add(List.of("e"));

            // then
            assertThat(attempts).containsExactly(List.of("a", "b"), List.of("a"), List.of("b", "c", "d"));
            assertThat(dropped).isEmpty();
        }

        @Test
        @DisplayName("Risks only the attempts of the oldest element of a batch at a pending limit while the transport stays down")
        void testFullBatchRisksItsOldestElementOnly() throws Exception {
            // given: at most four pending elements, given up on after three failures
            var attempts = new CopyOnWriteArrayList<List<String>>();
            var dropped = new CopyOnWriteArrayList<String>();
            Batcher<String> batcher = Batcher.<String>builder()
                    .flushThreshold(2)
                    .maxPendingElements(4)
                    .maxConsecutiveFailures(3)
                    .backoff(consecutiveFailures -> 1)
                    .transport(elements -> {
                        attempts.add(elements);
                        return completedFuture(TransmissionResult.failure(null));
                    })
                    .listener(recordingDrops(dropped, new CopyOnWriteArrayList<>()))
                    .build();
            batcher.add(List.of("a", "b"));
            batcher.awaitPendingTransmissions();

            // when: one more element each time the backoff is over
            for (String element : List.of("c", "d", "e", "f")) {
                awaitBackoffElapsed(batcher);
                batcher.add(List.of(element));
                batcher.awaitPendingTransmissions();
            }

            // then: the first one is given up on, and the second one discarded to make room, as without these attempts
            assertThat(attempts).containsExactly(List.of("a", "b"), List.of("a"), List.of("a"), List.of("b"));
            assertThat(dropped).containsExactly("a", "b");
            assertThat(batcher.metrics().pendingElements()).isEqualTo(4);
        }

        @Test
        @DisplayName("Retries a batch at a pending limit at the pace of a backoff over a second although what failed was given up on")
        void testFullBatchIsRetriedAfterAGiveUp() throws Exception {
            // given: at most two pending elements, each given up on at its first failure
            var attempts = new CopyOnWriteArrayList<List<String>>();
            var attemptNanos = new CopyOnWriteArrayList<Long>();
            Batcher<String> batcher = Batcher.<String>builder()
                    .flushThreshold(2)
                    .maxPendingElements(2)
                    .maxConsecutiveFailures(1)
                    .backoff(consecutiveFailures -> 1_100)
                    .transport(elements -> {
                        attemptNanos.add(System.nanoTime());
                        attempts.add(elements);
                        return completedFuture(TransmissionResult.failure(null));
                    })
                    .build();
            batcher.add(List.of("a", "b"));
            batcher.awaitPendingTransmissions();

            // when: the batch reaches its limit, then once more after the element tried was given up on
            batcher.add(List.of("c", "d"));
            batcher.awaitPendingTransmissions();
            awaitBackoffElapsed(batcher);
            batcher.add(List.of("e"));
            batcher.awaitPendingTransmissions();

            // then: nothing was left to hold the first one off, unlike the second one
            assertThat(attempts).containsExactly(List.of("a", "b"), List.of("c"), List.of("d"));
            assertThat(attemptNanos.get(2) - attemptNanos.get(1)).isGreaterThanOrEqualTo(MILLISECONDS.toNanos(1_100));
            assertThat(batcher.metrics().pendingElements()).isEqualTo(1);
        }

        @Test
        @DisplayName("Spaces the retries of a batch at a pending limit out as they fail, up to a second, whichever element each carries")
        void testRetriesOfAFullBatchAreSpacedOut() throws Exception {
            // given: at most two pending elements, and a backoff after a second failure in a row only, of an hour
            var attempts = new CopyOnWriteArrayList<List<String>>();
            var attemptNanos = new CopyOnWriteArrayList<Long>();
            var failing = new AtomicBoolean(true);
            Batcher<String> batcher = Batcher.<String>builder()
                    .flushThreshold(2)
                    .maxPendingElements(2)
                    .backoff(consecutiveFailures -> consecutiveFailures > 1 ? 3_600_000 : 0)
                    .transport(elements -> {
                        attemptNanos.add(System.nanoTime());
                        attempts.add(elements);
                        return completedFuture(failing.get() ? TransmissionResult.failure(null) : TransmissionResult.success());
                    })
                    .build();

            // when: the batch fills up twice, its oldest element having failed before, then never
            for (List<String> elements : List.of(List.of("a", "b"), List.of("c", "d"), List.of("e"))) {
                batcher.add(elements);
                batcher.awaitPendingTransmissions();
            }
            awaitBackoffElapsed(batcher);
            failing.set(false);
            batcher.add(List.of("f"));
            batcher.awaitPendingTransmissions();

            // then: the first retry holds off none, whatever its element failed before, and the second one the next for
            // a second, although its element failed once only
            assertThat(attempts).containsExactly(List.of("a", "b"), List.of("a"), List.of("c"), List.of("d"), List.of("e", "f"));
            assertThat(attemptNanos.get(3) - attemptNanos.get(2)).isGreaterThanOrEqualTo(SECONDS.toNanos(1));

            // when: the transport fails again
            failing.set(true);
            for (List<String> elements : List.of(List.of("g", "h"), List.of("i"), List.of("j"))) {
                batcher.add(elements);
                batcher.awaitPendingTransmissions();
            }

            // then: none is held off, a single one having failed since the transport recovered
            assertThat(attempts).endsWith(List.of("g", "h"), List.of("g"), List.of("h"));
        }

        @Test
        @DisplayName("Waits a second at most for the answer to that oldest element, then leaves the others to the next flush")
        void testUnansweredRetryDoesNotHoldUpTheBatch() throws Exception {
            // given: a transport whose first request fails, and whose second one is never answered
            var attempts = new CopyOnWriteArrayList<List<String>>();
            var dropped = new CopyOnWriteArrayList<String>();
            Batcher<String> batcher = Batcher.<String>builder()
                    .flushThreshold(2)
                    .maxPendingElements(4)
                    .backoff(consecutiveFailures -> 1)
                    .transport(elements -> {
                        attempts.add(elements);
                        return switch (attempts.size()) {
                            case 1 -> completedFuture(TransmissionResult.failure(null));
                            case 2 -> new CompletableFuture<>();
                            default -> completedFuture(TransmissionResult.success());
                        };
                    })
                    .listener(recordingDrops(dropped, new CopyOnWriteArrayList<>()))
                    .build();
            batcher.add(List.of("a", "b"));
            batcher.awaitPendingTransmissions();
            awaitBackoffElapsed(batcher);

            // when: the batch reaches its limit, then exceeds it, before it is flushed
            Thread adder = Thread.ofPlatform().daemon().start(() -> {
                batcher.add(List.of("c", "d"));
                batcher.add(List.of("e", "f"));
                batcher.flush();
            });
            adder.join(SECONDS.toMillis(5));

            // then: a single element was tried, and the flush sent the others
            assertThat(adder.isAlive()).as("The thread adding elements should have returned").isFalse();
            awaitDropped(dropped, 1);
            assertThat(dropped).containsExactly("b");
            assertThat(attempts).startsWith(List.of("a", "b"), List.of("a"));
            awaitStatus(batcher, DeliveryHealth.Status.UP);
            assertThat(attempts).containsExactly(List.of("a", "b"), List.of("a"), List.of("c", "d", "e", "f"));
        }

        private static void awaitBackoffElapsed(Batcher<String> batcher) throws InterruptedException {
            long deadlineNanos = System.nanoTime() + SECONDS.toNanos(5);
            while (batcher.health().status() == DeliveryHealth.Status.BACKING_OFF) {
                if (System.nanoTime() > deadlineNanos) {
                    throw new AssertionError("Timed out waiting for the backoff to elapse");
                }
                Thread.sleep(5);
            }
        }

        /**
         * Checks that a first attempt answered with the given future is reported as a failure without cause, and
         * that its element is retried with the next one.
         */
        private static void assertRetriedAfterFailureWithoutCause(
                @Nullable CompletableFuture<TransmissionResult<String>> firstAnswer) throws Exception {
            // given: a transport answering its first request with the given future, and the next ones with a success
            var transmitted = new CopyOnWriteArrayList<List<String>>();
            var failures = new CopyOnWriteArrayList<Optional<Throwable>>();
            Batcher<String> batcher = Batcher.<String>builder()
                    .transport(elements -> {
                        transmitted.add(elements);
                        return transmitted.size() == 1 ? firstAnswer : completedFuture(TransmissionResult.success());
                    })
                    .listener(new BatcherListener<>() {
                        @Override
                        public void onFailed(int count, @Nullable Throwable cause) {
                            failures.add(Optional.ofNullable(cause));
                        }
                    })
                    .build();

            // when
            batcher.add(List.of("a"));
            batcher.awaitPendingTransmissions();
            DeliveryHealth.Status afterFirstAttempt = batcher.health().status();
            batcher.add(List.of("b"));
            batcher.awaitPendingTransmissions();

            // then: a failure, as the transport contract says, rather than a success losing "a"
            assertThat(failures).containsExactly(Optional.empty());
            assertThat(afterFirstAttempt).isEqualTo(DeliveryHealth.Status.RETRYING);
            assertThat(transmitted).containsExactly(List.of("a"), List.of("a", "b"));
        }

    }

    @Nested
    @DisplayName("When a transmission is not answered in time")
    class TransmissionTimeout {

        @Test
        @DisplayName("Fails a transmission not answered within its timeout, and retries its elements")
        void testUnansweredTransmissionFailsAndIsRetried() throws Exception {
            // given: a transport never answering its first request
            var transmitted = new CopyOnWriteArrayList<List<String>>();
            var failures = new CopyOnWriteArrayList<Throwable>();
            Batcher<String> batcher = Batcher.<String>builder()
                    .transmissionTimeout(Duration.ofMillis(50))
                    .transport(elements -> {
                        transmitted.add(elements);
                        return transmitted.size() == 1 ? new CompletableFuture<>() : completedFuture(TransmissionResult.success());
                    })
                    .listener(recordingFailures(failures))
                    .build();

            // when: its slot is waited for, which the timeout alone frees
            long start = System.nanoTime();
            batcher.add(List.of("a"));
            batcher.awaitPendingTransmissions();
            long waitedMillis = (System.nanoTime() - start) / 1_000_000;
            DeliveryHealth.Status afterTheTimeout = batcher.health().status();
            Batcher.Metrics metricsAfterTheTimeout = batcher.metrics();
            batcher.flush();
            batcher.awaitPendingTransmissions();

            // then: a failure like any other, telling how long the answer was waited for
            assertThat(waitedMillis).isGreaterThanOrEqualTo(50);
            assertThat(failures).singleElement().isInstanceOf(TimeoutException.class)
                    .extracting(Throwable::getMessage).asString().contains("1 element(s)", "PT0.05S");
            assertThat(afterTheTimeout).isEqualTo(DeliveryHealth.Status.RETRYING);
            assertThat(metricsAfterTheTimeout.failedTransmissions()).isEqualTo(1);
            assertThat(metricsAfterTheTimeout.transmissionsInFlight()).isZero();
            assertThat(metricsAfterTheTimeout.pendingElements()).isEqualTo(1);
            assertThat(transmitted).containsExactly(List.of("a"), List.of("a"));
            assertThat(batcher.metrics().transmittedElements()).isEqualTo(1);
        }

        @Test
        @DisplayName("Interrupts a transport still blocked past the timeout, freeing its slot")
        void testBlockedTransportIsInterrupted() throws Exception {
            // given: a blocking client waiting for an answer that never comes
            var interrupted = new CountDownLatch(1);
            var failures = new CopyOnWriteArrayList<Throwable>();
            Batcher<String> batcher = Batcher.<String>builder()
                    .transmissionTimeout(Duration.ofMillis(50))
                    .maxConcurrentTransmissions(1)
                    .transport(elements -> {
                        try {
                            new CountDownLatch(1).await();
                        } catch (InterruptedException e) {
                            interrupted.countDown();
                            throw new IllegalStateException("Interrupted while waiting for an answer", e);
                        }
                        return completedFuture(TransmissionResult.success());
                    })
                    .listener(recordingFailures(failures))
                    .build();

            // when
            batcher.add(List.of("a"));
            batcher.awaitPendingTransmissions();

            // then: the failure is the timeout, not what the client threw once interrupted
            assertThat(interrupted.await(2, SECONDS)).as("The blocked transport should have been interrupted").isTrue();
            assertThat(failures).singleElement().isInstanceOf(TimeoutException.class);
            assertThat(batcher.metrics().failedTransmissions()).isEqualTo(1);
        }

        @Test
        @DisplayName("Cancels the future of a transmission that timed out")
        void testTimedOutFutureIsCancelled() {
            // given
            var answer = new CompletableFuture<TransmissionResult<String>>();
            Batcher<String> batcher = Batcher.<String>builder()
                    .transmissionTimeout(Duration.ofMillis(50))
                    .transport(elements -> answer)
                    .build();

            // when
            batcher.add(List.of("a"));

            // then: a client aborting its request on a cancellation is told to, possibly after the failure was
            // handled on another thread
            assertThat(answer).failsWithin(5, SECONDS).withThrowableOfType(CancellationException.class);
        }

        @Test
        @DisplayName("Ignores the answer of a transmission coming after its timeout")
        void testLateAnswerIsIgnored() throws Exception {
            // given: a client that cannot abort its request, and answers once the timeout elapsed
            var answer = new CompletableFuture<TransmissionResult<String>>() {
                @Override
                public boolean cancel(boolean mayInterruptIfRunning) {
                    return false;
                }
            };
            var succeeded = new AtomicInteger();
            var failures = new CopyOnWriteArrayList<Throwable>();
            Batcher<String> batcher = Batcher.<String>builder()
                    .transmissionTimeout(Duration.ofMillis(50))
                    .transport(elements -> answer)
                    .listener(new BatcherListener<>() {
                        @Override
                        public void onSucceeded(int count, long durationMillis) {
                            succeeded.addAndGet(count);
                        }

                        @Override
                        public void onFailed(int count, @Nullable Throwable cause) {
                            failures.add(cause);
                        }
                    })
                    .build();
            batcher.add(List.of("a"));
            batcher.awaitPendingTransmissions();

            // when
            answer.complete(TransmissionResult.success());
            batcher.awaitPendingTransmissions();

            // then: the element stays what the timeout made of it, failed once and waiting for its retry
            assertThat(succeeded).hasValue(0);
            assertThat(failures).hasSize(1);
            assertThat(batcher.metrics().transmittedElements()).isZero();
            assertThat(batcher.metrics().pendingElements()).isEqualTo(1);
        }

        @Test
        @DisplayName("Leaves a transmission answered in time alone, neither failed nor cancelled once its timeout elapses")
        void testTransmissionAnsweredInTimeIsLeftAlone() throws Exception {
            // given
            var answer = new CompletableFuture<TransmissionResult<String>>();
            var succeeded = new AtomicInteger();
            var failures = new CopyOnWriteArrayList<Throwable>();
            Batcher<String> batcher = Batcher.<String>builder()
                    .transmissionTimeout(Duration.ofMillis(50))
                    .transport(elements -> answer)
                    .listener(new BatcherListener<>() {
                        @Override
                        public void onSucceeded(int count, long durationMillis) {
                            succeeded.addAndGet(count);
                        }

                        @Override
                        public void onFailed(int count, @Nullable Throwable cause) {
                            failures.add(cause);
                        }
                    })
                    .build();

            // when: answered right away, then left for longer than the timeout
            batcher.add(List.of("a"));
            answer.complete(TransmissionResult.success());
            batcher.awaitPendingTransmissions();
            Thread.sleep(150);

            // then
            assertThat(succeeded).hasValue(1);
            assertThat(failures).isEmpty();
            assertThat(answer.isCancelled()).isFalse();
            assertThat(batcher.health().status()).isEqualTo(DeliveryHealth.Status.UP);
        }

        @Test
        @DisplayName("Still ends what a transport does for a transmission a close gave up on, without handling it again")
        void testTimeoutOutlivesAClose() throws Exception {
            // given: a blocking client waiting for good, behind a close that does not wait for it
            var interrupted = new CountDownLatch(1);
            var dropped = new CopyOnWriteArrayList<String>();
            var failures = new CopyOnWriteArrayList<Throwable>();
            Batcher<String> batcher = Batcher.<String>builder()
                    .transmissionTimeout(Duration.ofMillis(200))
                    .transport(elements -> {
                        try {
                            new CountDownLatch(1).await();
                        } catch (InterruptedException e) {
                            interrupted.countDown();
                        }
                        return completedFuture(TransmissionResult.success());
                    })
                    .listener(new BatcherListener<>() {
                        @Override
                        public void onFailed(int count, @Nullable Throwable cause) {
                            failures.add(cause);
                        }

                        @Override
                        public void onDropped(List<String> elements, String reason) {
                            dropped.addAll(elements);
                        }
                    })
                    .build();
            batcher.add(List.of("a"));

            // when
            batcher.close(Duration.ofMillis(10));

            // then: reported by the close, once, and its transport interrupted when its timeout comes
            assertThat(dropped).containsExactly("a");
            assertThat(interrupted.await(2, SECONDS)).as("The blocked transport should have been interrupted").isTrue();
            assertThat(failures).isEmpty();
            assertThat(dropped).containsExactly("a");
        }

        @Test
        @DisplayName("Fails transmissions not answered within their timeout although they hold every carrier thread")
        void testTimeoutsNeedNoCarrierThread() throws Exception {
            // given: a client waiting for good inside synchronized code, which on Java 21 to 23 holds the carrier of
            // its virtual thread, and more requests at once than there are carriers
            int requests = 8 * Runtime.getRuntime().availableProcessors();
            var release = new CountDownLatch(1);
            var dropped = new CountDownLatch(requests);
            Batcher<String> batcher = Batcher.<String>builder()
                    .maxRequestElements(1)
                    .maxConcurrentTransmissions(requests)
                    .maxConsecutiveFailures(1)
                    .transmissionTimeout(Duration.ofMillis(50))
                    .transport(elements -> {
                        Object client = new Object();
                        synchronized (client) {
                            try {
                                release.await();
                            } catch (InterruptedException e) {
                                // Timed out
                            }
                        }
                        return completedFuture(TransmissionResult.success());
                    })
                    .listener(new BatcherListener<>() {
                        @Override
                        public void onDropped(List<String> elements, String reason) {
                            elements.forEach(element -> dropped.countDown());
                        }
                    })
                    .build();

            try {
                // when
                batcher.add(IntStream.range(0, requests).mapToObj(String::valueOf).toList());

                // then
                assertThat(dropped.await(30, SECONDS)).as("Every request should have timed out").isTrue();
            } finally {
                // Or no virtual thread would run any longer in the tests after this one
                release.countDown();
                batcher.close();
            }
        }

        @Test
        @DisplayName("Runs its timeouts on a daemon platform thread, which the first transmission starts and the close ends")
        void testTimeoutThreadLastsAsLongAsTheEngine() throws Exception {
            // given
            Batcher<String> batcher = Batcher.<String>builder()
                    .transmissionThreadPrefix("lasting-")
                    .transmissionTimeout(Duration.ofHours(1))
                    .transport(elements -> completedFuture(TransmissionResult.success()))
                    .build();
            assertThat(platformThreadsNamed("lasting-timeout")).isEmpty();

            // when
            batcher.add(List.of("a"));
            batcher.add(List.of("b"));
            batcher.awaitPendingTransmissions();

            // then
            List<Thread> threads = platformThreadsNamed("lasting-timeout");
            assertThat(threads).singleElement().satisfies(thread -> assertThat(thread.isDaemon()).isTrue());

            // when
            batcher.close();

            // then
            assertThat(threads.getFirst().join(Duration.ofSeconds(10))).as("The thread should have ended").isTrue();
        }

        @Test
        @DisplayName("Still cancels the future of a transmission a close gave up on once its timeout elapses")
        void testTimeoutCancelsTheFutureAfterAClose() throws Exception {
            // given
            var called = new CountDownLatch(1);
            var answer = new CompletableFuture<TransmissionResult<String>>();
            Batcher<String> batcher = Batcher.<String>builder()
                    .transmissionTimeout(Duration.ofMillis(200))
                    .transport(elements -> {
                        called.countDown();
                        return answer;
                    })
                    .build();
            batcher.add(List.of("a"));
            assertThat(called.await(10, SECONDS)).as("The transport should have been called").isTrue();

            // when
            batcher.close(Duration.ofMillis(10));

            // then
            assertThat(answer).failsWithin(Duration.ofSeconds(10)).withThrowableOfType(CancellationException.class);
        }

        @Test
        @DisplayName("Leaves no platform thread behind for a transmission a close gave up on, once its transport returned")
        void testCloseLeavesNoTimeoutThread() throws Exception {
            // given: a client never answering, and a timeout nobody should have to wait for
            var called = new CountDownLatch(1);
            Batcher<String> batcher = Batcher.<String>builder()
                    .transmissionThreadPrefix("abandoned-")
                    .transmissionTimeout(Duration.ofHours(1))
                    .transport(elements -> {
                        called.countDown();
                        return new CompletableFuture<>();
                    })
                    .build();
            batcher.add(List.of("a"));
            assertThat(called.await(10, SECONDS)).as("The transport should have been called").isTrue();
            List<Thread> threads = platformThreadsNamed("abandoned-timeout");
            assertThat(threads).hasSize(1);

            // when
            batcher.close(Duration.ofMillis(10));

            // then
            assertThat(threads.getFirst().join(Duration.ofSeconds(10))).as("The thread should have ended").isTrue();
        }

        private static List<Thread> platformThreadsNamed(String name) {
            return Thread.getAllStackTraces().keySet().stream().filter(thread -> name.equals(thread.getName())).toList();
        }

        @Test
        @DisplayName("Lets go of the elements of a transmission once it is answered, without waiting for its timeout")
        void testAnsweredElementsAreNotHeldUntilTheTimeout() throws Exception {
            // given
            Batcher<Object> batcher = Batcher.builder()
                    .transmissionTimeout(Duration.ofHours(1))
                    .transport(elements -> completedFuture(TransmissionResult.success()))
                    .build();

            // when
            WeakReference<Object> element = addNewElement(batcher);
            batcher.awaitPendingTransmissions();

            // then
            long deadlineNanos = System.nanoTime() + SECONDS.toNanos(10);
            while (element.get() != null) {
                assertThat(System.nanoTime()).as("Something still holds on to the element").isLessThan(deadlineNanos);
                System.gc();
                Thread.sleep(10);
            }
        }

        /**
         * Adds an element nothing else holds on to once this returned.
         */
        private static WeakReference<Object> addNewElement(Batcher<Object> batcher) {
            Object element = new Object();
            batcher.add(List.of(element));
            return new WeakReference<>(element);
        }

        @Test
        @DisplayName("Waits for the answer for as long as it takes without a timeout, or with one that is not positive")
        void testWaitsWithoutBoundWithoutATimeout() throws Exception {
            for (Duration noTimeout : Arrays.asList(null, Duration.ZERO, Duration.ofSeconds(-1))) {
                // given
                var failures = new CopyOnWriteArrayList<Throwable>();
                Batcher<String> batcher = Batcher.<String>builder()
                        .transmissionTimeout(noTimeout)
                        .transport(elements -> new CompletableFuture<>())
                        .listener(recordingFailures(failures))
                        .build();

                // when: left unanswered for longer than the shortest timeout there is
                batcher.add(List.of("a"));
                Thread.sleep(100);

                // then
                assertThat(batcher.metrics().transmissionsInFlight()).as("Transmissions in flight with " + noTimeout).isEqualTo(1);
                assertThat(failures).as("Failures with " + noTimeout).isEmpty();

                // cleanup
                batcher.close(Duration.ZERO);
            }
        }

        private static BatcherListener<String> recordingFailures(List<Throwable> failures) {
            return new BatcherListener<>() {
                @Override
                public void onFailed(int count, @Nullable Throwable cause) {
                    failures.add(cause);
                }
            };
        }

    }

    @Nested
    @DisplayName("When a transmission partly fails")
    class PartialTransmissionFailure {

        @Test
        @DisplayName("Retries only the rejected elements of a PartialFailure, reporting the rest as succeeded")
        void testPartialFailureRetriesOnlyRejectedElements() throws Exception {
            // given: "b" is rejected every attempt, "a" and "c" are accepted the very first time
            var succeeded = new CopyOnWriteArrayList<Integer>();
            var attempts = new CopyOnWriteArrayList<List<String>>();
            Batcher<String> batcher = Batcher.<String>builder()
                    .flushThreshold(3)
                    .maxPendingElements(10)
                    .transport(elements -> {
                        attempts.add(elements);
                        List<String> rejected = elements.stream().filter("b"::equals).toList();
                        return completedFuture(rejected.isEmpty()
                                ? TransmissionResult.success()
                                : TransmissionResult.partialFailure(rejected, null));
                    })
                    .listener(new BatcherListener<>() {
                        @Override
                        public void onSucceeded(int count, long durationMillis) {
                            succeeded.add(count);
                        }
                    })
                    .build();

            // when: the first attempt rejects "b" only
            batcher.add(List.of("a", "b", "c"));
            batcher.awaitPendingTransmissions();

            // then: "a" and "c" were reported succeeded (2), only "b" is pending for retry
            assertThat(succeeded).containsExactly(2);
            assertThat(attempts).containsExactly(List.of("a", "b", "c"));

            // when: retried
            batcher.flush();
            batcher.awaitPendingTransmissions();

            // then: only "b" (not "a" or "c" again) was retried, and it still fails every time
            assertThat(attempts).containsExactly(List.of("a", "b", "c"), List.of("b"));
        }

        @Test
        @DisplayName("Treats a PartialFailure rejecting none of its elements as a success")
        void testPartialFailureRejectingNothingIsASuccess() throws Exception {
            // given: a transport answering every request with the elements it rejected, none of them here, as one
            // built on a bulk API listing the items that failed does
            var succeeded = new CopyOnWriteArrayList<Integer>();
            var failed = new CopyOnWriteArrayList<Integer>();
            var attempts = new CopyOnWriteArrayList<List<String>>();
            Batcher<String> batcher = Batcher.<String>builder()
                    .flushThreshold(2)
                    .transport(elements -> {
                        attempts.add(elements);
                        return completedFuture(TransmissionResult.partialFailure(List.of(), null));
                    })
                    .listener(new BatcherListener<>() {
                        @Override
                        public void onSucceeded(int count, long durationMillis) {
                            succeeded.add(count);
                        }

                        @Override
                        public void onFailed(int count, @Nullable Throwable cause) {
                            failed.add(count);
                        }
                    })
                    .build();

            // when: sent, then flushed for what would be left to retry
            batcher.add(List.of("a", "b"));
            batcher.awaitPendingTransmissions();
            batcher.flush();
            batcher.awaitPendingTransmissions();

            // then: both were accepted, nothing failed nor is retried, and the transport is not held as failing
            assertThat(succeeded).containsExactly(2);
            assertThat(failed).isEmpty();
            assertThat(attempts).containsExactly(List.of("a", "b"));
            assertThat(batcher.health().status()).isEqualTo(DeliveryHealth.Status.UP);
            assertThat(batcher.metrics()).isEqualTo(new Batcher.Metrics(0, 0, 0, 2, 0, 0));
        }

        @Test
        @DisplayName("Counts no success for a PartialFailure rejecting every one of its elements")
        void testPartialFailureRejectingEverythingIsNoSuccess() throws Exception {
            // given: a transport rejecting every element it is given, each by name
            var succeeded = new CopyOnWriteArrayList<Integer>();
            var failed = new CopyOnWriteArrayList<Integer>();
            Batcher<String> batcher = Batcher.<String>builder()
                    .flushThreshold(2)
                    .transport(elements -> completedFuture(TransmissionResult.partialFailure(elements, null)))
                    .listener(new BatcherListener<>() {
                        @Override
                        public void onSucceeded(int count, long durationMillis) {
                            succeeded.add(count);
                        }

                        @Override
                        public void onFailed(int count, @Nullable Throwable cause) {
                            failed.add(count);
                        }
                    })
                    .build();
            long builtBy = System.nanoTime();
            // Long enough for the attempt below to be told apart from the time the engine was built
            Thread.sleep(20);

            // when
            batcher.add(List.of("a", "b"));
            batcher.awaitPendingTransmissions();

            // then: a failure of both, with no success of none of them to notify nor to count from
            long checkedAfter = System.nanoTime();
            DeliveryHealth health = batcher.health();
            assertThat(succeeded).isEmpty();
            assertThat(failed).containsExactly(2);
            assertThat(health.status()).isEqualTo(DeliveryHealth.Status.RETRYING);
            assertThat(health.sinceLastSuccess().toNanos()).isGreaterThanOrEqualTo(checkedAfter - builtBy);
            assertThat(batcher.metrics()).isEqualTo(new Batcher.Metrics(2, 0, 0, 0, 1, 0));
        }

        @Test
        @DisplayName("Treats a PartialFailure reporting more rejected elements than were dispatched as a failure instead of losing them silently")
        void testMalformedPartialFailureDoesNotLoseElements() throws Exception {
            // given: a misbehaving transport reporting "a" as rejected twice for a chunk that only contains it
            // once; before the fix, this made the accepted/rejected split throw (a negative ArrayList capacity)
            // from inside a whenComplete() callback nobody observes, silently losing "a" without even a log line
            var dropped = new CopyOnWriteArrayList<String>();
            var attempts = new AtomicInteger();
            Batcher<String> batcher = Batcher.<String>builder()
                    .maxPendingElements(10)
                    .maxConsecutiveFailures(2)
                    .transport(elements -> {
                        attempts.incrementAndGet();
                        return completedFuture(TransmissionResult.partialFailure(List.of(elements.get(0), elements.get(0)), null));
                    })
                    .listener(new BatcherListener<>() {
                        @Override
                        public void onDropped(List<String> elements, String reason) {
                            dropped.addAll(elements);
                        }
                    })
                    .build();

            // when: retried until the malformed chunk is eventually given up on
            batcher.add(List.of("a"));
            batcher.awaitPendingTransmissions();
            for (int i = 0; i < 2; i++) {
                batcher.flush();
                batcher.awaitPendingTransmissions();
            }

            // then: "a" was retried (not lost after the very first malformed response) and reported dropped once
            // MaxConsecutiveFailures was reached, instead of vanishing without a trace, and once only, whatever
            // the number of times the transport named it
            assertThat(attempts.get())
                    .as("The malformed chunk should have been retried until given up on, not discarded outright")
                    .isEqualTo(2);
            assertThat(dropped).as("\"a\" should have been reported dropped once").containsExactly("a");
        }

        @Test
        @DisplayName("Never requeues an element a PartialFailure referenced but the chunk never contained")
        void testPartialFailureCannotInjectForeignElements() throws Exception {
            // given: a misbehaving transport reporting, alongside the element it was actually given, one that
            // was never part of the chunk (nor of this Batcher at all)
            var attempts = new CopyOnWriteArrayList<List<String>>();
            Batcher<String> batcher = Batcher.<String>builder()
                    .flushThreshold(10)
                    .maxConsecutiveFailures(0)
                    .transport(elements -> {
                        attempts.add(elements);
                        return completedFuture(TransmissionResult.partialFailure(List.of(elements.get(0), "foreign"), null));
                    })
                    .listener(BatcherListener.noop())
                    .build();
            batcher.add(List.of("a"));

            // when: retried a few times, each attempt reporting the same foreign element again
            for (int i = 0; i < 3; i++) {
                batcher.flush();
                batcher.awaitPendingTransmissions();
            }

            // then: only the element genuinely dispatched is ever retried, the foreign one never making its way
            // into the pending batch (where it would be transmitted as if it were real data)
            assertThat(attempts).hasSize(3);
            assertThat(attempts)
                    .as("Attempts should only ever contain \"a\", but were " + attempts)
                    .allMatch(List.of("a")::equals);
        }

        @Test
        @DisplayName("Warns of a rejected element the request never held, such as an equal copy of one it did")
        void testPartialFailureNamingAnEqualCopyIsReported() throws Exception {
            // given: a transport reporting a copy of the element it was given, equal to it but another instance
            record Item(String name) {

            }
            Batcher<Item> batcher = Batcher.<Item>builder()
                    .transport(elements -> completedFuture(TransmissionResult.partialFailure(
                            List.of(new Item(elements.getFirst().name())), null)))
                    .build();

            // when
            List<StatusData> statuses = captureStatuses(() -> {
                batcher.add(List.of(new Item("a")));
                batcher.awaitPendingTransmissions();
            });

            // then: the copy, matching nothing the request held, is said to be ignored
            assertThat(statuses)
                    .extracting(StatusData::getFormattedStatus)
                    .anyMatch(status -> status.contains("reported 1 rejected element(s) the batch of 1 does not hold"));
        }

        @Test
        @DisplayName("Does not warn of a request holding an element twice when the transport rejects it once")
        void testPartialFailureOfAnElementHeldTwiceIsNotReported() throws Exception {
            // given: one instance sent twice, the transport naming it once, as the very instance it was given
            String twice = "a";
            Batcher<String> batcher = Batcher.<String>builder()
                    .flushThreshold(2)
                    .transport(elements -> completedFuture(TransmissionResult.partialFailure(List.of(elements.getFirst()), null)))
                    .build();

            // when
            List<StatusData> statuses = captureStatuses(() -> {
                batcher.add(List.of(twice, twice));
                batcher.awaitPendingTransmissions();
            });

            // then: nothing the transport reported was ignored, the instance belonging to the request
            assertThat(statuses)
                    .extracting(StatusData::getFormattedStatus)
                    .noneMatch(status -> status.contains("rejected element(s)"));
        }

        @ParameterizedTest(name = "with a flush threshold of {0}")
        @ValueSource(ints = {1, 2})
        @DisplayName("Sends the next batch as soon as it is due, whatever was rejected out of the one before")
        void testRejectedElementsHoldNothingElseBack(int flushThreshold) throws Exception {
            // given: a backoff far longer than this test
            var transmitted = new CopyOnWriteArrayList<List<String>>();
            Batcher<String> batcher = Batcher.<String>builder()
                    .flushThreshold(flushThreshold)
                    .backoff(consecutiveFailures -> 60_000)
                    .transport(rejectingPoison(transmitted))
                    .build();

            // when
            batcher.add(List.of("a", "poison"));
            batcher.awaitPendingTransmissions();
            batcher.add(List.of("b", "c"));
            batcher.awaitPendingTransmissions();
            batcher.add(List.of("d"));
            batcher.flush();
            batcher.awaitPendingTransmissions();

            // then: the transport accepts what it is given, which used to pile up for as long as the element it
            // rejected had to wait for, the oldest being discarded past the pending limits
            assertThat(transmitted).containsExactly(List.of("a", "poison"), List.of("b", "c"), List.of("d"));
            assertThat(batcher.metrics()).isEqualTo(new Batcher.Metrics(1, 0, 0, 4, 1, 0));
        }

        @Test
        @DisplayName("Sends a rejected element again apart from the others, by the first flush once its own delay is over")
        void testRejectedElementIsSentAgainApartOnceItsDelayIsOver() throws Exception {
            // given: a policy asking for a minute after the first request, and for no delay after the next ones, as
            // any number below one does, and one transmission at a time, so that they keep their order
            var transmitted = new CopyOnWriteArrayList<List<String>>();
            var delaysAsked = new AtomicInteger();
            Batcher<String> batcher = Batcher.<String>builder()
                    .flushThreshold(2)
                    .maxConcurrentTransmissions(1)
                    .backoff(consecutiveFailures -> delaysAsked.incrementAndGet() == 1 ? 60_000 : Long.MIN_VALUE)
                    .transport(rejectingPoison(transmitted))
                    .build();
            batcher.add(List.of("a", "poison-1"));
            batcher.awaitPendingTransmissions();
            batcher.add(List.of("b", "poison-2"));
            batcher.awaitPendingTransmissions();

            // when: a batch reaches the threshold, then another one is flushed under it
            batcher.add(List.of("c", "d"));
            batcher.awaitPendingTransmissions();
            batcher.add(List.of("e"));
            batcher.flush();
            batcher.awaitPendingTransmissions();

            // then: the flush alone sends an element again, once its own delay is over, and after what was not
            // sent yet
            assertThat(transmitted).containsExactly(List.of("a", "poison-1"), List.of("b", "poison-2"), List.of("c", "d"),
                    List.of("e"), List.of("poison-2"));
        }

        @Test
        @DisplayName("Waits for the delay of a rejected element before sending it again")
        void testRejectedElementWaitsForItsDelay() throws Exception {
            // given: a transport rejecting "poison" out of its first request alone
            var attemptNanos = new CopyOnWriteArrayList<Long>();
            Batcher<String> batcher = Batcher.<String>builder()
                    .flushThreshold(2)
                    .backoff(consecutiveFailures -> 50)
                    .transport(elements -> {
                        attemptNanos.add(System.nanoTime());
                        return completedFuture(attemptNanos.size() == 1
                                ? TransmissionResult.partialFailure(List.of(elements.getLast()), null)
                                : TransmissionResult.success());
                    })
                    .build();
            batcher.add(List.of("a", "poison"));
            batcher.awaitPendingTransmissions();

            // when: flushed over and over until it is accepted
            long deadlineNanos = System.nanoTime() + SECONDS.toNanos(5);
            while (batcher.metrics().transmittedElements() < 2 && System.nanoTime() < deadlineNanos) {
                batcher.flush();
                batcher.awaitPendingTransmissions();
            }

            // then
            assertThat(attemptNanos).hasSize(2);
            assertThat(attemptNanos.get(1) - attemptNanos.get(0)).isGreaterThanOrEqualTo(Duration.ofMillis(50).toNanos());
        }

        @Test
        @DisplayName("Holds nothing back when a request of rejected elements alone fails altogether")
        void testRejectedElementsFailingOnTheirOwnHoldNothingElseBack() throws Exception {
            // given: a transport failing a request of which it accepts nothing, and a policy asking for a minute
            // from the second failure of an element on
            var transmitted = new CopyOnWriteArrayList<List<String>>();
            Batcher<String> batcher = Batcher.<String>builder()
                    .flushThreshold(2)
                    .backoff(consecutiveFailures -> consecutiveFailures == 1 ? 0 : 60_000)
                    .transport(rejectingPoison(transmitted))
                    .build();
            batcher.add(List.of("a", "poison"));
            batcher.awaitPendingTransmissions();

            // when: the rejected element is sent again, then the next batch fills up
            batcher.flush();
            batcher.awaitPendingTransmissions();
            batcher.add(List.of("b", "c"));
            batcher.awaitPendingTransmissions();

            // then: that failure tells nothing of the transport, which only waits to be given the element again
            assertThat(transmitted).containsExactly(List.of("a", "poison"), List.of("poison"), List.of("b", "c"));
            assertThat(batcher.health().status()).isEqualTo(DeliveryHealth.Status.RETRYING);
        }

        @Test
        @DisplayName("Ends the backoff of an earlier failure once a request is accepted in part")
        void testPartialSuccessEndsTheBackoff() throws Exception {
            // given: two transmissions in flight, each answered once told to, and a backoff far longer than this
            // test
            var partlyAccepted = new CompletableFuture<TransmissionResult<String>>();
            var failed = new CompletableFuture<TransmissionResult<String>>();
            var transmitted = new CopyOnWriteArrayList<List<String>>();
            Batcher<String> batcher = Batcher.<String>builder()
                    .flushThreshold(2)
                    .backoff(consecutiveFailures -> 60_000)
                    .transport(elements -> {
                        transmitted.add(elements);
                        if (elements.contains("poison")) {
                            return partlyAccepted;
                        }
                        return transmitted.size() <= 2 ? failed : completedFuture(TransmissionResult.success());
                    })
                    .build();
            batcher.add(List.of("a", "poison"));
            batcher.add(List.of("b", "c"));

            // when: one fails, which holds transmissions off for a minute, then the other is accepted in part
            failed.complete(TransmissionResult.failure(null));
            awaitStatus(batcher, DeliveryHealth.Status.BACKING_OFF);
            partlyAccepted.complete(TransmissionResult.partialFailure(List.of("poison"), null));
            batcher.awaitPendingTransmissions();
            batcher.flush();
            batcher.awaitPendingTransmissions();

            // then: the transport answering again, what failed went out with that flush rather than a minute later
            assertThat(transmitted).containsExactlyInAnyOrder(List.of("a", "poison"), List.of("b", "c"), List.of("b", "c"));
        }

        @Test
        @DisplayName("Holds everything back after a request accepting nothing, even if it names the elements it rejected")
        void testRequestAcceptingNothingHoldsEverythingBack() throws Exception {
            // given: requests of two elements at most, and a policy asking for no delay after the first one, accepted
            // in part, then for one far longer than this test
            var transmitted = new CopyOnWriteArrayList<List<String>>();
            var delaysAsked = new AtomicInteger();
            Batcher<String> batcher = Batcher.<String>builder()
                    .flushThreshold(2)
                    .maxRequestElements(2)
                    .maxConcurrentTransmissions(1)
                    .backoff(consecutiveFailures -> delaysAsked.incrementAndGet() == 1 ? 0 : 60_000)
                    .transport(elements -> {
                        transmitted.add(elements);
                        return completedFuture(TransmissionResult.partialFailure(
                                elements.stream().filter(element -> element.startsWith("poison")).toList(), null));
                    })
                    .build();
            batcher.add(List.of("a", "poison-1"));
            batcher.awaitPendingTransmissions();

            // when: an element is rejected alone in its request
            batcher.add(List.of("b", "c", "poison-2"));
            batcher.awaitPendingTransmissions();
            batcher.add(List.of("d", "e"));
            batcher.flush();
            batcher.awaitPendingTransmissions();

            // then: nothing tells that element from a transport rejecting everything, as one overloaded does, so that
            // the one rejected before waits as well, although its own delay is over
            assertThat(transmitted).containsExactly(List.of("a", "poison-1"), List.of("b", "c"), List.of("poison-2"));
            assertThat(batcher.health().status()).isEqualTo(DeliveryHealth.Status.BACKING_OFF);
        }

        @Test
        @DisplayName("Gives up on a rejected element at once when a single failure is allowed, and holds nothing back")
        void testRejectedElementGivenUpOnAtOnce() throws Exception {
            // given
            var transmitted = new CopyOnWriteArrayList<List<String>>();
            var dropped = new CopyOnWriteArrayList<String>();
            var reasons = new CopyOnWriteArrayList<String>();
            Batcher<String> batcher = Batcher.<String>builder()
                    .flushThreshold(2)
                    .maxConsecutiveFailures(1)
                    .transport(rejectingPoison(transmitted))
                    .listener(recordingDrops(dropped, reasons))
                    .build();

            // when
            batcher.add(List.of("a", "poison"));
            batcher.awaitPendingTransmissions();

            // then: nothing is left to retry, and the transport accepted the other element
            assertThat(dropped).containsExactly("poison");
            assertThat(reasons).containsExactly("maximum consecutive transmission failures exceeded");
            assertThat(batcher.health().status()).isEqualTo(DeliveryHealth.Status.UP);

            // when
            batcher.add(List.of("b", "c"));
            batcher.awaitPendingTransmissions();

            // then
            assertThat(transmitted).containsExactly(List.of("a", "poison"), List.of("b", "c"));
        }

        @Test
        @DisplayName("Splits the rejected elements it sends again within the request limits")
        void testRejectedElementsAreSplitWithinTheRequestLimits() throws Exception {
            // given: requests of 30 bytes at most with elements of 10, the first two rejecting two of them each
            var transmitted = new CopyOnWriteArrayList<List<String>>();
            Batcher<String> batcher = Batcher.<String>builder()
                    .flushThreshold(6)
                    .elementSize(element -> 10)
                    .maxRequestBytes(30L)
                    .maxConcurrentTransmissions(1)
                    .transport(rejectingPoison(transmitted))
                    .build();
            batcher.add(List.of("a", "poison-1", "poison-2", "b", "poison-3", "poison-4"));
            batcher.awaitPendingTransmissions();

            // when: they are sent again twice, each request failing altogether
            batcher.flush();
            batcher.awaitPendingTransmissions();
            batcher.flush();
            batcher.awaitPendingTransmissions();

            // then
            assertThat(transmitted.subList(2, transmitted.size())).containsExactly(
                    List.of("poison-1", "poison-2", "poison-3"), List.of("poison-4"),
                    List.of("poison-1", "poison-2", "poison-3"), List.of("poison-4"));
            assertThat(batcher.health().status()).isEqualTo(DeliveryHealth.Status.RETRYING);
        }

        @Test
        @DisplayName("Sends rejected elements a last time when closed, whatever is left of their delay")
        void testCloseSendsRejectedElementsALastTime() throws Exception {
            // given: a transport rejecting "poison" out of its first request alone, and a delay far longer than
            // this test
            var attempts = new AtomicInteger();
            var dropped = new CopyOnWriteArrayList<String>();
            Batcher<String> batcher = Batcher.<String>builder()
                    .flushThreshold(2)
                    .backoff(consecutiveFailures -> 60_000)
                    .transport(elements -> completedFuture(attempts.incrementAndGet() == 1
                            ? TransmissionResult.partialFailure(List.of(elements.getLast()), null)
                            : TransmissionResult.success()))
                    .listener(recordingDrops(dropped, new ArrayList<>()))
                    .build();
            batcher.add(List.of("a", "poison"));
            batcher.awaitPendingTransmissions();

            // when
            batcher.close();

            // then
            assertThat(attempts).hasValue(2);
            assertThat(batcher.metrics().transmittedElements()).isEqualTo(2);
            assertThat(dropped).isEmpty();
        }

        @Test
        @DisplayName("Reports once the elements rejected before a close, and by its last transmission")
        void testCloseReportsRejectedElementsOnce() throws Exception {
            // given: one element rejected already, and another one still pending
            var transmitted = new CopyOnWriteArrayList<List<String>>();
            var dropped = new CopyOnWriteArrayList<String>();
            var reasons = new CopyOnWriteArrayList<String>();
            Batcher<String> batcher = Batcher.<String>builder()
                    .flushThreshold(2)
                    .maxConcurrentTransmissions(1)
                    .transport(rejectingPoison(transmitted))
                    .listener(recordingDrops(dropped, reasons))
                    .build();
            batcher.add(List.of("a", "poison-1"));
            batcher.awaitPendingTransmissions();
            batcher.add(List.of("poison-2"));

            // when
            batcher.close();

            // then
            assertThat(transmitted).containsExactly(List.of("a", "poison-1"), List.of("poison-2"), List.of("poison-1"));
            assertThat(dropped).containsExactlyInAnyOrder("poison-1", "poison-2");
            assertThat(reasons).containsExactly("still pending when closed");
            assertThat(batcher.metrics()).isEqualTo(new Batcher.Metrics(0, 0, 0, 1, 3, 2));
        }

    }

    @Nested
    @DisplayName("Request and pending size limits")
    class SizeLimits {

        @Test
        @DisplayName("Splits a batch into chunks that each stay under the maximum request size")
        void testChunksByRequestBytes() throws Exception {
            // given: elements measured at 10 bytes each and a 25 byte request limit, so chunks hold two of them
            var attempts = new CopyOnWriteArrayList<List<String>>();
            Batcher<String> batcher = Batcher.<String>builder()
                    .flushThreshold(5)
                    // One at a time, so the chunks arrive in the order they were cut rather than racing each other
                    .maxConcurrentTransmissions(1)
                    .elementSize(element -> 10)
                    .maxRequestBytes(25L)
                    .transport(elements -> {
                        attempts.add(elements);
                        return completedFuture(TransmissionResult.success());
                    })
                    .build();

            // when
            batcher.add(List.of("a", "b", "c", "d", "e"));
            batcher.awaitPendingTransmissions();

            // then: cut before the element that would have pushed a chunk over, never after
            assertThat(attempts).containsExactly(List.of("a", "b"), List.of("c", "d"), List.of("e"));
        }

        @Test
        @DisplayName("Fills a chunk up to the maximum request size exactly, cutting only past it")
        void testChunkExactlyAtRequestBytesIsNotCut() throws Exception {
            // given: elements measured at 10 bytes each and a 20 byte request limit, which two of them reach exactly
            var attempts = new CopyOnWriteArrayList<List<String>>();
            Batcher<String> batcher = Batcher.<String>builder()
                    .flushThreshold(5)
                    // One at a time, so the chunks arrive in the order they were cut rather than racing each other
                    .maxConcurrentTransmissions(1)
                    .elementSize(element -> 10)
                    .maxRequestBytes(20L)
                    .transport(elements -> {
                        attempts.add(elements);
                        return completedFuture(TransmissionResult.success());
                    })
                    .build();

            // when
            batcher.add(List.of("a", "b", "c", "d", "e"));
            batcher.awaitPendingTransmissions();

            // then: a request of the maximum size is still within it, rather than cut one element early
            assertThat(attempts).containsExactly(List.of("a", "b"), List.of("c", "d"), List.of("e"));
        }

        @Test
        @DisplayName("Sends an element larger than the maximum request size on its own rather than never at all")
        void testOversizedElementIsStillDispatchedAlone() throws Exception {
            // given: "big" alone weighs more than a whole request is allowed to, and cannot be split any further
            var attempts = new CopyOnWriteArrayList<List<String>>();
            Batcher<String> batcher = Batcher.<String>builder()
                    // One at a time, so the chunks arrive in the order they were cut rather than racing each other
                    .maxConcurrentTransmissions(1)
                    .flushThreshold(3)
                    .elementSize(element -> element.equals("big") ? 500 : 10)
                    .maxRequestBytes(100L)
                    .transport(elements -> {
                        attempts.add(elements);
                        return completedFuture(TransmissionResult.success());
                    })
                    .build();

            // when
            batcher.add(List.of("a", "big", "b"));
            batcher.awaitPendingTransmissions();

            // then: it goes out alone (for the transport to accept or reject on its own merits) instead of
            // stalling the batch behind an element no chunk can ever fit
            assertThat(attempts).containsExactly(List.of("a"), List.of("big"), List.of("b"));
        }

        @Test
        @DisplayName("Sends elements measured at the largest size apart rather than adding them up past overflow")
        void testHugeMeasurementsDoNotOverflowTheLimits() throws Exception {
            // given: a measurement answering Long.MAX_VALUE for the elements it deems unbounded, two of which added
            // up to a negative size, under the limit, sending them in one request along with every small one
            var attempts = new CopyOnWriteArrayList<List<String>>();
            Batcher<String> batcher = Batcher.<String>builder()
                    // One at a time, so the chunks arrive in the order they were cut rather than racing each other
                    .maxConcurrentTransmissions(1)
                    .flushThreshold(100)
                    .elementSize(element -> element.startsWith("huge") ? Long.MAX_VALUE : 10)
                    .maxRequestBytes(1_000L)
                    .transport(elements -> {
                        attempts.add(elements);
                        return completedFuture(TransmissionResult.success());
                    })
                    .build();
            batcher.add(List.of("huge-1", "huge-2", "a", "b"));
            long pendingBytes = batcher.metrics().pendingBytes();

            // when
            batcher.flush();
            batcher.awaitPendingTransmissions();

            // then: each huge one alone, as any element heavier than a request, the small ones together
            assertThat(attempts).containsExactly(List.of("huge-1"), List.of("huge-2"), List.of("a", "b"));
            assertThat(pendingBytes).isEqualTo(2L * Integer.MAX_VALUE + 20);
        }

        @Test
        @DisplayName("Measures each element once for the request taking it, and the one it is cut before once more")
        void testRequestMeasuresItsElementsOnce() throws Exception {
            // given: elements measured at 10 bytes each and a 25 byte request limit, so chunks hold two of them
            var measured = new CopyOnWriteArrayList<String>();
            var attempts = new CopyOnWriteArrayList<List<String>>();
            Batcher<String> batcher = Batcher.<String>builder()
                    .flushThreshold(5)
                    // One at a time, so the chunks arrive in the order they were cut rather than racing each other
                    .maxConcurrentTransmissions(1)
                    .elementSize(element -> {
                        measured.add(element);
                        return 10;
                    })
                    .maxRequestBytes(25L)
                    .transport(elements -> {
                        attempts.add(elements);
                        return completedFuture(TransmissionResult.success());
                    })
                    .build();

            // when
            batcher.add(List.of("a", "b", "c", "d", "e"));
            batcher.awaitPendingTransmissions();

            // then: measured on the way in, then for its request, the last one going out alone whatever it weighs
            assertThat(attempts).containsExactly(List.of("a", "b"), List.of("c", "d"), List.of("e"));
            assertThat(measured).containsExactly("a", "b", "c", "d", "e", "a", "b", "c", "c", "d", "e");
        }

        @Test
        @DisplayName("Sends a batch weighing the maximum pending size exactly, as it sends one past it")
        void testBatchExactlyAtPendingBytesCapIsSent() throws Exception {
            // given: elements measured at 10 bytes each, a batch capped at 20 bytes, and a threshold it never reaches
            var transmitted = new CopyOnWriteArrayList<List<String>>();
            Batcher<String> batcher = Batcher.<String>builder()
                    .flushThreshold(100)
                    .elementSize(element -> 10)
                    .maxPendingBytes(20L)
                    .transport(elements -> {
                        transmitted.add(elements);
                        return completedFuture(TransmissionResult.success());
                    })
                    .build();
            batcher.add(List.of("a"));
            batcher.awaitPendingTransmissions();
            assertThat(transmitted).isEmpty();

            // when: a second element brings the batch to its cap
            batcher.add(List.of("b"));
            batcher.awaitPendingTransmissions();

            // then: it is sent, a batch that reached its cap having no room for anything but what would push its
            // oldest element out
            assertThat(transmitted).containsExactly(List.of("a", "b"));
        }

        @Test
        @DisplayName("Discards the oldest elements once the pending batch weighs more than allowed while held off")
        void testPendingBytesCapDiscardsOldestElements() throws Exception {
            // given: a batch capped at 25 bytes with elements of 10, whose first element fails, which holds
            // transmissions off until the next flush retries it
            var dropped = new CopyOnWriteArrayList<String>();
            var reasons = new CopyOnWriteArrayList<String>();
            var mutableLists = new CopyOnWriteArrayList<List<String>>();
            var failing = new AtomicBoolean(true);
            Batcher<String> batcher = Batcher.<String>builder()
                    .flushThreshold(100)
                    .elementSize(element -> 10)
                    .maxPendingBytes(25L)
                    .transport(elements -> completedFuture(failing.get()
                            ? TransmissionResult.failure(null)
                            : TransmissionResult.success()))
                    .listener(new BatcherListener<>() {
                        @Override
                        public void onDropped(List<String> elements, String reason) {
                            dropped.addAll(elements);
                            reasons.add(reason);
                            if (isModifiable(elements)) {
                                mutableLists.add(elements);
                            }
                        }
                    })
                    .build();

            batcher.add(List.of("a"));
            batcher.flush();
            batcher.awaitPendingTransmissions();

            // when: three more elements weigh 40 bytes with it, 15 over the cap
            batcher.add(List.of("b"));
            batcher.add(List.of("c"));
            batcher.add(List.of("d"));
            awaitDropped(dropped, 2);

            // then: the two oldest were discarded, leaving the batch back under the cap. Sorted, since each add()
            // above discarded one of them and notified it on a thread of its own, so they land in either order
            assertThat(dropped.stream().sorted().toList()).containsExactly("a", "b");
            assertThat(reasons.stream().distinct().toList()).containsExactly("maximum pending bytes exceeded");

            // and: handed over as the unmodifiable list this callback promises, like every other discard path,
            // rather than the working list this one used to expose to whatever the listener does with it
            assertThat(mutableLists).isEmpty();

            // and: what is left is exactly what the cap allows to be kept
            failing.set(false);
            batcher.flush();
            batcher.awaitPendingTransmissions();
            assertThat(batcher.health().status()).isEqualTo(DeliveryHealth.Status.UP);
        }

        @Test
        @DisplayName("Discards the oldest elements a failed request puts back past the maximum pending size")
        void testRequeuePastPendingBytesCapDiscardsOldestElements() throws Exception {
            // given: a batch capped at 25 bytes with elements of 10, and a first request of two elements answered
            // only once a third element was stacked behind it
            var transmitted = new CopyOnWriteArrayList<List<String>>();
            var dropped = new CopyOnWriteArrayList<String>();
            var reasons = new CopyOnWriteArrayList<String>();
            var firstAnswer = new CompletableFuture<TransmissionResult<String>>();
            Batcher<String> batcher = Batcher.<String>builder()
                    .flushThreshold(100)
                    .elementSize(element -> 10)
                    .maxPendingBytes(25L)
                    .transport(elements -> {
                        transmitted.add(elements);
                        return transmitted.size() == 1 ? firstAnswer : completedFuture(TransmissionResult.success());
                    })
                    .listener(new BatcherListener<>() {
                        @Override
                        public void onDropped(List<String> elements, String reason) {
                            dropped.addAll(elements);
                            reasons.add(reason);
                        }
                    })
                    .build();
            batcher.add(List.of("a", "b"));
            batcher.flush();
            batcher.add(List.of("c"));

            // when: the request fails, putting its 20 bytes back in front of the 10 stacked meanwhile
            firstAnswer.complete(TransmissionResult.failure(null));
            batcher.awaitPendingTransmissions();

            // then: the oldest was discarded to bring the batch back under the cap, the rest kept in order
            assertThat(dropped).containsExactly("a");
            assertThat(reasons).containsExactly("maximum pending bytes exceeded");
            batcher.flush();
            batcher.awaitPendingTransmissions();
            assertThat(transmitted).containsExactly(List.of("a", "b"), List.of("b", "c"));
        }

        @ParameterizedTest(name = "with a flush threshold of {0}")
        @ValueSource(ints = {1, 100})
        @DisplayName("Discards an element heavier than the maximum pending size alone while held off, keeping the others")
        void testElementHeavierThanTheLimitIsDiscardedAlone(int flushThreshold) throws Exception {
            // given: as many elements as may be pending, waiting for the retry of a failed request
            var dropped = new CopyOnWriteArrayList<String>();
            Batcher<String> batcher = pendingAtMost100Bytes(dropped)
                    .flushThreshold(flushThreshold)
                    .maxPendingElements(3)
                    .transport(elements -> completedFuture(TransmissionResult.failure(null)))
                    .build();
            batcher.add(List.of("a", "b"));
            batcher.flush();
            batcher.awaitPendingTransmissions();
            batcher.add(List.of("c"));

            // when
            batcher.add(List.of("heavy"));
            awaitDropped(dropped, 1);

            // then
            assertThat(dropped).containsExactly("heavy");
            assertThat(batcher.metrics()).isEqualTo(new Batcher.Metrics(3, 30, 0, 0, 1, 1));
        }

        @Test
        @DisplayName("Discards an element heavier than the maximum pending size alone out of a request that failed")
        void testHeavyElementOfAFailedRequestIsDiscardedAlone() throws Exception {
            // given: at most three pending elements
            var dropped = new CopyOnWriteArrayList<String>();
            Batcher<String> batcher = pendingAtMost100Bytes(dropped)
                    .maxPendingElements(3)
                    .transport(elements -> completedFuture(TransmissionResult.failure(null)))
                    .build();

            // when
            batcher.add(List.of("a", "b", "heavy", "c"));
            batcher.awaitPendingTransmissions();

            // then
            assertThat(dropped).containsExactly("heavy");
            assertThat(batcher.metrics()).isEqualTo(new Batcher.Metrics(3, 30, 0, 0, 1, 1));
        }

        @Test
        @DisplayName("Discards an element heavier than the maximum pending size alone out of those rejected")
        void testHeavyRejectedElementIsDiscardedAlone() throws Exception {
            // given: a transport accepting one element only, and at most two pending elements
            var dropped = new CopyOnWriteArrayList<String>();
            Batcher<String> batcher = pendingAtMost100Bytes(dropped)
                    .maxPendingElements(2)
                    .transport(elements -> completedFuture(
                            TransmissionResult.partialFailure(elements.subList(1, elements.size()), null)))
                    .build();

            // when
            batcher.add(List.of("a", "b", "heavy", "c"));
            batcher.awaitPendingTransmissions();

            // then
            assertThat(dropped).containsExactly("heavy");
            assertThat(batcher.metrics()).isEqualTo(new Batcher.Metrics(2, 20, 0, 1, 1, 1));
        }

        /**
         * Settings bounding what is pending to 100 bytes, "heavy" weighing one more and every other element 10, with a
         * backoff outlasting the test.
         */
        private static BatcherBuilder<String> pendingAtMost100Bytes(List<String> dropped) {
            return Batcher.<String>builder()
                    .flushThreshold(2)
                    .elementSize(element -> element.equals("heavy") ? 101 : 10)
                    .maxPendingBytes(100L)
                    .backoff(consecutiveFailures -> 60_000)
                    .listener(recordingDrops(dropped, new ArrayList<>()));
        }

        @Test
        @DisplayName("Never measures an element when no measurement was supplied at all")
        void testNoMeasurementWithoutAnElementSizeFunction() throws Exception {
            // given: byte limits set but no way to measure against them, which must be inert rather than
            // treating every element as weightless-but-still-counted (or worse, as unbounded)
            var transmitted = new CopyOnWriteArrayList<List<String>>();
            Batcher<String> batcher = Batcher.<String>builder()
                    .flushThreshold(3)
                    .maxRequestBytes(1L)
                    .maxPendingBytes(1L)
                    .transport(elements -> {
                        transmitted.add(elements);
                        return completedFuture(TransmissionResult.success());
                    })
                    .build();

            // when
            batcher.add(List.of("a", "b", "c"));
            batcher.awaitPendingTransmissions();

            // then: neither limit did anything, despite being far below what three elements would weigh
            assertThat(transmitted).containsExactly(List.of("a", "b", "c"));
        }

        @Test
        @DisplayName("Discards the elements it set aside, oldest first, before those of the batch filling up behind them")
        void testRejectedElementsAreDiscardedFirst() throws Exception {
            // given: at most four pending elements, those of a first request being all rejected but one
            var transmitted = new CopyOnWriteArrayList<List<String>>();
            var dropped = new CopyOnWriteArrayList<String>();
            var reasons = new CopyOnWriteArrayList<String>();
            Batcher<String> batcher = Batcher.<String>builder()
                    .flushThreshold(100)
                    .maxPendingElements(4)
                    .elementSize(element -> 10)
                    .transport(rejectingPoison(transmitted))
                    .listener(recordingDrops(dropped, reasons))
                    .build();
            batcher.add(List.of("poison-1", "poison-2", "poison-3", "poison-4", "a"));
            batcher.awaitPendingTransmissions();
            assertThat(batcher.metrics()).isEqualTo(new Batcher.Metrics(4, 40, 0, 1, 1, 0));

            // when
            batcher.add(List.of("b"));
            awaitDropped(dropped, 1);

            // then: the new element took the place of the oldest one, rather than leaving on its own, as every
            // later one would
            assertThat(dropped).containsExactly("poison-1");
            assertThat(reasons).containsExactly("maximum pending elements exceeded");
            assertThat(batcher.metrics()).isEqualTo(new Batcher.Metrics(4, 40, 0, 1, 1, 1));
            assertThat(transmitted).hasSize(1);

            // when: the batch fills up to half of the limit
            batcher.add(List.of("c"));
            batcher.awaitPendingTransmissions();

            // then: it leaves, nothing else having to be discarded for it
            assertThat(transmitted.getLast()).containsExactly("b", "c");
            assertThat(dropped).containsExactly("poison-1");
            assertThat(batcher.metrics()).isEqualTo(new Batcher.Metrics(3, 30, 0, 3, 1, 1));
        }

        @Test
        @DisplayName("Discards the elements it set aside first past the maximum pending size as well")
        void testRejectedElementsAreDiscardedFirstBySize() throws Exception {
            // given: at most 40 pending bytes with elements of 10, those of a first request being all rejected but one
            var transmitted = new CopyOnWriteArrayList<List<String>>();
            var dropped = new CopyOnWriteArrayList<String>();
            var reasons = new CopyOnWriteArrayList<String>();
            Batcher<String> batcher = Batcher.<String>builder()
                    .flushThreshold(100)
                    .elementSize(element -> 10)
                    .maxPendingBytes(40L)
                    .transport(rejectingPoison(transmitted))
                    .listener(recordingDrops(dropped, reasons))
                    .build();
            batcher.add(List.of("poison-1", "poison-2", "poison-3", "poison-4", "a"));
            batcher.awaitPendingTransmissions();

            // when
            batcher.add(List.of("b"));
            awaitDropped(dropped, 1);

            // then
            assertThat(dropped).containsExactly("poison-1");
            assertThat(reasons).containsExactly("maximum pending bytes exceeded");
            assertThat(batcher.metrics()).isEqualTo(new Batcher.Metrics(4, 40, 0, 1, 1, 1));
            assertThat(transmitted).hasSize(1);

            // when
            batcher.add(List.of("c"));
            batcher.awaitPendingTransmissions();

            // then
            assertThat(transmitted.getLast()).containsExactly("b", "c");
            assertThat(dropped).containsExactly("poison-1");
        }

        @Test
        @DisplayName("Sends a batch filling a pending limit along with what is set aside, rather than discarding any of it")
        void testBatchFillingTheLimitWithRejectedElementsIsSent() throws Exception {
            // given: at most four pending elements, the limit being what sends a batch, and one element set aside
            var transmitted = new CopyOnWriteArrayList<List<String>>();
            var dropped = new CopyOnWriteArrayList<String>();
            Batcher<String> batcher = Batcher.<String>builder()
                    .flushThreshold(100)
                    .maxPendingElements(4)
                    .transport(rejectingPoison(transmitted))
                    .listener(recordingDrops(dropped, new ArrayList<>()))
                    .build();
            batcher.add(List.of("a", "b", "c", "poison"));
            batcher.awaitPendingTransmissions();

            // when
            batcher.add(List.of("d", "e"));
            batcher.awaitPendingTransmissions();
            assertThat(transmitted).hasSize(1);
            batcher.add(List.of("f"));
            batcher.awaitPendingTransmissions();

            // then
            assertThat(transmitted).containsExactly(List.of("a", "b", "c", "poison"), List.of("d", "e", "f"));
            assertThat(dropped).isEmpty();
            assertThat(batcher.metrics().pendingElements()).isEqualTo(1);
        }

        @Test
        @DisplayName("Discards the oldest of the elements a request rejected when the batch filled up meanwhile, then sends it")
        void testRejectedElementsPastTheLimitAreDiscarded() throws Exception {
            // given: at most three pending elements, two being stacked while a first request waits for its answer
            var answer = new CompletableFuture<TransmissionResult<String>>();
            var dropped = new CopyOnWriteArrayList<String>();
            var reasons = new CopyOnWriteArrayList<String>();
            Batcher<String> batcher = Batcher.<String>builder()
                    .flushThreshold(100)
                    .maxPendingElements(3)
                    .transport(elements -> elements.contains("a") ? answer : completedFuture(TransmissionResult.success()))
                    .listener(recordingDrops(dropped, reasons))
                    .build();
            batcher.add(List.of("a", "poison-1", "poison-2"));
            batcher.add(List.of("b", "c"));

            // when
            answer.complete(TransmissionResult.partialFailure(List.of("poison-1", "poison-2"), null));
            batcher.awaitPendingTransmissions();

            // then: the batch, at its limit with the other one, left as soon as that request ended
            assertThat(dropped).containsExactly("poison-1");
            assertThat(reasons).containsExactly("maximum pending elements exceeded");
            assertThat(batcher.metrics()).isEqualTo(new Batcher.Metrics(1, 0, 0, 3, 1, 1));
        }

        @Test
        @DisplayName("Reports together the elements it set aside and those of the batch when it discards both at once")
        void testRejectedAndPendingElementsDiscardedAtOnceAreReported() throws Exception {
            // given: at most three pending elements, one being set aside and another one stacked while a request of
            // three waits for its answer
            var answer = new CompletableFuture<TransmissionResult<String>>();
            var dropped = new CopyOnWriteArrayList<String>();
            var reasons = new CopyOnWriteArrayList<String>();
            Batcher<String> batcher = Batcher.<String>builder()
                    .flushThreshold(100)
                    .maxPendingElements(3)
                    .transport(elements -> elements.contains("poison")
                            ? completedFuture(TransmissionResult.partialFailure(List.of("poison"), null))
                            : answer)
                    .listener(recordingDrops(dropped, reasons))
                    .build();
            batcher.add(List.of("a", "b", "poison"));
            batcher.awaitPendingTransmissions();
            batcher.add(List.of("c", "d", "e"));
            batcher.add(List.of("f"));

            // when: that request fails, which puts its elements back
            answer.complete(TransmissionResult.failure(null));
            batcher.awaitPendingTransmissions();

            // then
            assertThat(dropped).containsExactly("poison", "c");
            assertThat(reasons).containsExactly("maximum pending elements exceeded");
            assertThat(batcher.metrics()).isEqualTo(new Batcher.Metrics(3, 0, 0, 2, 2, 2));
        }

        private static boolean isModifiable(List<String> elements) {
            try {
                elements.add("probe");
                return true;
            } catch (UnsupportedOperationException e) {
                return false;
            }
        }

    }

    @Nested
    @DisplayName("While every transmission permit is taken")
    class NoPermitFree {

        private final BlockingQueue<Request> requests = new LinkedBlockingQueue<>();
        private final List<String> dropped = new CopyOnWriteArrayList<>();

        /**
         * A request the transport received, answered by the test.
         */
        private record Request(List<String> elements, CompletableFuture<TransmissionResult<String>> answer) {

        }

        /**
         * An engine with a single permit, batching two elements, whose requests go to {@link #requests}.
         */
        private BatcherBuilder<String> singlePermit() {
            return Batcher.<String>builder()
                    .flushThreshold(2)
                    .maxConcurrentTransmissions(1)
                    .transport(elements -> {
                        var answer = new CompletableFuture<TransmissionResult<String>>();
                        requests.add(new Request(elements, answer));
                        return answer;
                    })
                    .listener(recordingDrops(dropped, new CopyOnWriteArrayList<>()));
        }

        private Request nextRequest() throws InterruptedException {
            Request request = requests.poll(5, SECONDS);
            assertThat(request).as("The transport should have received one more request").isNotNull();
            return request;
        }

        private Thread addInBackground(Batcher<String> batcher, String... elements) {
            return Thread.ofPlatform().daemon().start(() -> batcher.add(List.of(elements)));
        }

        private void assertReturned(Thread thread) throws InterruptedException {
            thread.join(SECONDS.toMillis(5));
            assertThat(thread.isAlive()).as("The thread adding elements should have returned").isFalse();
        }

        @Test
        @DisplayName("Goes on filling the batch without holding up the thread adding to it, and sends it whole once a permit is free")
        void testBatchFillsUpUntilAPermitIsFree() throws Exception {
            // given
            Batcher<String> batcher = singlePermit().build();
            batcher.add(List.of("a", "b"));
            Request first = nextRequest();

            // when: the threshold is reached twice before that request is answered
            assertReturned(addInBackground(batcher, "c", "d"));
            assertReturned(addInBackground(batcher, "e", "f"));

            // then: all of it is still pending
            assertThat(batcher.metrics()).isEqualTo(new Batcher.Metrics(4, 0, 1, 0, 0, 0));

            // when
            first.answer().complete(TransmissionResult.success());

            // then: without waiting for one more element, nor for a flush
            assertThat(nextRequest().elements()).containsExactly("c", "d", "e", "f");
        }

        @Test
        @DisplayName("Leaves a batch under its threshold pending once a permit is free")
        void testBatchUnderItsThresholdStaysPending() throws Exception {
            // given
            Batcher<String> batcher = singlePermit().build();
            batcher.add(List.of("a", "b"));
            batcher.add(List.of("c"));

            // when
            nextRequest().answer().complete(TransmissionResult.success());
            batcher.awaitPendingTransmissions();

            // then
            assertThat(requests).isEmpty();
            assertThat(batcher.metrics()).isEqualTo(new Batcher.Metrics(1, 0, 0, 2, 0, 0));
        }

        @Test
        @DisplayName("Sends a batch flushed meanwhile once a permit is free, however small, with what came since")
        void testFlushedBatchLeavesOnceAPermitIsFree() throws Exception {
            // given
            Batcher<String> batcher = singlePermit().flushThreshold(10).build();
            batcher.add(List.of("a"));
            batcher.flush();
            Request first = nextRequest();

            // when
            batcher.add(List.of("b"));
            batcher.flush();
            batcher.add(List.of("c"));
            first.answer().complete(TransmissionResult.success());

            // then
            Request second = nextRequest();
            assertThat(second.elements()).containsExactly("b", "c");

            // when: one more element comes, which no flush asked for
            batcher.add(List.of("d"));
            second.answer().complete(TransmissionResult.success());
            batcher.awaitPendingTransmissions();

            // then
            assertThat(requests).isEmpty();
            assertThat(batcher.metrics().pendingElements()).isEqualTo(1);
        }

        @Test
        @DisplayName("Cuts the batch into a request at a time within the request limits, the last one under the threshold too")
        void testRequestsAreCutOneAtATime() throws Exception {
            // given
            Batcher<String> batcher = singlePermit().maxRequestElements(2).build();
            batcher.add(List.of("a", "b", "c", "d", "e"));
            Request first = nextRequest();
            assertThat(first.elements()).containsExactly("a", "b");

            // then: what is left counts as pending until its turn comes
            assertThat(batcher.metrics()).isEqualTo(new Batcher.Metrics(3, 0, 1, 0, 0, 0));

            // when
            first.answer().complete(TransmissionResult.success());
            Request second = nextRequest();
            second.answer().complete(TransmissionResult.success());

            // then
            assertThat(second.elements()).containsExactly("c", "d");
            assertThat(nextRequest().elements()).containsExactly("e");
        }

        @ParameterizedTest(name = "of {0} elements, or {1} bytes")
        @CsvSource({"3, 1000", "1000, 30"})
        @DisplayName("Holds up the thread filling the batch to a pending limit until it is sent, rather than discarding from it")
        void testFullBatchHoldsUpTheThreadFillingIt(int maxPendingElements, long maxPendingBytes) throws Exception {
            // given
            Batcher<String> batcher = singlePermit()
                    .maxPendingElements(maxPendingElements)
                    .elementSize(element -> 10)
                    .maxPendingBytes(maxPendingBytes)
                    .build();
            batcher.add(List.of("a", "b"));
            Request first = nextRequest();
            batcher.add(List.of("c", "d"));

            // when
            Thread adder = addInBackground(batcher, "e");
            awaitWaiting(List.of(adder));

            // then
            assertThat(batcher.metrics()).isEqualTo(new Batcher.Metrics(3, 30, 1, 0, 0, 0));

            // when
            first.answer().complete(TransmissionResult.success());

            // then
            assertThat(nextRequest().elements()).containsExactly("c", "d", "e");
            assertReturned(adder);
            assertThat(dropped).isEmpty();
        }

        @ParameterizedTest(name = "of {0} elements, or {1} bytes")
        @CsvSource({"3, 1000", "1000, 30"})
        @DisplayName("Sends elements added together that exceed a pending limit on their own, whatever fails before they have a permit")
        void testElementsPastALimitAreSentRatherThanLeftPending(int maxPendingElements, long maxPendingBytes) throws Exception {
            // given
            Batcher<String> batcher = singlePermit()
                    .maxPendingElements(maxPendingElements)
                    .elementSize(element -> 10)
                    .maxPendingBytes(maxPendingBytes)
                    .build();
            batcher.add(List.of("a", "b"));
            Request first = nextRequest();

            // when
            Thread adder = addInBackground(batcher, "c", "d", "e", "f");
            awaitWaiting(List.of(adder));
            first.answer().complete(TransmissionResult.failure(null));

            // then
            assertThat(nextRequest().elements()).containsExactly("c", "d", "e", "f");
            assertReturned(adder);
            assertThat(dropped).isEmpty();
        }

        @RepeatedTest(10)
        @DisplayName("Gives each free permit to a thread waiting for one, whose elements came first, rather than to the batch")
        void testThreadWaitingForAPermitGoesBeforeTheBatch() throws Exception {
            // given: requests of two elements, and a thread waiting to send more than can be pending
            Batcher<String> batcher = singlePermit().maxPendingElements(3).maxRequestElements(2).build();
            batcher.add(List.of("a", "b"));
            Request first = nextRequest();
            Thread waiting = addInBackground(batcher, "c", "d", "e", "f");
            awaitWaiting(List.of(waiting));

            // when: the batch is due as well, another thread filling it past its limit
            batcher.add(List.of("g", "h"));
            Thread filling = addInBackground(batcher, "i", "j");
            awaitWaiting(List.of(filling));
            first.answer().complete(TransmissionResult.success());

            // then
            Request second = nextRequest();
            assertThat(second.elements()).containsExactly("c", "d");

            // when
            awaitWaiting(List.of(waiting));
            second.answer().complete(TransmissionResult.success());

            // then
            Request third = nextRequest();
            assertThat(third.elements()).containsExactly("e", "f");
            assertReturned(waiting);

            // when
            third.answer().complete(TransmissionResult.success());

            // then: the thread filling the batch waited for its turn, rather than discarding from it
            assertThat(nextRequest().elements()).containsExactly("g", "h");
            assertReturned(filling);
            assertThat(batcher.metrics().pendingElements()).isEqualTo(2);
            assertThat(dropped).isEmpty();
        }

        @Test
        @DisplayName("Leaves what follows a flushed batch pending once that batch left with elements exceeding a pending limit")
        void testBatchFollowingAFlushedOneIsNotDue() throws Exception {
            // given: a batch flushed while no permit is free, then sent along with more than can be pending
            Batcher<String> batcher = singlePermit().maxPendingElements(3).build();
            batcher.add(List.of("a", "b"));
            Request first = nextRequest();
            batcher.add(List.of("c"));
            batcher.flush();
            Thread adder = addInBackground(batcher, "d", "e", "f", "g");
            awaitWaiting(List.of(adder));
            batcher.add(List.of("h"));

            // when
            first.answer().complete(TransmissionResult.success());
            Request second = nextRequest();
            second.answer().complete(TransmissionResult.success());
            assertReturned(adder);
            batcher.awaitPendingTransmissions();

            // then
            assertThat(second.elements()).containsExactly("c", "d", "e", "f", "g");
            assertThat(requests).isEmpty();
            assertThat(batcher.metrics().pendingElements()).isEqualTo(1);
        }

        @ParameterizedTest(name = "of {0} elements, or {1} bytes")
        @CsvSource({"3, 1000", "1000, 30"})
        @DisplayName("Holds up the thread filling the batch rather than discarding the rejected elements set aside")
        void testFullBatchDoesNotDiscardRejectedElements(int maxPendingElements, long maxPendingBytes) throws Exception {
            // given: at most three pending elements, one of them set aside for a minute
            Batcher<String> batcher = singlePermit()
                    .maxPendingElements(maxPendingElements)
                    .elementSize(element -> 10)
                    .maxPendingBytes(maxPendingBytes)
                    .backoff(consecutiveFailures -> 60_000)
                    .build();
            batcher.add(List.of("a", "poison"));
            nextRequest().answer().complete(TransmissionResult.partialFailure(List.of("poison"), null));
            batcher.awaitPendingTransmissions();
            batcher.add(List.of("b", "c"));
            Request second = nextRequest();

            // when
            Thread adder = addInBackground(batcher, "d", "e");
            awaitWaiting(List.of(adder));
            second.answer().complete(TransmissionResult.success());

            // then
            assertThat(nextRequest().elements()).containsExactly("d", "e");
            assertReturned(adder);
            assertThat(dropped).isEmpty();
            assertThat(batcher.metrics().pendingElements()).isEqualTo(1);
        }

        @Test
        @DisplayName("Holds up the thread filling the batch while what failed is given another try, rather than discarding from it")
        void testFullBatchWaitsForTheRetryInFlight() throws Exception {
            // given: at most three pending elements, and the retry of a failed transmission holding the permit
            Batcher<String> batcher = singlePermit().maxPendingElements(3).build();
            batcher.add(List.of("a", "b"));
            nextRequest().answer().complete(TransmissionResult.failure(null));
            batcher.awaitPendingTransmissions();
            batcher.flush();
            Request retry = nextRequest();
            batcher.add(List.of("c", "d"));

            // when
            Thread adder = addInBackground(batcher, "e", "f");
            awaitWaiting(List.of(adder));
            retry.answer().complete(TransmissionResult.success());

            // then
            assertThat(nextRequest().elements()).containsExactly("c", "d", "e", "f");
            assertReturned(adder);
            assertThat(dropped).isEmpty();
        }

        @Test
        @DisplayName("Holds up the thread filling the batch once the transport recovered, until it is within the pending limits again")
        void testFullBatchHoldsUpTheThreadFillingItOnceTheTransportRecovered() throws Exception {
            // given: requests of one element, the first of which fails, which holds off three elements
            Batcher<String> batcher = singlePermit()
                    .maxPendingElements(4)
                    .maxRequestElements(1)
                    .backoff(consecutiveFailures -> 1)
                    .build();
            batcher.add(List.of("a", "b"));
            nextRequest().answer().complete(TransmissionResult.failure(null));
            batcher.awaitPendingTransmissions();
            TransmissionFailure.awaitBackoffElapsed(batcher);
            batcher.add(List.of("c"));

            // when: three elements more than the batch has room for, the transport accepting each one again
            Thread adder = addInBackground(batcher, "d", "e", "f", "g");
            Request oldest = nextRequest();
            oldest.answer().complete(TransmissionResult.success());
            Request second = nextRequest();

            // then: five elements are left behind that one, more than the batch has room for
            assertThat(adder.join(Duration.ofMillis(100))).as("The thread adding elements should still wait").isFalse();
            second.answer().complete(TransmissionResult.success());
            assertThat(List.of(oldest.elements(), second.elements())).containsExactly(List.of("a"), List.of("b"));
            for (String element : List.of("c", "d", "e", "f", "g")) {
                Request request = nextRequest();
                assertThat(request.elements()).containsExactly(element);
                request.answer().complete(TransmissionResult.success());
            }
            assertReturned(adder);
            assertThat(dropped).isEmpty();
        }

        @Test
        @DisplayName("Sends what a failure held off with every free permit once a request in flight is accepted")
        void testRecoveryUsesEveryFreePermit() throws Exception {
            // given: two requests of two elements, one of which fails, which holds off two more elements
            Batcher<String> batcher = singlePermit().maxConcurrentTransmissions(2).maxRequestElements(2).build();
            batcher.add(List.of("a", "b", "c", "d"));
            Request failing = nextRequest();
            Request accepted = nextRequest();
            failing.answer().complete(TransmissionResult.failure(null));
            awaitInFlight(batcher, 1);
            batcher.add(List.of("e", "f"));
            assertThat(requests).isEmpty();

            // when
            accepted.answer().complete(TransmissionResult.success());

            // then: both leave, neither waiting for the answer to the other
            assertThat(List.of(nextRequest().elements(), nextRequest().elements()))
                    .containsExactlyInAnyOrder(failing.elements(), List.of("e", "f"));
        }

        @Test
        @DisplayName("Leaves the batch to the next flush once the transmission it waits for fails, discarding the oldest past a limit")
        void testFailureHoldsTheBatchBack() throws Exception {
            // given: at most three pending elements, no backoff, and a thread waiting for room
            Batcher<String> batcher = singlePermit().maxPendingElements(3).build();
            batcher.add(List.of("a", "b"));
            Request first = nextRequest();
            Thread adder = addInBackground(batcher, "c", "d", "e");
            awaitWaiting(List.of(adder));

            // when
            first.answer().complete(TransmissionResult.failure(null));
            assertReturned(adder);
            batcher.awaitPendingTransmissions();

            // then: nothing is sent again at once, over and over until it is given up on
            assertThat(dropped).containsExactly("a", "b");
            assertThat(requests).isEmpty();

            // when
            batcher.flush();

            // then
            assertThat(nextRequest().elements()).containsExactly("c", "d", "e");
        }

        @Test
        @DisplayName("Keeps the elements a thread interrupted while waiting for room added, past a limit included")
        void testInterruptedThreadLeavesItsElementsPending() throws Exception {
            // given: at most two pending elements, and a thread waiting with one more
            Batcher<String> batcher = singlePermit().maxPendingElements(2).build();
            batcher.add(List.of("a", "b"));
            Request first = nextRequest();
            batcher.add(List.of("c"));
            var interrupted = new AtomicBoolean();
            var adder = Thread.ofPlatform().daemon().start(() -> {
                batcher.add(List.of("d", "e"));
                interrupted.set(Thread.currentThread().isInterrupted());
            });
            awaitWaiting(List.of(adder));

            // when: interrupted, as the worker of an appender is when its stop gives up on it
            adder.interrupt();
            assertReturned(adder);

            // then: the interruption is kept for the caller, and nothing was discarded, which its thread could report
            // only once the close that follows returned
            assertThat(interrupted).isTrue();
            assertThat(batcher.metrics()).isEqualTo(new Batcher.Metrics(3, 0, 1, 0, 0, 0));

            // when
            first.answer().complete(TransmissionResult.success());

            // then
            assertThat(nextRequest().elements()).containsExactly("c", "d", "e");
            assertThat(dropped).isEmpty();
        }

        @ParameterizedTest(name = "of {0} elements, or {1} bytes")
        @CsvSource({"2, 1000", "1000, 20"})
        @DisplayName("Discards the oldest elements once a thread interrupted already fills the batch further past a limit")
        void testInterruptedThreadDoesNotFillTheBatchWithoutBound(int maxPendingElements, long maxPendingBytes) throws Exception {
            // given: at most two pending elements, and an interrupted thread, which waits for no room
            Batcher<String> batcher = singlePermit()
                    .maxPendingElements(maxPendingElements)
                    .elementSize(element -> 10)
                    .maxPendingBytes(maxPendingBytes)
                    .build();
            batcher.add(List.of("a", "b"));
            nextRequest();
            Thread.currentThread().interrupt();
            try {
                batcher.add(List.of("c"));
                batcher.add(List.of("d", "e"));

                // when
                batcher.add(List.of("f"));
            } finally {
                assertThat(Thread.interrupted()).isTrue();
            }

            // then
            awaitDropped(dropped, 2);
            assertThat(dropped).containsExactly("c", "d");
            assertThat(batcher.metrics().pendingElements()).isEqualTo(2);
        }

        @Test
        @DisplayName("Sends the batch a thread waits to leave when closed, and lets that thread go")
        void testCloseSendsTheBatchWaitingForAPermit() throws Exception {
            // given
            Batcher<String> batcher = singlePermit().maxPendingElements(3).build();
            batcher.add(List.of("a", "b"));
            Request first = nextRequest();
            Thread adder = addInBackground(batcher, "c", "d", "e");
            awaitWaiting(List.of(adder));

            // when
            var closer = Thread.ofPlatform().daemon().start(() -> batcher.close(Duration.ofSeconds(10)));
            awaitWaiting(List.of(closer));
            first.answer().complete(TransmissionResult.success());
            Request second = nextRequest();
            second.answer().complete(TransmissionResult.success());
            closer.join(SECONDS.toMillis(5));

            // then
            assertThat(second.elements()).containsExactly("c", "d", "e");
            assertThat(closer.isAlive()).as("The close should have returned").isFalse();
            assertReturned(adder);
            assertThat(batcher.metrics()).isEqualTo(new Batcher.Metrics(0, 0, 0, 5, 0, 0));
        }

        @Test
        @DisplayName("Sends the rejected elements a flush made due in turn with the batch, those rejected since waiting for the next flush")
        void testRejectedElementsTakeTurnsWithTheBatch() throws Exception {
            // given: requests of two elements, and three of them rejected without a delay
            Batcher<String> batcher = singlePermit().maxRequestElements(2).build();
            for (String poison : List.of("poison-1", "poison-2", "poison-3")) {
                batcher.add(List.of("accepted", poison));
                nextRequest().answer().complete(TransmissionResult.partialFailure(List.of(poison), null));
                batcher.awaitPendingTransmissions();
            }

            // when: flushed while a request holds the permit and two more are pending
            batcher.add(List.of("a", "b", "c", "d", "e", "f"));
            batcher.flush();
            var received = new ArrayList<List<String>>();
            for (int count = 0; count < 5; count++) {
                Request request = nextRequest();
                received.add(request.elements());
                request.answer().complete(request.elements().contains("poison-1")
                        ? TransmissionResult.failure(null)
                        : TransmissionResult.success());
            }
            batcher.awaitPendingTransmissions();

            // then
            assertThat(received).containsExactly(List.of("a", "b"), List.of("poison-1", "poison-2"),
                    List.of("c", "d"), List.of("poison-3"), List.of("e", "f"));
            assertThat(requests).isEmpty();

            // when
            batcher.flush();

            // then
            assertThat(nextRequest().elements()).containsExactly("poison-1", "poison-2");
        }

    }

    @Nested
    @DisplayName("When closing")
    class Closing {

        @Test
        @DisplayName("Reports the elements still pending when closed as dropped instead of discarding them silently")
        void testCloseReportsStillPendingElementsAsDropped() {
            // given: a transport that never succeeds, and no consecutive-failure limit, so the final flush's
            // documents are put back for a retry that will never come — this used to end there, the pending
            // batch simply going away with the engine, with no log line and no listener call to show for it
            var dropped = new CopyOnWriteArrayList<String>();
            var reasons = new CopyOnWriteArrayList<String>();
            Batcher<String> batcher = Batcher.<String>builder()
                    .flushThreshold(10)
                    .maxConsecutiveFailures(0)
                    .transport(elements -> completedFuture(TransmissionResult.failure(null)))
                    .listener(new BatcherListener<>() {
                        @Override
                        public void onDropped(List<String> elements, String reason) {
                            dropped.addAll(elements);
                            reasons.add(reason);
                        }
                    })
                    .build();
            batcher.add(List.of("a", "b"));

            // when
            batcher.close();

            // then: a dead-letter sink gets its last chance at them
            assertThat(dropped).containsExactly("a", "b");
            assertThat(reasons).containsExactly("still pending when closed");
        }

        @Test
        @DisplayName("Gives up closing once the timeout elapses instead of waiting forever on a stuck transport")
        void testCloseIsBoundedByItsTimeout() throws Exception {
            // given: a transport whose future is never completed, holding the single transmission permit for good
            var dropped = new CopyOnWriteArrayList<String>();
            Batcher<String> batcher = Batcher.<String>builder()
                    .flushThreshold(10)
                    .maxConcurrentTransmissions(1)
                    .transport(elements -> new CompletableFuture<>())
                    .listener(new BatcherListener<>() {
                        @Override
                        public void onDropped(List<String> elements, String reason) {
                            dropped.addAll(elements);
                        }
                    })
                    .build();
            batcher.add(List.of("stuck"));
            batcher.flush();
            batcher.add(List.of("pending"));

            // when: closing, which must both wait for a permit the stuck transmission never gives back and then
            // wait for that transmission itself, neither of which can be allowed to block a JVM shutdown forever
            long start = System.nanoTime();
            batcher.close(Duration.ofMillis(500));
            long elapsedMillis = (System.nanoTime() - start) / 1_000_000;

            // then: it waited that long and no more, a close waiting twice its timeout taking a second, and both
            // the element never handed to the stuck transport and the one it holds are reported
            assertThat(elapsedMillis)
                    .as("close() should have given up once its timeout elapsed, but took " + elapsedMillis + "ms")
                    .isBetween(500L, 950L);
            assertThat(dropped).containsExactly("pending", "stuck");
        }

        @Test
        @DisplayName("Still transmits the final flush when closed with no time to wait, and reports it, nothing waiting for it")
        void testCloseWithoutTimeToWaitStillTransmitsTheFinalFlush() throws Exception {
            // given: a pending batch, every transmission permit free, and a transport answering once told to
            var transmitted = new CopyOnWriteArrayList<List<String>>();
            var dropped = new CopyOnWriteArrayList<String>();
            var answer = new CompletableFuture<TransmissionResult<String>>();
            Batcher<String> batcher = batcher(10, elements -> {
                transmitted.add(elements);
                return answer;
            }, new BatcherListener<>() {
                @Override
                public void onDropped(List<String> elements, String reason) {
                    dropped.addAll(elements);
                }
            });
            batcher.add(List.of("a", "b"));

            // when: closed without waiting for anything
            batcher.close(Duration.ZERO);

            // then: the batch is reported, nothing being left to wait for the outcome of its transmission
            assertThat(dropped).containsExactly("a", "b");

            // when: that transmission succeeds after all
            answer.complete(TransmissionResult.success());
            batcher.awaitPendingTransmissions();

            // then: a zero budget only meant not waiting, the batch still going out on a permit already free
            // instead of being reported without an attempt, and its late success is not reported a second time
            assertThat(transmitted).containsExactly(List.of("a", "b"));
            assertThat(dropped).containsExactly("a", "b");
        }

        @Test
        @DisplayName("Releases a caller blocked waiting for a permit once a bounded close begins")
        void testBlockedDispatchIsReleasedByALaterClose() throws Exception {
            // given: the single transmission permit held for good by a transport whose future never completes,
            // so the next dispatch blocks waiting for it with no close in progress yet
            var dropped = new CopyOnWriteArrayList<String>();
            Batcher<String> batcher = Batcher.<String>builder()
                    .flushThreshold(1)
                    .maxConcurrentTransmissions(1)
                    .maxConsecutiveFailures(0)
                    .transport(elements -> new CompletableFuture<>())
                    .listener(new BatcherListener<>() {
                        @Override
                        public void onDropped(List<String> elements, String reason) {
                            dropped.addAll(elements);
                        }
                    })
                    .build();
            batcher.add(List.of("stuck"));

            var blocked = new AtomicBoolean(true);
            var adder = new Thread(() -> {
                batcher.add(List.of("waiting"));
                blocked.set(false);
            });
            adder.setDaemon(true);
            adder.start();
            // Waited for rather than slept through: an add() reaching the batcher once closed returns as well
            awaitWaiting(List.of(adder));
            assertThat(blocked.get()).as("The second add() should be waiting for the only transmission permit").isTrue();

            // when: closing with a budget, which the blocked caller must notice rather than wait out an
            // unbounded acquire it entered before the deadline existed
            batcher.close(Duration.ofMillis(200));

            // then: it comes back instead of staying blocked for as long as the transport stays stuck
            adder.join(SECONDS.toMillis(10));
            assertThat(blocked.get()).as("The blocked add() should have been released by the close").isFalse();
            assertThat(adder.isAlive()).as("The blocked add() should have returned").isFalse();
        }

        @Test
        @DisplayName("Reports the requests another thread still waits to transmit before the close returns, oldest first")
        void testRequestsAwaitingAPermitAreReportedByTheClose() throws Exception {
            // given: the single transmission permit held for good by a stuck transmission, and, without batching,
            // another thread waiting for it with three requests of two elements
            var reports = new CopyOnWriteArrayList<String>();
            var transmitted = new CopyOnWriteArrayList<List<String>>();
            Batcher<String> batcher = Batcher.<String>builder()
                    .flushThreshold(1)
                    .maxRequestElements(2)
                    .maxConcurrentTransmissions(1)
                    .transport(elements -> {
                        transmitted.add(elements);
                        return new CompletableFuture<>();
                    })
                    .listener(new BatcherListener<>() {
                        @Override
                        public void onDropped(List<String> elements, String reason) {
                            reports.add(Thread.currentThread().getName() + ": " + reason + ": " + elements);
                        }
                    })
                    .build();
            batcher.add(List.of("stuck"));
            var adder = new Thread(() -> batcher.add(List.of("a", "b", "c", "d", "e", "f")), "adder");
            adder.setDaemon(true);
            adder.start();
            awaitWaiting(List.of(adder));

            // when: closed by this thread, while the other one still waits for the permit
            batcher.close(Duration.ofMillis(100));
            List<String> reportedOnceClosed = List.copyOf(reports);
            adder.join(SECONDS.toMillis(10));

            // then: the close reported them itself rather than leaving them to the thread holding them, which may
            // only stop waiting once the close returned, and an application exiting on it then loses them
            String closing = Thread.currentThread().getName();
            assertThat(reportedOnceClosed).containsExactly(
                    closing + ": still pending when closed: [a, b, c, d, e, f]",
                    closing + ": still in flight when closed: [stuck]");

            // and: once it stops waiting, the other thread neither reports nor transmits what the close reported
            assertThat(adder.isAlive()).as("The thread waiting for the permit should have returned").isFalse();
            assertThat(reports).containsExactlyElementsOf(reportedOnceClosed);
            assertThat(transmitted).containsExactly(List.of("stuck"));
        }

        @Test
        @DisplayName("Leaves to the close the requests an interrupted thread could not transmit once it drained the batch")
        void testRequestsOfAnInterruptedThreadAreLeftToTheClose() throws Exception {
            // given: the single transmission permit held for good, another thread waiting for it with a request,
            // and one more element pending, which the close reports first, held up by the listener meanwhile
            var reports = new CopyOnWriteArrayList<String>();
            var batchDrained = new CountDownLatch(1);
            var adderReturned = new CountDownLatch(1);
            Batcher<String> batcher = Batcher.<String>builder()
                    .flushThreshold(1)
                    .maxConcurrentTransmissions(1)
                    .transport(elements -> new CompletableFuture<>())
                    .listener(new BatcherListener<>() {
                        @Override
                        public void onDropped(List<String> elements, String reason) {
                            reports.add(Thread.currentThread().getName() + ": " + reason + ": " + elements);
                            if (elements.contains("x")) {
                                batchDrained.countDown();
                                try {
                                    adderReturned.await(5, SECONDS);
                                } catch (InterruptedException e) {
                                    Thread.currentThread().interrupt();
                                }
                            }
                        }
                    })
                    .build();
            batcher.add(List.of("stuck"));
            var adder = new Thread(() -> {
                batcher.add(List.of("a", "b"));
                adderReturned.countDown();
            }, "adder");
            adder.setDaemon(true);
            adder.start();
            awaitWaiting(List.of(adder));
            // An interrupted thread waits for no permit, which leaves its element pending
            Thread.currentThread().interrupt();
            batcher.add(List.of("x"));
            assertThat(Thread.interrupted()).isTrue();

            // when: the close drained the batch and is yet to take what other threads hold, and the thread
            // holding a request is interrupted right then, as the worker of an appender is when its stop gives up
            var closer = new Thread(() -> batcher.close(Duration.ofMillis(50)), "closer");
            closer.start();
            assertThat(batchDrained.await(5, SECONDS)).as("The close should be reporting the pending batch").isTrue();
            adder.interrupt();
            adder.join(SECONDS.toMillis(10));
            closer.join(SECONDS.toMillis(10));

            // then: its request is reported once, by the close and before it returns, not by the thread giving it up
            assertThat(reports).containsExactly(
                    "closer: still pending when closed: [x]",
                    "closer: still pending when closed: [a, b]",
                    "closer: still in flight when closed: [stuck]");
        }

        @Test
        @DisplayName("Reports the requests a close found no permit for in their order, oldest first")
        void testRequestsWithoutPermitAtCloseAreReportedInOrder() {
            // given: the single transmission permit held for good by a stuck transmission, and a batch split into
            // three requests of two elements
            var dropped = new CopyOnWriteArrayList<String>();
            Batcher<String> batcher = Batcher.<String>builder()
                    .flushThreshold(10)
                    .maxRequestElements(2)
                    .maxConcurrentTransmissions(1)
                    .transport(elements -> new CompletableFuture<>())
                    .listener(new BatcherListener<>() {
                        @Override
                        public void onDropped(List<String> elements, String reason) {
                            dropped.addAll(elements);
                        }
                    })
                    .build();
            batcher.add(List.of("stuck"));
            batcher.flush();
            batcher.add(List.of("a", "b", "c", "d", "e", "f"));

            // when: closing, the final flush finding no permit within the budget for any of its requests
            batcher.close(Duration.ofMillis(100));

            // then: a dead-letter sink gets them as they were added. Each used to be put back in front of the one
            // before, reporting "e", "f", "c", "d", "a", "b"
            assertThat(dropped).containsExactly("a", "b", "c", "d", "e", "f", "stuck");
        }

        @Test
        @DisplayName("Reports the elements of a transmission still in flight once closing gives up on it, and only once")
        void testElementsInFlightWhenClosedAreReportedOnce() throws Exception {
            // given: a transport holding its future open, so closing gives up on it while that transmission is
            // still in flight, which used to lose its elements for good unless it failed later on
            var dropped = new CopyOnWriteArrayList<String>();
            var reasons = new CopyOnWriteArrayList<String>();
            var inFlight = new CopyOnWriteArrayList<CompletableFuture<TransmissionResult<String>>>();
            Batcher<String> batcher = Batcher.<String>builder()
                    .flushThreshold(1)
                    .maxConsecutiveFailures(0)
                    .transport(elements -> {
                        var future = new CompletableFuture<TransmissionResult<String>>();
                        inFlight.add(future);
                        return future;
                    })
                    .listener(new BatcherListener<>() {
                        @Override
                        public void onDropped(List<String> elements, String reason) {
                            dropped.addAll(elements);
                            reasons.add(reason);
                        }
                    })
                    .build();
            batcher.add(List.of("stuck"));
            // Dispatch hands the batch to a virtual thread, so the transport is reached shortly after add()
            long deadlineNanos = System.nanoTime() + SECONDS.toNanos(2);
            while (inFlight.isEmpty() && System.nanoTime() < deadlineNanos) {
                Thread.sleep(5);
            }
            assertThat(inFlight).as("The element should have been dispatched").hasSize(1);

            // when: closing gives up on the transmission
            batcher.close(Duration.ofMillis(200));

            // then: its element gets its last chance right away, rather than with a transport that may never answer
            assertThat(dropped).containsExactly("stuck");
            assertThat(reasons).containsExactly("still in flight when closed");

            // when: the transmission finally fails and hands its element back
            inFlight.get(0).complete(TransmissionResult.failure(null));
            batcher.awaitPendingTransmissions();

            // then: it is not reported a second time
            assertThat(dropped).containsExactly("stuck");
        }

        @Test
        @DisplayName("Returns at once when closed again, rather than waiting again for a transmission it gave up on")
        void testClosingAgainDoesNotWaitAgain() {
            // given: a transmission that never completes, which a first close gave up on and reported
            var dropped = new CopyOnWriteArrayList<String>();
            Batcher<String> batcher = batcherNeverAnswering(dropped);
            batcher.add(List.of("stuck"));
            batcher.close(Duration.ofMillis(200));

            // when: closed again, as an appender stopped twice closes its delivery twice
            long start = System.nanoTime();
            batcher.close(Duration.ofSeconds(10));
            long elapsedMillis = (System.nanoTime() - start) / 1_000_000;

            // then: it used to wait its whole timeout again for that transmission, which still holds its permit
            assertThat(elapsedMillis)
                    .as("Closing again should have returned at once, but took " + elapsedMillis + "ms")
                    .isLessThan(5_000);
            assertThat(dropped).containsExactly("stuck");
        }

        @Test
        @DisplayName("Waits for the close in progress when closed concurrently, rather than returning before it is over")
        void testClosingConcurrentlyWaitsForTheFirstClose() throws Exception {
            // given: a first close waiting for a transmission that never completes
            var dropped = new CopyOnWriteArrayList<String>();
            Batcher<String> batcher = batcherNeverAnswering(dropped);
            batcher.add(List.of("stuck"));
            var firstClose = new Thread(() -> batcher.close(Duration.ofMillis(500)));
            firstClose.setDaemon(true);
            firstClose.start();
            long deadlineNanos = System.nanoTime() + SECONDS.toNanos(2);
            while (batcher.health().status() != DeliveryHealth.Status.DOWN && System.nanoTime() < deadlineNanos) {
                Thread.sleep(5);
            }

            // when: closed again meanwhile, by a caller about to release what the transport uses
            long start = System.nanoTime();
            batcher.close(Duration.ofSeconds(10));
            long elapsedMillis = (System.nanoTime() - start) / 1_000_000;

            // then: it returns once the first close is over, neither before, nor after waiting its own timeout
            assertThat(dropped).containsExactly("stuck");
            assertThat(elapsedMillis)
                    .as("Closing again should have returned with the first close, but took " + elapsedMillis + "ms")
                    .isLessThan(5_000);
            firstClose.join(SECONDS.toMillis(5));
        }

        @Test
        @DisplayName("Logs an interrupted wait for the close in progress, as the close itself logs one")
        void testInterruptedWaitForTheFirstCloseIsLogged() throws Exception {
            // given: a first close waiting for a transmission that never completes
            var dropped = new CopyOnWriteArrayList<String>();
            Batcher<String> batcher = batcherNeverAnswering(dropped);
            batcher.add(List.of("stuck"));
            var firstClose = new Thread(() -> batcher.close(Duration.ofMillis(500)));
            firstClose.setDaemon(true);
            firstClose.start();
            long deadlineNanos = System.nanoTime() + SECONDS.toNanos(2);
            while (batcher.health().status() != DeliveryHealth.Status.DOWN && System.nanoTime() < deadlineNanos) {
                Thread.sleep(5);
            }

            // when: closed again meanwhile by an interrupted thread
            var stillInterrupted = new AtomicBoolean();
            List<StatusData> statuses = captureStatuses(() -> {
                Thread.currentThread().interrupt();
                batcher.close(Duration.ofSeconds(10));
                stillInterrupted.set(Thread.interrupted());
            });

            // then: it says it stopped waiting, rather than returning before the first close is over without a word
            assertThat(stillInterrupted).isTrue();
            assertThat(statuses)
                    .extracting(StatusData::getFormattedStatus)
                    .anyMatch(status -> status.contains("Interrupted while waiting for the close in progress to complete"));
            firstClose.join(SECONDS.toMillis(5));
        }

        @Test
        @DisplayName("Reports what a failed transmission puts back before returning, its listener still being told of it")
        void testElementsPutBackAreReportedBeforeReturning() throws Exception {
            // when
            List<String> dropped = closeWhileToldOfAFailure(Batcher.<String>builder()
                    .flushThreshold(1)
                    .maxConsecutiveFailures(0)
                    .transport(elements -> completedFuture(TransmissionResult.failure(null))),
                    batcher -> batcher.add(List.of("a")));

            // then
            assertThat(dropped).containsExactly("still pending when closed: [a]");
        }

        @Test
        @DisplayName("Reports what a transmission accepted in part puts back before returning, its listener still being told of it")
        void testElementsRejectedAreReportedBeforeReturning() throws Exception {
            // when
            List<String> dropped = closeWhileToldOfAFailure(Batcher.<String>builder()
                    .flushThreshold(2)
                    .transport(rejectingPoison(new ArrayList<>())),
                    batcher -> batcher.add(List.of("a", "poison")));

            // then: the rejected one, and not the accepted one
            assertThat(dropped).containsExactly("still pending when closed: [poison]");
        }

        @Test
        @DisplayName("Reports what a failed transmission gives up on before returning, its listener still being told of it")
        void testElementsGivenUpOnAreReportedBeforeReturning() throws Exception {
            // when
            List<String> dropped = closeWhileToldOfAFailure(Batcher.<String>builder()
                    .flushThreshold(2)
                    .maxConsecutiveFailures(1)
                    .transport(elements -> completedFuture(TransmissionResult.failure(null))),
                    batcher -> batcher.add(List.of("a", "b")));

            // then
            assertThat(dropped).containsExactly("maximum consecutive transmission failures exceeded: [a, b]");
        }

        @Test
        @DisplayName("Reports what a failed transmission leaves no room for before returning, its listener still being told of it")
        void testElementsInExcessAreReportedBeforeReturning() throws Exception {
            // when: an element added during the transmission, which puts back one more than may be pending with it
            var transmission = new CompletableFuture<TransmissionResult<String>>();
            List<String> dropped = closeWhileToldOfAFailure(Batcher.<String>builder()
                    .flushThreshold(2)
                    .maxPendingElements(2)
                    .transport(elements -> transmission), batcher -> {
                batcher.add(List.of("a", "b"));
                batcher.add(List.of("c"));
                transmission.complete(TransmissionResult.failure(null));
            });

            // then
            assertThat(dropped).containsExactly(
                    "maximum pending elements exceeded: [a]",
                    "still pending when closed: [b, c]");
        }

        /**
         * Closes an engine, with no time to wait, while its listener is still being told of a failed transmission.
         *
         * @param builder The settings of the engine
         * @param failure Adds elements whose transmission fails
         * @return What the close reported as dropped, each with its reason, checked to be all that ever is
         */
        private static List<String> closeWhileToldOfAFailure(BatcherBuilder<String> builder,
                                                             Consumer<Batcher<String>> failure) throws Exception {
            var dropped = new CopyOnWriteArrayList<String>();
            var failed = new CountDownLatch(1);
            var closed = new CountDownLatch(1);
            // A single permit, held until the listener returns: the last flush of the close sends nothing
            Batcher<String> batcher = builder.maxConcurrentTransmissions(1).listener(new BatcherListener<>() {
                @Override
                public void onFailed(int count, @Nullable Throwable cause) {
                    failed.countDown();
                    try {
                        closed.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }

                @Override
                public void onDropped(List<String> elements, String reason) {
                    dropped.add(reason + ": " + elements);
                }
            }).build();
            failure.accept(batcher);
            assertThat(failed.await(2, SECONDS)).as("The transmission should have failed").isTrue();

            batcher.close(Duration.ZERO);
            List<String> reported = List.copyOf(dropped);
            closed.countDown();
            batcher.awaitPendingTransmissions();
            assertThat(dropped).as("Nothing should be reported once closed").isEqualTo(reported);
            return reported;
        }

        @Test
        @DisplayName("Reports elements submitted after being closed as dropped instead of stacking them for nobody")
        void testElementsSubmittedAfterCloseAreReported() {
            // given
            var dropped = new CopyOnWriteArrayList<String>();
            var reasons = new CopyOnWriteArrayList<String>();
            Batcher<String> batcher = batcher(10, elements -> completedFuture(TransmissionResult.success()),
                    new BatcherListener<>() {
                        @Override
                        public void onDropped(List<String> elements, String reason) {
                            dropped.addAll(elements);
                            reasons.add(reason);
                        }
                    });
            batcher.close();

            // when: a late caller (a log event racing the shutdown) still hands over an element
            batcher.add(List.of("late"));

            // then: reported rather than stacked into a batch nothing will ever transmit, its dispatch being
            // rejected by the shut-down executor
            assertThat(dropped).containsExactly("late");
            assertThat(reasons).containsExactly("submitted after close");
        }

        @Test
        @DisplayName("Waits for the listener still notified of a dropped element before returning from close")
        void testCloseWaitsForTheDropNotificationsStillRunning() throws Exception {
            // given: an element pushed out of the batch, notified on a thread of its own to a listener taking its
            // time over it, as a remote dead-letter queue does
            var release = new CountDownLatch(1);
            var saved = new CopyOnWriteArrayList<String>();
            Batcher<String> batcher = batcherNotifyingTheFirstDiscard(release, saved);

            // when
            var closer = new Thread(() -> batcher.close(Duration.ofSeconds(10)));
            closer.setDaemon(true);
            closer.start();
            closer.join(300);

            // then: the close waits for that notification, which used to be left running, for the JVM exiting once
            // the appender stopped to cut short
            assertThat(closer.isAlive())
                    .as("close() should wait for the listener still notified of a dropped element")
                    .isTrue();
            release.countDown();
            closer.join(SECONDS.toMillis(5));
            assertThat(closer.isAlive()).as("close() should return once the listener did").isFalse();
            assertThat(saved).containsExactly("first", "second");
        }

        @Test
        @DisplayName("Gives up waiting for a listener stuck on a dropped element once the close timeout elapses")
        void testCloseBoundsTheWaitForTheDropNotifications() throws Exception {
            // given: the same notification, to a listener that does not return from it
            var release = new CountDownLatch(1);
            var saved = new CopyOnWriteArrayList<String>();
            Batcher<String> batcher = batcherNotifyingTheFirstDiscard(release, saved);

            // when
            long start = System.nanoTime();
            batcher.close(Duration.ofMillis(500));
            long elapsedMillis = (System.nanoTime() - start) / 1_000_000;

            // then: the wait is bounded like any other of the close, which still reports what is pending
            assertThat(elapsedMillis)
                    .as("close() should have given up once its timeout elapsed, but took " + elapsedMillis + "ms")
                    .isBetween(500L, 950L);
            assertThat(saved).containsExactly("second");
            release.countDown();
        }

        @Test
        @DisplayName("Ignores an active backoff while closing, that transmission being the last chance to send at all")
        void testCloseTransmitsDespiteAnActiveBackoff() throws Exception {
            // given: a backoff far longer than this test, engaged by a first failing attempt
            var attempts = new AtomicInteger();
            Batcher<String> batcher = Batcher.<String>builder()
                    .flushThreshold(10)
                    .maxConsecutiveFailures(0)
                    .backoff(consecutiveFailures -> 60_000)
                    .transport(elements -> completedFuture(
                            attempts.incrementAndGet() > 1 ? TransmissionResult.success() : TransmissionResult.failure(null)))
                    .listener(BatcherListener.noop())
                    .build();
            batcher.add(List.of("a"));
            batcher.flush();
            batcher.awaitPendingTransmissions();
            assertThat(batcher.health().status()).isEqualTo(DeliveryHealth.Status.BACKING_OFF);

            // when
            batcher.close();

            // then: the second attempt happened despite the backoff, and succeeded
            assertThat(attempts.get()).isEqualTo(2);
            assertThat(batcher.metrics().transmittedElements()).isEqualTo(1);
        }

        @Test
        @DisplayName("Sends again what its last transmission failed to, once the backoff is over")
        void testCloseRetriesWithinItsTimeout() {
            // given: a transport failing once, and a backoff far shorter than the time left to close
            var attempts = new AtomicInteger();
            var dropped = new CopyOnWriteArrayList<String>();
            Batcher<String> batcher = Batcher.<String>builder()
                    .flushThreshold(10)
                    .backoff(consecutiveFailures -> 50)
                    .transport(elements -> completedFuture(
                            attempts.incrementAndGet() > 1 ? TransmissionResult.success() : TransmissionResult.failure(null)))
                    .listener(recordingDrops(dropped, new ArrayList<>()))
                    .build();
            batcher.add(List.of("a", "b"));

            // when
            batcher.close(Duration.ofSeconds(30));

            // then
            assertThat(dropped).isEmpty();
            assertThat(attempts).hasValue(2);
            assertThat(batcher.metrics().transmittedElements()).isEqualTo(2);
        }

        @Test
        @DisplayName("Reports at once what a backoff outlasting the time left to close holds off")
        void testCloseDoesNotWaitForABackoffOutlastingIt() {
            // given
            var attempts = new AtomicInteger();
            var dropped = new CopyOnWriteArrayList<String>();
            Batcher<String> batcher = Batcher.<String>builder()
                    .flushThreshold(10)
                    .backoff(consecutiveFailures -> 3_600_000)
                    .transport(elements -> {
                        attempts.incrementAndGet();
                        return completedFuture(TransmissionResult.failure(null));
                    })
                    .listener(recordingDrops(dropped, new ArrayList<>()))
                    .build();
            batcher.add(List.of("a", "b"));

            // when
            long start = System.nanoTime();
            batcher.close(Duration.ofSeconds(30));
            Duration elapsed = Duration.ofNanos(System.nanoTime() - start);

            // then
            assertThat(elapsed).isLessThan(Duration.ofSeconds(10));
            assertThat(dropped).containsExactly("a", "b");
            assertThat(attempts).hasValue(1);
        }

        @Test
        @DisplayName("Does not wait to send rejected elements again when closing, however much time is left")
        void testCloseDoesNotWaitToRetryRejectedElements() {
            // given: a transport always rejecting "poison", and no limit of consecutive failures
            var transmitted = new CopyOnWriteArrayList<List<String>>();
            var dropped = new CopyOnWriteArrayList<String>();
            Batcher<String> batcher = Batcher.<String>builder()
                    .flushThreshold(10)
                    .maxConsecutiveFailures(0)
                    .backoff(consecutiveFailures -> 50)
                    .transport(rejectingPoison(transmitted))
                    .listener(recordingDrops(dropped, new ArrayList<>()))
                    .build();
            batcher.add(List.of("a", "poison"));

            // when
            batcher.close(Duration.ofSeconds(10));

            // then
            assertThat(transmitted).containsExactly(List.of("a", "poison"));
            assertThat(dropped).containsExactly("poison");
        }

        /**
         * A batcher sending every element on its own to a transport that never answers, reporting the elements it
         * drops to the given list.
         */
        private static Batcher<String> batcherNeverAnswering(List<String> dropped) {
            return Batcher.<String>builder()
                    .flushThreshold(1)
                    .transport(elements -> new CompletableFuture<>())
                    .listener(new BatcherListener<>() {
                        @Override
                        public void onDropped(List<String> elements, String reason) {
                            dropped.addAll(elements);
                        }
                    })
                    .build();
        }

        /**
         * A batcher holding "second", which pushed "first" out to a listener notified of it on a thread of its own,
         * and only returning from that notification once the given latch is released: the pending batch holds a
         * single element, and a failing transport holds the next ones off until a flush.
         */
        private static Batcher<String> batcherNotifyingTheFirstDiscard(CountDownLatch release, List<String> saved)
                throws InterruptedException {
            Batcher<String> batcher = Batcher.<String>builder()
                    .flushThreshold(100)
                    .maxPendingElements(1)
                    .transport(elements -> completedFuture(TransmissionResult.failure(null)))
                    .listener(new BatcherListener<>() {
                        @Override
                        public void onDropped(List<String> elements, String reason) {
                            if (elements.contains("first")) {
                                try {
                                    release.await();
                                } catch (InterruptedException e) {
                                    Thread.currentThread().interrupt();
                                }
                            }
                            saved.addAll(elements);
                        }
                    })
                    .build();
            batcher.add(List.of("first"));
            batcher.awaitPendingTransmissions();
            // From a thread of its own: notified on the calling thread, the discard would hold it for as long as the
            // listener, this test with it
            Thread adder = Thread.ofPlatform().daemon().start(() -> batcher.add(List.of("second")));
            adder.join(SECONDS.toMillis(5));
            assertThat(adder.isAlive())
                    .as("add() should not wait for the listener notified of the element it discarded")
                    .isFalse();
            return batcher;
        }

    }

    @Nested
    @DisplayName("Against faulty collaborators")
    class FaultyCollaborators {

        @Test
        @DisplayName("Counts a future that cannot be listened to as a failure, releasing its slot")
        void testFutureThatCannotBeListenedToIsAFailure() throws Exception {
            // given: a transport answering its first request with a future of its own making, which throws
            var transmitted = new CopyOnWriteArrayList<List<String>>();
            var failures = new CopyOnWriteArrayList<Throwable>();
            var broken = new CompletableFuture<TransmissionResult<String>>() {
                @Override
                public CompletableFuture<TransmissionResult<String>> whenComplete(
                        BiConsumer<? super TransmissionResult<String>, ? super Throwable> action) {
                    throw new IllegalStateException("Simulated faulty future");
                }
            };
            Batcher<String> batcher = Batcher.<String>builder()
                    .maxConcurrentTransmissions(1)
                    .transport(elements -> {
                        transmitted.add(elements);
                        return transmitted.size() == 1 ? broken : completedFuture(TransmissionResult.success());
                    })
                    .listener(new BatcherListener<>() {
                        @Override
                        public void onFailed(int count, @Nullable Throwable cause) {
                            failures.add(cause);
                        }
                    })
                    .build();

            // when: the single slot is waited for, which a transmission left without an outcome would keep
            batcher.add(List.of("a"));
            batcher.awaitPendingTransmissions();
            batcher.flush();
            batcher.awaitPendingTransmissions();

            // then
            assertThat(failures).singleElement().isInstanceOf(IllegalStateException.class);
            assertThat(transmitted).containsExactly(List.of("a"), List.of("a"));
            assertThat(batcher.metrics().transmittedElements()).isEqualTo(1);
        }

        @Test
        @DisplayName("Keeps the elements of a failed request whose transport tried to empty the list it was given")
        void testTransportCannotChangeTheElementsItWasGiven() throws Exception {
            // given: a transport clearing the list it was handed once done with it, then reporting a failure
            var attempts = new CopyOnWriteArrayList<List<String>>();
            var dropped = new CopyOnWriteArrayList<String>();
            Batcher<String> batcher = Batcher.<String>builder()
                    .flushThreshold(10)
                    .maxConsecutiveFailures(2)
                    .transport(elements -> {
                        attempts.add(List.copyOf(elements));
                        elements.clear();
                        return completedFuture(TransmissionResult.failure(null));
                    })
                    .listener(new BatcherListener<>() {
                        @Override
                        public void onDropped(List<String> elements, String reason) {
                            dropped.addAll(elements);
                        }
                    })
                    .build();
            batcher.add(List.of("a", "b"));

            // when: transmitted, then retried
            batcher.flush();
            batcher.awaitPendingTransmissions();
            batcher.flush();
            batcher.awaitPendingTransmissions();

            // then: the list the engine retries from was not the transport's to empty, so the elements were
            // retried, then given up on and reported, rather than lost after the first attempt without a trace
            assertThat(attempts).containsExactly(List.of("a", "b"), List.of("a", "b"));
            assertThat(dropped).containsExactly("a", "b");
        }

        @Test
        @DisplayName("Treats a measurement that throws as weightless instead of failing the pipeline")
        void testThrowingElementSizeIsTolerated() throws Exception {
            // given
            var transmitted = new CopyOnWriteArrayList<List<String>>();
            Batcher<String> batcher = Batcher.<String>builder()
                    .flushThreshold(2)
                    .elementSize(element -> {
                        throw new IllegalStateException("cannot measure " + element);
                    })
                    .maxRequestBytes(100L)
                    .maxPendingBytes(100L)
                    .transport(elements -> {
                        transmitted.add(elements);
                        return completedFuture(TransmissionResult.success());
                    })
                    .build();

            // when
            batcher.add(List.of("a", "b"));
            batcher.awaitPendingTransmissions();

            // then: the byte limits simply go unenforced, rather than the elements being lost over a faulty estimate
            assertThat(transmitted).containsExactly(List.of("a", "b"));
        }

        @Test
        @DisplayName("Retries a chunk whose transport threw an Error instead of leaking its transmission permit")
        void testTransportThrowingAnErrorDoesNotLeakAPermit() throws Exception {
            // given: a single transmission permit, and a transport whose first attempt throws an Error rather
            // than an Exception (a NoClassDefFoundError from a missing runtime dependency, a StackOverflowError
            // from serializing a self-referencing element, ...). This used to escape the virtual thread before
            // whenComplete() was registered, so the permit was never released and the elements never came back
            var transmitted = new CopyOnWriteArrayList<List<String>>();
            var attempts = new AtomicInteger();
            Batcher<String> batcher = Batcher.<String>builder()
                    .flushThreshold(1)
                    .maxConcurrentTransmissions(1)
                    .transport(elements -> {
                        if (attempts.incrementAndGet() == 1) {
                            throw new StackOverflowError("transport blew up");
                        }
                        transmitted.add(elements);
                        return completedFuture(TransmissionResult.success());
                    })
                    .build();

            // when: the first element fails on the Error, the second one needs the very permit it was holding
            batcher.add(List.of("a"));
            // Awaiting here rather than adding straight away makes the retry deterministic: the permit is only
            // released once the failure has been handled, so "a" is provably back in the pending batch by then
            batcher.awaitPendingTransmissions();
            batcher.add(List.of("b"));
            batcher.awaitPendingTransmissions();

            // then: the Error was treated as an ordinary failure, so "a" was put back and went out with "b"
            assertThat(attempts.get()).isEqualTo(2);
            assertThat(transmitted).containsExactly(List.of("a", "b"));
        }

        @Test
        @DisplayName("Retries a chunk whose thread failed to start with an Error instead of leaking its permit")
        void testThreadFailingToStartDoesNotLeakAPermit() throws Exception {
            // given: a single transmission permit, and a first thread failing to start, as one does once the
            // memory runs out
            var transmitted = new CopyOnWriteArrayList<List<String>>();
            Batcher<String> batcher = Batcher.<String>builder()
                    .flushThreshold(1)
                    .maxConcurrentTransmissions(1)
                    .transmissionThreadFactory(failingToCreate(1))
                    .transport(elements -> {
                        transmitted.add(elements);
                        return completedFuture(TransmissionResult.success());
                    })
                    .build();

            // when: the first element fails to start, the second one needs the very permit it took
            assertThatNoException().isThrownBy(() -> batcher.add(List.of("a")));
            assertThat(CompletableFuture.runAsync(() -> batcher.add(List.of("b")))).succeedsWithin(Duration.ofSeconds(5));
            batcher.awaitPendingTransmissions();

            // then: "a" was put back, and went out with "b" on the permit it gave back
            assertThat(transmitted).containsExactly(List.of("a", "b"));
        }

        @Test
        @DisplayName("Keeps the elements in front of the batch when no thread could be started for them, rather than trying over and over")
        void testBatchWhoseThreadFailsToStartStaysPending() {
            // given: a batch that two elements fill, which the thread adding them tries to send again rather than
            // discarding from it, both threads failing to start
            var transmitted = new CopyOnWriteArrayList<List<String>>();
            Batcher<String> batcher = Batcher.<String>builder()
                    .flushThreshold(2)
                    .maxPendingElements(2)
                    .maxConcurrentTransmissions(1)
                    .transmissionThreadFactory(failingToCreate(1, 2))
                    .transport(elements -> {
                        transmitted.add(elements);
                        return completedFuture(TransmissionResult.success());
                    })
                    .build();

            // when
            assertThat(CompletableFuture.runAsync(() -> batcher.add(List.of("a", "b")))).succeedsWithin(Duration.ofSeconds(5));

            // then: neither lost, nor counted as an attempt, the permit being free again
            assertThat(batcher.metrics()).isEqualTo(new Batcher.Metrics(2, 0, 0, 0, 0, 0));

            // when
            batcher.add(List.of("c"));
            batcher.close();

            // then
            assertThat(transmitted).containsExactly(List.of("a", "b", "c"));
        }

        @Test
        @DisplayName("Reports the elements no thread could be started for when closing, rather than trying over and over")
        void testCloseDoesNotRetryWhatNoThreadCouldBeStartedFor() {
            // given: a policy pacing the retries of what fails, which nothing does
            var started = new AtomicInteger();
            var dropped = new CopyOnWriteArrayList<String>();
            Batcher<String> batcher = Batcher.<String>builder()
                    .flushThreshold(10)
                    .backoff(consecutiveFailures -> 50)
                    .transmissionThreadFactory(task -> {
                        started.incrementAndGet();
                        throw new InternalError("Unable to start a thread");
                    })
                    .transport(elements -> completedFuture(TransmissionResult.success()))
                    .listener(recordingDrops(dropped, new ArrayList<>()))
                    .build();
            batcher.add(List.of("a", "b"));

            // when
            batcher.close(Duration.ofSeconds(1));

            // then
            assertThat(started).hasValue(1);
            assertThat(dropped).containsExactly("a", "b");
        }

        @Test
        @DisplayName("Keeps rejected elements set aside when no thread could be started to send them again")
        void testRejectedElementsWhoseThreadFailsToStartStaySetAside() throws Exception {
            // given: a rejected element, the thread sending it again failing to start
            var transmitted = new CopyOnWriteArrayList<List<String>>();
            Batcher<String> batcher = Batcher.<String>builder()
                    .flushThreshold(2)
                    .maxConcurrentTransmissions(1)
                    .transmissionThreadFactory(failingToCreate(2))
                    .transport(elements -> {
                        transmitted.add(elements);
                        return completedFuture(elements.size() > 1
                                ? TransmissionResult.partialFailure(List.of("poison"), null)
                                : TransmissionResult.success());
                    })
                    .build();
            batcher.add(List.of("poison", "a"));
            batcher.awaitPendingTransmissions();
            batcher.flush();
            assertThat(batcher.metrics()).isEqualTo(new Batcher.Metrics(1, 0, 0, 1, 1, 0));

            // when: the next element joins the batch rather than the rejected one
            batcher.add(List.of("b"));
            batcher.flush();
            batcher.close();

            // then
            assertThat(transmitted).containsExactly(List.of("poison", "a"), List.of("b"), List.of("poison"));
        }

        @Test
        @DisplayName("Notifies a discard on the calling thread when its own thread failed to start with an Error")
        void testDropNotificationWhoseThreadFailsToStartIsNotLost() throws Exception {
            // given: a pending cap of one, and a first element failing, which holds the next ones off until the
            // next flush; the first thread transmits it, and the second one, notifying its discard, fails to start
            var dropped = new CopyOnWriteArrayList<String>();
            Batcher<String> batcher = Batcher.<String>builder()
                    .flushThreshold(Integer.MAX_VALUE)
                    .maxPendingElements(1)
                    .transmissionThreadFactory(failingToCreate(2))
                    .transport(elements -> completedFuture(TransmissionResult.failure(null)))
                    .listener(new BatcherListener<>() {
                        @Override
                        public void onDropped(List<String> elements, String reason) {
                            dropped.addAll(elements);
                        }
                    })
                    .build();
            batcher.add(List.of("first"));
            batcher.awaitPendingTransmissions();

            // when: the next element pushes the first one out of the batch
            assertThatNoException().isThrownBy(() -> batcher.add(List.of("second")));

            // then: the listener was notified on the calling thread instead, rather than never
            assertThat(dropped).containsExactly("first");
        }

        @Test
        @DisplayName("Still requeues a failed chunk when the listener notified of that failure throws an Error")
        void testListenerThrowingAnErrorDoesNotLoseElements() throws Exception {
            // given: a listener whose onFailed throws an Error, sitting between the failure and the retry
            // handling it must never skip
            var dropped = new CopyOnWriteArrayList<String>();
            Batcher<String> batcher = Batcher.<String>builder()
                    .flushThreshold(10)
                    .maxConsecutiveFailures(0)
                    .transport(elements -> completedFuture(TransmissionResult.failure(null)))
                    .listener(new BatcherListener<>() {
                        @Override
                        public void onFailed(int count, Throwable cause) {
                            throw new StackOverflowError("listener blew up");
                        }

                        @Override
                        public void onDropped(List<String> elements, String reason) {
                            dropped.addAll(elements);
                        }
                    })
                    .build();
            batcher.add(List.of("a"));

            // when
            batcher.close();

            // then: the element was put back and reported on close, rather than vanishing with the notification
            assertThat(dropped).containsExactly("a");
        }

        @Test
        @DisplayName("Still requeues a failed chunk when the backoff policy consulted for it throws an Error")
        void testBackoffPolicyThrowingAnErrorDoesNotLoseElements() {
            // given: a policy throwing an Error, consulted between the decision to retry and the requeue
            var dropped = new CopyOnWriteArrayList<String>();
            Batcher<String> batcher = Batcher.<String>builder()
                    .flushThreshold(10)
                    .maxConsecutiveFailures(0)
                    .backoff(consecutiveFailures -> {
                        throw new StackOverflowError("policy blew up");
                    })
                    .transport(elements -> completedFuture(TransmissionResult.failure(null)))
                    .listener(new BatcherListener<>() {
                        @Override
                        public void onDropped(List<String> elements, String reason) {
                            dropped.addAll(elements);
                        }
                    })
                    .build();
            batcher.add(List.of("a"));

            // when
            batcher.close();

            // then
            assertThat(dropped).containsExactly("a");
        }

        @Test
        @DisplayName("Still sets rejected elements aside when the listener and the backoff policy throw an Error")
        void testFaultyCollaboratorsDoNotLoseRejectedElements() throws Exception {
            // given: a listener throwing whatever it is notified of, and a policy throwing too, both called between
            // the answer and the moment the rejected element is set aside
            var transmitted = new CopyOnWriteArrayList<List<String>>();
            Batcher<String> batcher = Batcher.<String>builder()
                    .flushThreshold(2)
                    .backoff(consecutiveFailures -> {
                        throw new StackOverflowError("policy blew up");
                    })
                    .transport(rejectingPoison(transmitted))
                    .listener(new BatcherListener<>() {
                        @Override
                        public void onSucceeded(int count, long durationMillis) {
                            throw new StackOverflowError("listener blew up");
                        }

                        @Override
                        public void onFailed(int count, @Nullable Throwable cause) {
                            throw new StackOverflowError("listener blew up");
                        }
                    })
                    .build();

            // when
            batcher.add(List.of("a", "poison"));
            batcher.awaitPendingTransmissions();
            batcher.flush();
            batcher.awaitPendingTransmissions();

            // then: that element alone is sent again, by the next flush, and still waits for the one after
            assertThat(transmitted).containsExactly(List.of("a", "poison"), List.of("poison"));
            assertThat(batcher.metrics()).isEqualTo(new Batcher.Metrics(1, 0, 0, 1, 2, 0));
        }

        @Test
        @DisplayName("Treats a measurement throwing an Error as weightless instead of propagating to the caller")
        void testElementSizeThrowingAnErrorIsTolerated() throws Exception {
            // given: a measurement throwing an Error, called by add() on a batch already appended to but not
            // yet accounted for in the running byte total
            var transmitted = new CopyOnWriteArrayList<List<String>>();
            Batcher<String> batcher = Batcher.<String>builder()
                    .flushThreshold(2)
                    .elementSize(element -> {
                        throw new StackOverflowError("cannot measure " + element);
                    })
                    .maxPendingBytes(100L)
                    .transport(elements -> {
                        transmitted.add(elements);
                        return completedFuture(TransmissionResult.success());
                    })
                    .build();

            // when
            batcher.add(List.of("a", "b"));
            batcher.awaitPendingTransmissions();

            // then: the byte limit simply goes unenforced, instead of the Error reaching whoever called add()
            assertThat(transmitted).containsExactly(List.of("a", "b"));
        }

        /**
         * A factory of virtual threads failing to create the given ones, counting from one, with an Error as a thread
         * fails to start once the memory runs out: an InternalError rather than an OutOfMemoryError, which JUnit
         * rethrows out of a failing test, aborting every other one.
         */
        private static ThreadFactory failingToCreate(Integer... failing) {
            var created = new AtomicInteger();
            ThreadFactory virtualThreads = Thread.ofVirtual().factory();
            return task -> {
                if (List.of(failing).contains(created.incrementAndGet())) {
                    throw new InternalError("Unable to start a thread");
                }
                return virtualThreads.newThread(task);
            };
        }

    }

    @Nested
    @DisplayName("Threads")
    class Threads {

        @Test
        @DisplayName("Transmits without the context of the thread handing the batch over")
        void testTransmissionDoesNotTakeTheContextOfTheCallingThread() throws Exception {
            // given: a transport reporting the context it runs with
            var requestContext = new InheritableThreadLocal<String>();
            var requestClassLoader = new ClassLoader() {
            };
            var transportContext = new CompletableFuture<List<Object>>();
            Batcher<String> batcher = batcher(1, elements -> {
                transportContext.complete(Arrays.asList(requestContext.get(), Thread.currentThread().getContextClassLoader()));
                return completedFuture(TransmissionResult.success());
            }, BatcherListener.noop());

            // when: the batch is handed over by a thread carrying a context of its own, as the thread undeploying a
            // web application does when it closes the engine, which sends the last batch
            Thread.ofPlatform().start(() -> {
                requestContext.set("request-1");
                Thread.currentThread().setContextClassLoader(requestClassLoader);
                batcher.add(List.of("a"));
            }).join();

            // then: a transmission that never completes runs for good, and a context it took from that thread would
            // be kept alive as long, the class loader of an undeployed application included
            var context = transportContext.get(5, SECONDS);
            assertThat(context.get(0))
                    .as("The transmission should not see the inheritable thread-locals of that thread")
                    .isNull();
            assertThat(context.get(1))
                    .as("The transmission should not use the class loader of that thread")
                    .isNotSameAs(requestClassLoader);
            batcher.close();
        }

        @Test
        @DisplayName("Calls the transport and the listener with the context class loader it was built with")
        void testTransportAndListenerRunWithTheContextClassLoaderGiven() throws Exception {
            // given: a transport and a listener reporting the context class loader they run with
            var applicationClassLoader = new ClassLoader() {
            };
            var transportContext = new CompletableFuture<ClassLoader>();
            var listenerContext = new CompletableFuture<ClassLoader>();
            var answer = new CompletableFuture<TransmissionResult<String>>();
            Batcher<String> batcher = Batcher.<String>builder()
                    .contextClassLoader(applicationClassLoader)
                    .transport(elements -> {
                        transportContext.complete(Thread.currentThread().getContextClassLoader());
                        return answer;
                    })
                    .listener(new BatcherListener<>() {
                        @Override
                        public void onSucceeded(int count, long durationMillis) {
                            listenerContext.complete(Thread.currentThread().getContextClassLoader());
                        }
                    })
                    .build();

            // when: the transport answers from a thread of its own, this one
            batcher.add(List.of("a"));
            answer.complete(TransmissionResult.success());

            // then: the class loader a client looks its providers up through, rather than the system one
            assertThat(transportContext.get(5, SECONDS)).isSameAs(applicationClassLoader);
            assertThat(listenerContext.get(5, SECONDS)).isSameAs(applicationClassLoader);
            batcher.close();
        }

        @Test
        @DisplayName("Cancels the future of a transmission that timed out with that context class loader too")
        void testTimeoutRunsWithTheContextClassLoaderGiven() throws Exception {
            // given: a client reporting the context class loader its future is cancelled with
            var applicationClassLoader = new ClassLoader() {
            };
            var cancellationContext = new CompletableFuture<ClassLoader>();
            var unanswered = new CompletableFuture<TransmissionResult<String>>() {
                @Override
                public boolean cancel(boolean mayInterruptIfRunning) {
                    cancellationContext.complete(Thread.currentThread().getContextClassLoader());
                    return super.cancel(mayInterruptIfRunning);
                }
            };
            Batcher<String> batcher = Batcher.<String>builder()
                    .contextClassLoader(applicationClassLoader)
                    .transmissionTimeout(Duration.ofMillis(50))
                    .transport(elements -> unanswered)
                    .build();

            // when
            batcher.add(List.of("a"));

            // then
            assertThat(cancellationContext.get(5, SECONDS)).isSameAs(applicationClassLoader);
            batcher.close(Duration.ZERO);
        }

        @Test
        @DisplayName("Does not block the calling thread on a transport that completes its future asynchronously")
        void testDoesNotBlockOnAsynchronousTransport() throws Exception {
            // given: a transport whose future is completed later, from a separate thread, rather than before
            // the transport function itself returns
            var releaseTransport = new CompletableFuture<Void>();
            var transmitted = new AtomicBoolean();
            Batcher<String> batcher = batcher(1, elements -> {
                var future = new CompletableFuture<TransmissionResult<String>>();
                releaseTransport.thenRun(() -> {
                    transmitted.set(true);
                    future.complete(TransmissionResult.success());
                });
                return future;
            }, BatcherListener.noop());

            // when
            var start = System.nanoTime();
            batcher.add(List.of("a"));
            var elapsedMillis = (System.nanoTime() - start) / 1_000_000;

            // then: add() returned promptly without waiting for the (still incomplete) transport future
            assertThat(elapsedMillis)
                    .as("add() should not block on an incomplete transport future, took " + elapsedMillis + "ms")
                    .isLessThan(500);
            assertThat(transmitted.get()).as("The transport should not have completed yet").isFalse();

            // cleanup
            releaseTransport.complete(null);
            batcher.awaitPendingTransmissions();
        }

        @Test
        @DisplayName("Never holds up the client thread completing a transmission with the handling of its result")
        void testResultIsHandledOffTheThreadCompletingIt() throws Exception {
            // given: a future the client completes later from a thread of its own, as the I/O thread of an
            // asynchronous HTTP client does, and a listener slow to return, as one writing to a file is
            var pending = new CompletableFuture<TransmissionResult<String>>();
            var releaseListener = new CountDownLatch(1);
            var listenerThread = new CompletableFuture<Thread>();
            Batcher<String> batcher = batcher(1, elements -> pending, new BatcherListener<>() {
                @Override
                public void onSucceeded(int count, long durationMillis) {
                    listenerThread.complete(Thread.currentThread());
                    try {
                        releaseListener.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
            });
            batcher.add(List.of("a"));
            long deadlineNanos = System.nanoTime() + SECONDS.toNanos(5);
            while (pending.getNumberOfDependents() == 0 && System.nanoTime() < deadlineNanos) {
                Thread.sleep(5);
            }

            // when
            var client = Thread.ofPlatform().name("client-io")
                    .start(() -> pending.complete(TransmissionResult.success()));

            // then: the client thread is free to serve its other requests while the listener still runs elsewhere
            client.join(SECONDS.toMillis(5));
            assertThat(client.isAlive()).as("The client thread should not have waited for the listener").isFalse();
            assertThat(listenerThread.get(5, SECONDS)).isNotSameAs(client);

            // cleanup
            releaseListener.countDown();
            batcher.awaitPendingTransmissions();
        }

        @Test
        @DisplayName("Retries the requests an interrupted dispatch put back in their order, oldest first")
        void testRequestsPutBackOnInterruptAreRetriedInOrder() throws Exception {
            // given: no batching, and the single transmission permit held by a transmission answering once told to
            var transmitted = new CopyOnWriteArrayList<List<String>>();
            var answer = new CompletableFuture<TransmissionResult<String>>();
            var attempts = new AtomicInteger();
            Batcher<String> batcher = Batcher.<String>builder()
                    .flushThreshold(1)
                    .maxRequestElements(2)
                    .maxConcurrentTransmissions(1)
                    .transport(elements -> {
                        transmitted.add(elements);
                        return attempts.incrementAndGet() == 1 ? answer : completedFuture(TransmissionResult.success());
                    })
                    .build();
            batcher.add(List.of("held"));

            // when: an interrupted thread, as the worker of an appender whose stop abandons it, adds what makes
            // three requests of two elements, every one of them being put back untried
            Thread.currentThread().interrupt();
            batcher.add(List.of("a", "b", "c", "d", "e", "f"));
            boolean stillInterrupted = Thread.interrupted();
            answer.complete(TransmissionResult.success());
            batcher.awaitPendingTransmissions();
            batcher.flush();
            batcher.awaitPendingTransmissions();

            // then: they go out as they were added, rather than newest first, the interruption kept for the caller
            assertThat(stillInterrupted).isTrue();
            assertThat(transmitted).containsExactly(
                    List.of("held"), List.of("a", "b"), List.of("c", "d"), List.of("e", "f"));
        }

        @Test
        @DisplayName("Retries the rejected elements an interrupted flush put back in their order, oldest first")
        void testRejectedElementsPutBackOnInterruptAreRetriedInOrder() throws Exception {
            // given: no batching, requests of two elements, three rejected elements, and the single transmission
            // permit held by a transmission answering once told to
            var transmitted = new CopyOnWriteArrayList<List<String>>();
            var answer = new CompletableFuture<TransmissionResult<String>>();
            Function<List<String>, CompletableFuture<TransmissionResult<String>>> transport = rejectingPoison(transmitted);
            Batcher<String> batcher = Batcher.<String>builder()
                    .flushThreshold(1)
                    .maxRequestElements(2)
                    .maxConcurrentTransmissions(1)
                    .transport(elements -> elements.contains("held") ? answer : transport.apply(elements))
                    .build();
            batcher.add(List.of("a", "poison-1", "b", "poison-2", "c", "poison-3"));
            batcher.awaitPendingTransmissions();
            batcher.add(List.of("held", "held"));

            // when: flushed by an interrupted thread, which puts them all back untried
            Thread.currentThread().interrupt();
            batcher.flush();
            boolean stillInterrupted = Thread.interrupted();
            answer.complete(TransmissionResult.success());
            batcher.awaitPendingTransmissions();
            batcher.flush();
            batcher.awaitPendingTransmissions();

            // then
            assertThat(stillInterrupted).isTrue();
            assertThat(transmitted.subList(3, transmitted.size()))
                    .containsExactly(List.of("poison-1", "poison-2"), List.of("poison-3"));
        }

        @Test
        @DisplayName("Bounds how many drop notifications a slow listener can have in flight at once")
        void testSlowListenerCannotAccumulateDropNotifications() throws Exception {
            // given: a listener that never returns, and a pending cap of one so that every add() past the first
            // discards. Handing each notification to its own thread would let them (and the elements each one
            // holds) pile up without bound, turning the cap that bounds memory into the thing consuming it.
            var release = new CountDownLatch(1);
            var inFlight = new AtomicInteger();
            var peak = new AtomicInteger();
            Batcher<String> batcher = Batcher.<String>builder()
                    // Never reached, the transport failing so that transmissions are held off until a flush, which
                    // never comes: nothing ever drains the batch and every add() trips the pending cap
                    .flushThreshold(Integer.MAX_VALUE)
                    .maxPendingElements(1)
                    .transport(elements -> completedFuture(TransmissionResult.failure(null)))
                    .listener(new BatcherListener<String>() {
                        @Override
                        public void onDropped(List<String> dropped, String reason) {
                            peak.accumulateAndGet(inFlight.incrementAndGet(), Math::max);
                            try {
                                release.await();
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                            }
                            inFlight.decrementAndGet();
                        }
                    })
                    .build();
            // A first element filling the batch is sent and fails, which holds the next ones off
            batcher.add(List.of("first"));
            batcher.awaitPendingTransmissions();

            // when: adding from a thread of its own, since saturating the bound makes add() notify inline and
            // therefore block on the listener above, which is the backpressure being asserted
            var adder = new Thread(() -> {
                for (int i = 0; i < 500; i++) {
                    batcher.add(List.of("element-" + i));
                }
            });
            adder.setDaemon(true);
            adder.start();

            // then: one notification runs on the thread of the engine, four wait for it, and the next one blocks
            // the caller, rather than one more running per add
            long deadlineNanos = System.nanoTime() + SECONDS.toNanos(2);
            while (inFlight.get() < 2 && System.nanoTime() < deadlineNanos) {
                Thread.sleep(5);
            }
            Thread.sleep(200);
            assertThat(peak.get())
                    .as("One notification should be in flight, plus the one blocking the caller, but peaked at " + peak.get())
                    .isEqualTo(2);

            release.countDown();
            adder.join(SECONDS.toMillis(5));
        }

        @Test
        @DisplayName("Leaves its carrier to other virtual threads while one waits for the pending batch")
        void testWaitingForTheBatchDoesNotPinACarrier() throws Exception {
            // given: a measurement blocking while it holds the pending batch, as a slow one does, and as many
            // virtual threads waiting for the batch as there are carriers to run virtual threads on. On Java 21, one
            // waiting to enter a monitor keeps its carrier, where one waiting for a lock gives it back; later
            // versions give it back either way
            var measuring = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            Batcher<String> batcher = Batcher.<String>builder()
                    .flushThreshold(10)
                    .elementSize(element -> {
                        measuring.countDown();
                        try {
                            release.await();
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                        return 1;
                    })
                    .transport(elements -> completedFuture(TransmissionResult.success()))
                    .build();
            Thread adder = Thread.ofPlatform().daemon().start(() -> batcher.add(List.of("a")));
            assertThat(measuring.await(5, SECONDS)).as("The measurement should have started").isTrue();
            int carriers = Integer.getInteger("jdk.virtualThreadScheduler.parallelism", Runtime.getRuntime().availableProcessors());
            var waiting = new ArrayList<Thread>();
            for (int i = 0; i < carriers; i++) {
                waiting.add(Thread.ofVirtual().start(batcher::metrics));
            }
            awaitWaiting(waiting);

            // when: one more virtual thread has something to run
            var ran = new CountDownLatch(1);
            Thread.ofVirtual().start(ran::countDown);
            boolean ranMeanwhile = ran.await(2, SECONDS);
            release.countDown();
            adder.join();
            for (Thread thread : waiting) {
                thread.join();
            }

            // then: it ran while the others waited, rather than once they were done
            assertThat(ranMeanwhile)
                    .as("A virtual thread should have run while " + carriers + " others waited for the batch")
                    .isTrue();
        }

    }

    @Nested
    @DisplayName("Health and observability")
    class Observability {

        @Test
        @DisplayName("Reports itself retrying after a failed transmission, up once one succeeds, and down once closed")
        void testHealthReflectsTheLastAttempt() throws Exception {
            // given: fails until told to succeed
            var succeeding = new AtomicBoolean(false);
            Batcher<String> batcher = batcher(1,
                    elements -> completedFuture(succeeding.get() ? TransmissionResult.success() : TransmissionResult.failure(null)),
                    BatcherListener.noop());
            long builtBy = System.nanoTime();

            // then: nothing attempted yet
            assertThat(batcher.health().status()).isEqualTo(DeliveryHealth.Status.UP);

            // when: the only attempt so far fails
            batcher.add(List.of("poison"));
            batcher.awaitPendingTransmissions();

            // then: retried at the next opportunity, without a success since the engine was built
            long checkedAfter = System.nanoTime();
            DeliveryHealth failing = batcher.health();
            assertThat(failing.status()).isEqualTo(DeliveryHealth.Status.RETRYING);
            assertThat(failing.sinceLastSuccess().toNanos()).isGreaterThanOrEqualTo(checkedAfter - builtBy);

            // when: retried and this time succeeds
            succeeding.set(true);
            long retriedAfter = System.nanoTime();
            batcher.flush();
            batcher.awaitPendingTransmissions();

            // then: counted from that success
            DeliveryHealth recovered = batcher.health();
            assertThat(recovered.status()).isEqualTo(DeliveryHealth.Status.UP);
            assertThat(recovered.sinceLastSuccess().toNanos()).isLessThanOrEqualTo(System.nanoTime() - retriedAfter);

            // when
            batcher.close();

            // then
            assertThat(batcher.health().status()).isEqualTo(DeliveryHealth.Status.DOWN);
        }

        @Test
        @DisplayName("Counts the time since its last success from a request accepted in part too")
        void testPartialSuccessIsTheLastSuccess() throws Exception {
            // given: a transport accepting "a" and rejecting "b", in an engine built a while before it is used
            Batcher<String> batcher = Batcher.<String>builder()
                    .flushThreshold(2)
                    .transport(elements -> completedFuture(
                            TransmissionResult.partialFailure(elements.stream().filter("b"::equals).toList(), null)))
                    .build();
            assertThat(batcher.health().status()).isEqualTo(DeliveryHealth.Status.UP);
            Thread.sleep(100);
            long sentAfter = System.nanoTime();

            // when
            batcher.add(List.of("a", "b"));
            batcher.awaitPendingTransmissions();

            // then: retrying what was rejected, and counting from that request, the transport having accepted
            // an element then, rather than from the time the engine was built
            DeliveryHealth health = batcher.health();
            long checkedBy = System.nanoTime();
            assertThat(health.status()).isEqualTo(DeliveryHealth.Status.RETRYING);
            assertThat(health.sinceLastSuccess().toNanos()).isLessThanOrEqualTo(checkedBy - sentAfter);
        }

        @Test
        @DisplayName("Reports itself retrying while rejected elements wait, up once they are accepted")
        void testHealthReflectsTheRejectedElementsWaiting() throws Exception {
            // given: a transport rejecting "b" until told to accept it
            var accepting = new AtomicBoolean();
            Batcher<String> batcher = Batcher.<String>builder()
                    .flushThreshold(2)
                    .transport(elements -> completedFuture(TransmissionResult.partialFailure(
                            elements.stream().filter(element -> element.equals("b") && !accepting.get()).toList(), null)))
                    .build();

            // when: rejected, whatever is accepted after it
            batcher.add(List.of("a", "b"));
            batcher.awaitPendingTransmissions();
            batcher.add(List.of("c", "d"));
            batcher.awaitPendingTransmissions();

            // then
            assertThat(batcher.health().status()).isEqualTo(DeliveryHealth.Status.RETRYING);

            // when
            accepting.set(true);
            batcher.flush();
            batcher.awaitPendingTransmissions();

            // then
            assertThat(batcher.metrics().transmittedElements()).isEqualTo(4);
            assertThat(batcher.health().status()).isEqualTo(DeliveryHealth.Status.UP);
        }

        @ParameterizedTest(name = "rejected by name: {0}")
        @ValueSource(booleans = {true, false})
        @DisplayName("Reports itself retrying once rejected elements sent again failed altogether, until the next success")
        void testHealthReflectsTheFailureOfRejectedElements(boolean byName) throws Exception {
            // given: an element rejected out of a first request, then failing on its own, two failures being allowed
            var requests = new AtomicInteger();
            Batcher<String> batcher = Batcher.<String>builder()
                    .flushThreshold(2)
                    .maxConsecutiveFailures(2)
                    .transport(elements -> completedFuture(switch (requests.incrementAndGet()) {
                        case 1 -> TransmissionResult.partialFailure(List.of(elements.getLast()), null);
                        case 2 -> byName ? TransmissionResult.partialFailure(elements, null) : TransmissionResult.failure(null);
                        default -> TransmissionResult.success();
                    }))
                    .build();
            batcher.add(List.of("a", "b"));
            batcher.awaitPendingTransmissions();

            // when
            batcher.flush();
            batcher.awaitPendingTransmissions();

            // then: nothing is left to retry, but nothing was accepted since either, as during an outage
            assertThat(batcher.metrics()).isEqualTo(new Batcher.Metrics(0, 0, 0, 1, 2, 1));
            assertThat(batcher.health().status()).isEqualTo(DeliveryHealth.Status.RETRYING);

            // when: the next batch is accepted, that failure holding nothing back
            batcher.add(List.of("c", "d"));
            batcher.awaitPendingTransmissions();

            // then
            assertThat(batcher.health().status()).isEqualTo(DeliveryHealth.Status.UP);
        }

        @Test
        @DisplayName("Tells the listener how long an accepted transmission took")
        void testListenerIsToldHowLongATransmissionTook() throws Exception {
            // given: a transport taking a tenth of a second to accept a request, and measuring it
            var transportMillis = new AtomicLong();
            var durations = new CopyOnWriteArrayList<Long>();
            Batcher<String> batcher = batcher(1, elements -> {
                long began = System.nanoTime();
                try {
                    Thread.sleep(100);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                transportMillis.set((System.nanoTime() - began) / 1_000_000);
                return completedFuture(TransmissionResult.success());
            }, new BatcherListener<>() {
                @Override
                public void onSucceeded(int count, long durationMillis) {
                    durations.add(durationMillis);
                }
            });

            // when
            long start = System.nanoTime();
            batcher.add(List.of("a"));
            batcher.awaitPendingTransmissions();
            long elapsedMillis = (System.nanoTime() - start) / 1_000_000;

            // then: at least the time the transport took, and at most the time it all took, which is what a
            // listener feeding the latency of the downstream system to a metrics library relies on
            assertThat(durations).singleElement()
                    .satisfies(duration -> assertThat(duration).isBetween(transportMillis.get(), elapsedMillis));
        }

        @Test
        @DisplayName("Reports itself backing off, the elements pending again, by the time its listener is told of a failure")
        void testHealthReportsTheBackoffToAListenerToldOfAFailure() throws Exception {
            // given
            var batcher = new AtomicReference<Batcher<String>>();
            var states = new CopyOnWriteArrayList<String>();
            batcher.set(Batcher.<String>builder()
                    .flushThreshold(1)
                    .maxConsecutiveFailures(0)
                    .backoff(consecutiveFailures -> 60_000)
                    .transport(elements -> completedFuture(TransmissionResult.failure(null)))
                    .listener(new BatcherListener<>() {
                        @Override
                        public void onFailed(int count, @Nullable Throwable cause) {
                            states.add(batcher.get().health().status() + ", pending " + batcher.get().metrics().pendingElements());
                        }
                    })
                    .build());

            // when
            batcher.get().add(List.of("a"));
            batcher.get().awaitPendingTransmissions();

            // then: nothing of a failure is left to do by the time it is told of
            assertThat(states).containsExactly("BACKING_OFF, pending 1");
            batcher.get().close(Duration.ZERO);
        }

        @Test
        @DisplayName("Reports its own diagnostics on Log4j2's status channel, not through an application logger")
        void testDiagnosticsGoToTheStatusLoggerNotTheApplicationPipeline() throws Exception {
            // given: an appender built on this engine is normally attached to the root logger, so anything this
            // class logs through an ordinary LogManager logger comes straight back to it as one more element to
            // transmit -- whose own failure logs again. That loop does not settle, and it starts exactly when a
            // downstream system goes down: one application log line against a failing transport produced sixty
            // thousand self-inflicted documents in three seconds before this was fixed. Log4j2's status channel
            // is where an appender's internals are expected to speak, and it feeds nothing back.
            var statusMessages = new CopyOnWriteArrayList<String>();
            var statusListener = new StatusListener() {
                @Override
                public void log(StatusData data) {
                    statusMessages.add(data.getFormattedStatus());
                }

                @Override
                public Level getStatusLevel() {
                    return Level.WARN;
                }

                @Override
                public void close() {
                    // Nothing to release
                }
            };
            StatusLogger.getLogger().registerListener(statusListener);

            // when: a pending cap of 1 makes the second element discard the first, which failed and waits for the
            // next flush, the discard being logged
            try {
                Batcher<String> batcher = Batcher.<String>builder()
                        .flushThreshold(10)
                        .maxPendingElements(1)
                        .transport(elements -> completedFuture(TransmissionResult.failure(null)))
                        .build();
                batcher.add(List.of("a"));
                batcher.awaitPendingTransmissions();
                batcher.add(List.of("b"));
                batcher.close();
            } finally {
                StatusLogger.getLogger().removeListener(statusListener);
            }

            // then
            assertThat(statusMessages)
                    .as("Expected the discard on the status channel, got: " + statusMessages)
                    .anyMatch(message -> message.contains("maximum pending element"));
        }

        @Test
        @DisplayName("Takes a snapshot of what it holds right now, and of what it did so far")
        void testMetricsTrackWhatItHoldsAndDid() throws Exception {
            // given: a first request left unanswered until the test answers it, and a failing next one
            var unanswered = new CompletableFuture<TransmissionResult<String>>();
            var requests = new AtomicInteger();
            Batcher<String> batcher = Batcher.<String>builder()
                    .flushThreshold(10)
                    .maxPendingElements(3)
                    .elementSize(element -> 10)
                    .maxPendingBytes(1_000L)
                    .transport(elements -> requests.incrementAndGet() == 1
                            ? unanswered
                            : completedFuture(TransmissionResult.failure(null)))
                    .build();

            // when: two elements are pending
            batcher.add(List.of("a", "b"));

            // then
            assertThat(batcher.metrics()).isEqualTo(new Batcher.Metrics(2, 20, 0, 0, 0, 0));

            // when: they are sent, the request left unanswered, then answered
            batcher.flush();
            assertThat(batcher.metrics()).isEqualTo(new Batcher.Metrics(0, 0, 1, 0, 0, 0));
            unanswered.complete(TransmissionResult.success());
            batcher.awaitPendingTransmissions();

            // then
            assertThat(batcher.metrics()).isEqualTo(new Batcher.Metrics(0, 0, 0, 2, 0, 0));

            // when: four more fill the batch past its pending cap of three, which sends them, and fail once
            batcher.add(List.of("c", "d", "e", "f"));
            batcher.awaitPendingTransmissions();

            // then: the three most recent are pending again, counted with the failed attempt and the oldest one,
            // discarded to put them back within the cap
            assertThat(batcher.metrics()).isEqualTo(new Batcher.Metrics(3, 30, 0, 2, 1, 1));
        }

        @Test
        @DisplayName("Counts as pending the elements of the requests waiting for a transmission to end")
        void testMetricsCountWhatWaitsForATransmissionToEnd() throws Exception {
            // given: elements sent one by one, the first request left unanswered until the test answers it
            var unanswered = new CompletableFuture<TransmissionResult<String>>();
            Batcher<String> batcher = Batcher.<String>builder()
                    .flushThreshold(1)
                    .maxRequestElements(1)
                    .maxConcurrentTransmissions(1)
                    .elementSize(element -> 10)
                    .transport(elements -> unanswered)
                    .build();

            // when
            Thread adding = Thread.ofPlatform().daemon().start(() -> batcher.add(List.of("a", "b", "c")));
            awaitInFlight(batcher, 1);
            awaitWaiting(List.of(adding));

            // then
            assertThat(batcher.metrics()).isEqualTo(new Batcher.Metrics(2, 20, 1, 0, 0, 0));

            // when
            unanswered.complete(TransmissionResult.success());
            adding.join();
            batcher.awaitPendingTransmissions();

            // then
            assertThat(batcher.metrics()).isEqualTo(new Batcher.Metrics(0, 0, 0, 3, 0, 0));
        }

        @Test
        @DisplayName("Logs the cause of every failure the transport returns, before any element is given up on")
        void testReturnedFailureIsLoggedWithItsCause() throws Exception {
            // given: a transport reporting its failure rather than throwing it, the way the README tells one to,
            // and room for several retries before anything is given up on
            var cause = new IOException("connection refused");
            Batcher<String> batcher = Batcher.<String>builder()
                    .flushThreshold(1)
                    .maxConsecutiveFailures(5)
                    .transport(elements -> completedFuture(TransmissionResult.failure(cause)))
                    .build();

            // when
            List<StatusData> statuses = captureStatuses(() -> {
                batcher.add(List.of("a"));
                batcher.awaitPendingTransmissions();
            });

            // then: the outage shows from its first failure, with what caused it
            assertThat(statuses)
                    .as("Expected a warning carrying the cause, got: " + statuses.stream().map(StatusData::getFormattedStatus).toList())
                    .anyMatch(status -> status.getLevel() == Level.WARN && status.getThrowable() == cause);
        }

        @Test
        @DisplayName("Logs the cause of the last failure along with the elements it gives up on")
        void testGivingUpIsLoggedWithTheCause() throws Exception {
            // given
            var cause = new IOException("connection refused");
            Batcher<String> batcher = Batcher.<String>builder()
                    .flushThreshold(1)
                    .maxConsecutiveFailures(1)
                    .transport(elements -> completedFuture(TransmissionResult.failure(cause)))
                    .build();

            // when
            List<StatusData> statuses = captureStatuses(() -> {
                batcher.add(List.of("a"));
                batcher.awaitPendingTransmissions();
            });

            // then
            assertThat(statuses)
                    .as("Expected an error carrying the cause, got: " + statuses.stream().map(StatusData::getFormattedStatus).toList())
                    .anyMatch(status -> status.getLevel() == Level.ERROR && status.getThrowable() == cause);
        }

        @ParameterizedTest(name = "of {0} elements, or {1} bytes")
        @CsvSource({"2, 1000", "1000, 20"})
        @DisplayName("Logs the elements discarded past a pending limit as an error once a minute, and as warnings meanwhile")
        void testDiscardsPastALimitAreLoggedAsAnErrorOnce(int maxPendingElements, long maxPendingBytes) throws Exception {
            // given: a batch at its limit, which a failure holds off for an hour
            Batcher<String> batcher = Batcher.<String>builder()
                    .flushThreshold(2)
                    .maxPendingElements(maxPendingElements)
                    .elementSize(element -> 10)
                    .maxPendingBytes(maxPendingBytes)
                    .backoff(consecutiveFailures -> 3_600_000)
                    .transport(elements -> completedFuture(TransmissionResult.failure(null)))
                    .build();
            batcher.add(List.of("a", "b"));
            batcher.awaitPendingTransmissions();

            // when: each element pushes another one out
            List<StatusData> statuses = captureStatuses(() -> {
                for (String element : List.of("c", "d", "e")) {
                    batcher.add(List.of(element));
                }
            });

            // then
            assertThat(statuses)
                    .filteredOn(status -> status.getMessage().getFormattedMessage().contains("exceeding the maximum pending"))
                    .extracting(StatusData::getLevel)
                    .containsExactly(Level.ERROR, Level.WARN, Level.WARN);
        }

    }

    private static Batcher<String> batcher(int flushThreshold,
            Function<List<String>, CompletableFuture<TransmissionResult<String>>> transport, BatcherListener<String> listener) {
        return Batcher.<String>builder()
                .flushThreshold(flushThreshold)
                .transport(transport)
                .listener(listener)
                .build();
    }

    /**
     * A transport recording its requests and rejecting the elements named "poison...": by name when it accepts
     * others of the request, and failing the request when it accepts none, as a delivery whose downstream system
     * answers for each document does.
     */
    private static Function<List<String>, CompletableFuture<TransmissionResult<String>>> rejectingPoison(
            List<List<String>> transmitted) {
        return elements -> {
            transmitted.add(elements);
            List<String> rejected = elements.stream().filter(element -> element.startsWith("poison")).toList();
            if (rejected.isEmpty()) {
                return completedFuture(TransmissionResult.success());
            }
            return completedFuture(rejected.size() == elements.size()
                    ? TransmissionResult.failure(null)
                    : TransmissionResult.partialFailure(rejected, null));
        };
    }

    private static BatcherListener<String> recordingDrops(List<String> dropped, List<String> reasons) {
        return new BatcherListener<>() {
            @Override
            public void onDropped(List<String> elements, String reason) {
                // The elements last, which a test waits for before it looks at the reasons
                reasons.add(reason);
                dropped.addAll(elements);
            }
        };
    }

    private static void awaitStatus(Batcher<String> batcher, DeliveryHealth.Status status) throws InterruptedException {
        long deadlineNanos = System.nanoTime() + SECONDS.toNanos(5);
        while (batcher.health().status() != status) {
            if (System.nanoTime() > deadlineNanos) {
                throw new AssertionError("Timed out waiting for the engine to be " + status);
            }
            Thread.sleep(1);
        }
    }

    private static void awaitInFlight(Batcher<String> batcher, int expected) throws InterruptedException {
        long deadlineNanos = System.nanoTime() + SECONDS.toNanos(5);
        while (batcher.metrics().transmissionsInFlight() != expected) {
            if (System.nanoTime() > deadlineNanos) {
                throw new AssertionError("Timed out waiting for " + expected + " transmissions in flight, got " + batcher.metrics());
            }
            Thread.sleep(1);
        }
    }

    private static void awaitDropped(List<String> dropped, int expected) throws InterruptedException {
        long deadlineNanos = System.nanoTime() + SECONDS.toNanos(2);
        while (dropped.size() < expected) {
            if (System.nanoTime() > deadlineNanos) {
                throw new AssertionError("Timed out waiting for " + expected + " dropped element(s)");
            }
            Thread.sleep(5);
        }
    }

    /**
     * Waits until each of the given threads waits: to enter a monitor, for a lock, or for a transmission permit,
     * which it waits for a slice at a time.
     */
    private static void awaitWaiting(List<Thread> threads) throws InterruptedException {
        long deadlineNanos = System.nanoTime() + SECONDS.toNanos(5);
        for (Thread thread : threads) {
            while (thread.getState() != Thread.State.BLOCKED && thread.getState() != Thread.State.WAITING
                    && thread.getState() != Thread.State.TIMED_WAITING) {
                if (System.nanoTime() > deadlineNanos) {
                    throw new AssertionError("Timed out waiting for " + thread + " to wait, " + thread.getState());
                }
                Thread.sleep(1);
            }
        }
    }

    /**
     * Runs the given action while capturing what is logged on the status channel of Log4j2 from warnings up.
     */
    private static List<StatusData> captureStatuses(ThrowingRunnable action) throws Exception {
        var statuses = new CopyOnWriteArrayList<StatusData>();
        var statusListener = new StatusListener() {
            @Override
            public void log(StatusData data) {
                statuses.add(data);
            }

            @Override
            public Level getStatusLevel() {
                return Level.WARN;
            }

            @Override
            public void close() {
                // Nothing to release
            }
        };
        StatusLogger.getLogger().registerListener(statusListener);
        try {
            action.run();
        } finally {
            StatusLogger.getLogger().removeListener(statusListener);
        }
        return statuses;
    }

    /**
     * An action a test captures the statuses of, free to throw what it waits for.
     */
    private interface ThrowingRunnable {

        void run() throws Exception;

    }

}
