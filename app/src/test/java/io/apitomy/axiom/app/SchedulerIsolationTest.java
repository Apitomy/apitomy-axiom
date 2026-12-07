package io.apitomy.axiom.app;

import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.util.List;

/**
 * A failure for one subject (task queue) or one wait (wait scheduler) must not stop the others.
 */
class SchedulerIsolationTest {

    @Test
    void taskQueuePollerContinuesAfterSubjectFailure() {
        TaskQueuePoller poller = new TaskQueuePoller();
        poller.taskExecutionService = Mockito.mock(TaskExecutionService.class);
        Mockito.doThrow(new RuntimeException("boom")).when(poller.taskExecutionService).dispatchNextTask(1L);

        poller.dispatchSubjects(List.of(1L, 2L));

        Mockito.verify(poller.taskExecutionService).dispatchNextTask(2L);
    }

    @Test
    void waitSchedulerContinuesAfterWaitFailure() {
        WorkflowWaitScheduler scheduler = Mockito.spy(new WorkflowWaitScheduler());
        Mockito.doThrow(new RuntimeException("boom")).when(scheduler).resumeWait(1L);
        Mockito.doNothing().when(scheduler).resumeWait(2L);

        scheduler.resumeWaits(List.of(1L, 2L));

        Mockito.verify(scheduler).resumeWait(2L);
    }
}
