package io.apitomy.axiom.agents.claudecode;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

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

    private static void await(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
