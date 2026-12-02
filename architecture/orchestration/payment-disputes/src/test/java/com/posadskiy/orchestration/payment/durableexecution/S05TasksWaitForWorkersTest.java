package com.posadskiy.orchestration.payment.durableexecution;

import io.temporal.client.WorkflowClient;
import io.temporal.client.WorkflowOptions;
import io.temporal.client.WorkflowStub;
import io.temporal.testing.TestWorkflowEnvironment;
import io.temporal.worker.Worker;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.concurrent.TimeUnit;

import static io.temporal.api.enums.v1.EventType.EVENT_TYPE_WORKFLOW_EXECUTION_STARTED;
import static io.temporal.api.enums.v1.EventType.EVENT_TYPE_WORKFLOW_TASK_SCHEDULED;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Session 5 lab (test part): the server never runs your code, so a workflow started while no
 * worker is polling just waits in the task queue, and nothing is lost.
 *
 * <p>The other part of the session 5 lab is the crash script, {@code scripts/crash-lab.sh}.
 *
 * <p>Run: {@code mvn -q test -Dtest=S05TasksWaitForWorkersTest}
 */
class S05TasksWaitForWorkersTest {

    private static final String TASK_QUEUE = "s05-no-worker-yet";
    private static final String WORKFLOW_ID = "s05-started-before-worker";

    private TestWorkflowEnvironment env;

    @BeforeEach
    void createTestServer() {
        env = TestWorkflowEnvironment.newInstance(); // the worker is created in the test, started later
    }

    @AfterEach
    void stopTestServer() {
        env.close();
    }

    @Test
    void workflowStartedWithNoWorkerWaitsInTheQueueAndRunsWhenAWorkerStarts() throws Exception {
        RecordingStepActivities activities = new RecordingStepActivities();
        Worker worker = env.newWorker(TASK_QUEUE);
        worker.registerWorkflowImplementationTypes(ThreeStepWorkflow.Impl.class);
        worker.registerActivitiesImplementations(activities);
        WorkflowClient client = env.getWorkflowClient();

        // Start the workflow. env.start() has not been called, so no worker polls the queue yet.
        ThreeStepWorkflow workflow = client.newWorkflowStub(
                ThreeStepWorkflow.class,
                WorkflowOptions.newBuilder().setTaskQueue(TASK_QUEUE).setWorkflowId(WORKFLOW_ID).build());
        WorkflowClient.start(workflow::run, "ref-1");

        Histories.print("history before any worker polls", client.fetchHistory(WORKFLOW_ID));
        assertThat(Histories.eventTypes(client, WORKFLOW_ID)).containsExactly(
                EVENT_TYPE_WORKFLOW_EXECUTION_STARTED,
                EVENT_TYPE_WORKFLOW_TASK_SCHEDULED);  // the first task waits in the queue
        assertThat(activities.calls).isEmpty();

        env.start();  // now the worker starts polling

        String result = WorkflowStub.fromTyped(workflow).getResult(30, TimeUnit.SECONDS, String.class);
        assertThat(result).isEqualTo("done:ref-1");
        assertThat(activities.calls).containsExactly("validate", "reserve", "psp");
    }
}
