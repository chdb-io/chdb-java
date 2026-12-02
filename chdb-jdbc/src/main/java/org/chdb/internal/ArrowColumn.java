package org.chdb.internal;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * One Arrow array with its buffers on the Java heap: what {@link ChdbNative#copyArrowArray}
 * makes of a scalar function's arguments, and what {@link ChdbNative#exportArrowArray} turns into
 * the function's result.
 *
 * <p>Not public API. The buffers are the array's Arrow C Data buffers in the order the format lays
 * them out -- the validity bitmap first, then offsets and values -- copied rather than viewed, so
 * nothing here points into engine memory that chDB frees when the callback returns. A null entry
 * is a buffer the array leaves out: a validity bitmap when nothing is null, or one of zero bytes.
 * Multi-byte values are in the platform's byte order, which is little-endian on every platform the
 * driver supports.
 *
 * <p>The shim constructs these and reads their fields by name, so the constructor's signature and
 * the field names are part of the JNI contract versioned by {@link ChdbNative#JNI_ABI_VERSION}.
 */
public final class ArrowColumn {

    final String format;
    /** {@code ARROW:extension:name} from the field's metadata, such as {@code arrow.uuid}; null if none. */
    final String extension;
    final boolean nullable;
    final int length;
    final int offset;
    /** -1 when the producer did not count them. */
    final int nullCount;
    final byte[][] buffers;
    final ArrowColumn[] children;

    ArrowColumn(
            String format,
            String extension,
            boolean nullable,
            int length,
            int offset,
            int nullCount,
            byte[][] buffers,
            ArrowColumn[] children) {
        this.format = format;
        this.extension = extension;
        this.nullable = nullable;
        this.length = length;
        this.offset = offset;
        this.nullCount = nullCount;
        this.buffers = buffers;
        this.children = children;
    }

    /** Rows in the array. For a scalar function's argument struct, rows in the batch. */
    public int length() {
        return length;
    }

    boolean isNull(int row) {
        if (nullCount == 0 || buffers.length == 0 || buffers[0] == null) {
            return false;
        }
        return !bit(buffers[0], offset + row);
    }

    /** Buffer {@code index} for reading values, or null when the array leaves it out. */
    ByteBuffer buffer(int index) {
        byte[] bytes = buffers[index];
        return bytes == null ? null : ByteBuffer.wrap(bytes).order(ByteOrder.nativeOrder());
    }

    static boolean bit(byte[] bitmap, int index) {
        return (bitmap[index >>> 3] & (1 << (index & 7))) != 0;
    }
}
