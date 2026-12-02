package org.chdb.internal;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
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
        TestCallback abandoned = new TestCallback(() -> { });
        long live = ScalarFunctionCallback.liveCount();
        abandoned.abandon();
        assertEquals(1, abandoned.releases.get());
        assertEquals(live, ScalarFunctionCallback.liveCount(), "a callback chDB never had was never counted");
    }

    @Test
    @DisplayName("a cause chain is cut after eight exceptions")
    void longCauseChain() {
        RuntimeException failure = new RuntimeException("cause 11");
        for (int i = 10; i >= 0; i--) {
            failure = new RuntimeException("cause " + i, failure);
        }
        RuntimeException thrown = failure;
        String message = failure(new TestCallback(() -> {
            throw thrown;
        }));
        assertEquals(8, message.split("; caused by ", -1).length, message);
        assertTrue(message.startsWith("java.lang.RuntimeException: cause 0;"), message);
        assertTrue(message.endsWith("java.lang.RuntimeException: cause 7"), message);
    }

    @Test
    @DisplayName("the driver's own report reads as a sentence even as the cause of another exception")
    void driverReportAsACause() {
        String message = failure(new TestCallback(() -> {
            throw new IllegalStateException("while encoding", new ScalarFunctionException("the function returned null"));
        }));
        assertEquals("java.lang.IllegalStateException: while encoding; caused by the function returned null", message);
    }

    @Test
    @DisplayName("a message goes to the shim as standard UTF-8, not JNI's modified UTF-8")
    void messageEncoding() {
        // Modified UTF-8 would write the emoji as two three-byte surrogates and the NUL as two bytes.
        byte[] message = new TestCallback(() -> {
            throw new ScalarFunctionException("é😀\0");
        }).invoke(1, 2, 3, 4);
        assertArrayEquals(new byte[] {(byte) 0xc3, (byte) 0xa9, (byte) 0xf0, (byte) 0x9f, (byte) 0x98, (byte) 0x80, 0}, message);
    }

    @Test
    @DisplayName("the flag bits are chdb.h's chdb_scalar_function_flag values")
    void flagValues() {
        assertEquals(1, ScalarFunctionCallback.VOLATILE);
        assertEquals(2, ScalarFunctionCallback.SPECIAL_NULL_HANDLING);
        assertEquals(4, ScalarFunctionCallback.BINARY_STRINGS);
    }

    @Test
    @DisplayName("a registration is counted while chDB has it: from before the hand-over until destroyed")
    void liveCount() {
        long live = ScalarFunctionCallback.liveCount();
        TestCallback callback = new TestCallback(() -> { });
        AtomicLong during = new AtomicLong();
        callback.handOver(() -> during.set(ScalarFunctionCallback.liveCount()));
        assertEquals(live + 1, during.get(), "counted before chDB can see it");
        assertEquals(live + 1, ScalarFunctionCallback.liveCount());
        callback.destroyed();
        assertEquals(live, ScalarFunctionCallback.liveCount());
        assertEquals(1, callback.releases.get(), "destroying releases it");

        // A drop by name on another thread can destroy it before the registration returns.
        TestCallback raced = new TestCallback(() -> { });
        raced.handOver(raced::destroyed);
        assertEquals(live, ScalarFunctionCallback.liveCount());
    }

    @Test
    @DisplayName("a refused registration is uncounted again, and its exception is the one that reaches the caller")
    void refusedRegistration() {
        long live = ScalarFunctionCallback.liveCount();
        TestCallback callback = new TestCallback(() -> { });
        ChdbNativeException refused = new ChdbNativeException("Scalar function 'f' is already registered");
        assertSame(refused, assertThrows(ChdbNativeException.class, () -> callback.handOver(() -> {
            throw refused;
        })));
        assertEquals(live, ScalarFunctionCallback.liveCount());
        OutOfMemoryError exhausted = new OutOfMemoryError("deliberate");
        assertSame(exhausted, assertThrows(OutOfMemoryError.class, () -> callback.handOver(() -> {
            throw exhausted;
        })));
        assertEquals(live, ScalarFunctionCallback.liveCount());
        assertEquals(0, callback.releases.get(), "refused, it is still the caller's to abandon");
    }
}
