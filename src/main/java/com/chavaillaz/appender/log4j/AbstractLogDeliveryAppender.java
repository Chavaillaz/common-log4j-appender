package com.chavaillaz.appender.log4j;

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.NANOSECONDS;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.LongAdder;

import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.core.Appender;
import org.apache.logging.log4j.core.Filter;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Property;
import org.apache.logging.log4j.core.selector.ContextSelector;
import org.apache.logging.log4j.core.util.Constants;
import org.apache.logging.log4j.message.AsynchronouslyFormattable;
import org.apache.logging.log4j.message.Message;
import org.jspecify.annotations.Nullable;

import com.chavaillaz.appender.DeadLetterListener;
import com.chavaillaz.appender.DeliveryHealth;
import com.chavaillaz.appender.DeliveryMetrics;
import com.chavaillaz.appender.DeliveryOptions;
import com.chavaillaz.appender.LogConfiguration;
import com.chavaillaz.appender.LogDelivery;
import com.chavaillaz.appender.LogDeliveryListener;
import com.chavaillaz.appender.internal.DropReporter;
import com.chavaillaz.appender.internal.ThreadFactories;

/**
 * Base of an appender transmitting logs from Log4j2.
 * <p>
 * {@link #append(LogEvent)} never blocks the application thread: it snapshots the event and queues it for a
 * single background thread, which converts the events (see {@link #getLogConverter()}) and batches them (see
 * {@link AbstractBatchLogDelivery}), transmissions running on virtual threads of their own. A scheduler thread
 * periodically requests a flush, which the background thread runs as soon as it is done with its current
 * event, so that batching only ever happens there. A subclass only creates its delivery (see
 * {@link #createLogDeliveryHandler()}).
 * <p>
 * The queue holds at most {@link DeliveryOptions#maxQueuedEvents()} events, so that events arriving faster than
 * they are processed, while every transmission slot is stuck on an unresponsive downstream system for
 * instance, cannot grow memory without bound. Once full, the oldest event is discarded to make room, and
 * reported through {@link LogDeliveryListener#onDocumentsDropped(List, String)} on a virtual thread, so that a
 * slow listener never holds up the application. At most as many discards as the queue holds wait to be
 * reported: a burst discarding events faster than they are reported leaves the next ones only counted, in
 * {@link #getMetrics()}, and logged.
 * <p>
 * An event at least as severe as {@link DeliveryOptions#flushLevel()} flushes the batch once no other event waits
 * behind it in the queue, so that it is not held back by settings favoring throughput. After a failed request, it
 * leaves the retry to the periodic flush.
 * <p>
 * The threads of an appender run with its class loader, the one of the concrete plugin, as their context class
 * loader, whatever thread starts it: a converter, or a library it calls, finds through it what it looks up
 * that way, in an application loaded by class loaders of its own as on a plain class path.
 * <p>
 * The delivery options are read once, when the appender is created (see
 * {@link LogConfiguration#getDeliveryOptions()}).
 * <p>
 * Log4j2 creates the appender through the builder of its plugin, which extends
 * {@link LogDeliveryAppenderBuilder}: the attributes every appender takes come with it, along with an appender
 * nested in its element, which this one starts and stops itself, and hands the documents dropped to (see
 * {@link DeadLetterListener}).
 *
 * @param <C> The configuration type
 */
public abstract class AbstractLogDeliveryAppender<C extends LogConfiguration> extends AbstractAppender {

    /**
     * Creates the threads of an executor, named after their role and their appender (see
     * {@link #threadName(String, String)}).
     * <p>
     * Daemon threads, like those of Log4j2: they only end with {@link #stop(long, TimeUnit)}, which the shutdown
     * hook of Log4j2 calls once the JVM starts shutting down, and a live non-daemon thread keeps it from doing so.
     * They take neither the inheritable thread-locals nor the context class loader of the thread creating them,
     * which they would otherwise keep reachable until the appender stops: their context class loader is the one
     * of this appender (see {@link #withContextClassLoader(ThreadFactory)}).
     *
     * @param role         The role of the threads
     * @param appenderName The name of the appender they belong to
     * @return The thread factory to use
     */
    private ThreadFactory namedThreadFactory(String role, String appenderName) {
        return withContextClassLoader(Thread.ofPlatform().name(threadName(role, appenderName)).daemon(true)
                .inheritInheritableThreadLocals(false).factory());
    }

    /**
     * Gives the threads of the given factory the class loader of this appender, the concrete plugin, as their
     * context class loader: the one that loaded its converter and its delivery, which a library they call looks
     * its providers up through (see {@link ThreadFactories}).
     *
     * @param factory The factory of the threads of this appender
     * @return A factory creating the same threads, with that context class loader
     */
    private ThreadFactory withContextClassLoader(ThreadFactory factory) {
        return ThreadFactories.withContextClassLoader(factory, getClass().getClassLoader());
    }

    /**
     * Names a thread of an appender after its role and the appender, so that a thread dump tells apart the
     * threads of two appenders, such as two instances of one plugin sending to different places.
     *
     * @param role         The role of the thread, such as {@code worker}
     * @param appenderName The name of the appender it belongs to
     * @return The name of the thread, {@code log-delivery-worker-Elasticsearch} for instance
     */
    private static String threadName(String role, String appenderName) {
        return "log-delivery-" + role + "-" + appenderName;
    }

    /**
     * The single background thread converting and batching events, fed by a queue bounded to
     * {@link DeliveryOptions#maxQueuedEvents()}, and the scheduler periodically requesting a flush, which that
     * thread runs as soon as it is done with its current event.
     */
    private final EventWorker worker;

    private final C logConfiguration;

    /**
     * The delivery, or {@code null} before {@link #start()}, or if it could not be created.
     * Volatile, being written by the thread starting the appender and read by every thread logging.
     */
    private volatile @Nullable LogDelivery logDeliveryHandler;

    /**
     * The converter {@link #getLogConverter()} returns by default, which every discarded event is also converted
     * with, whatever converter a subclass returns, one that failed on it included: this one is known to be safe
     * to call from the thread reporting it.
     */
    private final DefaultLogConverter defaultConverter;

    /**
     * The converter the builder of the plugin named, or {@code null} for {@link #defaultConverter}.
     */
    private final @Nullable LogConverter namedConverter;

    /**
     * The appender nested in the element of this one, which the dropped documents are handed to, or
     * {@code null} for none. Neither started nor stopped by Log4j2, which only knows of it through this one.
     */
    private final @Nullable Appender deadLetterAppender;

    /**
     * Reports the events discarded on their way to the delivery (see {@link #reportDiscarded(List, String)}), so
     * that converting them and calling the listener never holds up the thread logging, nor the worker. Bounded
     * like the queue, a discard past it being counted and logged rather than waited for. Runs on a virtual
     * thread, which takes neither the inheritable thread-locals nor the context class loader of the thread
     * discarding the first event, but the class loader of this appender (see
     * {@link #namedThreadFactory(String, String)}).
     */
    private final DropReporter<LogEvent> discardReporter;

    /**
     * Events discarded on their way to the delivery, reported or not, for {@link #getMetrics()}.
     */
    private final LongAdder discardedEvents = new LongAdder();

    /**
     * The minimum severity of an event flushing the batch, or {@code null} for none, taken from the delivery
     * options.
     */
    private final @Nullable Level flushLevel;

    /**
     * How long {@link #stop(long, TimeUnit)} may take when Log4j2 leaves it to the appender, or {@code null}
     * without bound, taken from the delivery options.
     */
    private final @Nullable Duration closeTimeout;

    /**
     * The error handler this appender starts with, unused once the application sets one of its own.
     */
    private final PerMessageErrorHandler errorHandler;

    /**
     * The {@link System#nanoTime()} reading when this appender was created, which {@link #getHealth()} counts
     * the time without a success from until a delivery exists.
     */
    private final long createdNanos = System.nanoTime();

    /**
     * Creates a new appender transmitting logs, without a layout: each event is sent as the document its
     * converter makes of it (see {@link #getLogConverter()}).
     *
     * @param name          The appender name
     * @param filter        The filter to associate with the appender, or {@code null} for none
     * @param configuration The configuration of the appender and of its delivery
     * @throws NullPointerException If the name, the configuration or its delivery options are {@code null}
     */
    protected AbstractLogDeliveryAppender(String name, @Nullable Filter filter, C configuration) {
        this(name, filter, configuration, null, null);
    }

    /**
     * Creates a new appender from the builder of its plugin, which gives its name, its filter, its converter
     * and its dead-letter appender (see {@link LogDeliveryAppenderBuilder}), along with the configuration it
     * built.
     *
     * @param builder       The builder of the plugin
     * @param configuration The configuration of the appender and of its delivery
     * @throws NullPointerException If the name, the configuration or its delivery options are {@code null}
     */
    protected AbstractLogDeliveryAppender(LogDeliveryAppenderBuilder<?, ?> builder, C configuration) {
        this(Objects.requireNonNull(builder.getName(), "name must not be null"), builder.getFilter(), configuration,
                builder.getConverter(), builder.getDeadLetterAppender());
    }

    /**
     * Creates a new appender transmitting logs.
     *
     * @param name          The appender name
     * @param filter        The filter to associate with the appender, or {@code null} for none
     * @param configuration The configuration of the appender and of its delivery
     * @param converter     The class name of the converter, or {@code null} for the default one
     * @param deadLetters   The appender the dropped documents are handed to, or {@code null} for none
     */
    // The reporter and the worker only keep the reference to this appender, calling it once an event is
    // discarded or delivered, which an appender under construction receives none of
    @SuppressWarnings("this-escape")
    private AbstractLogDeliveryAppender(String name, @Nullable Filter filter, C configuration, @Nullable String converter,
                                        @Nullable Appender deadLetters) {
        super(name, filter, null, true, Property.EMPTY_ARRAY);
        this.errorHandler = new PerMessageErrorHandler(this, System::nanoTime);
        super.setHandler(errorHandler);
        this.logConfiguration = Objects.requireNonNull(configuration, "configuration must not be null");
        DeliveryOptions options = Objects.requireNonNull(configuration.getDeliveryOptions(),
                "configuration.getDeliveryOptions() must not be null");
        this.flushLevel = options.flushLevel();
        this.closeTimeout = options.closeTimeout();
        // A flush interval of at least a millisecond, as the delivery options require
        this.worker = new EventWorker(options.maxQueuedEvents(), options.flushInterval().toMillis(),
                namedThreadFactory("worker", name), namedThreadFactory("flush-scheduler", name), new WorkerCallbacks());
        this.defaultConverter = new DefaultLogConverter(configuration);
        this.namedConverter = createConverter(converter, configuration);
        this.deadLetterAppender = deadLetters;
        this.discardReporter = new DropReporter<>(this::reportDiscarded, options.maxQueuedEvents(),
                withContextClassLoader(Thread.ofVirtual().name(threadName("discard-reporter", name))
                        .inheritInheritableThreadLocals(false).factory()));
    }

    /**
     * Creates the converter of the given class, built with the configuration (see
     * {@link LogConverter#newInstance(String, LogConfiguration)}). One that cannot be created is reported, the
     * default one converting the events instead, rather than every event being lost to a name misspelled.
     *
     * @param className     The class name of the converter, or {@code null} for the default one
     * @param configuration The configuration to build it with
     * @return The converter, or {@code null} for the default one
     */
    private static @Nullable LogConverter createConverter(@Nullable String className, LogConfiguration configuration) {
        if (className == null || className.isBlank() || DefaultLogConverter.class.getName().equals(className)) {
            return null;
        }
        try {
            return LogConverter.newInstance(className, configuration);
        } catch (Exception | LinkageError e) {
            LOGGER.error("Unable to create the converter {}, converting with the default one instead", className, e);
            return null;
        }
    }

    /**
     * Starts the log delivery handler (see {@link #createLogDeliveryHandler()}) and schedules the periodic flush
     * described in the class documentation.
     */
    @Override
    public void start() {
        if (logDeliveryHandler != null) {
            // Started again, which nothing in Log4j2 rules out: a second handler and scheduler would leak the
            // first ones
            super.start();
            return;
        }

        startLogDeliveryHandler();

        if (logDeliveryHandler != null) {
            worker.start();
        }

        super.start();
    }

    /**
     * Whether the given event is at least as severe as {@link DeliveryOptions#flushLevel()}, and so flushes the
     * batch. Always {@code false} while that setting is unset, or for an event without level, and after a failed
     * request until one succeeds: flushing retries its documents, which severe events would have given up on (see
     * {@link DeliveryOptions#maxConsecutiveFailures()}) well before the periodic flush does.
     *
     * @param event The logging event to check
     * @return {@code true} if this event should trigger a flush
     */
    private boolean isUrgent(LogEvent event) {
        Level eventLevel = event.getLevel();
        return flushLevel != null && eventLevel != null && eventLevel.isMoreSpecificThan(flushLevel)
                && !(logDeliveryHandler instanceof AbstractBatchLogDelivery<?> delivery && delivery.isFailing());
    }

    /**
     * Flushes the delivery handler, read on the background thread since it may not be created yet.
     */
    private void flushLogDeliveryHandler() {
        LogDelivery handler = logDeliveryHandler;
        if (handler != null) {
            handler.flush();
        }
    }

    /**
     * What the worker of this appender hands back to it: the events its full queue discards, the flushes it
     * runs, the severity of the events it delivers, and its own failures, reported through the
     * {@code ErrorHandler} of this appender, which a configuration may replace.
     */
    private final class WorkerCallbacks implements EventWorker.Callbacks {

        @Override
        public void discard(LogEvent event, String reason) {
            AbstractLogDeliveryAppender.this.discard(event, reason);
        }

        @Override
        public void flush() {
            flushLogDeliveryHandler();
            errorHandler.logLeftOut(false);
        }

        @Override
        public boolean isUrgent(LogEvent event) {
            return AbstractLogDeliveryAppender.this.isUrgent(event);
        }

        @Override
        public void error(String message) {
            AbstractLogDeliveryAppender.this.error(message);
        }

        @Override
        public void error(String message, Throwable cause) {
            AbstractLogDeliveryAppender.this.error(message, cause);
        }

    }

    /**
     * Creates the delivery, reporting a failure through the {@code ErrorHandler} of this appender rather
     * than throwing it out of {@link #start()}, the appender then discarding every event.
     */
    private void startLogDeliveryHandler() {
        try {
            LogDelivery handler = createLogDeliveryHandler();
            if (handler == null) {
                // Every event is then discarded, as after a creation that threw, which at least was reported
                error("Log delivery starting error: createLogDeliveryHandler() returned null, "
                        + "every logging event will be discarded");
                return;
            }
            try {
                attachDeadLetters(handler);
            } catch (Throwable e) {
                // Throwable, as below: the delivery still works, the documents it drops reaching no dead letters
                error("Dead-letter appender starting error, the documents dropped will not reach it", e);
            }
            logDeliveryHandler = handler;
        } catch (Throwable e) {
            // Throwable: a client library missing at runtime is an Error, which would fail the whole configuration
            error("Log delivery starting error", e);
        }
    }

    /**
     * Starts the dead-letter appender, if any, and has the delivery hand it every document dropped, those this
     * appender discards included, whatever its listener.
     *
     * @param handler The delivery just created
     */
    private void attachDeadLetters(LogDelivery handler) {
        Appender deadLetters = deadLetterAppender;
        if (deadLetters == null) {
            return;
        }
        if (!deadLetters.isStarted()) {
            deadLetters.start();
        }
        if (handler instanceof AbstractBatchLogDelivery<?> delivery) {
            delivery.setDeadLetterListener(new DeadLetterListener(deadLetters));
        } else {
            error("The delivery " + handler.getClass().getName() + " takes no listener: the documents it drops "
                    + "will not reach the dead-letter appender " + deadLetters.getName());
        }
    }

    /**
     * Creates the delivery, once, when the appender starts: the appender closes it when it stops.
     *
     * @return The delivery
     */
    protected abstract LogDelivery createLogDeliveryHandler();

    /**
     * The configuration this appender was created with.
     *
     * @return The configuration
     */
    public C getLogConfiguration() {
        return logConfiguration;
    }

    /**
     * The delivery {@link #createLogDeliveryHandler()} created when this appender started.
     *
     * @return The delivery, or {@code null} before the appender is started, or if it could not be created
     */
    public @Nullable LogDelivery getLogDeliveryHandler() {
        return logDeliveryHandler;
    }

    /**
     * {@inheritDoc}
     * <p>
     * Never fails the calling thread, nor blocks it while the appender runs: the event is snapshotted and queued
     * for the background thread, and a failure is reported through the {@code ErrorHandler} of this appender,
     * and through the listener of the delivery when it loses the event, rather than thrown. An event appended
     * once the appender stopped, which Log4j2 still allows, is reported to that listener on the calling thread,
     * no other thread being left to do it.
     *
     * @param loggingEvent The logging event to append
     */
    @Override
    public void append(LogEvent loggingEvent) {
        if (logDeliveryHandler == null) {
            // Creating the delivery failed, which starting reported: counted, with nothing to report it to
            discardedEvents.increment();
            return;
        }

        LogEvent immutableEvent = snapshot(loggingEvent);
        freezeMessage(immutableEvent);
        try {
            // Checked here, where the event it would lose is still reported, rather than once the worker runs it
            Runnable task = Objects.requireNonNull(createLogDeliveryTask(immutableEvent),
                    "createLogDeliveryTask() returned null");
            // Everything else, the check of its severity included, runs once it is queued, on the worker
            worker.submit(immutableEvent, task);
        } catch (RejectedExecutionException e) {
            // A full queue evicts rather than rejects, so this is the appender stopping
            error("Log delivery task rejected: the appender is stopping or stopped", e);
            discard(immutableEvent, "appender no longer accepting events");
        } catch (Throwable e) {
            // createLogDeliveryTask() failed or returned null, losing the event
            error("Log delivery task creation error", e);
            discard(immutableEvent, "log delivery task creation error");
        }
    }

    /**
     * Snapshots the event on the calling thread, Log4j2 being free to reuse (mutate) it once
     * {@link #append(LogEvent)} returns.
     * <p>
     * Its thread is read first, on the logging thread: a {@code Log4jLogEvent}, created by Log4j2 while its
     * thread-locals are off (by default whenever the Servlet API is on the classpath), records the thread that
     * first reads it, and its {@code toImmutable()} only reads it since Log4j2 2.25.
     * <p>
     * The caller location is left out unless {@link #requiresLocation()}: a synchronous logger includes it by
     * default, and {@code toImmutable()} finds it by walking the stack, twenty times what the rest of
     * {@link #append(LogEvent)} costs. The event is left as it was for the appenders after this one.
     *
     * @param event The logging event
     * @return An immutable snapshot of the event
     */
    private LogEvent snapshot(LogEvent event) {
        event.getThreadId();
        event.getThreadName();
        event.getThreadPriority();
        if (!event.isIncludeLocation() || requiresLocation()) {
            return event.toImmutable();
        }
        event.setIncludeLocation(false);
        try {
            return event.toImmutable();
        } finally {
            event.setIncludeLocation(true);
        }
    }

    /**
     * Whether the converter reads the location of the caller ({@link LogEvent#getSource()}), which Log4j2 then
     * finds when the event is logged, by walking the stack, if the logger includes it (a synchronous one does by
     * default). An event is otherwise snapshotted without it. Defaults to what the converter the {@code Converter}
     * attribute names says (see {@link LogConverter#requiresLocation()}), and to {@code false} without one.
     *
     * @return {@code true} for a converter reading the location of the caller
     */
    @Override
    public boolean requiresLocation() {
        return namedConverter != null && namedConverter.requiresLocation();
    }

    /**
     * Formats the message of the event on the calling thread, while its arguments still hold the values they
     * were logged with: {@link LogEvent#toImmutable()} only does so for a reusable message, where any other
     * would be formatted on the worker, racing the application modifying its arguments. Honors the opt-outs
     * of the {@code AsyncAppender} of Log4j2, which does the same.
     *
     * @param event The snapshot of the logging event
     */
    private static void freezeMessage(LogEvent event) {
        try {
            Message message = event.getMessage();
            if (message != null && !Constants.FORMAT_MESSAGES_IN_BACKGROUND
                    && !message.getClass().isAnnotationPresent(AsynchronouslyFormattable.class)) {
                message.getFormattedMessage();
            }
        } catch (Throwable e) {
            // Left for the conversion, where it only costs the message field rather than the whole event
        }
    }

    /**
     * Counts a discarded logging event, and hands it to {@link #discardReporter}, so that converting it and
     * calling the listener never holds up the thread discarding it, the one logging or the worker. Once stopped,
     * the event is reported on the calling thread instead.
     *
     * @param event  The logging event being discarded
     * @param reason A short, human-readable explanation of why it was discarded
     */
    private void discard(LogEvent event, String reason) {
        discardedEvents.increment();
        if (!discardReporter.report(List.of(event), reason)) {
            // The report falls behind the discards, which waiting for it would pass on to the application
            error("Unable to report a discarded logging event, as many as the queue holds are already waiting for "
                    + "the delivery listener");
        }
    }

    /**
     * Reports discarded events to the listener of the delivery and to the dead-letter appender in one notification,
     * on the calling thread: the one of {@link #discardReporter}, or the one stopping this appender. A listener
     * saving them usually pays per call, and a stop timing out abandons up to a full queue at once. They are
     * converted by {@link #defaultConverter}, and only when one of the two is there to receive them.
     *
     * @param events The logging events being discarded
     * @param reason A short, human-readable explanation of why they were discarded
     */
    private void reportDiscarded(List<LogEvent> events, String reason) {
        LogDelivery handler = logDeliveryHandler;
        if (handler == null || events.isEmpty()) {
            return;
        }
        try {
            LogDeliveryListener listener = handler.getListener();
            LogDeliveryListener deadLetterListener = handler instanceof AbstractBatchLogDelivery<?> delivery
                    ? delivery.getDeadLetterListener()
                    : LogDeliveryListener.NOOP;
            if (listener == LogDeliveryListener.NOOP && deadLetterListener == LogDeliveryListener.NOOP) {
                // Nothing would read the documents, not worth converting, stack traces included
                return;
            }
            List<Map<String, Object>> documents = new ArrayList<>(events.size());
            for (LogEvent event : events) {
                @Nullable Map<String, Object> document = convertDiscarded(event);
                if (document != null) {
                    documents.add(document);
                }
            }
            if (!documents.isEmpty()) {
                LogDeliveryListener.compose(listener, deadLetterListener)
                        .onDocumentsDropped(List.copyOf(documents), reason);
            }
        } catch (Throwable e) {
            // Throwable: a listener failing must not end the thread reporting, nor escape a stop
            error("Failed to report a discarded logging event to the delivery listener", e);
        }
    }

    /**
     * Converts a discarded event, which only an event of a custom {@code LogEventFactory} or memory running out
     * can make fail: then reported and left out, rather than costing the events reported along with it.
     *
     * @param event The logging event being discarded
     * @return Its document, or {@code null} if it failed to convert
     */
    private @Nullable Map<String, Object> convertDiscarded(LogEvent event) {
        try {
            return defaultConverter.convert(event);
        } catch (Throwable e) {
            error("Failed to convert a discarded logging event, the delivery listener will not receive it", e);
            return null;
        }
    }

    /**
     * Creates the task transmitting the given event, called on the application thread: it should only capture
     * what it needs, leaving the conversion and the transmission to the task, run on the background thread.
     * Defaults to a task converting the event with {@link #getLogConverter()} and sending the document to the
     * delivery handler, an event failing to convert, or that the delivery throws on, being reported as dropped.
     *
     * @param loggingEvent The logging event to send, an immutable snapshot
     * @return The task to run
     */
    protected Runnable createLogDeliveryTask(LogEvent loggingEvent) {
        return () -> {
            LogDelivery handler = logDeliveryHandler;
            if (handler == null) {
                return;
            }
            @Nullable Map<String, Object> document;
            try {
                document = getLogConverter().convert(loggingEvent);
            } catch (Throwable e) {
                // Never sent, so lost for good unless reported, converted the default way as any discard is
                error("Log conversion error, reporting the event as dropped", e);
                discard(loggingEvent, "log conversion error");
                return;
            }
            try {
                handler.send(document);
            } catch (Throwable e) {
                // Not kept by the delivery, which then has nothing to report: lost for good unless reported here
                error("Log delivery error, reporting the event as dropped", e);
                discard(loggingEvent, "log delivery error");
            }
        };
    }

    /**
     * The converter turning an event into the document sent, called for every event on the background thread by
     * the task {@link #createLogDeliveryTask(LogEvent)} creates by default. Defaults to the one the
     * {@code Converter} attribute of the plugin names (see {@link LogDeliveryAppenderBuilder}), or else to a
     * {@link DefaultLogConverter} built with the configuration of this appender; override it to return another
     * one, created once rather than on every call, along with {@link #requiresLocation()} for one reading the
     * location of the caller.
     * <p>
     * The events this appender discards, when its queue is full, a stop gives up on them, this converter fails on
     * them or the delivery throws on them, are reported to the listener converted by a {@link DefaultLogConverter}
     * whatever this returns: that one is safe to call from the thread reporting them, and only gives up the
     * fields it cannot read.
     *
     * @return The converter to use
     */
    protected LogConverter getLogConverter() {
        return namedConverter != null ? namedConverter : defaultConverter;
    }

    /**
     * Takes the health of this appender, the one of its delivery while it runs (see
     * {@link LogDelivery#getHealth()}), and {@link DeliveryHealth.Status#DOWN} otherwise: before it starts,
     * from the moment it starts stopping, and for good if creating its delivery failed, every event then being
     * discarded.
     *
     * @return The current health of the log delivery pipeline, with the time since documents were last
     *         accepted, or since this appender was created while none were yet
     */
    public DeliveryHealth getHealth() {
        LogDelivery handler = logDeliveryHandler;
        if (handler == null) {
            return DeliveryHealth.of(DeliveryHealth.Status.DOWN, Duration.ofNanos(System.nanoTime() - createdNanos));
        }
        DeliveryHealth health = handler.getHealth();
        return isStarted() ? health : DeliveryHealth.of(DeliveryHealth.Status.DOWN, health.sinceLastSuccess());
    }

    /**
     * Whether the queue feeding the background thread is full, the next event evicting the oldest one: a
     * signal an application can poll before events are lost, from a health indicator or an alert for instance,
     * not from a readiness probe (see {@link DeliveryHealth}).
     *
     * @return {@code true} if the queue is currently full
     */
    public boolean isBackpressured() {
        return worker.isFull();
    }

    /**
     * How many entries the queue feeding the background thread holds, out of
     * {@link DeliveryOptions#maxQueuedEvents()}: the graduated counterpart of {@link #isBackpressured()},
     * showing a queue trending towards full. A queued flush takes an entry too, one at most, so this measures
     * the pressure on the queue rather than exactly counting events.
     *
     * @return The number of entries currently queued
     */
    public int getQueuedEventCount() {
        return worker.size();
    }

    /**
     * Takes a snapshot of this appender and of its delivery, for a metrics library to poll (see
     * {@link DeliveryMetrics}): the dropped documents count the events this appender discarded as well, every
     * event if creating its delivery failed.
     *
     * @return The current metrics, those of the delivery being {@code 0} before it is created, or if it could
     *         not be
     */
    public DeliveryMetrics getMetrics() {
        LogDelivery handler = logDeliveryHandler;
        DeliveryMetrics delivery = handler != null ? handler.getMetrics() : DeliveryMetrics.NONE;
        // Whatever else the delivery measures is carried over as it is
        return delivery.with()
                .queuedEvents(getQueuedEventCount())
                .droppedDocuments(delivery.droppedDocuments() + discardedEvents.sum())
                .build();
    }

    /**
     * Stops accepting new logging events, waits for already-accepted ones to be processed and for discarded ones
     * to be reported, then flushes and closes the delivery handler, so logs accepted just before shutdown are
     * not lost. Each step shares one budget, getting what the steps before it left. Once it is spent, or a wait
     * interrupted, nothing is waited for any longer: the task running is interrupted, and the events still
     * queued or still waiting to be reported are reported as dropped on the calling thread, as is what the
     * delivery still holds when it closes, the batch the background thread was waiting to send included.
     *
     * @param timeout  The maximum time the whole stop may take, or {@code 0} or less for
     *                 {@link DeliveryOptions#closeTimeout()} instead: Log4j2 passes {@code 0} when its
     *                 {@code shutdownTimeout} is left unset, and on every reconfiguration, meaning each appender
     *                 uses its own default. So it does for the {@link ContextSelector#DEFAULT_STOP_TIMEOUT} of
     *                 50 ms, which {@code LogManager.shutdown()} passes whatever the configuration says, and which
     *                 the first request of a client outlasts: 50 ms chosen on purpose cannot be told apart
     * @param timeUnit The unit of {@code timeout}
     * @return Always {@code true}
     */
    @Override
    public boolean stop(long timeout, TimeUnit timeUnit) {
        // From the start, as the appenders of Log4j2 do, rather than started for as long as the stop takes
        setStopping();
        long startNanos = System.nanoTime();
        boolean chosen = timeout > 0
                && timeUnit.toNanos(timeout) != MILLISECONDS.toNanos(ContextSelector.DEFAULT_STOP_TIMEOUT);
        long budgetNanos = chosen ? timeUnit.toNanos(timeout) : defaultStopTimeoutNanos();
        try {
            // No more flushes nor events, and the queued ones processed, so that closing the handler flushes them.
            // Those still queued once the budget is spent, or the wait interrupted, are reported in one notification
            List<LogEvent> abandonedEvents = worker.stop(budgetNanos);
            discardedEvents.add(abandonedEvents.size());
            reportDiscarded(abandonedEvents, "appender stopped before the event could be processed");
        } finally {
            if (discardReporter.stop(remainingNanos(startNanos, budgetNanos))) {
                error("The delivery listener was still being notified of discarded logging events as the appender "
                        + "stopped");
            }
            stopLogDeliveryHandler(remainingBudget(startNanos, budgetNanos));
            // Last, once the delivery reported what it still held
            stopDeadLetterAppender();
            // The filter alone, the state of this appender being changed here
            super.stop(timeout, timeUnit, false);
            setStopped();
            errorHandler.logLeftOut(true);
        }
        return true;
    }

    /**
     * What is left of the budget of {@link #stop(long, TimeUnit)} for its next step.
     *
     * @param startNanos  The {@link System#nanoTime()} reading the stop started at
     * @param budgetNanos The budget of the whole stop in nanoseconds, {@link Long#MAX_VALUE} for none
     * @return The time left in nanoseconds, never negative, or {@code -1} to wait indefinitely
     */
    private static long remainingNanos(long startNanos, long budgetNanos) {
        return budgetNanos == Long.MAX_VALUE ? -1 : Math.max(0, budgetNanos - (System.nanoTime() - startNanos));
    }

    /**
     * What is left of the budget of {@link #stop(long, TimeUnit)} for its next step (see
     * {@link #remainingNanos(long, long)}).
     *
     * @param startNanos  The {@link System#nanoTime()} reading the stop started at
     * @param budgetNanos The budget of the whole stop in nanoseconds, {@link Long#MAX_VALUE} for none
     * @return The time left, never negative, or {@code null} to wait indefinitely
     */
    private static @Nullable Duration remainingBudget(long startNanos, long budgetNanos) {
        long remaining = remainingNanos(startNanos, budgetNanos);
        return remaining < 0 ? null : Duration.ofNanos(remaining);
    }

    /**
     * How long {@link #stop(long, TimeUnit)} may take when nobody chose a time for it:
     * {@link DeliveryOptions#closeTimeout()}.
     *
     * @return The time to wait in nanoseconds, {@link Long#MAX_VALUE} to wait indefinitely
     */
    private long defaultStopTimeoutNanos() {
        // Saturates rather than overflows, a close timeout never being negative
        return closeTimeout == null ? Long.MAX_VALUE : NANOSECONDS.convert(closeTimeout);
    }

    /**
     * Stops the dead-letter appender, if any, which no part of the configuration stops but this appender: even if it
     * was never started, for lack of a delivery, a file appender having opened its file as it was built.
     */
    private void stopDeadLetterAppender() {
        Appender deadLetters = deadLetterAppender;
        if (deadLetters == null || deadLetters.isStopped()) {
            return;
        }
        try {
            deadLetters.stop();
        } catch (Throwable e) {
            error("Dead-letter appender stopping error", e);
        }
    }

    /**
     * Closes the delivery.
     *
     * @param timeout The maximum time closing it may take, or {@code null} to wait indefinitely
     */
    private void stopLogDeliveryHandler(@Nullable Duration timeout) {
        LogDelivery handler = logDeliveryHandler;
        if (handler == null) {
            return;
        }

        try {
            handler.close(timeout);
        } catch (Throwable e) {
            // Throwable: a class the client only needs to close may fail to load while the JVM shuts down, and
            // super.stop() must still run
            error("Log delivery closing error", e);
        }
    }

}
