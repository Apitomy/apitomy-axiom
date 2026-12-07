package io.apitomy.axiom.agents.copilot;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;

import java.lang.reflect.Field;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests for {@link CopilotSubprocess}.
 */
@DisabledOnOs(OS.WINDOWS)
class CopilotSubprocessTest {

    private static final int LINES = 20_000;

    /**
     * stdout and stderr are read on separate threads that both append to the execution log; every
     * line from both streams must be present and intact.
     */
    @Test
    void concurrentStdoutAndStderrLinesAreAllLoggedIntact() throws Exception {
        String script = "(i=0; while [ $i -lt " + LINES + " ]; do "
                + "echo '{\"type\":\"tool.call\",\"data\":{\"name\":\"tool'$i'\"}}'; i=$((i+1)); done) & "
                + "(i=0; while [ $i -lt " + LINES + " ]; do echo err$i 1>&2; i=$((i+1)); done) & wait";
        CopilotSubprocess subprocess = new CopilotSubprocess(
                List.of("sh", "-c", script), null, Map.of(), Duration.ofSeconds(120));

        CopilotResult result = subprocess.execute().get(150, TimeUnit.SECONDS);

        String log = result.executionLog();
        List<String> lines = log.lines().toList();
        long toolLines = lines.stream().filter(l -> l.matches("\\[\\d\\d:\\d\\d:\\d\\d] Tool call: tool\\d+")).count();
        long errLines = lines.stream().filter(l -> l.matches("\\[\\d\\d:\\d\\d:\\d\\d] \\[stderr] err\\d+")).count();
        assertEquals(LINES, toolLines, "intact stdout log lines");
        assertEquals(LINES, errLines, "intact stderr log lines");
    }

    /**
     * A process that writes a burst of output and exits at once leaves up to a pipe's worth of
     * unread data behind; all of it, including the final result event, must still be logged.
     */
    @Test
    void burstOutputBeforeImmediateExitIsFullyDrained() throws Exception {
        // ~33KB: more than the reader buffers up front (~16KB), less than the 64KB pipe, so the
        // process exits while unread output is still in the pipe.
        int burst = 600;
        String script = "awk 'BEGIN { for (i = 0; i < " + burst + "; i++) "
                + "printf \"{\\\"type\\\":\\\"tool.call\\\",\\\"data\\\":{\\\"name\\\":\\\"tool%d\\\"}}\\n\", i; "
                + "print \"{\\\"type\\\":\\\"result\\\",\\\"exitCode\\\":0,\\\"sessionId\\\":\\\"s-1\\\"}\" }'";
        CopilotSubprocess subprocess = new CopilotSubprocess(
                List.of("sh", "-c", script), null, Map.of(), Duration.ofSeconds(60));
        Field logField = CopilotSubprocess.class.getDeclaredField("log");
        logField.setAccessible(true);
        StringBuilder log = (StringBuilder) logField.get(subprocess);

        CompletableFuture<CopilotResult> future = subprocess.execute();
        // Once the process is launched, hold the log monitor so the stdout reader stalls on its
        // first entry while the process writes everything and exits (a slow reader, as under load).
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!logContains(log, "=== Execution ===") && System.nanoTime() < deadline) {
            Thread.sleep(1);
        }
        synchronized (log) {
            Thread.sleep(2000);
        }
        CopilotResult result = future.get(90, TimeUnit.SECONDS);

        long toolLines = result.executionLog().lines()
                .filter(l -> l.matches("\\[\\d\\d:\\d\\d:\\d\\d] Tool call: tool\\d+")).count();
        assertEquals(burst, toolLines, "tool call lines");
        assertEquals("s-1", result.sessionId(), "session id from final result event");
    }

    /**
     * The stream readers must not depend on the common pool: with every common-pool worker but
     * one busy, a process writing more than a pipe's capacity must still be drained and finish.
     */
    @Test
    void readersDoNotStarveWhenCommonPoolIsBusy() throws Exception {
        // Leave exactly one common-pool worker free (with parallelism 1, as on a single CPU, the
        // pool already has only one).
        int blockerCount = Math.max(0, ForkJoinPool.getCommonPoolParallelism() - 1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch started = new CountDownLatch(blockerCount);
        List<CompletableFuture<Void>> blockers = new ArrayList<>();
        try {
            for (int i = 0; i < blockerCount; i++) {
                blockers.add(CompletableFuture.runAsync(() -> {
                    started.countDown();
                    awaitQuietly(release);
                }));
            }
            assertTrue(started.await(10, TimeUnit.SECONDS), "blockers occupy the common pool");

            String script = "awk 'BEGIN { for (i = 0; i < 5000; i++) "
                    + "printf \"{\\\"type\\\":\\\"tool.call\\\",\\\"data\\\":{\\\"name\\\":\\\"tool%d\\\"}}\\n\", i }'";
            CopilotSubprocess subprocess = new CopilotSubprocess(
                    List.of("sh", "-c", script), null, Map.of(), Duration.ofSeconds(20));

            long start = System.nanoTime();
            CopilotResult result = subprocess.execute().get(40, TimeUnit.SECONDS);
            long seconds = Duration.ofNanos(System.nanoTime() - start).toSeconds();

            assertEquals(0, result.exitCode(), "exit code (124 means the process timed out)");
            assertTrue(seconds < 10, "completed in " + seconds + "s");
        } finally {
            release.countDown();
            CompletableFuture.allOf(blockers.toArray(new CompletableFuture[0])).get(10, TimeUnit.SECONDS);
        }
    }

    private static boolean logContains(StringBuilder log, String text) {
        synchronized (log) {
            return log.indexOf(text) >= 0;
        }
    }

    private static void awaitQuietly(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * A kill requested before the process has started must still terminate it once started.
     */
    @Test
    void killBeforeStartTerminatesProcess() throws Exception {
        CopilotSubprocess subprocess = new CopilotSubprocess(
                List.of("sleep", "30"), null, Map.of(), Duration.ofSeconds(60));
        subprocess.kill();
        long start = System.nanoTime();
        subprocess.execute().get(20, TimeUnit.SECONDS);
        assertTrue(Duration.ofNanos(System.nanoTime() - start).toSeconds() < 15);
    }
}
