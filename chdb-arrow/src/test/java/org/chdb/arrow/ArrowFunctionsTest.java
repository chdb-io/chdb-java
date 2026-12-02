package org.chdb.arrow;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.vector.BigIntVector;
import org.apache.arrow.vector.BitVector;
import org.apache.arrow.vector.DateDayVector;
import org.apache.arrow.vector.FieldVector;
import org.apache.arrow.vector.Float8Vector;
import org.apache.arrow.vector.TimeStampSecTZVector;
import org.apache.arrow.vector.UInt8Vector;
import org.apache.arrow.vector.VarBinaryVector;
import org.apache.arrow.vector.VarCharVector;
import org.apache.arrow.vector.complex.ListVector;
import org.chdb.internal.ChdbNative;
import org.chdb.internal.ScalarFunctionCallback;
import org.chdb.jdbc.ChdbFunctions;
import org.chdb.jdbc.ChdbFunctions.RegisteredFunction;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

/**
 * Scalar functions computed with Arrow vectors. Run with a matching libchdb and JNI shim via
 * -Dchdb.library.path, like {@code ArrowSessionTest}; the engine must have the scalar function ABI.
 */
@EnabledIfSystemProperty(named = "chdb.arrow.it", matches = "true")
class ArrowFunctionsTest {

    private final List<RegisteredFunction> registered = new ArrayList<>();
    private Connection connection;

    @BeforeEach
    void open() throws SQLException {
        connection = DriverManager.getConnection("jdbc:chdb::memory:");
        assertTrue(ChdbFunctions.isScalarFunctionSupported(),
                "engine " + ChdbNative.engineVersion() + " lacks the scalar function ABI");
    }

    @AfterEach
    void dropAndClose() throws SQLException {
        for (RegisteredFunction function : registered) {
            function.close();
        }
        connection.close();
        assertEquals(0, ScalarFunctionCallback.liveCount(), "scalar functions chDB has not destroyed");
    }

    private void register(ArrowScalarFunctionBuilder builder) throws SQLException {
        registered.add(builder.register(connection));
    }

    private static ArrowScalarFunctionBuilder function(String name, String returnType, String... parameters) {
        return ArrowFunctions.scalarFunction().withName(name).withReturnType(returnType).withParameters(parameters);
    }

    private List<String> query(String sql) throws SQLException {
        return query(connection, sql);
    }

    private static List<String> query(Connection on, String sql) throws SQLException {
        List<String> rows = new ArrayList<>();
        try (Statement statement = on.createStatement(); ResultSet rs = statement.executeQuery(sql)) {
            while (rs.next()) {
                rows.add(rs.getString(1));
            }
        }
        return rows;
    }

    private static BigIntVector longs(BufferAllocator allocator, int rows) {
        BigIntVector out = new BigIntVector("out", allocator);
        out.allocateNew(rows);
        out.setValueCount(rows);
        return out;
    }

    @Test
    void addsBatchesAcrossTheEngineThreads() throws SQLException {
        AtomicInteger batches = new AtomicInteger();
        register(function("a_add", "Int64", "Int64", "Int64").withVectorizedFunction((arguments, allocator) -> {
            batches.incrementAndGet();
            BigIntVector left = (BigIntVector) arguments.getVector(0);
            BigIntVector right = (BigIntVector) arguments.getVector(1);
            BigIntVector out = longs(allocator, arguments.getRowCount());
            for (int i = 0; i < arguments.getRowCount(); i++) {
                out.set(i, left.get(i) + right.get(i));
            }
            return out;
        }));
        assertEquals(Arrays.asList("2000001000000"),
                query("SELECT sum(a_add(toInt64(number), 1)) FROM numbers(2000000) SETTINGS max_threads = 8"));
        assertTrue(batches.get() >= 2, "one call per block, not per row: " + batches.get() + " calls");
    }

    @Test
    void zeroArgumentFunctionsAndVolatility() throws SQLException {
        AtomicLong counter = new AtomicLong();
        ArrowScalarFunction next = (arguments, allocator) -> {
            BigIntVector out = longs(allocator, arguments.getRowCount());
            for (int i = 0; i < arguments.getRowCount(); i++) {
                out.set(i, counter.incrementAndGet());
            }
            return out;
        };
        register(function("a_next", "Int64").withVectorizedFunction(next));
        register(function("a_next_volatile", "Int64").withVolatile().withVectorizedFunction(next));
        assertEquals(Arrays.asList("1"), query("SELECT count(DISTINCT a_next()) FROM numbers(5)"));
        assertEquals(Arrays.asList("5"), query("SELECT count(DISTINCT a_next_volatile()) FROM numbers(5)"));
    }

    @Test
    void stringsBinaryStringsAndReturningAnArgument() throws SQLException {
        AtomicReference<Class<?>> argument = new AtomicReference<>();
        register(function("a_echo", "String", "String").withVectorizedFunction((arguments, allocator) -> {
            argument.set(arguments.getVector(0).getClass());
            return (FieldVector) arguments.getVector(0);
        }));
        assertEquals(Arrays.asList("0", "héllo"), query("SELECT a_echo(arrayJoin(['0', 'héllo']))"));
        assertEquals(VarCharVector.class, argument.get());

        register(function("a_byte_length", "UInt64", "String").withBinaryStrings().withVectorizedFunction((arguments, allocator) -> {
            argument.set(arguments.getVector(0).getClass());
            VarBinaryVector bytes = (VarBinaryVector) arguments.getVector(0);
            UInt8Vector out = new UInt8Vector("out", allocator);
            out.allocateNew(arguments.getRowCount());
            for (int i = 0; i < arguments.getRowCount(); i++) {
                out.set(i, bytes.get(i).length);
            }
            out.setValueCount(arguments.getRowCount());
            return out;
        }));
        assertEquals(Arrays.asList("3"), query("SELECT a_byte_length(unhex('FF00FF'))"));
        assertEquals(VarBinaryVector.class, argument.get());
    }

    @Test
    void nullHandling() throws SQLException {
        AtomicLong nullsSeen = new AtomicLong();
        register(function("a_plus_one", "Int64", "Int64").withVectorizedFunction((arguments, allocator) -> {
            BigIntVector in = (BigIntVector) arguments.getVector(0);
            nullsSeen.addAndGet(in.getNullCount());
            BigIntVector out = longs(allocator, arguments.getRowCount());
            for (int i = 0; i < arguments.getRowCount(); i++) {
                out.set(i, in.get(i) + 1);
            }
            return out;
        }));
        assertEquals(Arrays.asList(null, "2", null, "4"),
                query("SELECT a_plus_one(if(number % 2 = 0, NULL, toInt64(number))) FROM numbers(4)"));
        assertEquals(0, nullsSeen.get(), "a row with a NULL argument does not reach the function by default");

        register(function("a_is_null", "Bool", "Int64").withSpecialNullHandling().withVectorizedFunction((arguments, allocator) -> {
            FieldVector in = arguments.getVector(0);
            BitVector out = new BitVector("out", allocator);
            out.allocateNew(arguments.getRowCount());
            for (int i = 0; i < arguments.getRowCount(); i++) {
                out.set(i, in.isNull(i) ? 1 : 0);
            }
            out.setValueCount(arguments.getRowCount());
            return out;
        }));
        assertEquals(Arrays.asList("false", "true", "false"),
                query("SELECT a_is_null(if(number = 1, NULL, toInt64(number))) FROM numbers(3)"));
        assertEquals(Arrays.asList("Bool"), query("SELECT toTypeName(a_is_null(toNullable(toInt64(1))))"));
    }

    @Test
    void nestedAndTemporalArgumentsArriveAsArrowTypes() throws SQLException {
        register(function("a_array_sum", "Int64", "Array(Int64)").withVectorizedFunction((arguments, allocator) -> {
            ListVector lists = (ListVector) arguments.getVector(0);
            BigIntVector elements = (BigIntVector) lists.getDataVector();
            BigIntVector out = longs(allocator, arguments.getRowCount());
            for (int i = 0; i < arguments.getRowCount(); i++) {
                long sum = 0;
                for (int j = lists.getElementStartIndex(i); j < lists.getElementEndIndex(i); j++) {
                    sum += elements.get(j);
                }
                out.set(i, sum);
            }
            return out;
        }));
        assertEquals(Arrays.asList("6", "0"), query("SELECT a_array_sum(arrayJoin([[1, 2, 3], []]))"));

        AtomicReference<String> zone = new AtomicReference<>();
        register(function("a_seconds", "Int64", "DateTime('Asia/Shanghai')", "Date").withVectorizedFunction((arguments, allocator) -> {
            TimeStampSecTZVector times = (TimeStampSecTZVector) arguments.getVector(0);
            DateDayVector days = (DateDayVector) arguments.getVector(1);
            zone.set(times.getTimeZone());
            BigIntVector out = longs(allocator, arguments.getRowCount());
            for (int i = 0; i < arguments.getRowCount(); i++) {
                out.set(i, times.get(i) - days.get(i) * 86400L);
            }
            return out;
        }));
        assertEquals(Arrays.asList("10800"),
                query("SELECT a_seconds(toDateTime('2024-01-02 11:00:00', 'Asia/Shanghai'), toDate('2024-01-02'))"));
        assertEquals("Asia/Shanghai", zone.get());
    }

    @Test
    void resultsConvertToTheDeclaredType() throws SQLException {
        // Any Arrow type chDB converts without loss: a float64 for Float32, text for a Decimal.
        register(function("a_third", "Float32", "Float64").withVectorizedFunction((arguments, allocator) -> {
            Float8Vector in = (Float8Vector) arguments.getVector(0);
            Float8Vector out = new Float8Vector("out", allocator);
            out.allocateNew(arguments.getRowCount());
            for (int i = 0; i < arguments.getRowCount(); i++) {
                out.set(i, in.get(i) / 3);
            }
            out.setValueCount(arguments.getRowCount());
            return out;
        }));
        assertEquals(Arrays.asList("Float32"), query("SELECT toTypeName(a_third(1))"));
        register(function("a_price", "Decimal(10, 2)", "Int64").withVectorizedFunction((arguments, allocator) -> {
            VarCharVector out = new VarCharVector("out", allocator);
            out.allocateNew(arguments.getRowCount());
            for (int i = 0; i < arguments.getRowCount(); i++) {
                out.set(i, "12.34".getBytes(StandardCharsets.UTF_8));
            }
            out.setValueCount(arguments.getRowCount());
            return out;
        }));
        assertEquals(Arrays.asList("12.34"), query("SELECT toString(a_price(1))"));
    }

    @Test
    void failuresBecomeQueryErrors() throws SQLException {
        register(function("a_throws", "Int64", "Int64").withVectorizedFunction((arguments, allocator) -> {
            throw new IllegalStateException("no batches today");
        }));
        register(function("a_null", "Int64", "Int64").withVectorizedFunction((arguments, allocator) -> null));
        register(function("a_long", "Int64", "Int64").withVectorizedFunction((arguments, allocator) ->
                longs(allocator, arguments.getRowCount() + 1)));
        SQLException thrown = assertThrows(SQLException.class, () -> query("SELECT a_throws(1)"));
        assertTrue(thrown.getMessage().contains("java.lang.IllegalStateException: no batches today"), thrown.getMessage());
        SQLException nothing = assertThrows(SQLException.class, () -> query("SELECT a_null(1)"));
        assertTrue(nothing.getMessage().contains("returned null instead of a vector"), nothing.getMessage());
        SQLException tooLong = assertThrows(SQLException.class, () -> query("SELECT a_long(1)"));
        assertTrue(tooLong.getMessage().contains("returned 2 values for a batch of 1 rows"), tooLong.getMessage());
        assertEquals(Arrays.asList("1"), query("SELECT 1"));
    }

    @Test
    void concurrentQueriesShareTheFunction() throws Exception {
        register(function("a_double", "Int64", "Int64").withVectorizedFunction((arguments, allocator) -> {
            BigIntVector in = (BigIntVector) arguments.getVector(0);
            BigIntVector out = longs(allocator, arguments.getRowCount());
            for (int i = 0; i < arguments.getRowCount(); i++) {
                out.set(i, in.get(i) * 2);
            }
            return out;
        }));
        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            List<Future<List<String>>> results = new ArrayList<>();
            for (int t = 0; t < 4; t++) {
                results.add(pool.submit(() -> {
                    try (Connection own = DriverManager.getConnection("jdbc:chdb::memory:")) {
                        List<String> last = null;
                        for (int run = 0; run < 3; run++) {
                            last = query(own, "SELECT sum(a_double(toInt64(number))) FROM numbers(300000)");
                        }
                        return last;
                    }
                }));
            }
            for (Future<List<String>> result : results) {
                assertEquals(Arrays.asList("89999700000"), result.get(60, TimeUnit.SECONDS));
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void theAllocatorIsEmptyOnceTheFunctionIsDropped() throws SQLException {
        AtomicReference<BufferAllocator> used = new AtomicReference<>();
        RegisteredFunction function = function("a_length", "Int64", "String").withVectorizedFunction((arguments, allocator) -> {
            used.set(allocator);
            VarCharVector in = (VarCharVector) arguments.getVector(0);
            BigIntVector out = longs(allocator, arguments.getRowCount());
            for (int i = 0; i < arguments.getRowCount(); i++) {
                out.set(i, in.get(i).length);
            }
            return out;
        }).register(connection);
        assertEquals(Arrays.asList("10"), query("SELECT sum(a_length(toString(number))) FROM numbers(10)"));
        assertEquals(1, ScalarFunctionCallback.liveCount());
        function.close();
        // The imported arguments went back to chDB and chDB released every exported result, so the
        // allocator closed with nothing in it.
        assertEquals(0, ScalarFunctionCallback.liveCount());
        assertEquals(0, used.get().getAllocatedMemory());
    }
}
