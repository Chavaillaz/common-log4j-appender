package com.chavaillaz.appender.log4j;

import static com.chavaillaz.appender.log4j.PerMessageErrorHandler.INTERVAL_NANOS;
import static com.chavaillaz.appender.log4j.PerMessageErrorHandler.MAX_MESSAGES;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNoException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.lang.reflect.Field;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicLong;

import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.core.Appender;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.appender.AppenderLoggingException;
import org.apache.logging.log4j.core.impl.Log4jLogEvent;
import org.apache.logging.log4j.message.SimpleMessage;
import org.apache.logging.log4j.status.StatusData;
import org.apache.logging.log4j.status.StatusListener;
import org.apache.logging.log4j.status.StatusLogger;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.chavaillaz.appender.LogDelivery;
import com.chavaillaz.appender.LogDeliveryListener;

@DisplayName("Error handler of an appender")
class PerMessageErrorHandlerTest {

    private static final String QUEUE_FULL = "Log delivery task rejected: the internal queue is full, "
            + "discarding the oldest pending event";
    private static final String CONVERSION_ERROR = "Log conversion error, reporting the event as dropped";

    private final AtomicLong clock = new AtomicLong();
    private final PerMessageErrorHandler handler =
            new PerMessageErrorHandler(appenderIgnoringExceptions(true), clock::get);

    @Test
    @DisplayName("Logs a converter failing on every event even after a burst the queue had no room for")
    void testFailureIsLoggedAfterABurst() throws Exception {
        // given: a queue of one event, and a converter failing on each one, but holding the first one until a burst
        // is over
        var configuration = TestLogConfiguration.builder()
                .maxQueuedEvents(1)
                .flushInterval(Duration.ofHours(1)).build();
        var converting = new CountDownLatch(1);
        var burstOver = new CountDownLatch(1);
        var appender = new MockDeliveryAppender(configuration) {
            @Override
            protected LogConverter getLogConverter() {
                return event -> {
                    converting.countDown();
                    try {
                        burstOver.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    throw new IllegalStateException("Simulated conversion failure");
                };
            }
        };

        // when: ten events of the burst are discarded, the last one waiting for the converter
        List<String> errors = errorsStartingWith("Log ", () -> {
            appender.start();
            appender.append(event());
            assertThat(converting.await(5, SECONDS)).isTrue();
            for (int i = 0; i < 11; i++) {
                appender.append(event());
            }
            burstOver.countDown();
            appender.stop(5, SECONDS);
        });

        // then: each loss is logged as it starts, and what was left out of it once the appender stopped
        assertThat(errors).filteredOn(CONVERSION_ERROR::equals).hasSize(2);
        assertThat(errors).contains(QUEUE_FULL, QUEUE_FULL + " (9 times since it was last logged)");
    }

    @Test
    @DisplayName("Logs a message coming again after a minute, along with how many times it came since")
    void testMessageIsLoggedOnceAMinute() throws Exception {
        // given: a message logged as it first came, and left out twice since
        assertThat(errorsStartingWith("repeated", () -> {
            handler.error("repeated");
            handler.error("repeated");
            clock.addAndGet(INTERVAL_NANOS - 1);
            handler.error("repeated");
        })).containsExactly("repeated");

        // when / then: logged as it is once it came no more than that
        clock.incrementAndGet();
        assertThat(errorsStartingWith("repeated", () -> handler.error("repeated")))
                .containsExactly("repeated (3 times since it was last logged)");
        clock.addAndGet(INTERVAL_NANOS);
        assertThat(errorsStartingWith("repeated", () -> handler.error("repeated"))).containsExactly("repeated");
    }

    @Test
    @DisplayName("Logs what was left out of a message that stopped coming, after two minutes or as the appender stops")
    void testMessagesLeftOutAreLogged() throws Exception {
        // given: two messages left out, one of them a minute after the other
        handler.error("left out for two minutes");
        handler.error("left out for two minutes");
        handler.error("left out for two minutes");
        clock.addAndGet(INTERVAL_NANOS);
        handler.error("left out");
        handler.error("left out");

        // when / then: each is told once, in time to have come again itself, with its cause
        assertThat(errorsStartingWith("left out", () -> handler.logLeftOut(false))).isEmpty();
        clock.addAndGet(INTERVAL_NANOS);
        assertThat(errorsStartingWith("left out", () -> handler.logLeftOut(false)))
                .containsExactly("left out for two minutes (2 times since it was last logged)");
        assertThat(errorsStartingWith("left out", () -> handler.logLeftOut(true))).containsExactly("left out");
        clock.addAndGet(2 * INTERVAL_NANOS);
        assertThat(errorsStartingWith("left out", () -> handler.logLeftOut(true))).isEmpty();

        // and: having had nothing to tell holds back no message coming next
        assertThat(errorsStartingWith("left out", () -> handler.error("left out"))).containsExactly("left out");
    }

    @Test
    @DisplayName("Logs what was left out at a periodic flush of the appender, without waiting for it to stop")
    void testMessagesLeftOutAreLoggedByAPeriodicFlush() throws Exception {
        // given: an appender whose error handler left a message out twice, two minutes ago
        var appender = new MockDeliveryAppender(TestLogConfiguration.builder()
                .flushInterval(Duration.ofMillis(10)).build());
        Field field = AbstractLogDeliveryAppender.class.getDeclaredField("errorHandler");
        field.setAccessible(true);
        field.set(appender, handler);
        handler.error("left out by an appender");
        handler.error("left out by an appender");
        handler.error("left out by an appender");
        clock.addAndGet(2 * INTERVAL_NANOS);

        // when: two periodic flushes ran, the second one after everything the first one did
        List<String> errors = errorsStartingWith("left out by an appender", () -> {
            appender.start();
            verify(appender.delivery, timeout(5_000).atLeast(2)).flush();
        });
        appender.stop(5, SECONDS);

        // then
        assertThat(errors).containsExactly("left out by an appender (2 times since it was last logged)");
    }

    @Test
    @DisplayName("Leaves the messages past a hundred to the handler of Log4j2, rather than remembering all that vary")
    void testVaryingMessagesShareOneLimit() throws Exception {
        // when
        List<String> errors = errorsStartingWith("varying", () -> {
            for (int i = 0; i < 2 * MAX_MESSAGES; i++) {
                handler.error("varying " + i);
            }
        });

        // then: the four that one lets through on top of those limited on their own, which still are
        assertThat(errors).hasSize(MAX_MESSAGES + 4).doesNotHaveDuplicates();
        clock.addAndGet(INTERVAL_NANOS);
        assertThat(errorsStartingWith("varying", () -> handler.error("varying 0"))).containsExactly("varying 0");
    }

    @Test
    @DisplayName("Throws a failure to the application if the appender ignores none, as the handler of Log4j2 does")
    void testFailureIsThrownUnlessIgnored() throws Exception {
        // given
        var cause = new IllegalStateException("Simulated failure");
        var throwing = new PerMessageErrorHandler(appenderIgnoringExceptions(false), clock::get);

        // when / then
        assertThat(errorsStartingWith("failed", () -> {
            assertThatNoException().isThrownBy(() -> handler.error("failed, ignored", cause));
            assertThatNoException().isThrownBy(() -> throwing.error("failed without a cause"));
            assertThatThrownBy(() -> throwing.error("failed", cause))
                    .isInstanceOf(AppenderLoggingException.class).hasMessage("failed").hasCause(cause);
        })).containsExactly("failed, ignored", "failed without a cause", "failed");
    }

    private static Appender appenderIgnoringExceptions(boolean ignored) {
        var appender = mock(Appender.class);
        when(appender.ignoreExceptions()).thenReturn(ignored);
        return appender;
    }

    private static LogEvent event() {
        return Log4jLogEvent.newBuilder()
                .setLoggerName("com.chavaillaz.appender.log4j.MyClass")
                .setLevel(Level.INFO)
                .setMessage(new SimpleMessage("My message"))
                .build();
    }

    /**
     * Runs the given action while capturing the errors logged on the status channel of Log4j2 whose message starts
     * with the given text, another test possibly leaving one behind.
     */
    private static List<String> errorsStartingWith(String start, ThrowingRunnable action) throws Exception {
        var errors = new CopyOnWriteArrayList<String>();
        var statusListener = new StatusListener() {
            @Override
            public void log(StatusData data) {
                String message = data.getMessage().getFormattedMessage();
                if (message.startsWith(start)) {
                    errors.add(message);
                }
            }

            @Override
            public Level getStatusLevel() {
                return Level.ERROR;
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
        return errors;
    }

    /**
     * An appender whose delivery is a mock, taking every document and flush.
     */
    private static class MockDeliveryAppender extends AbstractLogDeliveryAppender<TestLogConfiguration> {

        private final LogDelivery delivery = mock(LogDelivery.class);

        MockDeliveryAppender(TestLogConfiguration configuration) {
            super("appender-name", null, configuration);
            when(delivery.getListener()).thenReturn(LogDeliveryListener.NOOP);
        }

        @Override
        protected LogDelivery createLogDeliveryHandler() {
            return delivery;
        }

    }

    /**
     * An action a test captures the errors of, free to throw what it waits for.
     */
    private interface ThrowingRunnable {

        void run() throws Exception;

    }

}
