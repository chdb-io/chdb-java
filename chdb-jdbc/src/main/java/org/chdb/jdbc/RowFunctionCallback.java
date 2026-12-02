package org.chdb.jdbc;

import java.util.List;
import org.chdb.internal.ArrowColumn;
import org.chdb.internal.ArrowDecoder;
import org.chdb.internal.ArrowEncoder;
import org.chdb.internal.ChdbNative;
import org.chdb.internal.ClickHouseType;
import org.chdb.internal.ScalarFunctionCallback;

/**
 * Runs a {@link ChdbRowFunction} over each batch chDB passes: copies the batch's Arrow arguments
 * onto the heap, calls the function once per row with Java values, and hands the results back to
 * chDB as one Arrow array in native memory.
 *
 * <p>Holds nothing native, so there is nothing to release when chDB destroys it.
 */
final class RowFunctionCallback extends ScalarFunctionCallback {

    private final ChdbRowFunction function;
    private final List<ClickHouseType> parameters;
    private final ArrowEncoder result;
    private final boolean binaryStrings;

    RowFunctionCallback(
            ChdbRowFunction function, List<ClickHouseType> parameters, ClickHouseType returnType, int flags) {
        this.function = function;
        this.parameters = parameters;
        this.result = ArrowEncoder.forType(returnType);
        this.binaryStrings = (flags & BINARY_STRINGS) != 0;
    }

    @Override
    protected void apply(long argumentSchema, long arguments, long resultSchema, long result) throws Exception {
        ArrowColumn values = compute(ChdbNative.copyArrowArray(argumentSchema, arguments));
        ChdbNative.exportArrowArray(values, resultSchema, result);
    }

    /** Computes one batch on the heap, from the copy of its arguments to the result to export. */
    ArrowColumn compute(ArrowColumn batch) throws Exception {
        ArrowDecoder.Reader[] readers = ArrowDecoder.readers(batch, parameters, binaryStrings);
        Object[] row = new Object[readers.length];
        Object[] results = new Object[batch.length()];
        for (int i = 0; i < results.length; i++) {
            for (int a = 0; a < readers.length; a++) {
                row[a] = readers[a].read(i);
            }
            results[i] = function.apply(row);
        }
        return result.encode(results);
    }
}
