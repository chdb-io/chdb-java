package org.chdb.jdbc;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.chdb.internal.ArrowColumn;
import org.chdb.internal.ArrowColumns;
import org.chdb.internal.ClickHouseType;
import org.chdb.internal.ScalarFunctionCallback;
import org.chdb.internal.ScalarFunctionException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * A function computed one row at a time, over whole batches on the heap: everything the callback
 * does between the shim's copy of chDB's arguments and its export of the result.
 */
class RowFunctionCallbackTest {

    private static RowFunctionCallback callback(ChdbRowFunction function, String returnType, int flags, String... parameters) {
        List<ClickHouseType> types = new ArrayList<>();
        for (String parameter : parameters) {
            types.add(ClickHouseType.parse(parameter));
        }
        return new RowFunctionCallback(function, types, ClickHouseType.parse(returnType), flags);
    }

    @Test
    @DisplayName("each row is computed in order, with one arguments array reused from row to row")
    void rowsInOrder() throws Exception {
        Map<Object[], Boolean> arrays = new IdentityHashMap<>();
        RowFunctionCallback repeat = callback(args -> {
            arrays.put(args, Boolean.TRUE);
            StringBuilder out = new StringBuilder();
            for (long i = 0; i < (Long) args[0]; i++) {
                out.append((String) args[1]);
            }
            return out.toString();
        }, "String", 0, "Int64", "String");
        ArrowColumn batch = ArrowColumns.batch(3,
                ArrowColumns.argument("Int64", 2L, 0L, 3L), ArrowColumns.argument("String", "ab", "x", "é"));
        ArrowColumn result = repeat.compute(batch);
        assertEquals("u", ArrowColumns.format(result));
        assertEquals(Arrays.asList("abab", "", "ééé"), ArrowColumns.values(result, "String"));
        assertEquals(1, arrays.size(), "the documented reuse: copy the array to keep it");
    }

    @Test
    @DisplayName("a function without arguments is called once per row of the batch, and not at all for none")
    void batchesWithoutArgumentsOrRows() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        RowFunctionCallback next = callback(args -> {
            assertEquals(0, args.length);
            return (long) calls.incrementAndGet();
        }, "Int64", ScalarFunctionCallback.VOLATILE);
        assertEquals(Arrays.asList(1L, 2L, 3L), ArrowColumns.values(next.compute(ArrowColumns.batch(3)), "Int64"));

        RowFunctionCallback never = callback(args -> {
            throw new AssertionError("called for a batch of no rows");
        }, "String", 0, "String");
        ArrowColumn empty = never.compute(ArrowColumns.batch(0, ArrowColumns.argument("String")));
        assertEquals(0, empty.length());
        assertEquals(Collections.emptyList(), ArrowColumns.values(empty, "String"));
    }

    @Test
    @DisplayName("binary strings make a String argument a byte[]; without them it is a String")
    void binaryStrings() throws Exception {
        ArrowColumn batch = ArrowColumns.batch(1, ArrowColumns.argument("String", "héllo"));
        RowFunctionCallback asText = callback(args -> args[0].getClass().getSimpleName(), "String", 0, "String");
        assertEquals(Collections.singletonList("String"), ArrowColumns.values(asText.compute(batch), "String"));
        RowFunctionCallback asBytes = callback(args -> {
            assertArrayEquals("héllo".getBytes(StandardCharsets.UTF_8), (byte[]) args[0]);
            return ((byte[]) args[0]).length;
        }, "UInt64", ScalarFunctionCallback.BINARY_STRINGS, "String");
        assertEquals(Collections.singletonList(6L), ArrowColumns.values(asBytes.compute(batch), "Int64"));
    }

    @Test
    @DisplayName("a NULL argument arrives as null, and a null result is a NULL")
    void nulls() throws Exception {
        RowFunctionCallback describe = callback(args -> args[0] == null ? null : "got " + args[0], "Nullable(String)",
                ScalarFunctionCallback.SPECIAL_NULL_HANDLING, "Int64");
        ArrowColumn batch = ArrowColumns.batch(3, ArrowColumns.argument("Nullable(Int64)", 1L, null, 3L));
        assertEquals(Arrays.asList("got 1", null, "got 3"), ArrowColumns.values(describe.compute(batch), "String"));
    }

    @Test
    @DisplayName("an exception leaves the batch as thrown, and a result of the wrong type is named")
    void failures() {
        ArrowColumn batch = ArrowColumns.batch(2, ArrowColumns.argument("Int64", 1L, 0L));
        IOException thrown = new IOException("zero is not allowed");
        RowFunctionCallback failing = callback(args -> {
            if ((Long) args[0] == 0) {
                throw thrown;
            }
            return args[0];
        }, "Int64", 0, "Int64");
        assertSame(thrown, assertThrows(IOException.class, () -> failing.compute(batch)));

        RowFunctionCallback wrongType = callback(args -> "one", "Int64", 0, "Int64");
        ScalarFunctionException e = assertThrows(ScalarFunctionException.class, () -> wrongType.compute(batch));
        assertTrue(e.getMessage().contains("returned a java.lang.String for a Int64 result"), e.getMessage());

        RowFunctionCallback twoArguments = callback(args -> args[0], "Int64", 0, "Int64", "Int64");
        assertThrows(ScalarFunctionException.class, () -> twoArguments.compute(batch), "one column for two parameters");
    }
}
