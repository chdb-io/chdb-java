package org.chdb.arrow;

/**
 * Scalar user-defined functions computed with Arrow vectors, a batch of rows per call.
 *
 * <pre>{@code
 * ArrowFunctions.scalarFunction()
 *         .withName("weighted")
 *         .withParameters("Float64", "Float64")
 *         .withReturnType("Float64")
 *         .withVectorizedFunction((arguments, allocator) -> {
 *             Float8Vector values = (Float8Vector) arguments.getVector(0);
 *             Float8Vector weights = (Float8Vector) arguments.getVector(1);
 *             Float8Vector out = new Float8Vector("weighted", allocator);
 *             out.allocateNew(arguments.getRowCount());
 *             for (int i = 0; i < arguments.getRowCount(); i++) {
 *                 out.set(i, values.get(i) * weights.get(i));
 *             }
 *             out.setValueCount(arguments.getRowCount());
 *             return out;
 *         })
 *         .register(connection);
 * }</pre>
 *
 * <p>The arguments arrive as chDB sends them, through Arrow's C Data Interface without a copy;
 * the result goes back the same way. The registry, the flags and the threading are chdb-jdbc's:
 * see {@code org.chdb.jdbc.ChdbFunctions}, which also drops these functions.
 */
public final class ArrowFunctions {

    private ArrowFunctions() {
    }

    /** Starts declaring a scalar function computed a batch at a time. */
    public static ArrowScalarFunctionBuilder scalarFunction() {
        return new ArrowScalarFunctionBuilder();
    }
}
