package io.apitomy.axiom.agents.claudecode;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Concurrency tests for {@link ClaudeCodeSubprocess} and {@link ExecutionLogBuilder}.
 */
class ClaudeCodeSubprocessConcurrencyTest {

    private static final int ENTRIES = 50_000;

    /**
     * Entries appended from two threads (stdout and stderr readers) must never interleave.
     */
    @Test
    void concurrentLogEntriesDoNotInterleave() throws Exception {
        ExecutionLogBuilder builder = new ExecutionLogBuilder();
        CountDownLatch go = new CountDownLatch(1);
        Thread a = new Thread(() -> {
            await(go);
            for (int i = 0; i < ENTRIES; i++) {
                builder.text("t" + i);
            }
        });
        Thread b = new Thread(() -> {
            await(go);
            for (int i = 0; i < ENTRIES; i++) {
                builder.stderr("e" + i);
            }
        });
        a.start();
        b.start();
        go.countDown();
        a.join();
        b.join();

        List<String> lines = builder.build().lines().toList();
        long text = lines.stream().filter(l -> l.matches("\\[\\d\\d:\\d\\d:\\d\\d] Text: t\\d+")).count();
        long err = lines.stream().filter(l -> l.matches("\\[\\d\\d:\\d\\d:\\d\\d] \\[stderr] e\\d+")).count();
        assertEquals(ENTRIES, text);
        assertEquals(ENTRIES, err);
    }

    /**
     * A kill requested before the process has started must still terminate it once started.
     */
    @Test
    @DisabledOnOs(OS.WINDOWS)
    void killBeforeStartTerminatesProcess() throws Exception {
        ClaudeCodeSubprocess subprocess = new ClaudeCodeSubprocess(List.of("sleep", "30"), null,
                Map.of(), Duration.ofSeconds(60), null, new ExecutionLogBuilder());
        subprocess.kill();
        long start = System.nanoTime();
        subprocess.execute().get(20, TimeUnit.SECONDS);
        assertTrue(Duration.ofNanos(System.nanoTime() - start).toSeconds() < 15);
    }

    /**
     * A process that writes a burst of output and exits at once leaves unread data in the pipe;
     * all of it, including the final result line, must still be read.
     */
    @Test
    @DisabledOnOs(OS.WINDOWS)
    void burstOutputBeforeImmediateExitIsFullyDrained() throws Exception {
        // ~40KB: more than the reader buffers up front (~16KB), less than the 64KB pipe, so the
        // process exits while unread output is still in the pipe.
        int burst = 600;
        String script = "awk 'BEGIN { for (i = 0; i < " + burst + "; i++) "
                + "printf \"{\\\"type\\\":\\\"assistant\\\",\\\"message\\\":{\\\"content\\\":"
                + "[{\\\"type\\\":\\\"text\\\",\\\"text\\\":\\\"t%d\\\"}]}}\\n\", i; "
                + "print \"{\\\"type\\\":\\\"result\\\",\\\"result\\\":\\\"done\\\",\\\"session_id\\\":\\\"s-1\\\"}\" }'";
        AtomicBoolean first = new AtomicBoolean(true);
        // A slow consumer (as under load): stall on the first line while the process writes
        // everything and exits.
        Consumer<String> slowListener = line -> {
            if (first.getAndSet(false)) {
                sleepQuietly(2000);
            }
        };
        ClaudeCodeSubprocess subprocess = new ClaudeCodeSubprocess(List.of("sh", "-c", script), null,
                Map.of(), Duration.ofSeconds(60), slowListener, new ExecutionLogBuilder());

        ClaudeCodeResult result = subprocess.execute().get(90, TimeUnit.SECONDS);

        long textLines = result.executionLog().lines()
                .filter(l -> l.matches("\\[\\d\\d:\\d\\d:\\d\\d] Text: t\\d+")).count();
        assertEquals(burst, textLines, "text lines");
        assertEquals("done", result.result(), "result from final line");
        assertEquals("s-1", result.sessionId(), "session id from final line");
    }

    /**
     * The stream readers must not depend on the common pool: with every common-pool worker but
     * one busy, a process writing more than a pipe's capacity must still be drained and finish.
     */
    @Test
    @DisabledOnOs(OS.WINDOWS)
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
                    await(release);
                }));
            }
            assertTrue(started.await(10, TimeUnit.SECONDS), "blockers occupy the common pool");

            String script = "awk 'BEGIN { for (i = 0; i < 5000; i++) "
                    + "printf \"{\\\"type\\\":\\\"assistant\\\",\\\"message\\\":{\\\"content\\\":"
                    + "[{\\\"type\\\":\\\"text\\\",\\\"text\\\":\\\"t%d\\\"}]}}\\n\", i; "
                    + "print \"{\\\"type\\\":\\\"result\\\",\\\"result\\\":\\\"done\\\"}\" }'";
            ClaudeCodeSubprocess subprocess = new ClaudeCodeSubprocess(List.of("sh", "-c", script), null,
                    Map.of(), Duration.ofSeconds(20), null, new ExecutionLogBuilder());

            long start = System.nanoTime();
            ClaudeCodeResult result = subprocess.execute().get(40, TimeUnit.SECONDS);
            long seconds = Duration.ofNanos(System.nanoTime() - start).toSeconds();

            assertEquals(0, result.exitCode(), "exit code (124 means the process timed out)");
            assertTrue(seconds < 10, "completed in " + seconds + "s");
        } finally {
            release.countDown();
            CompletableFuture.allOf(blockers.toArray(new CompletableFuture[0])).get(10, TimeUnit.SECONDS);
        }
    }

    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
