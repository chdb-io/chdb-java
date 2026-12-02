package org.chdb.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import org.chdb.internal.ChdbNativeException;
import org.chdb.jdbc.ChdbFunctions.RegisteredFunction;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Which drops a {@link RegisteredFunction} makes, against a registry whose drop is recorded rather
 * than sent to chDB. Names are process-wide, so a handle must never drop a name that was dropped
 * and registered again since it was made.
 */
class ChdbFunctionsTest {

    private final List<String> dropped = new ArrayList<>();
    private final ChdbFunctions.Registry registry = new ChdbFunctions.Registry(dropped::add);

    @Test
    @DisplayName("closing a handle drops its name once, and only while the name is still the handle's")
    void closeDropsOnlyItsOwnRegistration() throws SQLException {
        RegisteredFunction first = registry.add("f", () -> { });
        assertEquals("f", first.name());
        first.close();
        first.close();
        assertEquals(Collections.singletonList("f"), dropped);

        // Dropped by name, then registered again: the older handle has nothing left to drop.
        RegisteredFunction second = registry.add("f", () -> { });
        registry.dropByName("f");
        RegisteredFunction third = registry.add("f", () -> { });
        second.close();
        assertEquals(Arrays.asList("f", "f"), dropped);
        third.close();
        assertEquals(Arrays.asList("f", "f", "f"), dropped);

        // Names are independent of each other.
        RegisteredFunction a = registry.add("a", () -> { });
        RegisteredFunction b = registry.add("b", () -> { });
        a.close();
        b.close();
        assertEquals(Arrays.asList("f", "f", "f", "a", "b"), dropped);
    }

    @Test
    @DisplayName("a refused registration records nothing, and the handle that holds the name keeps it")
    void refusedRegistration() throws SQLException {
        RegisteredFunction existing = registry.add("f", () -> { });
        ChdbNativeException refused = new ChdbNativeException("Scalar function 'f' is already registered");
        assertSame(refused, assertThrows(ChdbNativeException.class, () -> registry.add("f", () -> {
            throw refused;
        })));
        existing.close();
        assertEquals(Collections.singletonList("f"), dropped);
    }

    @Test
    @DisplayName("a drop chDB refuses still forgets the name, so the handle does not try again")
    void refusedDrop() throws SQLException {
        List<String> attempts = new ArrayList<>();
        ChdbFunctions.Registry refusing = new ChdbFunctions.Registry(name -> {
            attempts.add(name);
            throw new SQLException("Scalar function '" + name + "' is not registered");
        });
        RegisteredFunction f = refusing.add("f", () -> { });
        assertThrows(SQLException.class, f::close);
        f.close();
        RegisteredFunction g = refusing.add("g", () -> { });
        assertThrows(SQLException.class, () -> refusing.dropByName("g"));
        g.close();
        assertEquals(Arrays.asList("f", "g"), attempts);
    }
}
