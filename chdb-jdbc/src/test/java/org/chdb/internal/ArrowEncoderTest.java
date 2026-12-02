package org.chdb.internal;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.net.InetAddress;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TimeZone;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * The result encoder: which Arrow type each declared return type is sent as, the buffers it
 * builds, and the Java values it refuses. That chDB reads these back as the declared type is the
 * integration suite's to show; the conversions it relies on were measured on v26.11.2-rc.3.
 */
class ArrowEncoderTest {

    private static ArrowColumn encode(String type, Object... values) {
        return ArrowEncoder.forType(ClickHouseType.parse(type)).encode(values);
    }

    private static ByteBuffer buffer(ArrowColumn column, int index) {
        return ByteBuffer.wrap(column.buffers[index]).order(ByteOrder.nativeOrder());
    }

    /** The values of a utf8 or binary column, as text. */
    private static List<String> texts(ArrowColumn column) {
        ByteBuffer offsets = buffer(column, 1);
        String[] out = new String[column.length];
        for (int i = 0; i < column.length; i++) {
            int start = offsets.getInt(i * 4);
            int end = offsets.getInt((i + 1) * 4);
            out[i] = column.isNull(i) ? null : new String(column.buffers[2], start, end - start, StandardCharsets.UTF_8);
        }
        return Arrays.asList(out);
    }

    @Test
    @DisplayName("every integer type is sent as int64, from any integral Java type")
    void integers() {
        for (String type : new String[] {"Int8", "Int64", "UInt8", "UInt64", "Int128", "Nullable(UInt32)", "IntervalDay"}) {
            ArrowColumn column = encode(type, (byte) 1, (short) 2, 3, 4L, BigInteger.valueOf(-5), null);
            assertEquals("l", column.format, type);
            assertEquals(6, column.length);
            assertEquals(1, column.nullCount);
            assertTrue(column.nullable);
            ByteBuffer data = buffer(column, 1);
            assertEquals(4L, data.getLong(3 * 8));
            assertEquals(-5L, data.getLong(4 * 8));
            assertTrue(column.isNull(5));
            assertFalse(column.isNull(0));
        }
    }

    @Test
    @DisplayName("a BigInteger beyond 64 bits sends the whole batch as decimal text, which chDB parses")
    void wideIntegers() {
        BigInteger big = new BigInteger("18446744073709551615");
        ArrowColumn column = encode("UInt64", 1L, big, null);
        assertEquals("u", column.format);
        assertEquals(Arrays.asList("1", "18446744073709551615", null), texts(column));
    }

    @Test
    @DisplayName("an integer type refuses what is not an integer, naming the type and what it takes")
    void integerMismatch() {
        ScalarFunctionException e = assertThrows(ScalarFunctionException.class, () -> encode("Int64", 1L, "2"));
        assertTrue(e.getMessage().contains("java.lang.String for a Int64 result"), e.getMessage());
        assertTrue(e.getMessage().contains("Long"), e.getMessage());
        assertThrows(ScalarFunctionException.class, () -> encode("Int32", 1.5));
    }

    @Test
    @DisplayName("floats take any Number, booleans only Boolean")
    void floatsAndBooleans() {
        ArrowColumn floats = encode("Float32", 1, 2.5f, 3.25);
        assertEquals("g", floats.format);
        assertEquals(2.5, buffer(floats, 1).getDouble(8));
        assertThrows(ScalarFunctionException.class, () -> encode("Float64", "1"));

        ArrowColumn bools = encode("Bool", true, false, null, true);
        assertEquals("b", bools.format);
        assertTrue(ArrowColumn.bit(bools.buffers[1], 0));
        assertFalse(ArrowColumn.bit(bools.buffers[1], 1));
        assertTrue(ArrowColumn.bit(bools.buffers[1], 3));
        assertTrue(bools.isNull(2));
        assertThrows(ScalarFunctionException.class, () -> encode("Bool", 1));
    }

    @Test
    @DisplayName("strings are utf8, unless a byte[] is among them, which makes the batch binary")
    void strings() {
        ArrowColumn text = encode("String", "héllo", "", null);
        assertEquals("u", text.format);
        assertEquals(Arrays.asList("héllo", "", null), texts(text));
        // A CharSequence is text too.
        assertEquals("u", encode("FixedString(3)", new StringBuilder("ab")).format);

        ArrowColumn binary = encode("String", "a", new byte[] {(byte) 0xff});
        assertEquals("z", binary.format);
        assertArrayEquals(new byte[] {'a', (byte) 0xff}, binary.buffers[2]);
        assertNull(binary.buffers[0], "no nulls, no validity bitmap");
        assertThrows(ScalarFunctionException.class, () -> encode("String", 1));
    }

    @Test
    @DisplayName("Decimal, UUID, IPv4 and IPv6 go as text, from their Java types or a String")
    void text() throws Exception {
        ArrowColumn decimals = encode("Decimal(10, 2)", new BigDecimal("1E+3"), 12, 0.1, "7.5");
        assertEquals("u", decimals.format);
        // Plain notation: ClickHouse does not parse an exponent.
        assertEquals(Arrays.asList("1000", "12", "0.1", "7.5"), texts(decimals));

        UUID uuid = UUID.fromString("123e4567-e89b-12d3-a456-426614174000");
        assertEquals(Arrays.asList(uuid.toString(), "00000000-0000-0000-0000-000000000000"),
                texts(encode("UUID", uuid, "00000000-0000-0000-0000-000000000000")));
        assertEquals(Collections.singletonList("1.2.3.4"), texts(encode("IPv4", InetAddress.getByName("1.2.3.4"))));
        assertThrows(ScalarFunctionException.class, () -> encode("UUID", 5L));
        assertThrows(ScalarFunctionException.class, () -> encode("Enum8('a' = 1)", 1));
    }

    @Test
    @DisplayName("a type without a mapping of its own takes a String for chDB to parse")
    void otherTypes() {
        assertEquals(Collections.singletonList("{\"a\":1}"), texts(encode("JSON", "{\"a\":1}")));
        assertEquals("u", encode("Time", "01:02:03").format);
        ScalarFunctionException e = assertThrows(ScalarFunctionException.class, () -> encode("Variant(Int64, String)", 1L));
        assertTrue(e.getMessage().contains("chDB parses as Variant(Int64, String)"), e.getMessage());
    }

    @Test
    @DisplayName("dates are date32 days; DateTime and DateTime64 are timestamps in the declared precision")
    void temporal() {
        ArrowColumn dates = encode("Date32", LocalDate.of(1900, 1, 1));
        assertEquals("tdD", dates.format);
        assertEquals(-25567, buffer(dates, 1).getInt(0));
        assertThrows(ScalarFunctionException.class, () -> encode("Date", "2024-01-02"));

        Instant instant = Instant.parse("2024-01-02T03:04:05.678912345Z");
        ArrowColumn seconds = encode("DateTime('Asia/Shanghai')", instant);
        assertEquals("tss:UTC", seconds.format);
        assertEquals(1704164645L, buffer(seconds, 1).getLong(0));
        assertEquals("tsm:UTC", encode("DateTime64(3)", instant).format);
        assertEquals(1704164645678L, buffer(encode("DateTime64(3)", instant), 1).getLong(0));
        assertEquals(1704164645678912L, buffer(encode("DateTime64(6)", instant), 1).getLong(0));
        assertEquals(1704164645678912345L, buffer(encode("DateTime64(9, 'UTC')", instant), 1).getLong(0));
        // Before the epoch the cut goes toward the past, as a coarser DateTime64 would.
        assertEquals(-1L, buffer(encode("DateTime64(3)", Instant.parse("1969-12-31T23:59:59.9995Z")), 1).getLong(0));

        // Any Java type that names an instant; never one that does not.
        ZonedDateTime zoned = instant.atZone(ZoneId.of("Asia/Shanghai"));
        OffsetDateTime offset = instant.atOffset(ZoneOffset.ofHours(-5));
        assertEquals(1704164645L, buffer(encode("DateTime", zoned), 1).getLong(0));
        assertEquals(1704164645L, buffer(encode("DateTime", offset), 1).getLong(0));
        ScalarFunctionException e = assertThrows(ScalarFunctionException.class,
                () -> encode("DateTime", LocalDateTime.of(2024, 1, 2, 3, 4)));
        assertTrue(e.getMessage().contains("Instant"), e.getMessage());
        assertThrows(ScalarFunctionException.class, () -> encode("DateTime64(9)", Instant.parse("2300-01-01T00:00:00Z")));
    }

    @Test
    @DisplayName("arrays from Lists and arrays, primitive ones included")
    void arrays() {
        ArrowColumn column = encode("Array(Int64)", Arrays.asList(1L, 2L), new long[] {3}, null, new Integer[0]);
        assertEquals("+l", column.format);
        ByteBuffer offsets = buffer(column, 1);
        assertArrayEquals(new int[] {0, 2, 3, 3, 3},
                new int[] {offsets.getInt(0), offsets.getInt(4), offsets.getInt(8), offsets.getInt(12), offsets.getInt(16)});
        assertTrue(column.isNull(2));
        ArrowColumn elements = column.children[0];
        assertEquals("l", elements.format);
        assertEquals(3, elements.length);
        assertEquals(3L, buffer(elements, 1).getLong(16));

        // Elements are checked against the element type.
        assertThrows(ScalarFunctionException.class, () -> encode("Array(Int64)", Collections.singletonList("x")));
        assertThrows(ScalarFunctionException.class, () -> encode("Array(Int64)", 5L));
    }

    @Test
    @DisplayName("maps have non-nullable keys and refuse a null one; tuples need every element")
    void mapsAndTuples() {
        Map<String, Long> map = new LinkedHashMap<>();
        map.put("k", 5L);
        map.put("j", null);
        ArrowColumn column = encode("Map(String, Nullable(Int64))", map);
        assertEquals("+m", column.format);
        ArrowColumn entries = column.children[0];
        assertEquals("+s", entries.format);
        assertFalse(entries.nullable);
        assertFalse(entries.children[0].nullable, "Arrow requires map keys to be declared non-nullable");
        assertEquals(Arrays.asList("k", "j"), texts(entries.children[0]));
        assertTrue(entries.children[1].isNull(1));

        Map<String, Long> nullKey = new LinkedHashMap<>();
        nullKey.put(null, 1L);
        assertThrows(ScalarFunctionException.class, () -> encode("Map(String, Int64)", nullKey));

        ArrowColumn tuples = encode("Tuple(a Int64, b String)", new Object[] {1L, "x"}, Arrays.asList(2L, "y"), null);
        assertEquals("+s", tuples.format);
        assertEquals(1, tuples.buffers.length, "a struct has only its validity bitmap");
        assertTrue(tuples.isNull(2));
        assertEquals(Arrays.asList("x", "y", null), texts(tuples.children[1]));
        ScalarFunctionException e = assertThrows(ScalarFunctionException.class,
                () -> encode("Tuple(a Int64, b String)", (Object) new Object[] {1L}));
        assertTrue(e.getMessage().contains("1 elements"), e.getMessage());
    }

    private static int[] offsets(ArrowColumn column) {
        ByteBuffer buffer = buffer(column, 1);
        int[] out = new int[column.length + 1];
        for (int i = 0; i < out.length; i++) {
            out[i] = buffer.getInt(i * 4);
        }
        return out;
    }

    /**
     * Checks a column and its children against the C Data layout of its format. The shim copies
     * what it is given without looking inside, so an offset past the data would be read by chDB.
     */
    private static void checkLayout(ArrowColumn column) {
        String format = column.format;
        int rows = column.length;
        int buffers = format.equals("+s") ? 1 : format.equals("u") || format.equals("z") ? 3 : 2;
        assertEquals(buffers, column.buffers.length, format + " buffers");
        if (column.nullCount == 0) {
            assertNull(column.buffers[0], format + ": no NULLs, no validity bitmap");
            assertFalse(column.nullable, format);
        } else {
            assertEquals((rows + 7) / 8, column.buffers[0].length, format + " validity bytes");
            assertTrue(column.nullable, format);
        }
        switch (format) {
            case "u":
            case "z":
            case "+l":
            case "+m": {
                int[] offsets = offsets(column);
                assertEquals(0, offsets[0], format + " starts at 0");
                for (int i = 0; i < rows; i++) {
                    assertTrue(offsets[i] <= offsets[i + 1], format + " offsets never decrease");
                }
                int end = format.startsWith("+") ? column.children[0].length : column.buffers[2].length;
                assertEquals(end, offsets[rows], format + " ends where its values do");
                break;
            }
            case "b":
                assertEquals((rows + 7) / 8, column.buffers[1].length, "bit-packed values");
                break;
            case "+s":
                break;
            default:
                int width = format.equals("tdD") ? 4 : 8;
                assertEquals(rows * width, column.buffers[1].length, format + " values");
        }
        for (ArrowColumn child : column.children) {
            if (format.equals("+s")) {
                assertEquals(rows, child.length, "a struct's fields have its length");
            }
            checkLayout(child);
        }
    }

    @Test
    @DisplayName("every encoder lays its buffers out as C Data does, for a batch of no rows as for one with NULLs")
    void bufferLayout() throws Exception {
        Map<String, Long> map = Collections.singletonMap("k", 1L);
        Object[][] samples = {
            {"Bool", true}, {"Int64", 1L}, {"UInt64", BigInteger.ONE.shiftLeft(64).subtract(BigInteger.ONE)},
            {"Float64", 1.5}, {"String", "héllo"}, {"String", new byte[] {1, 2}}, {"Date", LocalDate.of(2024, 1, 2)},
            {"DateTime64(3)", Instant.EPOCH}, {"Decimal(10, 2)", BigDecimal.ONE}, {"UUID", UUID.randomUUID()},
            {"IPv6", InetAddress.getByName("::1")}, {"Array(Nullable(Int64))", Arrays.asList(1L, null)},
            {"Map(String, Nullable(Int64))", map}, {"Tuple(a Int64, b Array(String))", new Object[] {1L, Arrays.asList("x")}},
        };
        for (Object[] sample : samples) {
            String type = (String) sample[0];
            ArrowColumn empty = encode(type);
            assertEquals(0, empty.length, type);
            checkLayout(empty);
            ArrowColumn some = encode(type, sample[1], null, sample[1]);
            assertEquals(3, some.length, type);
            assertEquals(1, some.nullCount, type);
            checkLayout(some);
        }
    }

    @Test
    @DisplayName("integers stay exact at the 64-bit limits, and a BigInteger one past them goes as text, not wrapped")
    void integerLimits() {
        ArrowColumn column = encode("Int64", Long.MIN_VALUE, Long.MAX_VALUE, Byte.MIN_VALUE, Short.MAX_VALUE,
                Integer.MIN_VALUE, BigInteger.valueOf(Long.MIN_VALUE), BigInteger.valueOf(Long.MAX_VALUE));
        assertEquals("l", column.format);
        long[] expected = {Long.MIN_VALUE, Long.MAX_VALUE, -128, 32767, Integer.MIN_VALUE, Long.MIN_VALUE, Long.MAX_VALUE};
        ByteBuffer data = buffer(column, 1);
        for (int i = 0; i < expected.length; i++) {
            assertEquals(expected[i], data.getLong(i * 8), "row " + i);
        }

        // One past either end needs 65 bits, where longValue() would wrap.
        BigInteger above = BigInteger.ONE.shiftLeft(63);
        BigInteger below = above.negate().subtract(BigInteger.ONE);
        assertEquals(Arrays.asList("9223372036854775808", "-9223372036854775809", "5"), texts(encode("Int128", above, below, 5L)));
        // A negative value for an unsigned type is sent as it is, for chDB's range check to refuse.
        assertEquals(-1L, buffer(encode("UInt64", -1L), 1).getLong(0));
    }

    @Test
    @DisplayName("a decimal goes in plain notation with its scale, a float as its shortest decimal, NaN as text")
    void decimalText() {
        assertEquals(Arrays.asList("120000", "1.50", "-0.000001", "12345678901234567890123456789012345678"),
                texts(encode("Decimal(38, 2)", new BigDecimal("1.2E+5"), new BigDecimal("1.50"), new BigDecimal("-1E-6"),
                        new BigInteger("12345678901234567890123456789012345678"))));
        // 0.1, not 0.1000000000000000055511151231257827: the decimal a double prints as.
        assertEquals(Arrays.asList("0.1", "0.10000000149011612", "NaN", "-Infinity"),
                texts(encode("Decimal(10, 2)", 0.1, 0.1f, Double.NaN, Float.NEGATIVE_INFINITY)));
    }

    @Test
    @DisplayName("text goes as valid UTF-8 whatever the String holds, and bytes go exactly")
    void stringBytes() {
        // Java's encoder replaces an unpaired surrogate, so a utf8 column never carries invalid UTF-8.
        assertArrayEquals("a?b😀".getBytes(StandardCharsets.UTF_8), encode("String", "a\uD800b", "😀").buffers[2]);
        ArrowColumn bytes = encode("FixedString(2)", new byte[] {(byte) 0xff, 0}, "é");
        assertEquals("z", bytes.format);
        assertArrayEquals(new byte[] {(byte) 0xff, 0, (byte) 0xc3, (byte) 0xa9}, bytes.buffers[2]);
    }

    @Test
    @DisplayName("an instant encodes the same from any zone, and a date does not depend on the JVM's zone")
    void temporalAcrossZones() {
        Instant instant = Instant.parse("2024-03-10T07:30:00.123456789Z");
        long nanos = buffer(encode("DateTime64(9)", instant), 1).getLong(0);
        assertEquals(1710055800123456789L, nanos);
        TimeZone saved = TimeZone.getDefault();
        try {
            for (String zone : new String[] {"Pacific/Kiritimati", "America/St_Johns", "Pacific/Pago_Pago"}) {
                TimeZone.setDefault(TimeZone.getTimeZone(zone));
                ZonedDateTime local = instant.atZone(ZoneId.of(zone));
                assertEquals(nanos, buffer(encode("DateTime64(9)", local), 1).getLong(0), zone);
                assertEquals(nanos, buffer(encode("DateTime64(9)", local.toOffsetDateTime()), 1).getLong(0), zone);
                assertEquals(-1, buffer(encode("Date", LocalDate.of(1969, 12, 31)), 1).getInt(0), zone);
            }
        } finally {
            TimeZone.setDefault(saved);
        }
        // Date32's last day, and a date no date type holds.
        assertEquals(120529, buffer(encode("Date32", LocalDate.of(2299, 12, 31)), 1).getInt(0));
        ScalarFunctionException e = assertThrows(ScalarFunctionException.class, () -> encode("Date32", LocalDate.MAX));
        assertTrue(e.getMessage().contains("no date type holds"), e.getMessage());
        // Microseconds before the epoch are cut toward the past too.
        assertEquals(-1L, buffer(encode("DateTime64(6)", Instant.parse("1969-12-31T23:59:59.9999995Z")), 1).getLong(0));
    }

    @Test
    @DisplayName("containers nest, and a NULL row is not an empty one")
    void nestedContainers() {
        // Array(Array(Int64)): [[1, 2], []], NULL, []
        ArrowColumn outer = encode("Array(Array(Int64))",
                Arrays.asList(Arrays.asList(1L, 2L), Collections.emptyList()), null, Collections.emptyList());
        assertArrayEquals(new int[] {0, 2, 2, 2}, offsets(outer));
        assertTrue(outer.isNull(1));
        assertFalse(outer.isNull(2), "an empty array is not NULL");
        ArrowColumn inner = outer.children[0];
        assertEquals("+l", inner.format);
        assertArrayEquals(new int[] {0, 2, 2}, offsets(inner));
        assertEquals(2L, buffer(inner.children[0], 1).getLong(8));

        ArrowColumn tuples = encode("Array(Tuple(Int64, String))", Collections.singletonList(new Object[] {7L, "x"}));
        assertEquals("+s", tuples.children[0].format);
        assertEquals(Collections.singletonList("x"), texts(tuples.children[0].children[1]));

        Map<String, List<Long>> map = new LinkedHashMap<>();
        map.put("k", Arrays.asList(1L, 2L));
        map.put("j", Collections.emptyList());
        ArrowColumn values = encode("Map(String, Array(Int64))", map).children[0].children[1];
        assertEquals("+l", values.format);
        assertArrayEquals(new int[] {0, 2, 2}, offsets(values));

        // An element of bytes makes the whole element column binary.
        assertEquals("z", encode("Array(String)", Arrays.asList("a", new byte[] {1})).children[0].format);
    }

    @Test
    @DisplayName("a result of the wrong Java type fails the batch, at any depth, naming the type it was for")
    void wrongTypes() throws Exception {
        Object[][] cases = {
            {"Map(String, Int64)", Collections.singletonList("k"), "a Map"},
            {"Tuple(Int64)", "x", "an Object[] or a List"},
            {"IPv4", 16909060, "an InetAddress or a String"},
            {"Bool", "true", "a Boolean"},
            // The java.sql types JDBC code tends to have to hand are not taken for granted.
            {"Date", java.sql.Date.valueOf("2024-01-02"), "a LocalDate"},
            {"DateTime", java.sql.Timestamp.from(Instant.EPOCH), "an Instant, OffsetDateTime or ZonedDateTime"},
            {"Array(Array(Int64))", Collections.singletonList(Collections.singletonList("1")), "for a Int64 result"},
            {"Map(String, Int64)", Collections.singletonMap(1, 1L), "for a String result"},
        };
        for (Object[] c : cases) {
            ScalarFunctionException e = assertThrows(ScalarFunctionException.class, () -> encode((String) c[0], c[1]), (String) c[0]);
            assertTrue(e.getMessage().contains((String) c[2]), c[0] + ": " + e.getMessage());
        }
    }
}
