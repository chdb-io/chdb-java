package org.chdb.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import org.chdb.internal.ScalarFunctionCallback;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * What the builder refuses before it reaches a connection, and so before any engine is loaded:
 * a declaration missing a part, a function whose arity contradicts the parameters, a parameter
 * type no Java value is read as, and a connection that is not chDB's.
 */
class ChdbScalarFunctionBuilderTest {

    /** A Connection that is not a chDB one, failing anything but unwrap. */
    private static final Connection FOREIGN = (Connection) Proxy.newProxyInstance(
            ChdbScalarFunctionBuilderTest.class.getClassLoader(),
            new Class<?>[] {Connection.class},
            (proxy, method, args) -> {
                if (method.getName().equals("unwrap")) {
                    throw new SQLException("not a wrapper");
                }
                throw new AssertionError("unexpected call to " + method.getName());
            });

    private static ChdbScalarFunctionBuilder complete() {
        return ChdbFunctions.scalarFunction().withName("f").withParameter("Int64").withReturnType("Int64")
                .withFunction((Long x) -> x);
    }

    @Test
    @DisplayName("a name, a return type and a function are required")
    void incomplete() {
        assertThrows(IllegalStateException.class,
                () -> ChdbFunctions.scalarFunction().withParameter("Int64").withReturnType("Int64")
                        .withFunction((Long x) -> x).register(FOREIGN));
        assertThrows(IllegalStateException.class,
                () -> ChdbFunctions.scalarFunction().withName("f").withFunction(() -> 1).register(FOREIGN));
        assertThrows(IllegalStateException.class,
                () -> ChdbFunctions.scalarFunction().withName("f").withReturnType("Int64").register(FOREIGN));
        assertThrows(IllegalArgumentException.class, () -> ChdbFunctions.scalarFunction().withName(" "));
        assertThrows(IllegalArgumentException.class, () -> ChdbFunctions.scalarFunction().withParameter(""));
        assertThrows(NullPointerException.class, () -> ChdbFunctions.scalarFunction().withReturnType(null));
    }

    @Test
    @DisplayName("a Supplier, Function or BiFunction must match the number of parameters")
    void arity() {
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> ChdbFunctions.scalarFunction().withName("f").withParameters("Int64", "Int64")
                        .withReturnType("Int64").withFunction((Long x) -> x).register(FOREIGN));
        assertTrue(e.getMessage().contains("Function takes 1 arguments"), e.getMessage());
        assertThrows(IllegalStateException.class,
                () -> ChdbFunctions.scalarFunction().withName("f").withParameter("Int64").withReturnType("Int64")
                        .withFunction(() -> 1L).register(FOREIGN));
        assertThrows(IllegalStateException.class,
                () -> ChdbFunctions.scalarFunction().withName("f").withReturnType("Int64")
                        .withFunction((Long x, Long y) -> x + y).register(FOREIGN));
    }

    @Test
    @DisplayName("a parameter type with no Java value is refused at registration, not at the first query")
    void unreadableParameter() {
        SQLFeatureNotSupportedException e = assertThrows(SQLFeatureNotSupportedException.class,
                () -> ChdbFunctions.scalarFunction().withName("f").withParameter("Time").withReturnType("String")
                        .withRowFunction(args -> "x").register(FOREIGN));
        assertTrue(e.getMessage().contains("Time"), e.getMessage());
        assertEquals("0A000", e.getSQLState());
    }

    @Test
    @DisplayName("registration needs a chDB connection, or one that wraps it")
    void foreignConnection() {
        SQLException e = assertThrows(SQLException.class, () -> complete().register(FOREIGN));
        assertTrue(e.getMessage().contains("chDB connection"), e.getMessage());
        // Named, with unwrap's own refusal kept as the cause.
        assertTrue(e.getMessage().contains(FOREIGN.getClass().getName()), e.getMessage());
        assertEquals("HY000", e.getSQLState());
        assertEquals("not a wrapper", e.getCause().getMessage());
        assertThrows(NullPointerException.class, () -> complete().register(null));
    }

    @Test
    @DisplayName("each option sets its own flag bit, once however often it is asked for")
    void flags() {
        assertEquals(0, complete().flags());
        assertEquals(ScalarFunctionCallback.VOLATILE, complete().withVolatile().flags());
        assertEquals(ScalarFunctionCallback.SPECIAL_NULL_HANDLING, complete().withSpecialNullHandling().flags());
        assertEquals(ScalarFunctionCallback.BINARY_STRINGS, complete().withBinaryStrings().withBinaryStrings().flags());
        assertEquals(ScalarFunctionCallback.VOLATILE | ScalarFunctionCallback.SPECIAL_NULL_HANDLING
                        | ScalarFunctionCallback.BINARY_STRINGS,
                complete().withBinaryStrings().withVolatile().withSpecialNullHandling().flags());
    }

    @Test
    @DisplayName("a type name the driver cannot parse is left to chDB to refuse, not refused here")
    void unparseableTypeName() {
        // Past the builder's own checks: what stops it is the connection, where chDB would be asked.
        SQLException e = assertThrows(SQLException.class, () -> ChdbFunctions.scalarFunction().withName("f")
                .withParameter("Array(").withReturnType("Map(String,").withRowFunction(args -> null).register(FOREIGN));
        assertTrue(e.getMessage().contains("chDB connection"), e.getMessage());
    }
}
