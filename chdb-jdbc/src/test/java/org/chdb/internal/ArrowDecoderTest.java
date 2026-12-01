package org.chdb.internal;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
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
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * The argument decoder against Arrow arrays laid out the way chDB sends them.
 *
 * <p>The formats are the ones measured from v26.11.2-rc.3 by registering a function per type and
 * logging its argument schema: {@code Int128} and {@code Enum8} as {@code u}, {@code IPv4} as
 * {@code I}, {@code UUID} as {@code w:16} tagged {@code arrow.uuid}, {@code IPv6} as a bare
 * {@code w:16}, {@code Date} and {@code Date32} as {@code tdD}, {@code DateTime} as {@code
 * tss:<zone>} and {@code DateTime64(p)} in the unit its precision needs. The integration suite
 * checks the same values arrive from real queries.
 */
class ArrowDecoderTest {

    private static final ArrowColumn[] NONE = new ArrowColumn[0];

    private static ArrowColumn column(String format, int length, byte[] validity, byte[]... rest) {
        return column(format, null, length, 0, validity, rest, NONE);
    }

    private static ArrowColumn column(
            String format, String extension, int length, int offset, byte[] validity, byte[][] rest,
            ArrowColumn[] children) {
        byte[][] buffers = new byte[rest.length + 1][];
        buffers[0] = validity;
        System.arraycopy(rest, 0, buffers, 1, rest.length);
        int nulls = 0;
        if (validity != null) {
            for (int i = 0; i < length; i++) {
                if (!ArrowColumn.bit(validity, offset + i)) {
                    nulls++;
                }
            }
        }
        return new ArrowColumn(format, extension, nulls > 0, length, offset, nulls, buffers, children);
    }

    private static ByteBuffer buffer(int bytes) {
        return ByteBuffer.allocate(bytes).order(ByteOrder.nativeOrder());
    }

    private static byte[] longs(long... values) {
        ByteBuffer out = buffer(values.length * 8);
        for (long value : values) {
            out.putLong(value);
        }
        return out.array();
    }

    private static byte[] ints(int... values) {
        ByteBuffer out = buffer(values.length * 4);
        for (int value : values) {
            out.putInt(value);
        }
        return out.array();
    }

    private static byte[] bitmap(boolean... valid) {
        byte[] bits = new byte[(valid.length + 7) / 8];
        for (int i = 0; i < valid.length; i++) {
            if (valid[i]) {
                bits[i >>> 3] |= (byte) (1 << (i & 7));
            }
        }
        return bits;
    }

    /** offsets then data, for utf8 or binary. */
    private static byte[][] text(String... values) {
        int[] offsets = new int[values.length + 1];
        StringBuilder data = new StringBuilder();
        for (int i = 0; i < values.length; i++) {
            data.append(values[i] == null ? "" : values[i]);
            offsets[i + 1] = data.toString().getBytes(StandardCharsets.UTF_8).length;
        }
        return new byte[][] {ints(offsets), data.toString().getBytes(StandardCharsets.UTF_8)};
    }

    private static ArrowColumn textColumn(String format, byte[] validity, String... values) {
        return column(format, null, values.length, 0, validity, text(values), NONE);
    }

    private static Object read(ArrowColumn column, String declared, int row) {
        return ArrowDecoder.reader(column, ClickHouseType.parse(declared), false).read(row);
    }

    @Test
    @DisplayName("integers arrive as the Java type getObject gives for the ClickHouse type")
    void integers() {
        ArrowColumn int8 = column("c", 2, null, new byte[] {-1, 7});
        assertEquals((byte) -1, read(int8, "Int8", 0));
        ArrowColumn uint8 = column("C", 1, null, new byte[] {(byte) 0xff});
        assertEquals((short) 255, read(uint8, "UInt8", 0));
        ByteBuffer shorts = buffer(4).putShort((short) -2).putShort((short) 0xffff);
        assertEquals((short) -2, read(column("s", 2, null, shorts.array()), "Int16", 0));
        assertEquals(65535, read(column("S", 2, null, shorts.array()), "UInt16", 1));
        assertEquals(-3, read(column("i", 1, null, ints(-3)), "Int32", 0));
        assertEquals(4294967295L, read(column("I", 1, null, ints(-1)), "UInt32", 0));
        assertEquals(Long.MIN_VALUE, read(column("l", 1, null, longs(Long.MIN_VALUE)), "Int64", 0));
        assertEquals(new BigInteger("18446744073709551615"), read(column("L", 1, null, longs(-1)), "UInt64", 0));
        assertEquals(BigInteger.valueOf(5), read(column("L", 1, null, longs(5)), "UInt64", 0));
        // Interval types arrive as int64 counts.
        assertEquals(3L, read(column("l", 1, null, longs(3)), "IntervalDay", 0));
    }

    @Test
    @DisplayName("128- and 256-bit integers arrive as text and are read as BigInteger")
    void bigIntegers() {
        String max = "170141183460469231731687303715884105727";
        assertEquals(new BigInteger(max), read(textColumn("u", null, max), "Int128", 0));
        assertEquals(new BigInteger("-5"), read(textColumn("u", null, "-5"), "Int256", 0));
        // Binary strings make the text binary, and it is still a number.
        assertEquals(new BigInteger(max), read(textColumn("z", null, max), "UInt128", 0));
    }

    @Test
    @DisplayName("floats, booleans and NULL")
    void scalars() {
        ByteBuffer floats = buffer(4).putFloat(1.5f);
        assertEquals(1.5f, read(column("f", 1, null, floats.array()), "Float32", 0));
        ByteBuffer doubles = buffer(8).putDouble(Double.NaN);
        assertTrue(Double.isNaN((Double) read(column("g", 1, null, doubles.array()), "Float64", 0)));
        ArrowColumn bools = column("b", 3, null, bitmap(true, false, true));
        assertEquals(Boolean.TRUE, read(bools, "Bool", 0));
        assertEquals(Boolean.FALSE, read(bools, "Bool", 1));

        ArrowColumn nullable = column("l", 3, bitmap(true, false, true), longs(1, 0, 3));
        assertEquals(1L, read(nullable, "Int64", 0));
        assertNull(read(nullable, "Int64", 1));
        assertNull(read(new ArrowColumn("n", null, true, 2, 0, 2, new byte[0][], NONE), "Nothing", 1));
    }

    @Test
    @DisplayName("strings are text, enums are labels, and binary strings are bytes")
    void strings() {
        ArrowColumn utf8 = textColumn("u", null, "héllo", "", "😀");
        assertEquals("héllo", read(utf8, "String", 0));
        assertEquals("", read(utf8, "String", 1));
        assertEquals("😀", read(utf8, "String", 2));
        assertEquals("a", read(textColumn("u", null, "a"), "Enum8('a' = 1)", 0));

        ArrowColumn binary = column("z", null, 1, 0, null, new byte[][] {ints(0, 2), new byte[] {(byte) 0xff, 0}}, NONE);
        assertArrayEquals(new byte[] {(byte) 0xff, 0}, (byte[]) read(binary, "String", 0));
        // An enum label is text even when the strings arrive binary.
        assertEquals("a", read(textColumn("z", null, "a"), "Enum8('a' = 1)", 0));
        // With binary strings asked for, a String argument is bytes whatever the Arrow type.
        Object bytes = ArrowDecoder.reader(utf8, ClickHouseType.parse("String"), true).read(0);
        assertArrayEquals("héllo".getBytes(StandardCharsets.UTF_8), (byte[]) bytes);
    }

    @Test
    @DisplayName("sixteen bytes of fixed-size binary are a UUID, an IPv6 address or a FixedString by declaration")
    void fixedSizeBinary() throws Exception {
        UUID uuid = UUID.fromString("123e4567-e89b-12d3-a456-426614174000");
        byte[] uuidBytes = ByteBuffer.allocate(16).putLong(uuid.getMostSignificantBits())
                .putLong(uuid.getLeastSignificantBits()).array();
        ArrowColumn tagged = column("w:16", "arrow.uuid", 1, 0, null, new byte[][] {uuidBytes}, NONE);
        assertEquals(uuid, read(tagged, "UUID", 0));
        // The extension decides on its own too.
        assertEquals(uuid, ArrowDecoder.reader(tagged, null, false).read(0));

        byte[] loopback = InetAddress.getByName("::1").getAddress();
        ArrowColumn ipv6 = column("w:16", null, 1, 0, null, new byte[][] {loopback}, NONE);
        assertEquals(InetAddress.getByName("::1"), read(ipv6, "IPv6", 0));

        ArrowColumn fixed = column("w:3", null, 1, 0, null, new byte[][] {"ab\0".getBytes(StandardCharsets.UTF_8)}, NONE);
        // The padding is part of the value, as it is to ClickHouse.
        assertEquals("ab\0", read(fixed, "FixedString(3)", 0));
        assertArrayEquals("ab\0".getBytes(StandardCharsets.UTF_8),
                (byte[]) ArrowDecoder.reader(fixed, ClickHouseType.parse("FixedString(3)"), true).read(0));
    }

    @Test
    @DisplayName("IPv4 arrives as its 32-bit number")
    void ipv4() throws Exception {
        ArrowColumn address = column("I", 1, null, ints(0x01020304));
        assertEquals(InetAddress.getByName("1.2.3.4"), read(address, "IPv4", 0));
    }

    @Test
    @DisplayName("dates, timestamps in every unit, and decimals")
    void temporalAndDecimal() {
        assertEquals(LocalDate.of(2024, 1, 2), read(column("tdD", 1, null, ints(19724)), "Date", 0));
        assertEquals(LocalDate.of(1900, 1, 1), read(column("tdD", 1, null, ints(-25567)), "Date32", 0));

        assertEquals(Instant.parse("2024-01-02T03:04:05Z"),
                read(column("tss:Asia/Shanghai", 1, null, longs(1704164645L)), "DateTime('Asia/Shanghai')", 0));
        assertEquals(Instant.parse("2024-01-02T03:04:05.678Z"),
                read(column("tsm:UTC", 1, null, longs(1704164645678L)), "DateTime64(3, 'UTC')", 0));
        // Before the epoch a sub-second value floors toward the past.
        assertEquals(Instant.parse("1969-12-31T23:59:59.999999Z"),
                read(column("tsu:UTC", 1, null, longs(-1)), "DateTime64(6, 'UTC')", 0));
        assertEquals(Instant.parse("1969-12-31T23:59:59.999999999Z"),
                read(column("tsn:UTC", 1, null, longs(-1)), "DateTime64(9, 'UTC')", 0));

        byte[] decimal128 = buffer(16).putLong(-1234).putLong(-1).array();
        assertEquals(new BigDecimal("-12.34"), read(column("d:10,2", 1, null, decimal128), "Decimal(10, 2)", 0));
        byte[] decimal256 = new byte[32];
        decimal256[0] = 1;
        assertEquals(new BigDecimal("1E-20"), read(column("d:76,20,256", 1, null, decimal256), "Decimal(76, 20)", 0));
    }

    @Test
    @DisplayName("arrays are Lists, tuples Object[] and maps Maps, with element types from the declaration")
    void nested() {
        // Array(Nullable(Int128)): the element's declaration still makes its text a number.
        ArrowColumn elements = textColumn("u", bitmap(true, false, true), "1", null, "2");
        ArrowColumn list = column("+l", null, 2, 0, null, new byte[][] {ints(0, 2, 3)}, new ArrowColumn[] {elements});
        assertEquals(Arrays.asList(BigInteger.ONE, null), read(list, "Array(Nullable(Int128))", 0));
        assertEquals(Collections.singletonList(BigInteger.valueOf(2)), read(list, "Array(Nullable(Int128))", 1));

        ArrowColumn tuple = column("+s", null, 1, 0, null, new byte[0][],
                new ArrowColumn[] {column("l", 1, null, longs(7)), textColumn("u", null, "z")});
        assertArrayEquals(new Object[] {7L, "z"}, (Object[]) read(tuple, "Tuple(a Int64, b String)", 0));

        ArrowColumn entries = column("+s", null, 2, 0, null, new byte[0][],
                new ArrowColumn[] {textColumn("u", null, "k", "j"), column("l", 2, null, longs(5, 6))});
        ArrowColumn map = column("+m", null, 1, 0, null, new byte[][] {ints(0, 2)}, new ArrowColumn[] {entries});
        Map<Object, Object> expected = new LinkedHashMap<>();
        expected.put("k", 5L);
        expected.put("j", 6L);
        assertEquals(expected, read(map, "Map(String, Int64)", 0));
    }

    @Test
    @DisplayName("array and struct offsets are honoured")
    void offsets() {
        // A slice starting at slot 1 of a nullable int64 array.
        ArrowColumn sliced = column("l", null, 2, 1, bitmap(true, true, false), new byte[][] {longs(9, 10, 11)}, NONE);
        assertEquals(10L, read(sliced, "Int64", 0));
        assertNull(read(sliced, "Int64", 1));
        // A struct's offset applies to its children.
        ArrowColumn struct = column("+s", null, 1, 1, null, new byte[0][], new ArrowColumn[] {column("l", 2, null, longs(1, 2))});
        ArrowDecoder.Reader[] readers =
                ArrowDecoder.readers(struct, Collections.singletonList(ClickHouseType.parse("Int64")), false);
        assertEquals(2L, readers[0].read(0));
    }

    @Test
    @DisplayName("a batch must be a struct with one child per declared argument")
    void batchShape() {
        ArrowColumn batch = column("+s", null, 1, 0, null, new byte[0][], new ArrowColumn[] {column("l", 1, null, longs(1))});
        List<ClickHouseType> two = Arrays.asList(ClickHouseType.parse("Int64"), ClickHouseType.parse("Int64"));
        assertThrows(ScalarFunctionException.class, () -> ArrowDecoder.readers(batch, two, false));
        ArrowColumn noArguments = column("+s", null, 3, 0, null, new byte[0][], NONE);
        assertEquals(0, ArrowDecoder.readers(noArguments, Collections.emptyList(), false).length);
    }

    @Test
    @DisplayName("an Arrow type with no Java value fails with a message pointing at chdb-arrow")
    void unsupported() {
        ArrowColumn union = column("+ud:0,1", 1, null, new byte[1], ints(0));
        ScalarFunctionException e = assertThrows(ScalarFunctionException.class, () -> read(union, "Variant(Int64, String)", 0));
        assertTrue(e.getMessage().contains("chdb-arrow"), e.getMessage());

        for (String type : new String[] {"Time", "Time64(3)", "Variant(Int64, String)", "Array(Nullable(Time))",
                "Map(String, Time)", "Tuple(a Time)"}) {
            IllegalArgumentException refused =
                    assertThrows(IllegalArgumentException.class, () -> ArrowDecoder.checkReadable(ClickHouseType.parse(type)));
            assertTrue(refused.getMessage().contains("ArrowFunctions"), refused.getMessage());
        }
        ArrowDecoder.checkReadable(ClickHouseType.parse("Map(String, Array(Nullable(Decimal(10, 2))))"));
        ArrowDecoder.checkReadable(ClickHouseType.parse("JSON(a Time)"));
    }
}
