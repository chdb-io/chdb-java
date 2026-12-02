package org.chdb.arrow;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.Buffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.arrow.c.ArrowArray;
import org.apache.arrow.c.ArrowSchema;
import org.apache.arrow.c.Data;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.memory.RootAllocator;
import org.apache.arrow.vector.BigIntVector;
import org.apache.arrow.vector.FieldVector;
import org.apache.arrow.vector.VectorSchemaRoot;
import org.apache.arrow.vector.types.pojo.Schema;
import org.apache.arrow.vector.util.TransferPair;
import org.chdb.internal.ScalarFunctionException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;

/**
 * A batch through {@link ArrowFunctionCallback} the way chDB passes one, without an engine: the
 * test plays chDB, exporting the arguments into C Data structs and importing the result from
 * them. Its allocator stands for chDB's memory, so closing it afterwards fails any test whose
 * callback kept an argument or a result buffer it had to give back.
 *
 * <p>Needs {@code --add-opens=java.base/java.nio=ALL-UNNAMED}, as every Arrow test here does.
 */
@EnabledIf("arrowCanAllocate")
class ArrowFunctionCallbackTest {

    private BufferAllocator chdb;

    /** Arrow's allocator reads java.nio internals, which a JVM since 16 opens only when asked. */
    static boolean arrowCanAllocate() {
        return Buffer.class.getModule().isOpen("java.nio", ArrowFunctionCallbackTest.class.getModule());
    }

    @BeforeEach
    void open() {
        chdb = new RootAllocator();
    }

    @AfterEach
    void everythingWasGivenBack() {
        chdb.close();
    }

    /**
     * Runs one batch: exports {@code arguments}, calls the callback with the structs' addresses,
     * releases what it left in the argument structs, as chDB does, and imports the result.
     */
    private FieldVector call(ArrowFunctionCallback callback, VectorSchemaRoot arguments) throws Exception {
        try (ArrowArray array = ArrowArray.allocateNew(chdb);
                ArrowSchema schema = ArrowSchema.allocateNew(chdb);
                ArrowArray result = ArrowArray.allocateNew(chdb);
                ArrowSchema resultSchema = ArrowSchema.allocateNew(chdb)) {
            Data.exportVectorSchemaRoot(chdb, arguments, null, array, schema);
            try {
                callback.apply(schema.memoryAddress(), array.memoryAddress(), resultSchema.memoryAddress(), result.memoryAddress());
            } catch (Exception e) {
                assertEquals(0, result.snapshot().release, "a failed batch leaves the result structs empty");
                throw e;
            } finally {
                assertEquals(0, array.snapshot().release, "the callback took the arguments over");
                array.release();
                schema.release();
            }
            return Data.importVector(chdb, result, resultSchema, null);
        }
    }

    private VectorSchemaRoot longs(long... values) {
        BigIntVector vector = new BigIntVector("c0", chdb);
        vector.allocateNew(values.length);
        for (int i = 0; i < values.length; i++) {
            vector.set(i, values[i]);
        }
        vector.setValueCount(values.length);
        VectorSchemaRoot root = VectorSchemaRoot.of(vector);
        root.setRowCount(values.length);
        return root;
    }

    private static BigIntVector longs(BufferAllocator allocator, int rows, long value) {
        BigIntVector out = new BigIntVector("out", allocator);
        out.allocateNew(rows);
        for (int i = 0; i < rows; i++) {
            out.set(i, value);
        }
        out.setValueCount(rows);
        return out;
    }

    private static List<Object> values(FieldVector vector) {
        List<Object> out = new ArrayList<>();
        for (int i = 0; i < vector.getValueCount(); i++) {
            out.add(vector.getObject(i));
        }
        return out;
    }

    @Test
    void aBatchIsImportedComputedAndExported() throws Exception {
        AtomicReference<BufferAllocator> own = new AtomicReference<>();
        ArrowFunctionCallback plusOne = new ArrowFunctionCallback((arguments, allocator) -> {
            own.set(allocator);
            BigIntVector in = (BigIntVector) arguments.getVector(0);
            BigIntVector out = longs(allocator, arguments.getRowCount(), 0);
            for (int i = 0; i < arguments.getRowCount(); i++) {
                out.set(i, in.get(i) + 1);
            }
            return out;
        });
        try (VectorSchemaRoot arguments = longs(1, 2, 3); FieldVector result = call(plusOne, arguments)) {
            assertEquals(Arrays.asList(2L, 3L, 4L), values(result));
            assertTrue(own.get().getAllocatedMemory() > 0, "the result is the callback's until chDB releases it");
        }
        assertEquals(0, own.get().getAllocatedMemory(), "releasing the result gave everything back");
        plusOne.abandon();
    }

    @Test
    void aBatchWithoutArgumentsKeepsItsRowCount() throws Exception {
        ArrowFunctionCallback rows = new ArrowFunctionCallback((arguments, allocator) -> {
            assertEquals(0, arguments.getFieldVectors().size());
            return longs(allocator, arguments.getRowCount(), arguments.getRowCount());
        });
        try (VectorSchemaRoot none = new VectorSchemaRoot(new Schema(Collections.emptyList()), Collections.emptyList(), 3);
                FieldVector result = call(rows, none)) {
            assertEquals(Arrays.asList(3L, 3L, 3L), values(result));
        }
        rows.abandon();
    }

    @Test
    void anArgumentCanBeTheResult() throws Exception {
        ArrowFunctionCallback identity = new ArrowFunctionCallback((arguments, allocator) -> (FieldVector) arguments.getVector(0));
        FieldVector result;
        try (VectorSchemaRoot arguments = longs(7, 9)) {
            result = call(identity, arguments);
        }
        // The arguments' own buffers, outliving both the batch and the root they came from.
        try (FieldVector kept = result) {
            assertEquals(Arrays.asList(7L, 9L), values(kept));
        }
        identity.abandon();
    }

    @Test
    void aResultOfTheWrongLengthOrNoneFailsTheBatch() throws Exception {
        AtomicReference<BufferAllocator> own = new AtomicReference<>();
        ArrowFunctionCallback tooLong = new ArrowFunctionCallback((arguments, allocator) -> {
            own.set(allocator);
            return longs(allocator, arguments.getRowCount() + 1, 0);
        });
        ArrowFunctionCallback nothing = new ArrowFunctionCallback((arguments, allocator) -> null);
        try (VectorSchemaRoot arguments = longs(1)) {
            ScalarFunctionException e = assertThrows(ScalarFunctionException.class, () -> call(tooLong, arguments));
            assertEquals("the function returned 2 values for a batch of 1 rows", e.getMessage());
            assertEquals(0, own.get().getAllocatedMemory(), "the refused vector was closed");
        }
        try (VectorSchemaRoot arguments = longs(1)) {
            ScalarFunctionException e = assertThrows(ScalarFunctionException.class, () -> call(nothing, arguments));
            assertEquals("the function returned null instead of a vector", e.getMessage());
        }
        tooLong.abandon();
        nothing.abandon();
    }

    @Test
    void anExceptionGivesTheArgumentsBack() throws Exception {
        IllegalStateException thrown = new IllegalStateException("no batches today");
        ArrowFunctionCallback failing = new ArrowFunctionCallback((arguments, allocator) -> {
            throw thrown;
        });
        try (VectorSchemaRoot arguments = longs(1, 2)) {
            assertSame(thrown, assertThrows(IllegalStateException.class, () -> call(failing, arguments)));
        }
        failing.abandon();
    }

    @Test
    void aTransferredArgumentOutlivesTheBatchUntilClosed() throws Exception {
        AtomicReference<BufferAllocator> own = new AtomicReference<>();
        AtomicReference<FieldVector> kept = new AtomicReference<>();
        ArrowFunctionCallback keeping = new ArrowFunctionCallback((arguments, allocator) -> {
            own.set(allocator);
            TransferPair transfer = arguments.getVector(0).getTransferPair(allocator);
            transfer.transfer();
            kept.set((FieldVector) transfer.getTo());
            return longs(allocator, arguments.getRowCount(), 0);
        });
        try (VectorSchemaRoot arguments = longs(42); FieldVector result = call(keeping, arguments)) {
            assertEquals(Collections.singletonList(0L), values(result));
        }
        // chDB has released the batch, and the transferred argument is still there to read.
        try (FieldVector buffer = kept.get()) {
            assertEquals(Collections.singletonList(42L), values(buffer));
            assertTrue(own.get().getAllocatedMemory() > 0);
        }
        // Closed, it went back to chDB, and the registration's allocator closes without complaint.
        assertEquals(0, own.get().getAllocatedMemory());
        keeping.release();
    }
}
