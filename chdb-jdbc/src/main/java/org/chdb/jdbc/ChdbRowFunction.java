package org.chdb.jdbc;

/**
 * A scalar function computed one row at a time, from any number of arguments.
 *
 * <p>Registered with {@link ChdbScalarFunctionBuilder#withRowFunction}. For one or two arguments,
 * {@link ChdbScalarFunctionBuilder#withFunction(java.util.function.Function)} and its {@code
 * BiFunction} and {@code Supplier} overloads take an ordinary lambda instead.
 *
 * <p>chDB calls it from several of its own threads at once, so it must be safe for concurrent
 * use, and it runs inside a query, so it must not use chDB: the driver refuses any statement,
 * connection or registration started from inside it.
 */
@FunctionalInterface
public interface ChdbRowFunction {

    /**
     * Computes one row.
     *
     * @param arguments one value per declared parameter, in order, as the type mapping in {@link
     *     ChdbFunctions} gives them. The array is reused for the next row; copy it to keep it.
     * @return the row's value, of a Java type the declared return type takes, or null for NULL
     * @throws Exception to fail the query, with the exception as its error message
     */
    Object apply(Object[] arguments) throws Exception;
}
