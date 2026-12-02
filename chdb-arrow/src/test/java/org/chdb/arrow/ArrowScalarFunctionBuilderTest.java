package org.chdb.arrow;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import org.chdb.internal.ScalarFunctionCallback;
import org.junit.jupiter.api.Test;

/**
 * What the Arrow builder refuses before it reaches a connection. Runs without an engine, and
 * without the JVM options Arrow's allocator needs: every check here comes before one is created.
 */
class ArrowScalarFunctionBuilderTest {

    /** A Connection that is not a chDB one, failing anything but unwrap. */
    private static final Connection FOREIGN = (Connection) Proxy.newProxyInstance(
            ArrowScalarFunctionBuilderTest.class.getClassLoader(),
            new Class<?>[] {Connection.class},
            (proxy, method, args) -> {
                if (method.getName().equals("unwrap")) {
                    throw new SQLException("not a wrapper");
                }
                throw new AssertionError("unexpected call to " + method.getName());
            });

    private static final ArrowScalarFunction NOTHING = (arguments, allocator) -> null;

    private static ArrowScalarFunctionBuilder complete() {
        return ArrowFunctions.scalarFunction().withName("f").withParameter("Int64").withReturnType("Int64")
                .withVectorizedFunction(NOTHING);
    }

    @Test
    void aNameAReturnTypeAndAFunctionAreRequired() {
        IllegalStateException e = assertThrows(IllegalStateException.class, () -> ArrowFunctions.scalarFunction()
                .withParameter("Int64").withReturnType("Int64").withVectorizedFunction(NOTHING).register(FOREIGN));
        assertTrue(e.getMessage().contains("withVectorizedFunction"), e.getMessage());
        assertThrows(IllegalStateException.class, () -> ArrowFunctions.scalarFunction().withName("f")
                .withVectorizedFunction(NOTHING).register(FOREIGN));
        assertThrows(IllegalStateException.class, () -> ArrowFunctions.scalarFunction().withName("f")
                .withReturnType("Int64").register(FOREIGN));
        assertThrows(IllegalArgumentException.class, () -> ArrowFunctions.scalarFunction().withName(""));
        assertThrows(IllegalArgumentException.class, () -> ArrowFunctions.scalarFunction().withParameters("Int64", " "));
        assertThrows(NullPointerException.class, () -> ArrowFunctions.scalarFunction().withVectorizedFunction(null));
        assertThrows(NullPointerException.class, () -> complete().register(null));
    }

    @Test
    void eachOptionSetsItsOwnFlag() {
        assertEquals(0, complete().flags());
        assertEquals(ScalarFunctionCallback.VOLATILE, complete().withVolatile().withVolatile().flags());
        assertEquals(ScalarFunctionCallback.SPECIAL_NULL_HANDLING, complete().withSpecialNullHandling().flags());
        assertEquals(ScalarFunctionCallback.BINARY_STRINGS, complete().withBinaryStrings().flags());
        assertEquals(ScalarFunctionCallback.VOLATILE | ScalarFunctionCallback.SPECIAL_NULL_HANDLING
                        | ScalarFunctionCallback.BINARY_STRINGS,
                complete().withSpecialNullHandling().withBinaryStrings().withVolatile().flags());
    }

    @Test
    void registrationNeedsAChdbConnection() {
        SQLException e = assertThrows(SQLException.class, () -> complete().register(FOREIGN));
        assertTrue(e.getMessage().contains("chDB connection"), e.getMessage());
        assertTrue(e.getMessage().contains(FOREIGN.getClass().getName()), e.getMessage());
        assertEquals("HY000", e.getSQLState());
        assertEquals("not a wrapper", e.getCause().getMessage());
    }
}
