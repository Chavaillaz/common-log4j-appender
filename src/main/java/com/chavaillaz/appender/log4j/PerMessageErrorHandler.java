package com.chavaillaz.appender.log4j;

import static java.util.concurrent.TimeUnit.MINUTES;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

import org.apache.logging.log4j.Logger;
import org.apache.logging.log4j.core.Appender;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.appender.AppenderLoggingException;
import org.apache.logging.log4j.core.appender.DefaultErrorHandler;
import org.apache.logging.log4j.status.StatusLogger;
import org.jspecify.annotations.Nullable;

/**
 * The error handler of an appender whose application sets none: logs on the status logger as the one of Log4j2 does,
 * which lets four errors through and then one every five minutes whatever they are, a burst overflowing the queue
 * thus hiding a converter that fails on every event after it. This one limits each message on its own: logged as it
 * first comes, then once a minute at most, along with how many times it came since.
 */
final class PerMessageErrorHandler extends DefaultErrorHandler {

    /**
     * The least time between two logs of a message, in nanoseconds.
     */
    static final long INTERVAL_NANOS = MINUTES.toNanos(1);

    /**
     * The number of messages limited on their own, several times those of this library: the ones past it, of an
     * appender whose messages vary, are left to the handler of Log4j2 rather than all remembered.
     */
    static final int MAX_MESSAGES = 100;

    private static final Logger LOGGER = StatusLogger.getLogger();

    private final Map<String, Occurrences> occurrencesByMessage = new ConcurrentHashMap<>();
    private final LongSupplier nanoTime;

    /**
     * Creates the error handler of an appender.
     *
     * @param appender The appender
     * @param nanoTime The time in nanoseconds, {@link System#nanoTime()} but in tests
     */
    PerMessageErrorHandler(Appender appender, LongSupplier nanoTime) {
        super(appender);
        this.nanoTime = nanoTime;
    }

    @Override
    public void error(@Nullable String message) {
        error(message, null, null);
    }

    @Override
    public void error(@Nullable String message, @Nullable Throwable cause) {
        error(message, null, cause);
    }

    @Override
    public void error(@Nullable String message, @Nullable LogEvent event, @Nullable Throwable cause) {
        String key = String.valueOf(message);
        if (occurrencesByMessage.size() >= MAX_MESSAGES && !occurrencesByMessage.containsKey(key)) {
            super.error(message, event, cause);
            return;
        }
        log(key, occurrencesByMessage.computeIfAbsent(key, added -> new Occurrences()).take(1, INTERVAL_NANOS), cause);
        if (cause != null && !(cause instanceof AppenderLoggingException) && !getAppender().ignoreExceptions()) {
            throw new AppenderLoggingException(message, cause);
        }
    }

    /**
     * Logs the messages left out, for a burst to be told in full although nothing fails after it.
     *
     * @param all Whether to log all of them, the appender stopping, or only those that did not come for a while: one
     *            still coming logs itself after a minute, with its cause
     */
    void logLeftOut(boolean all) {
        long leastNanos = all ? 0 : 2 * INTERVAL_NANOS;
        occurrencesByMessage.forEach((message, occurrences) -> log(message, occurrences.take(0, leastNanos), null));
    }

    /**
     * Logs a message, unless it did not come or has to wait.
     *
     * @param message The message
     * @param times   How many times it came since it was last logged, or {@code 0} to log nothing
     * @param cause   The failure, or {@code null} for none
     */
    private static void log(String message, long times, @Nullable Throwable cause) {
        if (times > 0) {
            LOGGER.error(times == 1 ? message : message + " (" + times + " times since it was last logged)", cause);
        }
    }

    /**
     * How many times a message came since it was last logged.
     */
    private final class Occurrences {

        private long count;
        private long loggedNanos = nanoTime.getAsLong() - INTERVAL_NANOS;

        /**
         * Counts the message, and takes its count once it may be logged.
         *
         * @param added      How many times it comes now
         * @param leastNanos The least time since it was last logged, in nanoseconds
         * @return The count to log it with, or {@code 0} to log nothing
         */
        synchronized long take(int added, long leastNanos) {
            count += added;
            long now = nanoTime.getAsLong();
            if (count == 0 || now - loggedNanos < leastNanos) {
                return 0;
            }
            long taken = count;
            count = 0;
            loggedNanos = now;
            return taken;
        }

    }

}
