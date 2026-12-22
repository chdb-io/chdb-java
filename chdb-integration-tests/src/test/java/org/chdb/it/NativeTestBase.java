package org.chdb.it;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import org.chdb.internal.ChdbNative;
import org.junit.jupiter.api.AfterEach;

/**
 * Shared setup for tests that drive a real engine.
 *
 * <p>The important part is {@link #assertNoLeakedHandles()}: work plan section 5.11 requires
 * every native handle to be released by the end of every test, success or failure. Asserting it
 * after each test is what makes a leak show up in the test that caused it rather than as a
 * mysterious drift much later in the run.
 */
abstract class NativeTestBase {

    /** In-memory database. Shared per process, which is why tests use distinct table names. */
    static final String MEMORY_URL = "jdbc:chdb::memory:";

    static final boolean WINDOWS = File.separatorChar == '\\';

    static Connection openMemory() throws SQLException {
        return DriverManager.getConnection(MEMORY_URL);
    }

    /**
     * Resident set size in KB, from ps, or from tasklist on Windows. Coarse, but enough to tell
     * bounded from linear.
     */
    static long residentKb() throws IOException {
        String pid = Long.toString(ProcessHandle.current().pid());
        ProcessBuilder builder =
                WINDOWS
                        ? new ProcessBuilder("tasklist", "/FI", "PID eq " + pid, "/FO", "CSV", "/NH")
                        : new ProcessBuilder("ps", "-o", "rss=", "-p", pid);
        Process process = builder.redirectErrorStream(true).start();
        try (BufferedReader reader =
                new BufferedReader(new InputStreamReader(process.getInputStream()))) {
            String line = reader.readLine();
            if (WINDOWS && line != null) {
                // "java.exe","1234","Console","1","123,456 K", with the digits grouped the way the
                // system locale does it.
                line = line.substring(line.lastIndexOf(",\"") + 1).replaceAll("[^0-9]", "");
            }
            return line == null ? -1 : Long.parseLong(line.trim());
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    @AfterEach
    void assertNoLeakedHandles() {
        assertEquals(
                0, ChdbNative.openHandleCount(ChdbNative.KIND_ROW_BINARY),
                "leaked row-binary stream handles");
        assertEquals(0, ChdbNative.openHandleCount(ChdbNative.KIND_RESULT), "leaked result handles");
        assertEquals(
                0, ChdbNative.openHandleCount(ChdbNative.KIND_CONNECTION), "leaked connection handles");
    }
}
