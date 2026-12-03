package com.posadskiy.orchestration.payment.durableexecution;

import io.temporal.client.WorkflowClient;
import io.temporal.client.WorkflowOptions;
import io.temporal.client.WorkflowStub;
import io.temporal.testing.TestWorkflowEnvironment;
import io.temporal.worker.Worker;
import io.temporal.workflow.SignalMethod;
import io.temporal.workflow.Workflow;
import io.temporal.workflow.WorkflowInterface;
import io.temporal.workflow.WorkflowMethod;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Lesson 7 lab: durable timers.
 *
 * <p>A 24-hour sleep and a 30-day deadline, both finished in milliseconds because the test
 * server skips time when every workflow is just waiting.
 *
 * <p>Run: {@code mvn -q test -Dtest=L07TimersTest}
 */
class L07TimersTest {

    private static final String TASK_QUEUE = "l07-timers";

    /** Reserve, wait 24 hours, release. */
    @WorkflowInterface
    public interface CoolingOffWorkflow {

        @WorkflowMethod
        String run(String refundId);

        class Impl implements CoolingOffWorkflow {
            private final StepActivities activities = StepActivities.newStub();

            @Override
            public String run(String refundId) {
                activities.step("reserve");
                Workflow.sleep(Duration.ofHours(24));  // durable: the server owns the timer, no thread waits
                activities.step("release");
                return "released";
            }
        }
    }

    /** Wait up to 30 days for evidence; whichever comes first decides the outcome. */
    @WorkflowInterface
    public interface ChargebackDeadlineWorkflow {

        @WorkflowMethod
        String run(String chargebackId);

        /** A message from outside into the running workflow (lesson 7 section 3, in depth in lesson 8). */
        @SignalMethod
        void evidenceReceived();

        class Impl implements ChargebackDeadlineWorkflow {
            private final StepActivities activities = StepActivities.newStub();
            private boolean evidence;

            @Override
            public String run(String chargebackId) {
                boolean arrived = Workflow.await(Duration.ofDays(30), () -> evidence);
                if (arrived) {
                    activities.step("represent");
                    return "REPRESENTED";
                }
                activities.step("accept-liability");
                return "ACCEPTED_AFTER_DEADLINE";
            }

            @Override
            public void evidenceReceived() {
                evidence = true;
            }
        }
    }

    private TestWorkflowEnvironment env;
    private WorkflowClient client;
    private RecordingStepActivities activities;

    /** Before each test: an in-memory Temporal server and one worker that polls TASK_QUEUE. */
    @BeforeEach
    void start() {
        env = TestWorkflowEnvironment.newInstance();
        Worker worker = env.newWorker(TASK_QUEUE);
        worker.registerWorkflowImplementationTypes(CoolingOffWorkflow.Impl.class, ChargebackDeadlineWorkflow.Impl.class);
        activities = new RecordingStepActivities();
        worker.registerActivitiesImplementations(activities);
        env.start();
        client = env.getWorkflowClient();
    }

    @AfterEach
    void stop() {
        env.close();
    }

    @Test
    void sleepIsRecordedAsTimerStartedThenTimerFired() {
        CoolingOffWorkflow workflow = client.newWorkflowStub(CoolingOffWorkflow.class, options("l07-cooling-off"));

        // run() blocks until the workflow ends. While the workflow sleeps, nothing else runs,
        // so the test server jumps its clock forward 24 hours instead of waiting.
        assertThat(workflow.run("r-1")).isEqualTo("released");

        Histories.print("cooling-off history", client.fetchHistory("l07-cooling-off"));
        // The sleep is two events: the worker asked for a timer, later the server fired it.
        // containsSubsequence: these events in this order, other events (workflow tasks) between them.
        List<String> events = Histories.events(client, "l07-cooling-off");
        assertThat(events).containsSubsequence(
                "ActivityTaskScheduled",  // reserve
                "TimerStarted",           // the 24 h sleep begins
                "TimerFired",             // 24 h later (test time)
                "ActivityTaskScheduled"); // release
    }

    @Test
    void thirtyDayDeadlinePassesInMillisecondsOfRealTime() {
        // Two clocks: the real one (wall time) and the test server's clock, which it can skip forward.
        long wallStart = System.nanoTime();
        long testClockStart = env.currentTimeMillis();

        // No evidence is sent, so the workflow waits the full 30 days and then accepts liability.

        String result = client.newWorkflowStub(ChargebackDeadlineWorkflow.class, options("l07-deadline")).run("cb-1");

        long testClockDays = Duration.ofMillis(env.currentTimeMillis() - testClockStart).toDays();
        long wallMillis = Duration.ofNanos(System.nanoTime() - wallStart).toMillis();
        System.out.println("TEST CLOCK MOVED: " + testClockDays + " days; WALL TIME: " + wallMillis + " ms");

        assertThat(result).isEqualTo("ACCEPTED_AFTER_DEADLINE");
        assertThat(activities.calls).containsExactly("accept-liability");
        assertThat(testClockDays).isGreaterThanOrEqualTo(30);  // 30 days passed for the workflow...
        assertThat(wallMillis).isLessThan(10_000);            // ...in a few real milliseconds
    }

    @Test
    void evidenceBeforeTheDeadlineWinsAndTheTimerNeverFires() {
        ChargebackDeadlineWorkflow workflow = client.newWorkflowStub(ChargebackDeadlineWorkflow.class, options("l07-evidence"));
        WorkflowClient.start(workflow::run, "cb-2");  // returns at once; the workflow starts its 30-day wait

        env.sleep(Duration.ofDays(10));  // move the test clock: ten days pass without evidence
        workflow.evidenceReceived();     // a signal: the await condition becomes true

        // getResult() blocks until the workflow completes.

        assertThat(WorkflowStub.fromTyped(workflow).getResult(String.class)).isEqualTo("REPRESENTED");
        Histories.print("evidence on day 10", client.fetchHistory("l07-evidence"));
        List<String> events = Histories.events(client, "l07-evidence");
        assertThat(events).contains("TimerStarted", "WorkflowExecutionSignaled");
        // The signal came first, so the workflow went on and finished. The 30-day timer never fired.
        assertThat(events).doesNotContain("TimerFired");
    }

    /** Which queue the workflow goes to, and its ID. */
    private static WorkflowOptions options(String workflowId) {
        return WorkflowOptions.newBuilder().setTaskQueue(TASK_QUEUE).setWorkflowId(workflowId).build();
    }
}
