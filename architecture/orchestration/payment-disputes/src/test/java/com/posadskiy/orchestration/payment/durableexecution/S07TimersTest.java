package com.posadskiy.orchestration.payment.durableexecution;

import io.temporal.api.enums.v1.EventType;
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

import static io.temporal.api.enums.v1.EventType.EVENT_TYPE_ACTIVITY_TASK_SCHEDULED;
import static io.temporal.api.enums.v1.EventType.EVENT_TYPE_TIMER_FIRED;
import static io.temporal.api.enums.v1.EventType.EVENT_TYPE_TIMER_STARTED;
import static io.temporal.api.enums.v1.EventType.EVENT_TYPE_WORKFLOW_EXECUTION_SIGNALED;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Session 7 lab: durable timers.
 *
 * <p>A 24-hour sleep and a 30-day deadline, both finished in milliseconds because the test
 * server skips time when every workflow is just waiting.
 *
 * <p>Run: {@code mvn -q test -Dtest=S07TimersTest}
 */
class S07TimersTest {

    private static final String TASK_QUEUE = "s07-timers";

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

        /** A message from outside into the running workflow (session 7 section 3, in depth in session 8). */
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

    @BeforeEach
    void startTestServerAndWorker() {
        env = TestWorkflowEnvironment.newInstance();
        Worker worker = env.newWorker(TASK_QUEUE);
        worker.registerWorkflowImplementationTypes(CoolingOffWorkflow.Impl.class, ChargebackDeadlineWorkflow.Impl.class);
        activities = new RecordingStepActivities();
        worker.registerActivitiesImplementations(activities);
        env.start();
        client = env.getWorkflowClient();
    }

    @AfterEach
    void stopTestServer() {
        env.close();
    }

    @Test
    void sleepIsRecordedAsTimerStartedThenTimerFired() {
        CoolingOffWorkflow workflow = client.newWorkflowStub(CoolingOffWorkflow.class, options("s07-cooling-off"));

        assertThat(workflow.run("r-1")).isEqualTo("released");

        Histories.print("cooling-off history", client.fetchHistory("s07-cooling-off"));
        List<EventType> timersAndActivities = Histories.eventTypes(client, "s07-cooling-off").stream()
                .filter(type -> type.name().contains("TIMER") || type == EVENT_TYPE_ACTIVITY_TASK_SCHEDULED)
                .toList();
        assertThat(timersAndActivities).containsExactly(
                EVENT_TYPE_ACTIVITY_TASK_SCHEDULED,  // reserve
                EVENT_TYPE_TIMER_STARTED,            // sleep 24 h begins
                EVENT_TYPE_TIMER_FIRED,              // 24 h later
                EVENT_TYPE_ACTIVITY_TASK_SCHEDULED); // release
    }

    @Test
    void thirtyDayDeadlinePassesInMillisecondsOfRealTime() {
        long wallStart = System.nanoTime();
        long testClockStart = env.currentTimeMillis();

        String result = client.newWorkflowStub(ChargebackDeadlineWorkflow.class, options("s07-deadline")).run("cb-1");

        long testClockDays = Duration.ofMillis(env.currentTimeMillis() - testClockStart).toDays();
        long wallMillis = Duration.ofNanos(System.nanoTime() - wallStart).toMillis();
        System.out.println("TEST CLOCK MOVED: " + testClockDays + " days; WALL TIME: " + wallMillis + " ms");

        assertThat(result).isEqualTo("ACCEPTED_AFTER_DEADLINE");
        assertThat(activities.calls).containsExactly("accept-liability");
        assertThat(testClockDays).isGreaterThanOrEqualTo(30);
        assertThat(wallMillis).isLessThan(10_000);
    }

    @Test
    void evidenceBeforeTheDeadlineWinsAndTheTimerNeverFires() {
        ChargebackDeadlineWorkflow workflow = client.newWorkflowStub(ChargebackDeadlineWorkflow.class, options("s07-evidence"));
        WorkflowClient.start(workflow::run, "cb-2");

        env.sleep(Duration.ofDays(10));  // move the test clock: ten days pass without evidence
        workflow.evidenceReceived();

        assertThat(WorkflowStub.fromTyped(workflow).getResult(String.class)).isEqualTo("REPRESENTED");
        Histories.print("evidence on day 10", client.fetchHistory("s07-evidence"));
        List<EventType> history = Histories.eventTypes(client, "s07-evidence");
        assertThat(history).contains(EVENT_TYPE_TIMER_STARTED, EVENT_TYPE_WORKFLOW_EXECUTION_SIGNALED);
        assertThat(history).doesNotContain(EVENT_TYPE_TIMER_FIRED);  // the signal won the race
    }

    private static WorkflowOptions options(String workflowId) {
        return WorkflowOptions.newBuilder().setTaskQueue(TASK_QUEUE).setWorkflowId(workflowId).build();
    }
}
