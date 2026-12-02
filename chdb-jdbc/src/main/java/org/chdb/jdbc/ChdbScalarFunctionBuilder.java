package org.chdb.jdbc;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Supplier;
import org.chdb.internal.ArrowDecoder;
import org.chdb.internal.ClickHouseType;
import org.chdb.internal.ScalarFunctionCallback;

/**
 * Declares a scalar function computed one row at a time, and registers it. From {@link
 * ChdbFunctions#scalarFunction()}.
 *
 * <p>A name, a return type and a function are required; parameters are declared in order, and the
 * function's arity has to match them. Types are ClickHouse type names, such as {@code "Int64"},
 * {@code "Nullable(String)"} or {@code "Array(Float64)"}.
 *
 * <p>Unlike DuckDB, chDB keeps NULLs away from a function by default: a row with a NULL argument
 * yields NULL without the function being called, and the result becomes {@code Nullable}. {@link
 * #withSpecialNullHandling()} passes them instead.
 */
public final class ChdbScalarFunctionBuilder {

    private String name;
    private final List<String> parameters = new ArrayList<>();
    private String returnType;
    private int flags;
    private ChdbRowFunction function;
    /** How many parameters the function takes, or -1 for any. */
    private int arity = -1;
    private String functionKind;

    ChdbScalarFunctionBuilder() {
    }

    /** The name SQL calls the function by. Case-sensitive. */
    public ChdbScalarFunctionBuilder withName(String name) {
        Objects.requireNonNull(name, "name");
        if (name.trim().isEmpty()) {
            throw new IllegalArgumentException("a scalar function name cannot be empty");
        }
        this.name = name;
        return this;
    }

    /** Declares the next parameter, as a ClickHouse type name. */
    public ChdbScalarFunctionBuilder withParameter(String clickHouseType) {
        parameters.add(typeName(clickHouseType));
        return this;
    }

    /** Declares the next parameters, in order. */
    public ChdbScalarFunctionBuilder withParameters(String... clickHouseTypes) {
        for (String type : clickHouseTypes) {
            withParameter(type);
        }
        return this;
    }

    /**
     * The ClickHouse type of the result. What the function returns is converted to it the way CAST
     * does, and a value that does not fit fails the query.
     */
    public ChdbScalarFunctionBuilder withReturnType(String clickHouseType) {
        this.returnType = typeName(clickHouseType);
        return this;
    }

    /**
     * Marks the function as returning different results for the same arguments, like {@code
     * rand()}. Otherwise chDB may evaluate a call with constant arguments, or none, once for all
     * rows of a query.
     */
    public ChdbScalarFunctionBuilder withVolatile() {
        flags |= ScalarFunctionCallback.VOLATILE;
        return this;
    }

    /**
     * Passes NULL arguments to the function, as Java {@code null}, and keeps the return type as
     * declared. By default a row with a NULL argument yields NULL without a call, and the result
     * becomes {@code Nullable}. With it, an argument that can be NULL needs a declared type that
     * can hold one, which an {@code Array} cannot.
     */
    public ChdbScalarFunctionBuilder withSpecialNullHandling() {
        flags |= ScalarFunctionCallback.SPECIAL_NULL_HANDLING;
        return this;
    }

    /**
     * Passes {@code String} and {@code FixedString} arguments as {@code byte[]} rather than as
     * {@code String}, for data that is not valid UTF-8. Without it, a value that is not valid UTF-8
     * fails the query.
     */
    public ChdbScalarFunctionBuilder withBinaryStrings() {
        flags |= ScalarFunctionCallback.BINARY_STRINGS;
        return this;
    }

    /** The function of a scalar function without parameters, called once per row. */
    public ChdbScalarFunctionBuilder withFunction(Supplier<?> function) {
        Objects.requireNonNull(function, "function");
        return set(arguments -> function.get(), 0, "Supplier");
    }

    /** The function of a scalar function with one parameter. */
    public <A> ChdbScalarFunctionBuilder withFunction(Function<A, ?> function) {
        Objects.requireNonNull(function, "function");
        @SuppressWarnings("unchecked")
        Function<Object, ?> untyped = (Function<Object, ?>) function;
        return set(arguments -> untyped.apply(arguments[0]), 1, "Function");
    }

    /** The function of a scalar function with two parameters. */
    public <A, B> ChdbScalarFunctionBuilder withFunction(BiFunction<A, B, ?> function) {
        Objects.requireNonNull(function, "function");
        @SuppressWarnings("unchecked")
        BiFunction<Object, Object, ?> untyped = (BiFunction<Object, Object, ?>) function;
        return set(arguments -> untyped.apply(arguments[0], arguments[1]), 2, "BiFunction");
    }

    /** The function, for any number of parameters, which may throw checked exceptions. */
    public ChdbScalarFunctionBuilder withRowFunction(ChdbRowFunction function) {
        return set(Objects.requireNonNull(function, "function"), -1, "ChdbRowFunction");
    }

    /**
     * Registers the function through {@code connection}, which must be a chDB connection or wrap
     * one. The registration is process-wide and outlives the connection; close what this returns,
     * or call {@link ChdbFunctions#dropScalarFunction}, to drop it.
     *
     * @throws IllegalStateException if the name, the return type or the function is missing, or
     *     the function takes a different number of arguments than the parameters declared
     * @throws SQLFeatureNotSupportedException if a parameter has a type no Java value is read as,
     *     or the loaded engine cannot register functions
     * @throws SQLException if chDB refuses the registration: the name is taken, or a type is
     *     unknown or has no Arrow form
     */
    public ChdbFunctions.RegisteredFunction register(Connection connection) throws SQLException {
        Objects.requireNonNull(connection, "connection");
        if (name == null || returnType == null || function == null) {
            throw new IllegalStateException("a scalar function needs withName, withReturnType and withFunction"
                    + " or withRowFunction before register");
        }
        if (arity >= 0 && arity != parameters.size()) {
            throw new IllegalStateException("a " + functionKind + " takes " + arity + " arguments, but " + name + " declares "
                    + parameters.size() + " parameters");
        }
        List<ClickHouseType> types = new ArrayList<>(parameters.size());
        for (String parameter : parameters) {
            ClickHouseType type = parse(parameter);
            try {
                ArrowDecoder.checkReadable(type);
            } catch (IllegalArgumentException e) {
                throw new SQLFeatureNotSupportedException("Cannot register " + name + ": " + e.getMessage(), "0A000");
            }
            types.add(type);
        }
        RowFunctionCallback callback =
                new RowFunctionCallback(function, Collections.unmodifiableList(types), parse(returnType), flags);
        return unwrap(connection).registerScalarFunctionNative(name, parameters, returnType, flags, callback);
    }

    private ChdbScalarFunctionBuilder set(ChdbRowFunction function, int arity, String kind) {
        this.function = function;
        this.arity = arity;
        this.functionKind = kind;
        return this;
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

    /**
     * The type as the decoder and encoder see it. A name the parser rejects outright is kept as
     * an unknown type: chDB is the authority on what a type name means, and refuses it at
     * registration with its own message.
     */
    private static ClickHouseType parse(String type) {
        try {
            return ClickHouseType.parse(type);
        } catch (IllegalArgumentException e) {
            return ClickHouseType.unknown(type);
        }
    }

    private static ChdbConnection unwrap(Connection connection) throws SQLException {
        try {
            return connection.unwrap(ChdbConnection.class);
        } catch (SQLException e) {
            throw new SQLException("Scalar functions are registered through a chDB connection, and "
                    + connection.getClass().getName() + " is not one and does not wrap one", "HY000", e);
        }
    }
}
