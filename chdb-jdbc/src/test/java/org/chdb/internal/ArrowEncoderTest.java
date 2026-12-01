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
}
