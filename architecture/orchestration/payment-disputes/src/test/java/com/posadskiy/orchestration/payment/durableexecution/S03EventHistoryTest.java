package com.posadskiy.orchestration.payment.durableexecution;

import io.temporal.api.history.v1.HistoryEvent;
import io.temporal.client.WorkflowClient;
import io.temporal.client.WorkflowOptions;
import io.temporal.client.WorkflowStub;
import io.temporal.common.WorkflowExecutionHistory;
import io.temporal.testing.TestWorkflowEnvironment;
import io.temporal.worker.Worker;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static io.temporal.api.enums.v1.EventType.EVENT_TYPE_ACTIVITY_TASK_SCHEDULED;
import static io.temporal.api.enums.v1.EventType.EVENT_TYPE_ACTIVITY_TASK_STARTED;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Session 3 lab: what the event history contains, and what it does not.
 *
 * <p>Runs {@link ThreeStepWorkflow} (validate, reserve, psp) on Temporal's in-process test server.
 *
 * <p>Run: {@code mvn -q test -Dtest=S03EventHistoryTest}
 */
class S03EventHistoryTest {

    private static final String TASK_QUEUE = "s03-history";

    /** Like {@link RecordingStepActivities}, but a test can hold the "psp" step open. */
    static class GatedStepActivities implements StepActivities {
        final CountDownLatch pspEntered = new CountDownLatch(1);
        volatile CountDownLatch pspGate = new CountDownLatch(0);  // open unless a test closes it

        @Override
        public String step(String name) {
            if (name.equals("psp")) {
                pspEntered.countDown();
                awaitQuietly(pspGate);
            }
            return name + ":done";
        }

        @Override
        public void audit(String name) {
        }
    }

    private TestWorkflowEnvironment env;
    private WorkflowClient client;
    private GatedStepActivities activities;

    @BeforeEach
    void startTestServerAndWorker() {
        env = TestWorkflowEnvironment.newInstance();
        Worker worker = env.newWorker(TASK_QUEUE);
        worker.registerWorkflowImplementationTypes(ThreeStepWorkflow.Impl.class);
        activities = new GatedStepActivities();
        worker.registerActivitiesImplementations(activities);
        env.start();
        client = env.getWorkflowClient();
    }

    @AfterEach
    void stopTestServer() {
        env.close();
    }

    @Test
    void historyStoresEveryInputAndEveryResult() {
        ThreeStepWorkflow workflow = newWorkflow("s03-payloads");
        workflow.run("ref-1");
        WorkflowExecutionHistory history = client.fetchHistory("s03-payloads");
        Histories.print("finished three-step workflow", history);

        List<HistoryEvent> events = history.getEvents();
        List<String> activityInputs = events.stream()
                .filter(HistoryEvent::hasActivityTaskScheduledEventAttributes)
                .map(e -> Histories.json(e.getActivityTaskScheduledEventAttributes().getInput()))
                .toList();
        List<String> activityResults = events.stream()
                .filter(HistoryEvent::hasActivityTaskCompletedEventAttributes)
                .map(e -> Histories.json(e.getActivityTaskCompletedEventAttributes().getResult()))
                .toList();

        // Payloads are stored as JSON text, readable by anyone who can read the history.
        assertThat(Histories.json(events.getFirst().getWorkflowExecutionStartedEventAttributes().getInput()))
                .isEqualTo("\"ref-1\"");
        assertThat(activityInputs).containsExactly("\"validate\"", "\"reserve\"", "\"psp\"");
        assertThat(activityResults).containsExactly("\"validate:done\"", "\"reserve:done\"", "\"psp:done\"");
        assertThat(Histories.json(events.getLast().getWorkflowExecutionCompletedEventAttributes().getResult()))
                .isEqualTo("\"done:ref-1\"");
    }

    @Test
    void activityThatIsStillRunningIsNotInTheHistoryYet() throws Exception {
        activities.pspGate = new CountDownLatch(1);  // psp will hang until the test releases it
        ThreeStepWorkflow workflow = newWorkflow("s03-in-flight");
        WorkflowClient.start(workflow::run, "ref-1");
        assertThat(activities.pspEntered.await(10, TimeUnit.SECONDS)).isTrue();

        // A worker is inside psp right now. The history only says "psp was scheduled".
        WorkflowExecutionHistory whileRunning = client.fetchHistory("s03-in-flight");
        Histories.print("while psp is running", whileRunning);
        assertThat(Histories.eventTypes(whileRunning)).last().isEqualTo(EVENT_TYPE_ACTIVITY_TASK_SCHEDULED);
        assertThat(Histories.count(Histories.eventTypes(whileRunning), EVENT_TYPE_ACTIVITY_TASK_STARTED))
                .isEqualTo(2);  // validate and reserve; psp's start is written only when it finishes

        activities.pspGate.countDown();
        WorkflowStub.fromTyped(workflow).getResult(String.class);

        assertThat(Histories.count(Histories.eventTypes(client, "s03-in-flight"), EVENT_TYPE_ACTIVITY_TASK_STARTED))
                .isEqualTo(3);
    }

    private ThreeStepWorkflow newWorkflow(String workflowId) {
        return client.newWorkflowStub(
                ThreeStepWorkflow.class,
                WorkflowOptions.newBuilder().setTaskQueue(TASK_QUEUE).setWorkflowId(workflowId).build());
    }

    private static void awaitQuietly(CountDownLatch latch) {
        try {
            latch.await(30, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}
