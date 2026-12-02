package org.chdb.internal;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicLong;

/**
 * What the shim calls for one registered scalar function: {@link #invoke} once per batch of rows,
 * and {@link #destroyed} once chDB has let go of the registration.
 *
 * <p>Not public API. Subclasses turn the batch's Arrow C Data into the function's arguments and
 * its result back into Arrow: one row at a time with {@link ArrowDecoder} and {@link ArrowEncoder}
 * in chdb-jdbc, with Arrow Java in chdb-arrow.
 *
 * <h2>Threads</h2>
 * chDB runs {@link #invoke} on its own threads, several at once, and the shim attaches each one to
 * the JVM as a daemon the first time. So {@link #apply} must be safe to run concurrently, and so
 * must the user's function behind it. While it runs, {@link #isRunningOnThisThread()} is true,
 * which is what lets the driver refuse SQL from inside a function instead of deadlocking on it.
 *
 * <h2>Ownership</h2>
 * A successful registration hands this object to chDB, which keeps it until the function is
 * dropped and nothing uses it any more, then calls {@link #destroyed}. A failed one hands over
 * nothing, and the registering code calls {@link #abandon} instead.
 */
public abstract class ScalarFunctionCallback {

    /** {@code chdb_scalar_function_flag} bits, as chdb.h defines them. */
    public static final int VOLATILE = 1;
    public static final int SPECIAL_NULL_HANDLING = 1 << 1;
    public static final int BINARY_STRINGS = 1 << 2;

    private static final ThreadLocal<Boolean> RUNNING = new ThreadLocal<>();

    /** Registrations chDB holds: counted before chDB can see them, uncounted in {@link #destroyed}. */
    private static final AtomicLong LIVE = new AtomicLong();

    protected ScalarFunctionCallback() {
    }

    /** Whether this thread is running a scalar function, where chDB must not be called. */
    public static boolean isRunningOnThisThread() {
        return RUNNING.get() != null;
    }

    /**
     * Functions registered and not yet destroyed by chDB. Diagnostic, like {@link
     * ChdbNative#openHandleCount(int)}: after every function is dropped and no query is using one,
     * it is back to zero.
     */
    public static long liveCount() {
        return LIVE.get();
    }

    /**
     * {@code chdb_create_scalar_function} with this object as the function. On success chDB owns
     * it; on failure nothing changed hands and the caller still has to {@link #abandon} it.
     *
     * @throws ChdbNativeException carrying chDB's error if the registration is refused
     */
    public final void register(long connection, byte[] name, byte[][] argumentTypes, byte[] returnType, int flags) {
        handOver(() -> ChdbNative.createScalarFunction(connection, name, argumentTypes, returnType, flags, this));
    }

    /**
     * Runs {@code registration}, which hands this object to chDB, with it counted as live. Counted
     * first: once chDB has it, a drop by name on another thread can destroy it before the
     * registration even returns. Uncounted again if the registration throws, since chDB then never
     * had it.
     */
    final void handOver(Runnable registration) {
        LIVE.incrementAndGet();
        try {
            registration.run();
        } catch (RuntimeException | Error e) {
            LIVE.decrementAndGet();
            throw e;
        }
    }

    /**
     * Computes one batch: reads the arguments chDB passes at {@code argumentSchema} and {@code
     * arguments} -- a struct array with one child per argument -- and fills the zeroed {@code
     * resultSchema} and {@code result} with exactly as many values as it has rows. The addresses
     * are valid only during the call.
     */
    protected abstract void apply(long argumentSchema, long arguments, long resultSchema, long result)
            throws Exception;

    /**
     * Frees what the function holds, once chDB is done with it or after a failed registration.
     * Runs on any thread, possibly inside another chDB call, so it must not call chDB.
     */
    protected void release() {
    }

    /** Releases a callback that never reached chDB. */
    public final void abandon() {
        releaseQuietly();
    }

    /**
     * Called by the shim, on an engine thread, once per batch. Returns null on success, or the
     * failure as UTF-8 for chDB's error buffer, which makes it the query's error. Catches every
     * Throwable: an exception left pending here would surface in whatever Java frame the engine
     * thread reaches next, or in none.
     */
    final byte[] invoke(long argumentSchema, long arguments, long resultSchema, long result) {
        RUNNING.set(Boolean.TRUE);
        try {
            apply(argumentSchema, arguments, resultSchema, result);
            return null;
        } catch (Throwable failure) {
            return describe(failure).getBytes(StandardCharsets.UTF_8);
        } finally {
            RUNNING.remove();
        }
    }

    /** Called by the shim when chDB destroys the registration. Never throws. */
    final void destroyed() {
        LIVE.decrementAndGet();
        releaseQuietly();
    }

    private void releaseQuietly() {
        try {
            release();
        } catch (Throwable ignored) {
            // Nobody to report it to: this runs on whichever thread chDB destroyed the function
            // on, after every query that could have shown the error has finished.
        }
    }

    /**
     * The message a failed batch reports: the exception and its causes, each as its class and
     * message, since a bare message can be empty (a NullPointerException) or say nothing without
     * its type. A {@link ScalarFunctionException} is the driver's own report and is shown as is.
     */
    static String describe(Throwable failure) {
        StringBuilder text = new StringBuilder();
        Throwable current = failure;
        // Bounded: a cause chain can be a cycle.
        for (int depth = 0; current != null && depth < 8; depth++, current = current.getCause()) {
            if (depth > 0) {
                text.append("; caused by ");
            }
            text.append(current instanceof ScalarFunctionException ? current.getMessage() : current.toString());
        }
        return text.toString();
    }
}
