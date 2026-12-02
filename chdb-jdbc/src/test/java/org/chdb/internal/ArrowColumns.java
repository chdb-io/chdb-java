package org.chdb.internal;

import java.util.ArrayList;
import java.util.List;

/**
 * Builds and reads {@link ArrowColumn}s for tests outside this package, which cannot see their
 * constructor or fields.
 */
public final class ArrowColumns {

    private ArrowColumns() {
    }

    /** A batch as chDB passes one: a struct of {@code rows} rows, one child per argument. */
    public static ArrowColumn batch(int rows, ArrowColumn... arguments) {
        return new ArrowColumn("+s", null, false, rows, 0, 0, new byte[][] {null}, arguments);
    }

    /** {@code values} as the column chDB would pass for an argument declared as {@code type}. */
    public static ArrowColumn argument(String type, Object... values) {
        return ArrowEncoder.forType(ClickHouseType.parse(type)).encode(values);
    }

    public static String format(ArrowColumn column) {
        return column.format;
    }

    /** Every row of {@code column}, read the way an argument declared as {@code type} is. */
    public static List<Object> values(ArrowColumn column, String type) {
        ArrowDecoder.Reader reader = ArrowDecoder.reader(column, ClickHouseType.parse(type), false);
        List<Object> out = new ArrayList<>(column.length);
        for (int i = 0; i < column.length; i++) {
            out.add(reader.read(i));
        }
        return out;
    }
}
