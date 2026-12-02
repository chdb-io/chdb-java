package org.chdb.arrow;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import org.chdb.internal.ScalarFunctionCallback;
import org.chdb.jdbc.ChdbConnection;
import org.chdb.jdbc.ChdbFunctions;

/**
 * Declares a scalar function computed a batch at a time with Arrow vectors, and registers it.
 * From {@link ArrowFunctions#scalarFunction()}.
 *
 * <p>The same declaration as chdb-jdbc's {@code ChdbScalarFunctionBuilder} -- ClickHouse type
 * names, the same flags, the same process-wide registration -- with an {@link ArrowScalarFunction}
 * in place of a function of Java values. Use it for nested types, for types the row-at-a-time
 * mapping does not cover, or to avoid a call per row.
 */
public final class ArrowScalarFunctionBuilder {

    private String name;
    private final List<String> parameters = new ArrayList<>();
    private String returnType;
    private int flags;
    private ArrowScalarFunction function;

    ArrowScalarFunctionBuilder() {
    }

    /** The name SQL calls the function by. Case-sensitive. */
    public ArrowScalarFunctionBuilder withName(String name) {
        Objects.requireNonNull(name, "name");
        if (name.trim().isEmpty()) {
            throw new IllegalArgumentException("a scalar function name cannot be empty");
        }
        this.name = name;
        return this;
    }

    /** Declares the next parameter, as a ClickHouse type name. */
    public ArrowScalarFunctionBuilder withParameter(String clickHouseType) {
        parameters.add(typeName(clickHouseType));
        return this;
    }

    /** Declares the next parameters, in order. */
    public ArrowScalarFunctionBuilder withParameters(String... clickHouseTypes) {
        for (String type : clickHouseTypes) {
            withParameter(type);
        }
        return this;
    }

    /**
     * The ClickHouse type of the result. The vector the function returns is converted to it the
     * way CAST does, and a value that does not fit fails the query.
     */
    public ArrowScalarFunctionBuilder withReturnType(String clickHouseType) {
        this.returnType = typeName(clickHouseType);
        return this;
    }

    /** As {@code ChdbScalarFunctionBuilder.withVolatile()}: never folded into one call for all rows. */
    public ArrowScalarFunctionBuilder withVolatile() {
        flags |= ScalarFunctionCallback.VOLATILE;
        return this;
    }

    /**
     * Passes rows with NULL arguments to the function, as Arrow nulls, and keeps the return type
     * as declared. By default such a row yields NULL without reaching the function.
     */
    public ArrowScalarFunctionBuilder withSpecialNullHandling() {
        flags |= ScalarFunctionCallback.SPECIAL_NULL_HANDLING;
        return this;
    }

    /**
     * Passes {@code String} arguments, at any depth, as Arrow binary ({@code VarBinaryVector})
     * instead of UTF-8 ({@code VarCharVector}), for data that is not valid UTF-8.
     */
    public ArrowScalarFunctionBuilder withBinaryStrings() {
        flags |= ScalarFunctionCallback.BINARY_STRINGS;
        return this;
    }

    /** The function, called once per batch: {@code withVectorizedFunction} in duckdb-java. */
    public ArrowScalarFunctionBuilder withVectorizedFunction(ArrowScalarFunction function) {
        this.function = Objects.requireNonNull(function, "function");
        return this;
    }

    /**
     * Registers the function through {@code connection}, which must be a chDB connection or wrap
     * one. The registration is process-wide and outlives the connection; close what this returns,
     * or call {@link ChdbFunctions#dropScalarFunction}, to drop it.
     *
     * @throws IllegalStateException if the name, the return type or the function is missing
     * @throws SQLException if chDB refuses the registration, or the loaded engine cannot register
     *     functions
     */
    public ChdbFunctions.RegisteredFunction register(Connection connection) throws SQLException {
        Objects.requireNonNull(connection, "connection");
        if (name == null || returnType == null || function == null) {
            throw new IllegalStateException(
                    "a scalar function needs withName, withReturnType and withVectorizedFunction before register");
        }
        ChdbConnection chdb;
        try {
            chdb = connection.unwrap(ChdbConnection.class);
        } catch (SQLException e) {
            throw new SQLException("Scalar functions are registered through a chDB connection, and "
                    + connection.getClass().getName() + " is not one and does not wrap one", "HY000", e);
        }
        ArrowFunctionCallback callback = new ArrowFunctionCallback(function);
        boolean registered = false;
        try {
            ChdbFunctions.RegisteredFunction handle =
                    chdb.registerScalarFunctionNative(name, parameters, returnType, flags, callback);
            registered = true;
            return handle;
        } finally {
            if (!registered) {
                // Never reached chDB, so chDB will never destroy it: close its allocator here.
                callback.abandon();
            }
        }
    }

    /** The {@code ScalarFunctionCallback} flag bits declared so far. For tests. */
    int flags() {
        return flags;
    }

    private static String typeName(String clickHouseType) {
        Objects.requireNonNull(clickHouseType, "clickHouseType");
        if (clickHouseType.trim().isEmpty()) {
            throw new IllegalArgumentException("a ClickHouse type name cannot be empty");
        }
        return clickHouseType;
    }
}
