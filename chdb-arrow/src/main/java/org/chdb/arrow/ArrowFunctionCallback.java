package org.chdb.arrow;

import org.apache.arrow.c.ArrowArray;
import org.apache.arrow.c.ArrowSchema;
import org.apache.arrow.c.Data;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.memory.RootAllocator;
import org.apache.arrow.vector.FieldVector;
import org.apache.arrow.vector.VectorSchemaRoot;
import org.chdb.internal.ScalarFunctionCallback;
import org.chdb.internal.ScalarFunctionException;

/**
 * Runs an {@link ArrowScalarFunction} over each batch chDB passes, through Arrow Java's C Data
 * Interface: the arguments are imported without a copy, and the result is exported the same way.
 *
 * <h2>Memory</h2>
 * Importing moves chDB's argument array into Arrow Java, which releases it back to chDB when the
 * imported vectors close. Exporting hands chDB a reference to the result's buffers, which chDB
 * drops by calling the array's release -- on an engine thread, after this call returned. So the
 * buffers have to come from an allocator that outlives every batch: one owned by the registration,
 * and closed only when chDB destroys the function, after the last query that used it.
 */
final class ArrowFunctionCallback extends ScalarFunctionCallback {

    private final ArrowScalarFunction function;
    private final BufferAllocator allocator = new RootAllocator();

    ArrowFunctionCallback(ArrowScalarFunction function) {
        this.function = function;
    }

    @Override
    protected void apply(long argumentSchema, long arguments, long resultSchema, long result) throws Exception {
        try (VectorSchemaRoot batch = Data.importVectorSchemaRoot(
                allocator, ArrowArray.wrap(arguments), ArrowSchema.wrap(argumentSchema), null)) {
            FieldVector values = function.apply(batch, allocator);
            if (values == null) {
                throw new ScalarFunctionException("the function returned null instead of a vector");
            }
            try {
                if (values.getValueCount() != batch.getRowCount()) {
                    throw new ScalarFunctionException("the function returned " + values.getValueCount()
                            + " values for a batch of " + batch.getRowCount() + " rows");
                }
                Data.exportVector(allocator, values, null, ArrowArray.wrap(result), ArrowSchema.wrap(resultSchema));
            } finally {
                // The export holds its own references to the buffers, until chDB releases them.
                values.close();
            }
        }
    }

    @Override
    protected void release() {
        // Throws if a function still holds a buffer from it -- an argument it transferred and never
        // closed -- and frees nothing that is in use. destroyed() swallows the exception: chDB has
        // let go of the function by then, and there is nobody left to tell.
        allocator.close();
    }
}
