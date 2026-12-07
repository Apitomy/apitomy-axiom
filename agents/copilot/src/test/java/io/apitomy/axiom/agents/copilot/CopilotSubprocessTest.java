package io.apitomy.axiom.agents.copilot;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;

import java.time.Duration;
import java.util.List;
import java.util.Map;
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
