package io.apitomy.axiom.agents.opencode;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;

import java.io.IOException;
import java.net.ServerSocket;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests the start/retry behaviour of {@link OpenCodeServerManager} when the server never becomes healthy.
 */
@DisabledOnOs(OS.WINDOWS)
class OpenCodeServerManagerRestartTest {

    /**
     * Manager whose "server" is a long sleep that never answers health checks.
     */
    private static class UnhealthyManager extends OpenCodeServerManager {
        final List<Process> launched = new CopyOnWriteArrayList<>();

        UnhealthyManager(int port) {
            super("127.0.0.1", port);
            healthTimeoutMs = 200;
        }

        @Override
        Process launchProcess(int launchPort) throws IOException {
            Process p = new ProcessBuilder("sleep", "60").start();
            launched.add(p);
            return p;
        }

        @Override
        void backoff(long millis) {
            // no delay in tests
        }
    }

    private static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    @Test
    void failedAttemptsKillTheirProcesses() throws Exception {
        UnhealthyManager manager = new UnhealthyManager(freePort());
        assertThrows(IllegalStateException.class, manager::ensureRunning);
        assertEquals(5, manager.launched.size());
        Thread.sleep(500);
        for (Process p : manager.launched) {
            assertFalse(p.isAlive(), "launched process left running");
        }
    }

    @Test
    void laterEnsureRunningRetriesAgain() throws Exception {
        UnhealthyManager manager = new UnhealthyManager(freePort());
        assertThrows(IllegalStateException.class, manager::ensureRunning);
        assertThrows(IllegalStateException.class, manager::ensureRunning);
        assertEquals(10, manager.launched.size());
    }

    @Test
    void interruptStopsRetrying() throws Exception {
        UnhealthyManager manager = new UnhealthyManager(freePort()) {
            @Override
            Process launchProcess(int launchPort) throws IOException {
                Process p = super.launchProcess(launchPort);
                // Interrupt arrives while the first attempt waits for the server to become healthy
                Thread.currentThread().interrupt();
                return p;
            }
        };
        try {
            assertThrows(IllegalStateException.class, manager::ensureRunning);
            assertTrue(Thread.currentThread().isInterrupted(), "interrupt status preserved");
        } finally {
            Thread.interrupted();
        }
        assertEquals(1, manager.launched.size());
        Thread.sleep(500);
        assertFalse(manager.launched.get(0).isAlive(), "interrupted attempt's process left running");
    }
}
