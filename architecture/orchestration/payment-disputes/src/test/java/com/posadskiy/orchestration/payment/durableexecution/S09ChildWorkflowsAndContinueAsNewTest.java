package com.posadskiy.orchestration.payment.durableexecution;

import io.temporal.api.common.v1.WorkflowExecution;
import io.temporal.api.enums.v1.EventType;
import io.temporal.client.WorkflowClient;
import io.temporal.client.WorkflowOptions;
import io.temporal.client.WorkflowStub;
import io.temporal.common.WorkflowExecutionHistory;
import io.temporal.testing.TestWorkflowEnvironment;
import io.temporal.worker.Worker;
import io.temporal.workflow.Async;
import io.temporal.workflow.ChildWorkflowOptions;
import io.temporal.workflow.Promise;
import io.temporal.workflow.Workflow;
import io.temporal.workflow.WorkflowInterface;
import io.temporal.workflow.WorkflowMethod;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

import static io.temporal.api.enums.v1.EventType.EVENT_TYPE_ACTIVITY_TASK_SCHEDULED;
import static io.temporal.api.enums.v1.EventType.EVENT_TYPE_CHILD_WORKFLOW_EXECUTION_STARTED;
import static io.temporal.api.enums.v1.EventType.EVENT_TYPE_WORKFLOW_EXECUTION_COMPLETED;
import static io.temporal.api.enums.v1.EventType.EVENT_TYPE_WORKFLOW_EXECUTION_CONTINUED_AS_NEW;
import static io.temporal.api.enums.v1.EventType.EVENT_TYPE_WORKFLOW_EXECUTION_STARTED;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Session 9 lab: child workflows (fan-out) and continue-as-new (bounded history).
 *
 * <p>Run: {@code mvn -q test -Dtest=S09ChildWorkflowsAndContinueAsNewTest}
 */
class S09ChildWorkflowsAndContinueAsNewTest {

    private static final String TASK_QUEUE = "s09-children";

    /** One evidence item; a real one would fetch, validate and upload. */
    @WorkflowInterface
    public interface EvidenceItemWorkflow {

        @WorkflowMethod
        String collect(int index);

        class Impl implements EvidenceItemWorkflow {
            @Override
            public String collect(int index) {
                return "item-" + index;
            }
        }
    }

    /** Starts one child per evidence item, all in parallel, and waits for all of them. */
    @WorkflowInterface
    public interface CollectAllEvidenceWorkflow {

        @WorkflowMethod
        String run(int count);

        class Impl implements CollectAllEvidenceWorkflow {
            @Override
            public String run(int count) {
                List<Promise<String>> pending = new ArrayList<>();
                for (int i = 0; i < count; i++) {
                    EvidenceItemWorkflow child = Workflow.newChildWorkflowStub(
                            EvidenceItemWorkflow.class,
                            ChildWorkflowOptions.newBuilder().setWorkflowId("evidence-item-" + i).build());
                    pending.add(Async.function(child::collect, i));  // start, do not wait yet
                }
                Promise.allOf(pending).get();                         // now wait for all
                return pending.stream().map(Promise::get).collect(Collectors.joining(","));
            }
        }
    }

    /** Pays out items {@code from..total-1}, {@link #BATCH} per run, then continues as new. */
    @WorkflowInterface
    public interface PayoutBatchWorkflow {

        int BATCH = 3;

        @WorkflowMethod
        String run(int from, int total);

        class Impl implements PayoutBatchWorkflow {
            private final StepActivities activities = StepActivities.newStub();

            @Override
            public String run(int from, int total) {
                int end = Math.min(from + BATCH, total);
                for (int i = from; i < end; i++) {
                    activities.step("payout-" + i);
                }
                if (end < total) {
                    // End this run; start a new one with the same workflow ID and an empty history.
                    Workflow.continueAsNew(end, total);
                }
                return "all " + total + " payouts done";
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
        worker.registerWorkflowImplementationTypes(
                EvidenceItemWorkflow.Impl.class, CollectAllEvidenceWorkflow.Impl.class, PayoutBatchWorkflow.Impl.class);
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
    void parentFansOutToChildrenThatEachHaveTheirOwnHistory() {
        CollectAllEvidenceWorkflow parent = client.newWorkflowStub(
                CollectAllEvidenceWorkflow.class,
                WorkflowOptions.newBuilder().setTaskQueue(TASK_QUEUE).setWorkflowId("s09-parent").build());

        assertThat(parent.run(3)).isEqualTo("item-0,item-1,item-2");

        List<EventType> parentHistory = Histories.eventTypes(client, "s09-parent");
        assertThat(Histories.count(parentHistory, EVENT_TYPE_CHILD_WORKFLOW_EXECUTION_STARTED)).isEqualTo(3);

        List<EventType> childHistory = Histories.eventTypes(client, "evidence-item-1");  // its own execution
        assertThat(childHistory).first().isEqualTo(EVENT_TYPE_WORKFLOW_EXECUTION_STARTED);
        assertThat(childHistory).last().isEqualTo(EVENT_TYPE_WORKFLOW_EXECUTION_COMPLETED);
    }

    @Test
    void continueAsNewSplitsALongJobIntoRunsWithShortHistories() {
        PayoutBatchWorkflow workflow = client.newWorkflowStub(
                PayoutBatchWorkflow.class,
                WorkflowOptions.newBuilder().setTaskQueue(TASK_QUEUE).setWorkflowId("s09-batch").build());

        WorkflowExecution firstRun = WorkflowClient.start(workflow::run, 0, 8);
        String result = WorkflowStub.fromTyped(workflow).getResult(String.class);  // follows the chain of runs

        assertThat(result).isEqualTo("all 8 payouts done");
        assertThat(activities.calls).containsExactly(
                "payout-0", "payout-1", "payout-2", "payout-3", "payout-4", "payout-5", "payout-6", "payout-7");

        // The first run holds only its own three payouts and ends by handing over to the next run.
        WorkflowExecutionHistory firstRunHistory = client.fetchHistory("s09-batch", firstRun.getRunId());
        Histories.print("first run of the batch", firstRunHistory);
        assertThat(Histories.count(Histories.eventTypes(firstRunHistory), EVENT_TYPE_ACTIVITY_TASK_SCHEDULED))
                .isEqualTo(PayoutBatchWorkflow.BATCH);
        assertThat(Histories.eventTypes(firstRunHistory)).last().isEqualTo(EVENT_TYPE_WORKFLOW_EXECUTION_CONTINUED_AS_NEW);

        // Same workflow ID, new run ID: getResult above followed the chain to the last run.
        String lastRunId = client.newUntypedWorkflowStub("s09-batch").describe()
                .getWorkflowExecutionInfo().getExecution().getRunId();
        assertThat(lastRunId).isNotEqualTo(firstRun.getRunId());
    }
}
