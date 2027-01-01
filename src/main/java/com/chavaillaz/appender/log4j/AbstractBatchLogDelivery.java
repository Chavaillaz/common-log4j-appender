package com.chavaillaz.appender.log4j;

import static java.util.Collections.singletonList;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;

import org.jspecify.annotations.Nullable;

import com.chavaillaz.appender.DeliveryHealth;
import com.chavaillaz.appender.DeliveryMetrics;
import com.chavaillaz.appender.DeliveryOptions;
import com.chavaillaz.appender.DocumentSizeEstimator;
import com.chavaillaz.appender.LogConfiguration;
import com.chavaillaz.appender.LogDelivery;
import com.chavaillaz.appender.LogDeliveryListener;
import com.chavaillaz.appender.TransmissionResult;
import com.chavaillaz.appender.internal.BackoffPolicy;
import com.chavaillaz.appender.internal.Batcher;
import com.chavaillaz.appender.internal.BatcherListener;

/**
 * Base of a delivery transmitting logs by batches, adapting the batching engine of the library to a
 * {@link LogConfiguration} and a {@link LogDeliveryListener}: a subclass only implements
 * {@link #sendBulk(List)}.
 * <p>
 * A batch due (its threshold or a pending limit reached, or {@link #flush()} called) is transmitted on a
 * virtual thread of its own, at most {@link DeliveryOptions#maxConcurrentTransmissions()} at once. While there are
 * as many, it goes on filling up until one of them ends, the thread accumulating documents (the background thread of
 * {@link AbstractLogDeliveryAppender}, never the application thread) waiting for that only once a pending limit is
 * reached, or for every document with a threshold of one. The documents of a failed transmission are put back at the
 * front of the batch and retried, and those rejected out of a transmission accepted in part are retried on their own,
 * holding nothing else back, so that documents may be delivered out of order, each carrying its own timestamp.
 * <p>
 * The pending documents are capped by {@link DeliveryOptions#maxPendingDocuments()} and
 * {@link DeliveryOptions#maxPendingBytes()}, a request by {@link DeliveryOptions#maxRequestDocuments()} and
 * {@link DeliveryOptions#maxRequestBytes()}, and documents failing
 * {@link DeliveryOptions#maxConsecutiveFailures()} times in a row are given up on. Every document discarded is
 * reported through {@link LogDeliveryListener#onDocumentsDropped(List, String)}.
 * <p>
 * The delivery options are read once, when the delivery is created (see
 * {@link LogConfiguration#getDeliveryOptions()}).
 *
 * @param <C> The configuration type
 */
public abstract class AbstractBatchLogDelivery<C extends LogConfiguration> implements LogDelivery {

    private final C configuration;

    /**
     * The listener notified of the outcome of every transmission attempt, volatile since
     * {@link #setListener(LogDeliveryListener)} may replace it from any thread while transmissions read it.
     */
    private volatile LogDeliveryListener listener;

    /**
     * What hands the documents dropped to the dead-letter appender of the appender, if any. Apart from
     * {@link #listener}, which the application replaces, or composes with its own, whenever it wants.
     */
    private final AtomicReference<LogDeliveryListener> deadLetterListener = new AtomicReference<>(LogDeliveryListener.NOOP);

    private final Batcher<Map<String, Object>> batcher;

    /**
     * How long {@link #close()} waits for the transmissions in flight, taken from the delivery options.
     */
    private final @Nullable Duration closeTimeout;

    /**
     * Creates a delivery sending documents by batches.
     *
     * @param configuration The configuration to use
     * @throws NullPointerException If the configuration or its delivery options are {@code null}
     */
    protected AbstractBatchLogDelivery(C configuration) {
        this(configuration, LogDeliveryListener.NOOP);
    }

    /**
     * Creates a delivery sending documents by batches.
     *
     * @param configuration The configuration to use
     * @param listener      The listener to notify of the outcome of every transmission attempt, or
     *                      {@code null} to not notify any listener
     * @throws NullPointerException If the configuration or its delivery options are {@code null}
     */
    // The engine only keeps the references to this delivery, calling them once it is given documents, which a
    // delivery under construction is not
    @SuppressWarnings("this-escape")
    protected AbstractBatchLogDelivery(C configuration, @Nullable LogDeliveryListener listener) {
        this.configuration = Objects.requireNonNull(configuration, "configuration must not be null");
        DeliveryOptions options = Objects.requireNonNull(configuration.getDeliveryOptions(),
                "configuration.getDeliveryOptions() must not be null");
        this.closeTimeout = options.closeTimeout();
        this.listener = listener != null ? listener : LogDeliveryListener.NOOP;
        this.batcher = Batcher.<Map<String, Object>>builder()
                .flushThreshold(options.flushThreshold())
                .maxPendingElements(options.maxPendingDocuments())
                .maxRequestElements(options.maxRequestDocuments())
                .maxConsecutiveFailures(options.maxConsecutiveFailures())
                .maxPendingBytes(options.maxPendingBytes())
                .maxRequestBytes(options.maxRequestBytes())
                // Only under a byte limit, measuring costing something for every document
                .elementSize(isBounded(options.maxPendingBytes()) || isBounded(options.maxRequestBytes())
                        ? this::estimateDocumentSize
                        : null)
                .maxConcurrentTransmissions(options.maxConcurrentTransmissions())
                .transmissionTimeout(options.transmissionTimeout())
                .backoff(backoffOf(options))
                .transmissionThreadPrefix("log-delivery-transmission-")
                // The class loader of the concrete delivery, which loaded its client too
                .contextClassLoader(getClass().getClassLoader())
                .elementNoun("document")
                .transport(this::sendBulk)
                .listener(new BatcherListener<>() {
                    @Override
                    public void onSucceeded(int count, long durationMillis) {
                        AbstractBatchLogDelivery.this.listener.onTransmissionSucceeded(count, durationMillis);
                    }

                    @Override
                    public void onFailed(int count, @Nullable Throwable cause) {
                        AbstractBatchLogDelivery.this.listener.onTransmissionFailed(count, cause);
                    }

                    @Override
                    public void onDropped(List<Map<String, Object>> dropped, String reason) {
                        LogDeliveryListener.compose(AbstractBatchLogDelivery.this.listener, deadLetterListener.get())
                                .onDocumentsDropped(dropped, reason);
                    }
                })
                .build();
    }

    /**
     * The policy holding off the retries of a delivery with the given options: a delay drawn at random up to
     * {@code RetryBackoff}, which doubles with each consecutive failure up to {@code MaxRetryBackoff}.
     *
     * @param options The options of the delivery
     * @return The backoff policy of its batching engine
     */
    static BackoffPolicy backoffOf(DeliveryOptions options) {
        return BackoffPolicy.exponential(options.retryBackoff(), options.maxRetryBackoff());
    }

    /**
     * Whether the given byte limit actually bounds anything, as opposed to being left at its unbounded default.
     *
     * @param limit The limit to check
     * @return {@code true} if the limit is in effect
     */
    private static boolean isBounded(long limit) {
        return limit < Long.MAX_VALUE;
    }

    /**
     * The configuration this delivery was created with.
     *
     * @return The configuration
     */
    public C getConfiguration() {
        return configuration;
    }

    /**
     * {@inheritDoc}
     *
     * @return The listener, {@link LogDeliveryListener#NOOP} while none is set
     */
    @Override
    public LogDeliveryListener getListener() {
        return listener;
    }

    /**
     * Sets the listener to notify of the outcome of every transmission attempt, instead of the current one: compose
     * it with {@link #getListener()} to keep both. The appender nested for the dead letters, if any, gets the
     * documents dropped whatever the listener.
     *
     * @param listener The listener, or {@code null} to stop notifying any listener
     */
    public void setListener(@Nullable LogDeliveryListener listener) {
        this.listener = listener != null ? listener : LogDeliveryListener.NOOP;
    }

    /**
     * What hands the documents dropped to the dead-letter appender, for the appender to report those it discards.
     *
     * @return The listener, {@link LogDeliveryListener#NOOP} without a dead-letter appender
     */
    LogDeliveryListener getDeadLetterListener() {
        return deadLetterListener.get();
    }

    /**
     * Sets what hands the documents dropped to the dead-letter appender.
     *
     * @param deadLetterListener The listener, notified after {@link #getListener()}
     */
    void setDeadLetterListener(LogDeliveryListener deadLetterListener) {
        this.deadLetterListener.set(deadLetterListener);
    }

    /**
     * Estimates how many bytes the given document takes on the wire, to enforce
     * {@link DeliveryOptions#maxPendingBytes()} and {@link DeliveryOptions#maxRequestBytes()}, and never called
     * while both are unbounded.
     * <p>
     * Defaults to {@link DocumentSizeEstimator#estimate(Map)}, a compact JSON approximation. Override it when
     * the encoding differs enough to matter: an Elasticsearch bulk body adds an action line per document, and a
     * compressed or binary transport is smaller. Expected to be cheap and free of side effects, being called
     * for every document on the way in, and again when a batch is split, trimmed or put back after a failure, and by
     * {@link #getMetrics()} for those of a request waiting for one in flight to end.
     *
     * @param document The document to measure
     * @return The estimated size of the document in bytes
     */
    protected long estimateDocumentSize(Map<String, Object> document) {
        return DocumentSizeEstimator.estimate(document);
    }

    /**
     * {@inheritDoc}
     *
     * @param document The document, or {@code null} to skip this event
     */
    @Override
    public void send(@Nullable Map<String, Object> document) {
        if (document != null) {
            send(singletonList(document));
        }
    }

    /**
     * {@inheritDoc}
     *
     * @param documents The documents, or {@code null}
     */
    @Override
    public void send(@Nullable List<@Nullable Map<String, Object>> documents) {
        if (documents != null && !documents.isEmpty()) {
            List<Map<String, Object>> filtered = withoutNullElements(documents);
            if (!filtered.isEmpty()) {
                batcher.add(filtered);
            }
        }
    }

    /**
     * Filters out the {@code null} elements of the given list, copying it only if it has any.
     *
     * @param documents The list of documents to filter
     * @return The given list, or a copy of it without its null elements if it had any
     */
    private static List<Map<String, Object>> withoutNullElements(List<@Nullable Map<String, Object>> documents) {
        int firstNullIndex = -1;
        for (int i = 0; i < documents.size(); i++) {
            if (documents.get(i) == null) {
                firstNullIndex = i;
                break;
            }
        }
        if (firstNullIndex < 0) {
            return documents;
        }

        List<Map<String, Object>> filtered = new ArrayList<>(documents.size() - 1);
        filtered.addAll(documents.subList(0, firstNullIndex));
        for (int i = firstNullIndex + 1; i < documents.size(); i++) {
            Map<String, Object> document = documents.get(i);
            if (document != null) {
                filtered.add(document);
            }
        }
        return filtered;
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public void flush() {
        batcher.flush();
    }

    /**
     * {@inheritDoc}
     * <p>
     * {@link DeliveryHealth.Status#DOWN} once closed, {@link DeliveryHealth.Status#BACKING_OFF} while the retry
     * backoff holds transmissions off after a failure, and otherwise what the last completed transmission attempt
     * left: {@link DeliveryHealth.Status#RETRYING} if it failed, or while rejected documents wait for their retry,
     * {@link DeliveryHealth.Status#UP} if it succeeded or none was made yet.
     *
     * @return The current health, with the time since documents were last accepted, or since this delivery was
     *         created while none were yet
     */
    @Override
    public DeliveryHealth getHealth() {
        return batcher.health();
    }

    /**
     * {@inheritDoc}
     * <p>
     * The pending size is only estimated under a byte limit (see {@link #estimateDocumentSize(Map)}), and
     * {@code 0} otherwise.
     *
     * @return The current metrics
     */
    @Override
    public DeliveryMetrics getMetrics() {
        Batcher.Metrics metrics = batcher.metrics();
        return DeliveryMetrics.builder()
                .pendingDocuments(metrics.pendingElements())
                .pendingBytes(metrics.pendingBytes())
                .transmissionsInFlight(metrics.transmissionsInFlight())
                .transmittedDocuments(metrics.transmittedElements())
                .failedTransmissions(metrics.failedTransmissions())
                .droppedDocuments(metrics.droppedElements())
                .build();
    }

    /**
     * Sends the given documents, called on a virtual thread of its own, concurrently with the other
     * transmissions. That thread, like those the listener is notified on, has the class loader of this delivery
     * as its context class loader, the one that loaded the client along with it, whatever thread created the
     * delivery: a client finds through it the providers it looks up that way.
     * <p>
     * The returned future may be completed before this method returns, by a blocking client holding only that
     * thread, or later by an asynchronous one, the result then being handled on a thread of this delivery rather
     * than on the one of the client.
     * <p>
     * A transmission not answered within {@link DeliveryOptions#transmissionTimeout()} counts as failed: its slot
     * is freed and its documents are retried, the thread still inside this method is interrupted, and the future
     * it returned is cancelled, an answer coming later being ignored. Give the client a shorter timeout of its
     * own, whose failure says more, yet long enough for the biggest request to be answered (see
     * {@link DeliveryOptions#maxRequestDocuments()}). Without either, a request never answered holds one of the
     * {@link DeliveryOptions#maxConcurrentTransmissions()} slots until this delivery closes, and once such
     * requests hold them all, nothing more is sent until then.
     * <p>
     * On Java 21 to 23, a blocking client must not wait while holding a monitor, inside {@code synchronized}
     * code: the virtual thread then keeps its carrier, and requests waiting on a slow downstream system keep
     * every other virtual thread of the application from running once they hold all the carriers, one per
     * processor by default. Their timeout, which runs on a platform thread, frees them, unless the client ignores
     * the interruption as well.
     * <p>
     * It completes with {@link TransmissionResult#success()} when every document was accepted,
     * {@link TransmissionResult#failure(Throwable)} when none was, or
     * {@link TransmissionResult#partialFailure(List, Throwable)} when only some were rejected, a malformed
     * document in a bulk response for instance, so that only those are retried, without holding back the documents
     * behind them as a failure does. An exception thrown, a future completed exceptionally or with {@code null} all
     * count as a failure.
     *
     * @param documents The documents to send, as an unmodifiable list
     * @return A future completed with the outcome of the transmission
     */
    protected abstract CompletableFuture<TransmissionResult<Map<String, Object>>> sendBulk(List<Map<String, Object>> documents);

    /**
     * Closes this delivery within {@link DeliveryOptions#closeTimeout()} (see {@link #close(Duration)}, the
     * one to override).
     *
     * @throws IOException If a subclass fails to release the resources of its client (see
     *                     {@link #close(Duration)})
     */
    @Override
    public final void close() throws IOException {
        close(closeTimeout);
    }

    /**
     * Flushes the current batch and waits, up to the given timeout, for every pending transmission, that final
     * one included, and for the listener still being notified of documents dropped before. The documents of a
     * transmission that fails meanwhile are sent again once {@link DeliveryOptions#retryBackoff()} allows it.
     * <p>
     * A subclass overriding it calls it first, then releases the resources of {@link #sendBulk(List)}, without
     * waiting for the transmissions given up on, which may still be running.
     * <p>
     * What is still pending once that wait is over, the documents of a transmission still in flight included,
     * is reported through {@link LogDeliveryListener#onDocumentsDropped(List, String)}, giving a dead-letter sink
     * a last chance: a transmission answering after that may still deliver them.
     * <p>
     * Only the first call closes: a later one, an appender stopped twice for instance, waits for it to be over,
     * within its own timeout, rather than waiting again for the transmissions it gave up on.
     *
     * @param timeout The maximum time to wait, or {@code null} to wait indefinitely
     * @throws IOException Never thrown by this implementation, but by a subclass failing to release the resources
     *                     of its client: an interruption while waiting is caught, re-flagged on the current
     *                     thread, and logged instead
     */
    @Override
    public void close(@Nullable Duration timeout) throws IOException {
        batcher.close(timeout);
    }

    /**
     * Whether a request failed as a whole and none succeeded since, for an appender to leave its retry to the periodic
     * flush rather than to severe events (see {@link DeliveryOptions#flushLevel()}).
     *
     * @return {@code true} while the downstream system is failing
     */
    boolean isFailing() {
        return batcher.isFailing();
    }

    /**
     * Waits until every transmission dispatched so far has completed, for the tests to wait for them.
     *
     * @throws InterruptedException If the current thread is interrupted while waiting
     */
    void awaitPendingTransmissions() throws InterruptedException {
        batcher.awaitPendingTransmissions();
    }

}
