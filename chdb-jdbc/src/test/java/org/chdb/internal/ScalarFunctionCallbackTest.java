package org.chdb.internal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * What the shim relies on from the Java half of a callback: that {@link
 * ScalarFunctionCallback#invoke} never throws, reports a failure as its message, and marks the
 * thread while the function runs. Exercised without a shim, since invoke is plain Java.
 */
class ScalarFunctionCallbackTest {

    /** A callback whose batch does whatever the test says. */
    private static final class TestCallback extends ScalarFunctionCallback {
        private final ThrowingRunnable batch;
        final AtomicInteger releases = new AtomicInteger();

        TestCallback(ThrowingRunnable batch) {
            this.batch = batch;
        }

        @Override
        protected void apply(long argumentSchema, long arguments, long resultSchema, long result) throws Exception {
            batch.run();
        }

        @Override
        protected void release() {
            releases.incrementAndGet();
            throw new IllegalStateException("release fails, and must not escape");
        }
    }

    @FunctionalInterface
    private interface ThrowingRunnable {
        void run() throws Exception;
    }

    private static String failure(ScalarFunctionCallback callback) {
        byte[] message = callback.invoke(1, 2, 3, 4);
        return message == null ? null : new String(message, StandardCharsets.UTF_8);
    }

    @Test
    @DisplayName("a batch that succeeds reports nothing, and the thread is marked only while it runs")
    void success() {
        AtomicBoolean inside = new AtomicBoolean();
        TestCallback callback = new TestCallback(() -> inside.set(ScalarFunctionCallback.isRunningOnThisThread()));
        assertFalse(ScalarFunctionCallback.isRunningOnThisThread());
        assertNull(failure(callback));
        assertTrue(inside.get());
        assertFalse(ScalarFunctionCallback.isRunningOnThisThread());
    }

    @Test
    @DisplayName("an exception becomes its class and message, with its causes")
    void exceptions() {
        assertEquals("java.lang.IllegalArgumentException: zero is not allowed",
                failure(new TestCallback(() -> {
                    throw new IllegalArgumentException("zero is not allowed");
                })));
        // Without its class a NullPointerException would report nothing at all.
        assertEquals("java.lang.NullPointerException", failure(new TestCallback(() -> {
            throw new NullPointerException();
        })));
        assertEquals("java.lang.RuntimeException: outer; caused by java.io.IOException: inner",
                failure(new TestCallback(() -> {
                    throw new RuntimeException("outer", new java.io.IOException("inner"));
                })));
        // The driver's own reports are already sentences.
        assertEquals("the function returned 2 values for a batch of 1 rows", failure(new TestCallback(() -> {
            throw new ScalarFunctionException("the function returned 2 values for a batch of 1 rows");
        })));
        assertFalse(ScalarFunctionCallback.isRunningOnThisThread());
    }

    @Test
    @DisplayName("an Error is reported too, rather than escaping into the engine thread")
    void errors() {
        String message = failure(new TestCallback(() -> {
            throw new StackOverflowError("deep");
        }));
        assertEquals("java.lang.StackOverflowError: deep", message);
    }

    @Test
    @DisplayName("a cause chain that loops is cut off")
    void causeCycle() {
        RuntimeException first = new RuntimeException("first");
        RuntimeException second = new RuntimeException("second", first);
        first.initCause(second);
        String message = failure(new TestCallback(() -> {
            throw first;
        }));
        assertTrue(message.startsWith("java.lang.RuntimeException: first; caused by java.lang.RuntimeException: second"),
                message);
    }

    @Test
    @DisplayName("abandoning a callback releases it once and swallows what release throws")
    void release() {
        // destroyed() takes the same path, and also uncounts a live registration, which only a
        // real one has; the integration suite checks that the count returns to zero.
        TestCallback abandoned = new TestCallback(() -> { });
        abandoned.abandon();
        assertEquals(1, abandoned.releases.get());
    }
}
