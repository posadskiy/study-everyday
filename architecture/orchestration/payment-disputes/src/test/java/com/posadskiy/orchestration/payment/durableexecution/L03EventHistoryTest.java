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

    /**
     * The lab activities, plus a way to keep psp running until the test lets it finish.
     * With {@code holdPsp = true}, psp signals "I started" and then waits for "you may finish".
     */
    static class PspCanWait extends RecordingStepActivities {
        volatile boolean holdPsp;
        final CountDownLatch pspStarted = new CountDownLatch(1);    // psp counts down: "I am running"
        final CountDownLatch pspMayFinish = new CountDownLatch(1);  // the test counts down: "finish now"

        @Override
        public String step(String name) {
            if (name.equals("psp") && holdPsp) {
                pspStarted.countDown();
                try {
                    pspMayFinish.await(30, TimeUnit.SECONDS);  // the activity thread waits here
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

    /** Before each test: an in-memory Temporal server and one worker that runs our workflow and activities. */
    @BeforeEach
    void start() {
        env = TestWorkflowEnvironment.newInstance();
        Worker worker = env.newWorker(TASK_QUEUE);  // polls TASK_QUEUE
        worker.registerWorkflowImplementationTypes(ThreeStepWorkflow.Impl.class);
        activities = new PspCanWait();
        worker.registerActivitiesImplementations(activities);
        env.start();                                // the worker starts polling
        client = env.getWorkflowClient();           // what an application uses to start workflows
    }

    @AfterEach
    void stop() {
        env.close();
    }

    @Test
    void historyStoresEveryInputAndEveryResult() {
        // run() blocks until the whole workflow completes, so the history below is complete.
        newWorkflow("l03-payloads").run("ref-1");

        WorkflowExecutionHistory history = client.fetchHistory("l03-payloads");
        Histories.print("finished three-step workflow", history);

        // The workflow input, each activity's input and result, the workflow result: all stored as JSON.
        assertThat(Histories.payloads(history)).containsExactly(
                "\"ref-1\"",                            // workflow input
                "\"validate\"", "\"validate:done\"",    // activity input, activity result
                "\"reserve\"", "\"reserve:done\"",
                "\"psp\"", "\"psp:done\"",
                "\"done:ref-1\"");                      // workflow result
    }

    @Test
    void activityThatIsStillRunningIsNotInTheHistoryYet() throws Exception {
        activities.holdPsp = true;

        // start() returns at once; the workflow runs in the background on the worker.
        ThreeStepWorkflow workflow = newWorkflow("l03-in-flight");
        WorkflowClient.start(workflow::run, "ref-1");

        // Wait until validate and reserve are done and the worker is inside psp.
        activities.pspStarted.await(10, TimeUnit.SECONDS);

        // Read the history now, while psp is running. The server only knows "psp was scheduled":
        // a running attempt writes nothing. Its Started event is written together with its result.
        Histories.print("while psp is running", client.fetchHistory("l03-in-flight"));
        assertThat(Histories.events(client, "l03-in-flight")).last().isEqualTo("ActivityTaskScheduled");
        assertThat(startedCount("l03-in-flight")).isEqualTo(2);  // ActivityTaskStarted for validate and reserve only

        // Let psp finish, then wait for the workflow to complete.
        activities.pspMayFinish.countDown();
        WorkflowStub.fromTyped(workflow).getResult(String.class);

        assertThat(startedCount("l03-in-flight")).isEqualTo(3);  // now psp has its Started event too
    }

    /** How many ActivityTaskStarted events the history has. */
    private int startedCount(String workflowId) {
        return Collections.frequency(Histories.events(client, workflowId), "ActivityTaskStarted");
    }

    /** A client-side handle for a new workflow with this ID. Creating it starts nothing. */
    private ThreeStepWorkflow newWorkflow(String workflowId) {
        return client.newWorkflowStub(
                ThreeStepWorkflow.class,
                WorkflowOptions.newBuilder().setTaskQueue(TASK_QUEUE).setWorkflowId(workflowId).build());
    }
}
