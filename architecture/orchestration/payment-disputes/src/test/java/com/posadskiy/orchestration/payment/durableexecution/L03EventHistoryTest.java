package com.posadskiy.orchestration.payment.durableexecution;

import io.temporal.client.WorkflowClient;
import io.temporal.client.WorkflowOptions;
import io.temporal.client.WorkflowStub;
import io.temporal.common.WorkflowExecutionHistory;
import io.temporal.testing.TestWorkflowEnvironment;
import io.temporal.worker.Worker;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Collections;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Lesson 3 lab: what the event history contains, and what it does not.
 *
 * <p>Run: {@code mvn -q test -Dtest=L03EventHistoryTest}
 */
class L03EventHistoryTest {

    private static final String TASK_QUEUE = "l03-history";

    /** The lab activities, plus a switch that holds the psp step open until the test says go. */
    static class PspCanWait extends RecordingStepActivities {
        volatile boolean holdPsp;
        final CountDownLatch pspStarted = new CountDownLatch(1);
        final CountDownLatch pspMayFinish = new CountDownLatch(1);

        @Override
        public String step(String name) {
            if (name.equals("psp") && holdPsp) {
                pspStarted.countDown();
                try {
                    pspMayFinish.await(30, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    throw new RuntimeException(e);
                }
            }
            return super.step(name);
        }
    }

    private TestWorkflowEnvironment env;
    private WorkflowClient client;
    private PspCanWait activities;

    @BeforeEach
    void start() {
        env = TestWorkflowEnvironment.newInstance();
        Worker worker = env.newWorker(TASK_QUEUE);
        worker.registerWorkflowImplementationTypes(ThreeStepWorkflow.Impl.class);
        activities = new PspCanWait();
        worker.registerActivitiesImplementations(activities);
        env.start();
        client = env.getWorkflowClient();
    }

    @AfterEach
    void stop() {
        env.close();
    }

    @Test
    void historyStoresEveryInputAndEveryResult() {
        newWorkflow("l03-payloads").run("ref-1");

        WorkflowExecutionHistory history = client.fetchHistory("l03-payloads");
        Histories.print("finished three-step workflow", history);

        // The workflow input, each activity's input and result, the workflow result: all stored as JSON.
        assertThat(Histories.payloads(history)).containsExactly(
                "\"ref-1\"",
                "\"validate\"", "\"validate:done\"",
                "\"reserve\"", "\"reserve:done\"",
                "\"psp\"", "\"psp:done\"",
                "\"done:ref-1\"");
    }

    @Test
    void activityThatIsStillRunningIsNotInTheHistoryYet() throws Exception {
        activities.holdPsp = true;
        ThreeStepWorkflow workflow = newWorkflow("l03-in-flight");
        WorkflowClient.start(workflow::run, "ref-1");
        activities.pspStarted.await(10, TimeUnit.SECONDS);

        // A worker is inside psp right now. The history only says "psp was scheduled".
        Histories.print("while psp is running", client.fetchHistory("l03-in-flight"));
        assertThat(Histories.events(client, "l03-in-flight")).last().isEqualTo("ActivityTaskScheduled");
        assertThat(startedCount("l03-in-flight")).isEqualTo(2);  // validate and reserve only

        activities.pspMayFinish.countDown();
        WorkflowStub.fromTyped(workflow).getResult(String.class);

        assertThat(startedCount("l03-in-flight")).isEqualTo(3);  // psp's Started is written when it ends
    }

    private int startedCount(String workflowId) {
        return Collections.frequency(Histories.events(client, workflowId), "ActivityTaskStarted");
    }

    private ThreeStepWorkflow newWorkflow(String workflowId) {
        return client.newWorkflowStub(
                ThreeStepWorkflow.class,
                WorkflowOptions.newBuilder().setTaskQueue(TASK_QUEUE).setWorkflowId(workflowId).build());
    }
}
