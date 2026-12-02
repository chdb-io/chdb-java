package org.chdb.arrow;

import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.vector.FieldVector;
import org.apache.arrow.vector.VectorSchemaRoot;

/**
 * A scalar function computed one batch of rows at a time, with Arrow vectors. Registered with
 * {@link ArrowScalarFunctionBuilder#withVectorizedFunction}.
 *
 * <p>chDB calls it from several of its own threads at once, so it must be safe for concurrent
 * use, and it runs inside a query, so it must not use chDB.
 */
@FunctionalInterface
public interface ArrowScalarFunction {

    /**
     * Computes one batch.
     *
     * @param arguments one vector per declared parameter, in declaration order -- read them by
     *     index, since their names are chDB's {@code c0}, {@code c1}, ... -- holding the batch's
     *     rows. Valid only during the call: it is closed when the call returns, so transfer what
     *     you keep.
     * @param allocator for the result, and for anything else the call allocates. It belongs to the
     *     registration, which closes it once chDB has dropped the function.
     * @return a vector of exactly {@code arguments.getRowCount()} values, of any Arrow type chDB
     *     converts to the declared return type. The result is exported to chDB and then closed,
     *     so it must not be used afterwards. It may be one of the argument vectors.
     * @throws Exception to fail the query, with the exception as its error message
     */
    FieldVector apply(VectorSchemaRoot arguments, BufferAllocator allocator) throws Exception;
}
