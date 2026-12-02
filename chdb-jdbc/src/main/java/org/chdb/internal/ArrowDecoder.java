package org.chdb.internal;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Reads a scalar function's arguments, as chDB passes them in Arrow, as the Java values a function
 * called one row at a time receives.
 *
 * <p>Not public API. The Arrow format decides how a value is read, and the declared ClickHouse type
 * settles what it means where the format alone cannot: chDB sends {@code Int128} and {@code Enum8}
 * as text like a {@code String}, {@code IPv4} as a {@code UInt32}, and {@code UUID}, {@code IPv6}
 * and {@code FixedString(16)} as sixteen bytes of fixed-size binary. The values match what {@code
 * ResultSet.getObject} returns for the same type, except that a date is a {@link LocalDate}, a
 * timestamp an {@link Instant}, an {@code Array} a {@link List} and a {@code Tuple} an {@code
 * Object[]}: the exact types rather than the {@code java.sql} ones JDBC prescribes.
 *
 * <p>Every value is a copy, so a function may keep what it is given.
 */
public final class ArrowDecoder {

    /** One argument column, read one row at a time. */
    public interface Reader {
        Object read(int row);
    }

    private ArrowDecoder() {
    }

    /**
     * Fails for a declared argument type with no Java value here: {@code Time} and {@code Time64}
     * arrive as Arrow times and {@code Variant} as a union, which a function called per row cannot
     * be given faithfully. Checked when the function is registered rather than on every query.
     *
     * @throws IllegalArgumentException naming the type and what to do instead
     */
    public static void checkReadable(ClickHouseType type) {
        switch (type.kind()) {
            case TIME:
            case TIME64:
            case VARIANT:
                throw new IllegalArgumentException(
                        "a function called one row at a time cannot take a " + type.name() + " argument;"
                                + " declare it as String and pass toString(...), or use chdb-arrow's"
                                + " ArrowFunctions, which receives the Arrow arrays themselves");
            case ARRAY:
            case MAP:
            case TUPLE:
            case NULLABLE:
            case LOW_CARDINALITY:
                for (ClickHouseType element : type.arguments()) {
                    checkReadable(element);
                }
                return;
            default:
                // Everything else arrives as a value this reads, JSON's typed paths included:
                // JSON arrives as its text.
        }
    }

    /**
     * Readers for the arguments of one batch: the children of {@code arguments}, chDB's struct
     * array, in declaration order.
     *
     * @param types the declared argument types, as many as the struct has children
     * @param binaryStrings whether the function was registered with binary strings, which makes a
     *     {@code String} or {@code FixedString} argument a {@code byte[]}
     */
    public static Reader[] readers(ArrowColumn arguments, List<ClickHouseType> types, boolean binaryStrings) {
        if (!"+s".equals(arguments.format) || arguments.children.length != types.size()) {
            throw new ScalarFunctionException("chDB passed a batch of Arrow format '" + arguments.format + "' with "
                    + arguments.children.length + " columns for " + types.size() + " declared arguments");
        }
        Reader[] readers = new Reader[types.size()];
        for (int i = 0; i < readers.length; i++) {
            readers[i] = field(arguments, i, types.get(i), binaryStrings);
        }
        return readers;
    }

    /** A struct's field: the struct's own offset applies to its children too. */
    private static Reader field(ArrowColumn struct, int index, ClickHouseType declared, boolean binaryStrings) {
        Reader child = reader(struct.children[index], declared, binaryStrings);
        int offset = struct.offset;
        return offset == 0 ? child : row -> child.read(offset + row);
    }

    static Reader reader(ArrowColumn column, ClickHouseType declared, boolean binaryStrings) {
        Reader values = values(column, declared == null ? null : declared.unwrapped(), binaryStrings);
        if (column.nullCount == 0 || column.buffers.length == 0 || column.buffers[0] == null) {
            return values;
        }
        return row -> column.isNull(row) ? null : values.read(row);
    }

    private static Reader values(ArrowColumn column, ClickHouseType declared, boolean binaryStrings) {
        String format = column.format;
        ClickHouseType.Kind kind = declared == null ? ClickHouseType.Kind.UNKNOWN : declared.kind();
        int offset = column.offset;
        switch (format) {
            case "n":
                return row -> null;
            case "b": {
                byte[] bits = column.buffers[1];
                return row -> ArrowColumn.bit(bits, offset + row);
            }
            case "c": {
                ByteBuffer data = column.buffer(1);
                return row -> data.get(offset + row);
            }
            case "C": {
                ByteBuffer data = column.buffer(1);
                return row -> (short) (data.get(offset + row) & 0xFF);
            }
            case "s": {
                ByteBuffer data = column.buffer(1);
                return row -> data.getShort((offset + row) * 2);
            }
            case "S": {
                ByteBuffer data = column.buffer(1);
                return row -> data.getShort((offset + row) * 2) & 0xFFFF;
            }
            case "i": {
                ByteBuffer data = column.buffer(1);
                return row -> data.getInt((offset + row) * 4);
            }
            case "I": {
                ByteBuffer data = column.buffer(1);
                if (kind == ClickHouseType.Kind.IPV4) {
                    return row -> ipv4(data.getInt((offset + row) * 4));
                }
                return row -> data.getInt((offset + row) * 4) & 0xFFFFFFFFL;
            }
            case "l": {
                ByteBuffer data = column.buffer(1);
                return row -> data.getLong((offset + row) * 8);
            }
            case "L": {
                ByteBuffer data = column.buffer(1);
                return row -> unsigned(data.getLong((offset + row) * 8));
            }
            case "f": {
                ByteBuffer data = column.buffer(1);
                return row -> data.getFloat((offset + row) * 4);
            }
            case "g": {
                ByteBuffer data = column.buffer(1);
                return row -> data.getDouble((offset + row) * 8);
            }
            case "u":
            case "U":
            case "z":
            case "Z":
                return variable(column, kind, binaryStrings);
            case "tdD": {
                ByteBuffer data = column.buffer(1);
                return row -> LocalDate.ofEpochDay(data.getInt((offset + row) * 4));
            }
            case "+l":
            case "+L":
                return list(column, declared, binaryStrings);
            case "+s":
                return tuple(column, declared, binaryStrings);
            case "+m":
                return map(column, declared, binaryStrings);
            default:
                break;
        }
        if (format.startsWith("ts") && format.length() >= 4 && format.charAt(3) == ':') {
            return timestamp(column, format.charAt(2));
        }
        if (format.startsWith("d:")) {
            return decimal(column);
        }
        if (format.startsWith("w:")) {
            return fixedBinary(column, kind, binaryStrings);
        }
        throw new ScalarFunctionException("cannot read an argument of Arrow format '" + format + "'"
                + (declared == null ? "" : " (" + declared.name() + ")")
                + " as a Java value; use chdb-arrow's ArrowFunctions, which receives the Arrow arrays");
    }

    /** utf8 and binary, as text, bytes or a number by what the argument was declared as. */
    private static Reader variable(ArrowColumn column, ClickHouseType.Kind kind, boolean binaryStrings) {
        boolean large = column.format.equals("U") || column.format.equals("Z");
        boolean binary = column.format.equals("z") || column.format.equals("Z");
        ByteBuffer offsets = column.buffer(1);
        byte[] data = column.buffers[2] == null ? new byte[0] : column.buffers[2];
        int offset = column.offset;
        Reader bytes = row -> {
            int start = large ? (int) offsets.getLong((offset + row) * 8) : offsets.getInt((offset + row) * 4);
            int end = large ? (int) offsets.getLong((offset + row + 1) * 8) : offsets.getInt((offset + row + 1) * 4);
            return Arrays.copyOfRange(data, start, end);
        };
        switch (kind) {
            // 128- and 256-bit integers arrive as their decimal text.
            case INT128:
            case INT256:
            case UINT128:
            case UINT256:
                return row -> new BigInteger(new String((byte[]) bytes.read(row), StandardCharsets.US_ASCII));
            // An enum label is defined in SQL, and JSON text is UTF-8 even when strings arrive as binary.
            case ENUM8:
            case ENUM16:
            case JSON:
            case DYNAMIC:
                return row -> new String((byte[]) bytes.read(row), StandardCharsets.UTF_8);
            default:
                if (binary || binaryStrings) {
                    return bytes;
                }
                return row -> new String((byte[]) bytes.read(row), StandardCharsets.UTF_8);
        }
    }

    /** UUID, IPv6 and FixedString(N) all arrive as N bytes of fixed-size binary. */
    private static Reader fixedBinary(ArrowColumn column, ClickHouseType.Kind kind, boolean binaryStrings) {
        int width = Integer.parseInt(column.format.substring(2));
        // An array of no rows may leave its buffer out, which the UUID reader below would wrap.
        byte[] data = column.buffers[1] == null ? new byte[0] : column.buffers[1];
        int offset = column.offset;
        Reader bytes = row -> Arrays.copyOfRange(data, (offset + row) * width, (offset + row + 1) * width);
        if (width == 16 && (kind == ClickHouseType.Kind.UUID || "arrow.uuid".equals(column.extension))) {
            // RFC 4122 byte order, which is big-endian whatever the platform's order is.
            ByteBuffer big = ByteBuffer.wrap(data).order(ByteOrder.BIG_ENDIAN);
            return row -> new UUID(big.getLong((offset + row) * 16), big.getLong((offset + row) * 16 + 8));
        }
        if (width == 16 && kind == ClickHouseType.Kind.IPV6) {
            return row -> address((byte[]) bytes.read(row));
        }
        if (kind == ClickHouseType.Kind.FIXED_STRING && !binaryStrings) {
            // chDB fails a query whose String argument is not valid UTF-8, but sends a FixedString
            // as raw bytes, so this checks it: decoding leniently would hand the function
            // replacement characters instead of the value.
            CharsetDecoder utf8 = StandardCharsets.UTF_8.newDecoder();
            return row -> {
                try {
                    return utf8.decode(ByteBuffer.wrap((byte[]) bytes.read(row))).toString();
                } catch (CharacterCodingException e) {
                    throw new ScalarFunctionException("a FixedString argument is not valid UTF-8; register the function"
                            + " withBinaryStrings() to receive it as byte[]");
                }
            };
        }
        return bytes;
    }

    private static Reader timestamp(ArrowColumn column, char unit) {
        ByteBuffer data = column.buffer(1);
        int offset = column.offset;
        switch (unit) {
            case 's':
                return row -> Instant.ofEpochSecond(data.getLong((offset + row) * 8));
            case 'm':
                return row -> Instant.ofEpochMilli(data.getLong((offset + row) * 8));
            case 'u':
                return row -> {
                    long micros = data.getLong((offset + row) * 8);
                    return Instant.ofEpochSecond(Math.floorDiv(micros, 1_000_000L), Math.floorMod(micros, 1_000_000L) * 1_000L);
                };
            default:
                return row -> {
                    long nanos = data.getLong((offset + row) * 8);
                    return Instant.ofEpochSecond(Math.floorDiv(nanos, 1_000_000_000L), Math.floorMod(nanos, 1_000_000_000L));
                };
        }
    }

    /** "d:precision,scale[,bits]": a little-endian two's-complement integer of 128 or 256 bits. */
    private static Reader decimal(ArrowColumn column) {
        String[] parts = column.format.substring(2).split(",");
        int scale = Integer.parseInt(parts[1]);
        int width = parts.length > 2 ? Integer.parseInt(parts[2]) / 8 : 16;
        byte[] data = column.buffers[1];
        int offset = column.offset;
        return row -> {
            byte[] bigEndian = new byte[width];
            int start = (offset + row) * width;
            for (int i = 0; i < width; i++) {
                bigEndian[i] = data[start + width - 1 - i];
            }
            return new BigDecimal(new BigInteger(bigEndian), scale);
        };
    }

    private static Reader list(ArrowColumn column, ClickHouseType declared, boolean binaryStrings) {
        boolean large = column.format.equals("+L");
        ByteBuffer offsets = column.buffer(1);
        Reader elements = reader(column.children[0], element(declared, ClickHouseType.Kind.ARRAY, 0), binaryStrings);
        int offset = column.offset;
        return row -> {
            int start = large ? (int) offsets.getLong((offset + row) * 8) : offsets.getInt((offset + row) * 4);
            int end = large ? (int) offsets.getLong((offset + row + 1) * 8) : offsets.getInt((offset + row + 1) * 4);
            List<Object> out = new ArrayList<>(end - start);
            for (int i = start; i < end; i++) {
                out.add(elements.read(i));
            }
            return out;
        };
    }

    private static Reader tuple(ArrowColumn column, ClickHouseType declared, boolean binaryStrings) {
        boolean typed = declared != null && declared.kind() == ClickHouseType.Kind.TUPLE
                && declared.arguments().size() == column.children.length;
        Reader[] fields = new Reader[column.children.length];
        for (int i = 0; i < fields.length; i++) {
            fields[i] = field(column, i, typed ? declared.arguments().get(i) : null, binaryStrings);
        }
        return row -> {
            Object[] out = new Object[fields.length];
            for (int i = 0; i < fields.length; i++) {
                out[i] = fields[i].read(row);
            }
            return out;
        };
    }

    private static Reader map(ArrowColumn column, ClickHouseType declared, boolean binaryStrings) {
        ByteBuffer offsets = column.buffer(1);
        ArrowColumn entries = column.children[0];
        Reader keys = field(entries, 0, element(declared, ClickHouseType.Kind.MAP, 0), binaryStrings);
        Reader values = field(entries, 1, element(declared, ClickHouseType.Kind.MAP, 1), binaryStrings);
        int offset = column.offset;
        return row -> {
            int start = offsets.getInt((offset + row) * 4);
            int end = offsets.getInt((offset + row + 1) * 4);
            Map<Object, Object> out = new LinkedHashMap<>();
            for (int i = start; i < end; i++) {
                out.put(keys.read(i), values.read(i));
            }
            return out;
        };
    }

    /** The declared type of a nested element, when the declaration has that shape. */
    private static ClickHouseType element(ClickHouseType declared, ClickHouseType.Kind kind, int index) {
        if (declared == null || declared.kind() != kind || declared.arguments().size() <= index) {
            return null;
        }
        return declared.arguments().get(index);
    }

    private static BigInteger unsigned(long value) {
        BigInteger magnitude = BigInteger.valueOf(value & Long.MAX_VALUE);
        return value < 0 ? magnitude.setBit(Long.SIZE - 1) : magnitude;
    }

    /** IPv4 arrives as the address's 32-bit number, a.b.c.d being a << 24 | b << 16 | c << 8 | d. */
    private static InetAddress ipv4(int value) {
        return address(new byte[] {(byte) (value >>> 24), (byte) (value >>> 16), (byte) (value >>> 8), (byte) value});
    }

    private static InetAddress address(byte[] bytes) {
        try {
            return InetAddress.getByAddress(bytes);
        } catch (UnknownHostException e) {
            // Only thrown for a length other than 4 or 16, which the callers rule out.
            throw new IllegalStateException(e);
        }
    }
}
