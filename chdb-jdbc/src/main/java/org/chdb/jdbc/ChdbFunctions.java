package org.chdb.jdbc;

import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.chdb.internal.ChdbNative;
import org.chdb.internal.ChdbNativeException;
import org.chdb.internal.NativeLibraryLoader;
import org.chdb.internal.ScalarFunctionCallback;
import org.chdb.internal.UnsupportedPlatformException;

/**
 * Scalar user-defined functions: Java code called from SQL.
 *
 * <pre>{@code
 * try (Connection connection = DriverManager.getConnection("jdbc:chdb:")) {
 *     ChdbFunctions.scalarFunction()
 *             .withName("plus_one")
 *             .withParameter("Int64")
 *             .withReturnType("Int64")
 *             .withFunction((Long x) -> x + 1)
 *             .register(connection);
 *     // SELECT plus_one(toInt64(number)) FROM numbers(3)  ->  1, 2, 3
 * }
 * }</pre>
 *
 * <p>Parameters and the result are declared as ClickHouse type names, which is what the engine
 * checks a call against; an argument of another type is accepted when it converts without loss,
 * an {@code Int32} for an {@code Int64} parameter, and arrives converted. Each value reaches Java
 * as the type {@code ResultSet.getObject} gives for it, with {@code java.time} types for dates and
 * timestamps; {@code docs/scalar-functions.md} has the full mapping in both directions.
 *
 * <h2>Process-wide, unlike DuckDB</h2>
 * A function is registered with the engine, not with the connection it was registered through.
 * Every connection in the JVM can call it, including ones opened later, and it stays registered
 * after all of them are closed, until it is dropped with {@link #dropScalarFunction} or by
 * closing the {@link RegisteredFunction} the registration returned. DuckDB's functions belong to
 * a connection's database instead. The name must be free: registering one that a built-in,
 * aggregate or SQL function already has, or that another registration holds, fails.
 *
 * <h2>Threads</h2>
 * chDB calls a function once per block of rows, from several of its own threads at once, so the
 * function must be safe for concurrent use. It runs inside a query, so it must not use chDB: a
 * statement, connection or registration started from inside it is refused with an
 * SQLException rather than left to deadlock.
 *
 * <p>Needs chdb-core v26.11.2-rc.3 or later; {@link #isScalarFunctionSupported()} says whether
 * the loaded engine has it.
 */
public final class ChdbFunctions {

    /** The registrations made through this class, dropped through chDB. */
    private static final Registry REGISTRY = new Registry(ChdbFunctions::drop);

    private ChdbFunctions() {
    }

    /** Starts declaring a scalar function computed one row at a time. */
    public static ChdbScalarFunctionBuilder scalarFunction() {
        return new ChdbScalarFunctionBuilder();
    }

    /**
     * Whether the loaded libchdb can register scalar functions: chdb-core v26.11.2-rc.3 and later.
     *
     * @throws SQLException if the native runtime cannot be loaded at all
     */
    public static boolean isScalarFunctionSupported() throws SQLException {
        // Loaded first, as ChdbConnection does, so that a missing runtime is this SQLException
        // rather than an ExceptionInInitializerError out of ChdbNative's static initializer.
        try {
            NativeLibraryLoader.ensureLoaded();
        } catch (UnsupportedPlatformException e) {
            throw ChdbExceptions.wrap("Cannot load the chDB native runtime", e);
        } catch (ChdbNativeException e) {
            throw ChdbExceptions.wrap("Cannot load the chDB native runtime", e);
        }
        return ChdbNative.scalarFunctionsAvailable();
    }

    /**
     * Unregisters the function of this name, whoever registered it. A query already using it
     * finishes with it, and chDB releases it once nothing does. Needs no connection.
     *
     * @throws SQLException if no function of that name is registered, or this engine cannot
     *     register functions at all
     */
    public static void dropScalarFunction(String name) throws SQLException {
        Objects.requireNonNull(name, "name");
        refuseInsideAFunction();
        requireSupport();
        REGISTRY.dropByName(name);
    }

    /**
     * Registers {@code callback} under {@code name} through the connection with handle {@code
     * connection}. The caller holds the connection's statement slot.
     */
    static RegisteredFunction create(
            long connection,
            String name,
            List<String> argumentTypes,
            String returnType,
            int flags,
            ScalarFunctionCallback callback) {
        return REGISTRY.add(name, () -> callback.register(
                connection, Utf8.encode(name), Utf8.encodeAll(argumentTypes), Utf8.encode(returnType), flags));
    }

    /** Refuses before anything else when the engine lacks the ABI, with the release that has it. */
    static void requireSupport() throws SQLException {
        if (isScalarFunctionSupported()) {
            return;
        }
        throw new SQLFeatureNotSupportedException(
                "This libchdb (engine " + ChdbNative.engineVersion() + ") lacks the scalar function ABI, chdb_create_scalar_function"
                        + " and chdb_drop_scalar_function: Java scalar functions need chdb-core v26.11.2-rc.3 or"
                        + " later.",
                "0A000");
    }

    /**
     * Checked before the registry is touched, so that a drop refused inside a function leaves the
     * registration and its handle as they were.
     */
    private static void refuseInsideAFunction() throws SQLException {
        if (ScalarFunctionCallback.isRunningOnThisThread()) {
            throw ChdbExceptions.insideScalarFunction();
        }
    }

    private static void drop(String name) throws SQLException {
        try {
            ChdbNative.dropScalarFunction(Utf8.encode(name));
        } catch (ChdbNativeException e) {
            throw ChdbExceptions.wrap("Cannot drop scalar function " + name, e);
        }
    }

    /**
     * The registrations made through this class, by name. Lets a {@link RegisteredFunction} drop
     * only the registration it came from, never a later one that reused the name. Each operation
     * holds the monitor across chDB's call and the bookkeeping, so the two cannot disagree.
     */
    static final class Registry {

        /** Unregisters a name: chDB's drop, in the driver. */
        @FunctionalInterface
        interface Drop {
            void drop(String name) throws SQLException;
        }

        private final Map<String, RegisteredFunction> byName = new HashMap<>();
        private final Drop drop;

        Registry(Drop drop) {
            this.drop = drop;
        }

        /** Runs {@code registration} and, unless it throws, records a handle for {@code name}. */
        synchronized RegisteredFunction add(String name, Runnable registration) {
            registration.run();
            RegisteredFunction handle = new RegisteredFunction(this, name);
            byName.put(name, handle);
            return handle;
        }

        /** Drops {@code name}, whichever handle it belongs to. */
        synchronized void dropByName(String name) throws SQLException {
            // Forgotten even if chDB refuses: the only refusal left is that the name is not
            // registered, and then there is nothing a handle could drop either.
            byName.remove(name);
            drop.drop(name);
        }

        /** Drops the handle's name if the handle still holds it, and otherwise does nothing. */
        synchronized void close(RegisteredFunction handle) throws SQLException {
            if (byName.get(handle.name) != handle) {
                return;
            }
            byName.remove(handle.name);
            drop.drop(handle.name);
        }
    }

    /**
     * A function registered through {@link ChdbScalarFunctionBuilder#register} or chdb-arrow's
     * {@code ArrowScalarFunctionBuilder}. Closing it drops the function.
     */
    public static final class RegisteredFunction implements AutoCloseable {
        private final Registry registry;
        private final String name;

        private RegisteredFunction(Registry registry, String name) {
            this.registry = registry;
            this.name = name;
        }

        /** The name SQL calls the function by. */
        public String name() {
            return name;
        }

        /**
         * Drops the function, if it is still this registration under its name: after {@link
         * #dropScalarFunction}, or after another registration took the name, there is nothing of
         * this one left to drop and closing does nothing. Idempotent.
         *
         * @throws SQLException if chDB refuses the drop
         */
        @Override
        public void close() throws SQLException {
            refuseInsideAFunction();
            registry.close(this);
        }
    }
}
