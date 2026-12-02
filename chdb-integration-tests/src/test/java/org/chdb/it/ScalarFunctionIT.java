package org.chdb.it;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.chdb.internal.ChdbNative;
import org.chdb.internal.ScalarFunctionCallback;
import org.chdb.jdbc.ChdbFunctions;
import org.chdb.jdbc.ChdbFunctions.RegisteredFunction;
import org.chdb.jdbc.ChdbScalarFunctionBuilder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Scalar functions computed one row at a time, against the real engine.
 *
 * <p>Every function a test registers is dropped after it, and {@link NativeTestBase} then checks
 * that chDB destroyed them all: a registration chDB still holds is a leaked global reference.
 * The engine must have the scalar function ABI; a run against one without it fails here rather
 * than skipping, as the Arrow tests do for their ABI.
 */
@Timeout(value = 2, unit = TimeUnit.MINUTES)
class ScalarFunctionIT extends NativeTestBase {

    private final List<RegisteredFunction> registered = new ArrayList<>();
    private Connection connection;

    @BeforeAll
    static void engineHasTheAbi() throws SQLException {
        // Asserted rather than trusted: a libchdb picked up from anywhere but the staged pair
        // would make every result below meaningless.
        assertEquals(System.getProperty("chdb.it.engine.version"), ChdbNative.engineVersion());
        assertTrue(ChdbFunctions.isScalarFunctionSupported(), "the pinned engine must export the scalar function ABI");
    }

    @BeforeEach
    void open() throws SQLException {
        connection = openMemory();
    }

    @AfterEach
    void dropAndClose() throws SQLException {
        for (RegisteredFunction function : registered) {
            function.close();
        }
        connection.close();
        // Dropped with no query using them, so chDB destroys them inside the drop.
        assertEquals(0, ScalarFunctionCallback.liveCount(), "scalar functions chDB has not destroyed");
    }

    private RegisteredFunction register(ChdbScalarFunctionBuilder builder) throws SQLException {
        RegisteredFunction function = builder.register(connection);
        registered.add(function);
        return function;
    }

    private static ChdbScalarFunctionBuilder function(String name, String returnType, String... parameters) {
        return ChdbFunctions.scalarFunction().withName(name).withReturnType(returnType).withParameters(parameters);
    }

    /** The first column of every row, as text. */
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

    private Object single(String sql) throws SQLException {
        try (Statement statement = connection.createStatement(); ResultSet rs = statement.executeQuery(sql)) {
            assertTrue(rs.next());
            return rs.getObject(1);
        }
    }

    private SQLException failure(String sql) {
        return assertThrows(SQLException.class, () -> query(sql), sql);
    }

    private static void assertContains(String expected, Throwable failure) {
        assertTrue(failure.getMessage().contains(expected), "expected \"" + expected + "\" in: " + failure.getMessage());
    }

    @Test
    @DisplayName("functions of zero, one, two and any number of arguments")
    void arities() throws SQLException {
        register(function("j_answer", "Int64").withFunction(() -> 42L));
        register(function("j_plus_one", "Int64", "Int64").withFunction((Long x) -> x + 1));
        register(function("j_add", "Int64", "Int64", "Int64").withFunction((Long x, Long y) -> x + y));
        register(function("j_join", "String", "String", "String", "String")
                .withRowFunction(args -> args[0] + "-" + args[1] + "-" + args[2]));

        assertEquals(Arrays.asList("42"), query("SELECT j_answer()"));
        assertEquals(Arrays.asList("1", "2", "3"), query("SELECT j_plus_one(toInt64(number)) FROM numbers(3)"));
        assertEquals(Arrays.asList("10"), query("SELECT j_add(4, 6)"));
        assertEquals(Arrays.asList("a-b-c"), query("SELECT j_join('a', 'b', 'c')"));
        assertEquals(Arrays.asList("Int64"), query("SELECT toTypeName(j_plus_one(1))"));
    }

    @Test
    @DisplayName("integer and float arguments arrive as their getObject types, and convert from narrower columns")
    void numbers() throws SQLException {
        AtomicReference<Class<?>> seen = new AtomicReference<>();
        register(function("j_int32", "Int32", "Int32").withFunction((Integer x) -> {
            seen.set(x.getClass());
            return x * 2;
        }));
        assertEquals(-14, single("SELECT j_int32(toInt32(-7))"));
        assertEquals(Integer.class, seen.get());

        // An Int32 column converts to an Int64 parameter; a UInt64 one does not, and says so.
        register(function("j_int64", "Int64", "Int64").withFunction((Long x) -> x));
        assertEquals(Arrays.asList("-5"), query("SELECT j_int64(toInt32(-5))"));
        assertContains("does not convert to the declared Int64", failure("SELECT j_int64(toUInt64(1))"));

        // UInt64 beyond Long.MAX_VALUE, both ways, as BigInteger.
        register(function("j_uint64", "UInt64", "UInt64").withFunction((BigInteger x) -> x.subtract(BigInteger.ONE)));
        assertEquals(Arrays.asList("18446744073709551614"), query("SELECT j_uint64(toUInt64('18446744073709551615'))"));

        register(function("j_half", "Float64", "Float64").withFunction((Double x) -> x / 2));
        assertEquals(Arrays.asList("1.25"), query("SELECT j_half(2.5)"));

        // A result is narrowed to the declared type, and one that does not fit fails the query.
        register(function("j_times_hundred", "UInt8", "Int64").withFunction((Long x) -> x * 100));
        assertEquals(Arrays.asList("200"), query("SELECT j_times_hundred(2)"));
        assertContains("while converting the result of Scalar function 'j_times_hundred'",
                failure("SELECT j_times_hundred(3)"));
    }

    @Test
    @DisplayName("Bool and String, with UTF-8 intact, and binary strings as byte[]")
    void boolsAndStrings() throws SQLException {
        register(function("j_not", "Bool", "Bool").withFunction((Boolean b) -> !b));
        assertEquals(Arrays.asList("true", "false"), query("SELECT j_not(toBool(number)) FROM numbers(2)"));

        register(function("j_upper", "String", "String").withFunction((String s) -> s.toUpperCase()));
        assertEquals(Arrays.asList("HÉLLO 😀"), query("SELECT j_upper('héllo 😀')"));
        // Text that is not valid UTF-8 cannot become a String...
        assertContains("not valid UTF-8", failure("SELECT j_upper(unhex('FF'))"));

        // ...which binary strings are for.
        register(function("j_byte_length", "UInt64", "String").withBinaryStrings()
                .withFunction((byte[] bytes) -> (long) bytes.length));
        assertEquals(Arrays.asList("3", "6"), query("SELECT j_byte_length(arrayJoin([unhex('FF00FF'), 'héllo']))"));
        register(function("j_reverse_bytes", "String", "String").withBinaryStrings().withFunction((byte[] bytes) -> {
            byte[] out = new byte[bytes.length];
            for (int i = 0; i < bytes.length; i++) {
                out[i] = bytes[bytes.length - 1 - i];
            }
            return out;
        }));
        assertEquals(Arrays.asList("00FF01"), query("SELECT hex(j_reverse_bytes(unhex('01FF00')))"));

        // A FixedString keeps its padding, and fails like a String when it is not valid UTF-8:
        // chDB passes its bytes unchecked, so the driver checks them.
        register(function("j_length", "UInt64", "FixedString(4)").withFunction((String s) -> (long) s.length()));
        assertEquals(Arrays.asList("4"), query("SELECT j_length(toFixedString('ab', 4))"));
        assertContains("a FixedString argument is not valid UTF-8", failure("SELECT j_length(toFixedString(unhex('FFFE'), 4))"));
    }

    @Test
    @DisplayName("dates as LocalDate and timestamps as Instant, back into the declared zone")
    void temporal() throws SQLException {
        register(function("j_next_day", "Date32", "Date32").withFunction((LocalDate d) -> d.plusDays(1)));
        assertEquals(Arrays.asList("1900-01-02"), query("SELECT j_next_day(toDate32('1900-01-01'))"));
        register(function("j_day_of", "Date", "Date").withFunction((LocalDate d) -> d));
        assertEquals(Arrays.asList("2024-02-29"), query("SELECT j_day_of(toDate('2024-02-29'))"));

        AtomicReference<Object> seen = new AtomicReference<>();
        register(function("j_later", "DateTime('Asia/Shanghai')", "DateTime('Asia/Shanghai')")
                .withFunction((Instant t) -> {
                    seen.set(t);
                    return t.plus(Duration.ofHours(1));
                }));
        assertEquals(Arrays.asList("2024-01-02 12:04:05"),
                query("SELECT toString(j_later(toDateTime('2024-01-02 11:04:05', 'Asia/Shanghai')))"));
        assertEquals(Instant.parse("2024-01-02T03:04:05Z"), seen.get());

        register(function("j_millis", "DateTime64(3, 'UTC')", "DateTime64(3, 'UTC')")
                .withFunction((Instant t) -> t.plusMillis(1)));
        assertEquals(Arrays.asList("2024-01-02 03:04:05.679"),
                query("SELECT toString(j_millis(toDateTime64('2024-01-02 03:04:05.678', 3, 'UTC')))"));
    }

    @Test
    @DisplayName("Decimal, UUID, IPv4, IPv6, Enum and Int128 as their Java types")
    void otherScalars() throws Exception {
        register(function("j_double_decimal", "Decimal(18, 4)", "Decimal(18, 4)")
                .withFunction((BigDecimal d) -> d.multiply(BigDecimal.valueOf(2))));
        assertEquals(Arrays.asList("-24.6912"), query("SELECT toString(j_double_decimal(toDecimal64('-12.3456', 4)))"));

        UUID uuid = UUID.fromString("123e4567-e89b-12d3-a456-426614174000");
        register(function("j_uuid", "UUID", "UUID").withFunction((UUID u) -> {
            assertEquals(uuid, u);
            return new UUID(u.getLeastSignificantBits(), u.getMostSignificantBits());
        }));
        assertEquals(Arrays.asList("a4564266-1417-4000-123e-4567e89b12d3"),
                query("SELECT toString(j_uuid(toUUID('" + uuid + "')))"));

        register(function("j_ip", "String", "IPv4", "IPv6")
                .withFunction((InetAddress v4, InetAddress v6) -> v4.getHostAddress() + " " + v6.getHostAddress()));
        assertEquals(Arrays.asList(InetAddress.getByName("192.168.1.1").getHostAddress() + " "
                        + InetAddress.getByName("2001:db8::1").getHostAddress()),
                query("SELECT j_ip(toIPv4('192.168.1.1'), toIPv6('2001:db8::1'))"));
        register(function("j_next_ip", "IPv4", "IPv4").withFunction((InetAddress a) -> {
            byte[] bytes = a.getAddress();
            bytes[3]++;
            try {
                return InetAddress.getByAddress(bytes);
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
        }));
        assertEquals(Arrays.asList("10.0.0.2"), query("SELECT toString(j_next_ip(toIPv4('10.0.0.1')))"));

        register(function("j_label", "Enum8('low' = 1, 'high' = 2)", "Enum8('low' = 1, 'high' = 2)")
                .withFunction((String label) -> label.equals("low") ? "high" : "low"));
        assertEquals(Arrays.asList("high"),
                query("SELECT toString(j_label(CAST('low', 'Enum8(\\'low\\' = 1, \\'high\\' = 2)')))"));

        register(function("j_int128", "Int128", "Int128").withFunction((BigInteger x) -> x.negate()));
        assertEquals(Arrays.asList("-170141183460469231731687303715884105727"),
                query("SELECT toString(j_int128(toInt128('170141183460469231731687303715884105727')))"));
    }

    @Test
    @DisplayName("Array, Map and Tuple as List, Map and Object[], both ways")
    void nested() throws SQLException {
        register(function("j_sum", "Int64", "Array(Int64)").withFunction((List<Long> values) -> {
            long sum = 0;
            for (Long value : values) {
                sum += value;
            }
            return sum;
        }));
        assertEquals(Arrays.asList("6"), query("SELECT j_sum([1, 2, 3])"));
        register(function("j_split", "Array(String)", "String").withFunction((String s) -> Arrays.asList(s.split(","))));
        assertEquals(Arrays.asList("['a','b','c']"), query("SELECT toString(j_split('a,b,c'))"));
        register(function("j_squares", "Array(Nullable(Int64))", "Int64").withFunction((Long n) -> {
            Long[] out = new Long[(int) (long) n];
            for (int i = 0; i < out.length; i++) {
                out[i] = i % 2 == 0 ? (long) i * i : null;
            }
            return out;
        }));
        assertEquals(Arrays.asList("[0,NULL,4]"), query("SELECT toString(j_squares(3))"));

        register(function("j_keys", "String", "Map(String, Int64)").withFunction((Map<String, Long> map) -> map.toString()));
        assertEquals(Arrays.asList("{k=1, j=2}"), query("SELECT j_keys(map('k', 1, 'j', 2))"));
        register(function("j_inverse", "Map(Int64, String)", "Map(String, Int64)").withFunction((Map<String, Long> map) -> {
            Map<Long, String> out = new LinkedHashMap<>();
            map.forEach((key, value) -> out.put(value, key));
            return out;
        }));
        assertEquals(Arrays.asList("{1:'k',2:'j'}"), query("SELECT toString(j_inverse(map('k', 1, 'j', 2)))"));

        register(function("j_swap", "Tuple(String, Int64)", "Tuple(a Int64, b String)")
                .withFunction((Object[] tuple) -> new Object[] {tuple[1], tuple[0]}));
        assertEquals(Arrays.asList("('x',7)"), query("SELECT toString(j_swap((7, 'x')))"));
    }

    @Test
    @DisplayName("a null result is NULL for a Nullable type, and an error otherwise")
    void nullableResults() throws SQLException {
        register(function("j_maybe", "Nullable(String)", "Int64")
                .withFunction((Long x) -> x % 2 == 0 ? null : "odd " + x));
        assertEquals(Arrays.asList(null, "odd 1", null), query("SELECT j_maybe(toInt64(number)) FROM numbers(3)"));
        assertEquals(Arrays.asList("Nullable(String)"), query("SELECT toTypeName(j_maybe(1))"));

        register(function("j_never_null", "String", "Int64").withFunction((Long x) -> null));
        assertContains("Cannot convert NULL value to non-Nullable type", failure("SELECT j_never_null(1)"));
    }

    @Test
    @DisplayName("by default a row with a NULL argument yields NULL without a call")
    void nullsSkippedByDefault() throws SQLException {
        AtomicInteger calls = new AtomicInteger();
        AtomicInteger nulls = new AtomicInteger();
        register(function("j_counted", "Int64", "Int64").withRowFunction(args -> {
            calls.incrementAndGet();
            if (args[0] == null) {
                nulls.incrementAndGet();
            }
            return (Long) args[0] + 1;
        }));
        assertEquals(Arrays.asList(null, "2", null, "4"),
                query("SELECT j_counted(if(number % 2 = 0, NULL, toInt64(number))) FROM numbers(4)"));
        assertEquals(2, calls.get());
        assertEquals(0, nulls.get());
        assertEquals(Arrays.asList("Nullable(Int64)"), query("SELECT toTypeName(j_counted(toNullable(toInt64(1))))"));
    }

    @Test
    @DisplayName("with special NULL handling the function sees NULLs, and the type stays as declared")
    void specialNullHandling() throws SQLException {
        register(function("j_is_null", "Bool", "String").withSpecialNullHandling()
                .withFunction((String s) -> s == null));
        assertEquals(Arrays.asList("false", "true", "false"),
                query("SELECT j_is_null(if(number = 1, NULL, 'a')) FROM numbers(3)"));
        assertEquals(Arrays.asList("Bool"), query("SELECT toTypeName(j_is_null(toNullable('a')))"));
        assertEquals(Arrays.asList("true"), query("SELECT j_is_null(NULL)"));
    }

    @Test
    @DisplayName("a deterministic function without arguments is evaluated once; a volatile one per row")
    void volatility() throws SQLException {
        AtomicInteger counter = new AtomicInteger();
        register(function("j_next", "Int64").withFunction(() -> (long) counter.incrementAndGet()));
        register(function("j_next_volatile", "Int64").withVolatile().withFunction(() -> (long) counter.incrementAndGet()));
        assertEquals(Arrays.asList("1"), query("SELECT count(DISTINCT j_next()) FROM numbers(5)"));
        assertEquals(Arrays.asList("5"), query("SELECT count(DISTINCT j_next_volatile()) FROM numbers(5)"));
    }

    @Test
    @DisplayName("an exception fails the query with its message, and the connection carries on")
    void exceptions() throws SQLException {
        register(function("j_fail", "Int64", "Int64").withFunction((Long x) -> {
            if (x == 0) {
                throw new IllegalArgumentException("zero is not allowed");
            }
            return x;
        }));
        SQLException e = failure("SELECT j_fail(toInt64(number)) FROM numbers(2)");
        assertContains("java.lang.IllegalArgumentException: zero is not allowed", e);
        assertContains("UDF_EXECUTION_FAILED", e);
        // Short-circuit evaluation keeps the rows a branch does not take away from the function.
        assertEquals(Arrays.asList("-1", "1"), query("SELECT if(number > 0, j_fail(toInt64(number)), -1) FROM numbers(2)"));

        register(function("j_checked", "Int64", "Int64").withRowFunction(args -> {
            throw new IOException("checked, from a row function");
        }));
        assertContains("java.io.IOException: checked, from a row function", failure("SELECT j_checked(1)"));
        register(function("j_npe", "Int64", "Int64").withRowFunction(args -> ((String) null).length()));
        assertContains("java.lang.NullPointerException", failure("SELECT j_npe(1)"));
        register(function("j_overflow", "Int64", "Int64").withRowFunction(args -> {
            throw new StackOverflowError("deliberate");
        }));
        assertContains("java.lang.StackOverflowError: deliberate", failure("SELECT j_overflow(1)"));
        register(function("j_wrong_type", "Int64", "Int64").withFunction((Long x) -> "not a number"));
        assertContains("returned a java.lang.String for a Int64 result", failure("SELECT j_wrong_type(1)"));
        register(function("j_wrong_parameter", "Int64", "Int64").withFunction((Integer x) -> x));
        assertContains("ClassCastException", failure("SELECT j_wrong_parameter(1)"));

        assertEquals(Arrays.asList("1"), query("SELECT 1"));
    }

    @Test
    @DisplayName("an unknown type, a type without an Arrow form, and a taken name fail registration")
    void registrationFailures() throws SQLException {
        assertContains("NotAType", assertThrows(SQLException.class,
                () -> register(function("j_bad_type", "Int64", "NotAType").withRowFunction(args -> 1L))));
        assertContains("has no Arrow form", assertThrows(SQLException.class,
                () -> register(function("j_bad_return", "AggregateFunction(sum, UInt64)", "Int64").withRowFunction(args -> 1L))));
        assertContains("a built-in function with that name already exists", assertThrows(SQLException.class,
                () -> register(function("plus", "Int64", "Int64").withFunction((Long x) -> x))));
        // Built-in names are matched as SQL matches them, case-insensitively where SQL does.
        assertContains("a built-in function with that name already exists", assertThrows(SQLException.class,
                () -> register(function("LOWER", "String", "String").withFunction((String s) -> s))));
        assertContains("an aggregate function with that name already exists", assertThrows(SQLException.class,
                () -> register(function("sum", "Int64", "Int64").withFunction((Long x) -> x))));
        register(function("j_once", "Int64", "Int64").withFunction((Long x) -> x));
        assertContains("is already registered", assertThrows(SQLException.class,
                () -> register(function("j_once", "Int64", "Int64").withFunction((Long x) -> x))));
        // A parameter type no Java value is read as is refused before chDB sees it.
        assertThrows(SQLFeatureNotSupportedException.class,
                () -> register(function("j_time", "String", "Time").withRowFunction(args -> "x")));
        assertEquals(1, ScalarFunctionCallback.liveCount(), "a refused registration leaves nothing registered");
    }

    @Test
    @DisplayName("drop, drop again, and register the name anew")
    void dropAndReRegister() throws SQLException {
        RegisteredFunction first = register(function("j_versioned", "Int64", "Int64").withFunction((Long x) -> x + 1));
        assertEquals(Arrays.asList("2"), query("SELECT j_versioned(1)"));
        ChdbFunctions.dropScalarFunction("j_versioned");
        assertEquals(0, ScalarFunctionCallback.liveCount(), "dropping destroys the function at once when no query uses it");
        assertContains("UNKNOWN_FUNCTION", failure("SELECT j_versioned(1)"));
        assertContains("is not registered", assertThrows(SQLException.class, () -> ChdbFunctions.dropScalarFunction("j_versioned")));

        RegisteredFunction second = register(function("j_versioned", "Int64", "Int64").withFunction((Long x) -> x + 2));
        assertEquals(Arrays.asList("3"), query("SELECT j_versioned(1)"));
        // The first registration's handle no longer owns the name, so closing it drops nothing.
        first.close();
        assertEquals(Arrays.asList("3"), query("SELECT j_versioned(1)"));
        second.close();
        second.close();
        assertContains("UNKNOWN_FUNCTION", failure("SELECT j_versioned(1)"));
    }

    @Test
    @DisplayName("the brief's multi-threaded query gives the right sum")
    void largeParallelQuery() throws SQLException {
        register(function("j_plus_one", "Int64", "Int64").withFunction((Long x) -> x + 1));
        assertEquals(Arrays.asList("2000001000000"),
                query("SELECT sum(j_plus_one(toInt64(number))) FROM numbers(2000000) SETTINGS max_threads = 8"));
        assertEquals(Arrays.asList("500000500000"), query(
                "SELECT sum(j_plus_one(toInt64(number))) FROM numbers_mt(1000000) SETTINGS max_threads = 8, max_block_size = 8192"));
    }

    @Test
    @DisplayName("queries from several Java threads run the function on several engine threads at once")
    void concurrentQueries() throws Exception {
        int threads = 4;
        // Each query calls the function on exactly one row with number = 0, which waits for the
        // other queries' calls: the barrier only trips if all four run at the same time.
        CyclicBarrier together = new CyclicBarrier(threads);
        register(function("j_meet", "Int64", "Int64").withFunction((Long x) -> {
            if (x == 0) {
                try {
                    together.await(30, TimeUnit.SECONDS);
                } catch (Exception e) {
                    throw new IllegalStateException("the calls did not run concurrently", e);
                }
            }
            return x * 2;
        }));
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            List<Future<List<String>>> results = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                results.add(pool.submit(() -> {
                    try (Connection own = openMemory()) {
                        return query(own, "SELECT sum(j_meet(toInt64(number))) FROM numbers(100000)");
                    }
                }));
            }
            for (Future<List<String>> result : results) {
                assertEquals(Arrays.asList("9999900000"), result.get(60, TimeUnit.SECONDS));
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("a function is the process's: every connection sees it, and it outlives the one that registered it")
    void processWide() throws SQLException {
        RegisteredFunction function;
        try (Connection registering = openMemory()) {
            function = ChdbFunctions.scalarFunction().withName("j_shared").withParameter("Int64").withReturnType("Int64")
                    .withFunction((Long x) -> x * 10).register(registering);
        }
        registered.add(function);
        try (Connection later = openMemory()) {
            assertEquals(Arrays.asList("70"), query(later, "SELECT j_shared(7)"));
        }
        // Through a connection that only wraps a chDB one, as a pool's proxy does.
        Connection wrapper = (Connection) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[] {Connection.class}, (proxy, method, args) -> method.invoke(connection, args));
        registered.add(ChdbFunctions.scalarFunction().withName("j_through_wrapper").withReturnType("Int64")
                .withFunction(() -> 1L).register(wrapper));
        assertEquals(Arrays.asList("1"), query("SELECT j_through_wrapper()"));

        // Dropping needs no connection at all, even when none is open and the engine has gone.
        connection.close();
        function.close();
        connection = openMemory();
        assertContains("UNKNOWN_FUNCTION", failure("SELECT j_shared(7)"));
        // What was not dropped survived the engine going and coming back.
        assertEquals(Arrays.asList("1"), query("SELECT j_through_wrapper()"));
    }

    @Test
    @DisplayName("SQL from inside a function is refused, not left to deadlock")
    void noChdbInsideAFunction() throws SQLException {
        Connection other = openMemory();
        try {
            register(function("j_same_connection", "Int64", "Int64").withRowFunction(args -> query(connection, "SELECT 1").size()));
            register(function("j_other_connection", "Int64", "Int64").withRowFunction(args -> query(other, "SELECT 1").size()));
            register(function("j_new_connection", "Int64", "Int64").withRowFunction(args -> {
                openMemory().close();
                return 1L;
            }));
            register(function("j_drop_inside", "Int64", "Int64").withRowFunction(args -> {
                ChdbFunctions.dropScalarFunction("j_same_connection");
                return 1L;
            }));
            for (String name : new String[] {"j_same_connection", "j_other_connection", "j_new_connection", "j_drop_inside"}) {
                assertContains("from inside a scalar function", failure("SELECT " + name + "(1)"));
            }
            assertEquals(Arrays.asList("1"), query(other, "SELECT 1"));
        } finally {
            other.close();
        }
    }

    @Test
    @DisplayName("a function is released once dropped, and not before")
    void releasedAfterDrop() throws SQLException {
        assertEquals(0, ScalarFunctionCallback.liveCount());
        RegisteredFunction function = register(function("j_counted_release", "String", "String")
                .withFunction((String s) -> new String(s.getBytes(StandardCharsets.UTF_8), StandardCharsets.UTF_8)));
        assertEquals(1, ScalarFunctionCallback.liveCount());
        assertEquals(Arrays.asList("x"), query("SELECT j_counted_release('x')"));
        assertEquals(1, ScalarFunctionCallback.liveCount(), "a query does not release it");
        function.close();
        assertEquals(0, ScalarFunctionCallback.liveCount());
    }
}
