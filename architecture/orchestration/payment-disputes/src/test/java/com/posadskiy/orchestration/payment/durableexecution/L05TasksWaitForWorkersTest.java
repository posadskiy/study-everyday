package com.posadskiy.orchestration.payment.durableexecution;

import io.temporal.client.WorkflowClient;
import io.temporal.client.WorkflowOptions;
import io.temporal.client.WorkflowStub;
import io.temporal.testing.TestWorkflowEnvironment;
import io.temporal.worker.Worker;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Lesson 5 lab (test part): a workflow started while no worker polls just waits in the queue.
 * The other part of the lab is {@code scripts/crash-lab.sh}.
 *
 * <p>Run: {@code mvn -q test -Dtest=L05TasksWaitForWorkersTest}
 */
class L05TasksWaitForWorkersTest {

    private static final String TASK_QUEUE = "l05-no-worker-yet";
    private static final String WORKFLOW_ID = "l05-started-before-worker";

    private final TestWorkflowEnvironment env = TestWorkflowEnvironment.newInstance();

    @AfterEach
    void stop() {
        env.close();
    }

    @Test
    void workflowStartedWithNoWorkerWaitsInTheQueueAndRunsWhenAWorkerStarts() {
        // A worker is created and registered, but it does not poll until env.start().
        RecordingStepActivities activities = new RecordingStepActivities();
        Worker worker = env.newWorker(TASK_QUEUE);
        worker.registerWorkflowImplementationTypes(ThreeStepWorkflow.Impl.class);
        worker.registerActivitiesImplementations(activities);
        WorkflowClient client = env.getWorkflowClient();

        // Start the workflow. env.start() was not called yet, so no worker polls the queue.
        ThreeStepWorkflow workflow = client.newWorkflowStub(
                ThreeStepWorkflow.class,
                WorkflowOptions.newBuilder().setTaskQueue(TASK_QUEUE).setWorkflowId(WORKFLOW_ID).build());
        WorkflowClient.start(workflow::run, "ref-1");  // returns at once; the server accepted the start

        Histories.print("before any worker polls", client.fetchHistory(WORKFLOW_ID));
        assertThat(Histories.events(client, WORKFLOW_ID))
                .containsExactly("WorkflowExecutionStarted", "WorkflowTaskScheduled");
        // The server put a workflow task on the queue. Nobody took it, so no WorkflowTaskStarted,
        // and none of our code ran. Nothing failed or timed out: the task just waits.
        assertThat(activities.calls).isEmpty();

        env.start();  // now the worker polls, takes the waiting task, and the workflow runs

        // getResult() blocks until the workflow completes.
        assertThat(WorkflowStub.fromTyped(workflow).getResult(String.class)).isEqualTo("done:ref-1");
        assertThat(activities.calls).containsExactly("validate", "reserve", "psp");
        Histories.print("after workflow completed", client.fetchHistory(WORKFLOW_ID));
    }
}
