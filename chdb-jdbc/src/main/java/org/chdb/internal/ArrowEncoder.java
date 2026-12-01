package org.chdb.internal;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.net.InetAddress;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;

/**
 * Turns the values a scalar function returned, one per row, into the Arrow array chDB reads its
 * result from.
 *
 * <p>Not public API. The declared return type decides the Arrow type, and so which Java values are
 * accepted. chDB converts the array to the declared type the way CAST does, refusing a value that
 * does not fit, so each type is sent in the Arrow form that converts to it exactly: int64 for every
 * integer type, falling back to the number's decimal text when a {@code BigInteger} needs more
 * than 64 bits; float64 for every float; date32 for a date; a timestamp in the declared precision
 * for a {@code DateTime}; and text for the types Java holds as an object with a canonical text
 * form -- {@code Decimal}, {@code UUID}, {@code IPv4}, {@code IPv6}, {@code Enum} -- and for every
 * type without a mapping of its own, which then takes a {@code String} for chDB to parse.
 *
 * <p>A null is a NULL, which chDB accepts only where the declared type is {@code Nullable}.
 */
public abstract class ArrowEncoder {

    private static final ArrowColumn[] NO_CHILDREN = new ArrowColumn[0];

    /** The declared type, as declared, for messages. */
    final String typeName;

    private ArrowEncoder(ClickHouseType type) {
        this.typeName = type.name();
    }

    /** The encoder for a declared return type, or for an element of one. */
    public static ArrowEncoder forType(ClickHouseType declared) {
        ClickHouseType type = declared.unwrapped();
        List<ClickHouseType> arguments = type.arguments();
        switch (type.kind()) {
            case BOOL:
                return new Bools(type);
            case INT8:
            case INT16:
            case INT32:
            case INT64:
            case INT128:
            case INT256:
            case UINT8:
            case UINT16:
            case UINT32:
            case UINT64:
            case UINT128:
            case UINT256:
            case INTERVAL:
                return new Integers(type);
            case FLOAT32:
            case FLOAT64:
            case BFLOAT16:
                return new Floats(type);
            case STRING:
            case FIXED_STRING:
                return new Strings(type);
            case DATE:
            case DATE32:
                return new Dates(type);
            case DATETIME:
                return new Timestamps(type, 0);
            case DATETIME64:
                return new Timestamps(type, type.scale());
            case DECIMAL:
                return new Text(type, ArrowEncoder::decimalText, "a BigDecimal, another Number or a String");
            case UUID:
                return new Text(type, value -> value instanceof UUID ? value.toString() : charSequence(value),
                        "a UUID or a String");
            case IPV4:
            case IPV6:
                return new Text(type, value -> value instanceof InetAddress
                                ? ((InetAddress) value).getHostAddress() : charSequence(value),
                        "an InetAddress or a String");
            case ARRAY:
                if (arguments.size() == 1) {
                    return new Lists(type, forType(arguments.get(0)));
                }
                break;
            case MAP:
                if (arguments.size() == 2) {
                    return new Maps(type, forType(arguments.get(0)), forType(arguments.get(1)));
                }
                break;
            case TUPLE: {
                List<ArrowEncoder> elements = new ArrayList<>(arguments.size());
                for (ClickHouseType element : arguments) {
                    elements.add(forType(element));
                }
                return new Tuples(type, elements);
            }
            default:
                break;
        }
        return new Text(type, ArrowEncoder::charSequence, "a String, which chDB parses as " + type.name());
    }

    /** One batch of results, values[i] being row i's. */
    public abstract ArrowColumn encode(Object[] values);

    ScalarFunctionException mismatch(Object value, String expected) {
        return new ScalarFunctionException("the function returned a " + value.getClass().getName() + " for a "
                + typeName + " result; return " + expected);
    }

    // ------------------------------------------------------------------ encoders

    private static final class Bools extends ArrowEncoder {
        Bools(ClickHouseType type) {
            super(type);
        }

        @Override
        public ArrowColumn encode(Object[] values) {
            byte[] bits = new byte[bitmapBytes(values.length)];
            for (int i = 0; i < values.length; i++) {
                Object value = values[i];
                if (value == null) {
                    continue;
                }
                if (!(value instanceof Boolean)) {
                    throw mismatch(value, "a Boolean");
                }
                if ((Boolean) value) {
                    setBit(bits, i);
                }
            }
            return column("b", values, NO_CHILDREN, bits);
        }
    }

    private static final class Integers extends ArrowEncoder {
        Integers(ClickHouseType type) {
            super(type);
        }

        @Override
        public ArrowColumn encode(Object[] values) {
            boolean fitsLong = true;
            for (Object value : values) {
                if (value == null || value instanceof Long || value instanceof Integer || value instanceof Short
                        || value instanceof Byte) {
                    continue;
                }
                if (!(value instanceof BigInteger)) {
                    throw mismatch(value, "an Integer, Long, Short, Byte or BigInteger");
                }
                fitsLong &= ((BigInteger) value).bitLength() < Long.SIZE;
            }
            if (!fitsLong) {
                // An Int128, a UInt64 above Long.MAX_VALUE: as decimal text, which chDB parses
                // with the range check it applies to any other value.
                return text("u", values, value -> value.toString().getBytes(StandardCharsets.US_ASCII));
            }
            ByteBuffer data = allocate(values.length, Long.BYTES);
            for (int i = 0; i < values.length; i++) {
                if (values[i] != null) {
                    data.putLong(i * Long.BYTES, ((Number) values[i]).longValue());
                }
            }
            return column("l", values, NO_CHILDREN, data.array());
        }
    }

    private static final class Floats extends ArrowEncoder {
        Floats(ClickHouseType type) {
            super(type);
        }

        @Override
        public ArrowColumn encode(Object[] values) {
            ByteBuffer data = allocate(values.length, Double.BYTES);
            for (int i = 0; i < values.length; i++) {
                Object value = values[i];
                if (value == null) {
                    continue;
                }
                if (!(value instanceof Number)) {
                    throw mismatch(value, "a Number");
                }
                data.putDouble(i * Double.BYTES, ((Number) value).doubleValue());
            }
            return column("g", values, NO_CHILDREN, data.array());
        }
    }

    private static final class Strings extends ArrowEncoder {
        Strings(ClickHouseType type) {
            super(type);
        }

        @Override
        public ArrowColumn encode(Object[] values) {
            boolean binary = false;
            for (Object value : values) {
                if (value instanceof byte[]) {
                    binary = true;
                } else if (value != null && !(value instanceof CharSequence)) {
                    throw mismatch(value, "a String or a byte[]");
                }
            }
            return text(binary ? "z" : "u", values,
                    value -> value instanceof byte[] ? (byte[]) value : value.toString().getBytes(StandardCharsets.UTF_8));
        }
    }

    private static final class Dates extends ArrowEncoder {
        Dates(ClickHouseType type) {
            super(type);
        }

        @Override
        public ArrowColumn encode(Object[] values) {
            ByteBuffer data = allocate(values.length, Integer.BYTES);
            for (int i = 0; i < values.length; i++) {
                Object value = values[i];
                if (value == null) {
                    continue;
                }
                if (!(value instanceof LocalDate)) {
                    throw mismatch(value, "a LocalDate");
                }
                long day = ((LocalDate) value).toEpochDay();
                if (day != (int) day) {
                    throw new ScalarFunctionException("the function returned " + value + ", which no date type holds");
                }
                data.putInt(i * Integer.BYTES, (int) day);
            }
            return column("tdD", values, NO_CHILDREN, data.array());
        }
    }

    private static final class Timestamps extends ArrowEncoder {
        private final char unit;

        Timestamps(ClickHouseType type, int scale) {
            super(type);
            // The declared precision, so that chDB has nothing to round: what does not fit in it
            // is cut here, toward the past, as a cast to a coarser DateTime64 would.
            this.unit = scale == 0 ? 's' : scale <= 3 ? 'm' : scale <= 6 ? 'u' : 'n';
        }

        @Override
        public ArrowColumn encode(Object[] values) {
            ByteBuffer data = allocate(values.length, Long.BYTES);
            for (int i = 0; i < values.length; i++) {
                Object value = values[i];
                if (value == null) {
                    continue;
                }
                Instant instant;
                if (value instanceof Instant) {
                    instant = (Instant) value;
                } else if (value instanceof OffsetDateTime) {
                    instant = ((OffsetDateTime) value).toInstant();
                } else if (value instanceof ZonedDateTime) {
                    instant = ((ZonedDateTime) value).toInstant();
                } else {
                    // Not LocalDateTime: it names no instant, so any zone chosen here would be a guess.
                    throw mismatch(value, "an Instant, OffsetDateTime or ZonedDateTime");
                }
                try {
                    data.putLong(i * Long.BYTES, since(instant));
                } catch (ArithmeticException e) {
                    throw new ScalarFunctionException("the function returned " + instant
                            + ", which is out of range for " + typeName);
                }
            }
            // UTC because an instant has no zone; chDB shows it in the declared type's.
            return column("ts" + unit + ":UTC", values, NO_CHILDREN, data.array());
        }

        private long since(Instant instant) {
            long seconds = instant.getEpochSecond();
            int nanos = instant.getNano();
            switch (unit) {
                case 's':
                    return seconds;
                case 'm':
                    return Math.addExact(Math.multiplyExact(seconds, 1_000L), nanos / 1_000_000);
                case 'u':
                    return Math.addExact(Math.multiplyExact(seconds, 1_000_000L), nanos / 1_000);
                default:
                    return Math.addExact(Math.multiplyExact(seconds, 1_000_000_000L), nanos);
            }
        }
    }

    /** Values sent as their text, which chDB parses as the declared type. */
    private static final class Text extends ArrowEncoder {
        private final Function<Object, String> textOf;
        private final String expected;

        /** textOf returns null for a value of a class the type does not take. */
        Text(ClickHouseType type, Function<Object, String> textOf, String expected) {
            super(type);
            this.textOf = textOf;
            this.expected = expected;
        }

        @Override
        public ArrowColumn encode(Object[] values) {
            String[] texts = new String[values.length];
            for (int i = 0; i < values.length; i++) {
                if (values[i] != null) {
                    texts[i] = textOf.apply(values[i]);
                    if (texts[i] == null) {
                        throw mismatch(values[i], expected);
                    }
                }
            }
            return text("u", texts, text -> ((String) text).getBytes(StandardCharsets.UTF_8));
        }
    }

    private static final class Lists extends ArrowEncoder {
        private final ArrowEncoder elements;

        Lists(ClickHouseType type, ArrowEncoder elements) {
            super(type);
            this.elements = elements;
        }

        @Override
        public ArrowColumn encode(Object[] values) {
            ByteBuffer offsets = allocate(values.length + 1, Integer.BYTES);
            List<Object> flat = new ArrayList<>();
            for (int i = 0; i < values.length; i++) {
                offsets.putInt(i * Integer.BYTES, flat.size());
                Object value = values[i];
                if (value == null) {
                    continue;
                }
                if (value instanceof Collection) {
                    flat.addAll((Collection<?>) value);
                } else if (value.getClass().isArray()) {
                    // Primitive arrays too: java.lang.reflect.Array boxes their elements.
                    int length = java.lang.reflect.Array.getLength(value);
                    for (int j = 0; j < length; j++) {
                        flat.add(java.lang.reflect.Array.get(value, j));
                    }
                } else {
                    throw mismatch(value, "a List or an array");
                }
            }
            offsets.putInt(values.length * Integer.BYTES, flat.size());
            return column("+l", values, new ArrowColumn[] {elements.encode(flat.toArray())}, offsets.array());
        }
    }

    private static final class Maps extends ArrowEncoder {
        private final ArrowEncoder keys;
        private final ArrowEncoder items;

        Maps(ClickHouseType type, ArrowEncoder keys, ArrowEncoder items) {
            super(type);
            this.keys = keys;
            this.items = items;
        }

        @Override
        public ArrowColumn encode(Object[] values) {
            ByteBuffer offsets = allocate(values.length + 1, Integer.BYTES);
            List<Object> keyValues = new ArrayList<>();
            List<Object> itemValues = new ArrayList<>();
            for (int i = 0; i < values.length; i++) {
                offsets.putInt(i * Integer.BYTES, keyValues.size());
                Object value = values[i];
                if (value == null) {
                    continue;
                }
                if (!(value instanceof Map)) {
                    throw mismatch(value, "a Map");
                }
                for (Map.Entry<?, ?> entry : ((Map<?, ?>) value).entrySet()) {
                    if (entry.getKey() == null) {
                        throw new ScalarFunctionException(
                                "the function returned a Map with a null key, which a " + typeName + " cannot hold");
                    }
                    keyValues.add(entry.getKey());
                    itemValues.add(entry.getValue());
                }
            }
            offsets.putInt(values.length * Integer.BYTES, keyValues.size());
            // Arrow requires a map's keys, and its entries, to be declared non-nullable.
            ArrowColumn entries = new ArrowColumn("+s", null, false, keyValues.size(), 0, 0, new byte[][] {null},
                    new ArrowColumn[] {keys.encode(keyValues.toArray()), items.encode(itemValues.toArray())});
            return column("+m", values, new ArrowColumn[] {entries}, offsets.array());
        }
    }

    private static final class Tuples extends ArrowEncoder {
        private final List<ArrowEncoder> elements;

        Tuples(ClickHouseType type, List<ArrowEncoder> elements) {
            super(type);
            this.elements = elements;
        }

        @Override
        public ArrowColumn encode(Object[] values) {
            int width = elements.size();
            Object[][] columns = new Object[width][values.length];
            for (int i = 0; i < values.length; i++) {
                Object value = values[i];
                if (value == null) {
                    continue;
                }
                Object[] items;
                if (value instanceof Object[]) {
                    items = (Object[]) value;
                } else if (value instanceof List) {
                    items = ((List<?>) value).toArray();
                } else {
                    throw mismatch(value, "an Object[] or a List");
                }
                if (items.length != width) {
                    throw new ScalarFunctionException("the function returned " + items.length + " elements for a "
                            + typeName + " result, which has " + width);
                }
                for (int j = 0; j < width; j++) {
                    columns[j][i] = items[j];
                }
            }
            ArrowColumn[] children = new ArrowColumn[width];
            for (int j = 0; j < width; j++) {
                children[j] = elements.get(j).encode(columns[j]);
            }
            return column("+s", values, children);
        }
    }

    // ------------------------------------------------------------------ buffers

    /**
     * A column of values: its validity bitmap, left out when nothing is null, then {@code buffers}.
     */
    private static ArrowColumn column(String format, Object[] values, ArrowColumn[] children, byte[]... buffers) {
        int nulls = 0;
        for (Object value : values) {
            if (value == null) {
                nulls++;
            }
        }
        byte[][] all = new byte[buffers.length + 1][];
        if (nulls > 0) {
            all[0] = new byte[bitmapBytes(values.length)];
            for (int i = 0; i < values.length; i++) {
                if (values[i] != null) {
                    setBit(all[0], i);
                }
            }
        }
        System.arraycopy(buffers, 0, all, 1, buffers.length);
        return new ArrowColumn(format, null, nulls > 0, values.length, 0, nulls, all, children);
    }

    /** utf8 or binary: int32 offsets, then every value's bytes end to end. */
    private static ArrowColumn text(String format, Object[] values, Function<Object, byte[]> bytesOf) {
        byte[][] each = new byte[values.length][];
        long total = 0;
        for (int i = 0; i < values.length; i++) {
            if (values[i] != null) {
                each[i] = bytesOf.apply(values[i]);
                total += each[i].length;
            }
        }
        if (total > Integer.MAX_VALUE) {
            throw new ScalarFunctionException(
                    "the function returned " + total + " bytes of text for one batch, more than an Arrow string column holds");
        }
        ByteBuffer offsets = allocate(values.length + 1, Integer.BYTES);
        byte[] data = new byte[(int) total];
        int at = 0;
        for (int i = 0; i < values.length; i++) {
            offsets.putInt(i * Integer.BYTES, at);
            if (each[i] != null) {
                System.arraycopy(each[i], 0, data, at, each[i].length);
                at += each[i].length;
            }
        }
        offsets.putInt(values.length * Integer.BYTES, at);
        return column(format, values, NO_CHILDREN, offsets.array(), data);
    }

    private static ByteBuffer allocate(int count, int width) {
        return ByteBuffer.wrap(new byte[count * width]).order(ByteOrder.nativeOrder());
    }

    private static int bitmapBytes(int bits) {
        return (bits + 7) / 8;
    }

    private static void setBit(byte[] bitmap, int index) {
        bitmap[index >>> 3] |= (byte) (1 << (index & 7));
    }

    private static String charSequence(Object value) {
        return value instanceof CharSequence ? value.toString() : null;
    }

    private static String decimalText(Object value) {
        if (value instanceof BigDecimal) {
            return ((BigDecimal) value).toPlainString();
        }
        if (value instanceof Double || value instanceof Float) {
            double number = ((Number) value).doubleValue();
            // NaN and the infinities go as they are, for chDB to refuse with its own message.
            return Double.isFinite(number) ? BigDecimal.valueOf(number).toPlainString() : Double.toString(number);
        }
        if (value instanceof Number) {
            return value.toString();
        }
        return charSequence(value);
    }
}
