package com.posadskiy.orchestration.payment.durableexecution;

import io.temporal.api.common.v1.WorkflowExecution;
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
import java.util.Collections;
import java.util.List;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Lesson 9 lab: child workflows (fan-out) and continue-as-new (bounded history).
 *
 * <p>Run: {@code mvn -q test -Dtest=L09ChildWorkflowsAndContinueAsNewTest}
 */
class L09ChildWorkflowsAndContinueAsNewTest {

    private static final String TASK_QUEUE = "l09-children";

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

    /** Before each test: an in-memory Temporal server and one worker that polls TASK_QUEUE. */
    @BeforeEach
    void start() {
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
    void stop() {
        env.close();
    }

    @Test
    void parentFansOutToChildrenThatEachHaveTheirOwnHistory() {
        CollectAllEvidenceWorkflow parent = client.newWorkflowStub(
                CollectAllEvidenceWorkflow.class,
                WorkflowOptions.newBuilder().setTaskQueue(TASK_QUEUE).setWorkflowId("l09-parent").build());

        // run() blocks until the parent completes, and the parent waits for all three children.
        assertThat(parent.run(3)).isEqualTo("item-0,item-1,item-2");

        // The parent's history has one ChildWorkflowExecutionStarted per child, not the children's steps.
        List<String> parentEvents = Histories.events(client, "l09-parent");
        assertThat(Collections.frequency(parentEvents, "ChildWorkflowExecutionStarted")).isEqualTo(3);

        // A child is a normal workflow with its own ID and its own history.
        List<String> childEvents = Histories.events(client, "evidence-item-1");
        assertThat(childEvents).first().isEqualTo("WorkflowExecutionStarted");
        assertThat(childEvents).last().isEqualTo("WorkflowExecutionCompleted");
    }

    @Test
    void continueAsNewSplitsALongJobIntoRunsWithShortHistories() {
        PayoutBatchWorkflow workflow = client.newWorkflowStub(
                PayoutBatchWorkflow.class,
                WorkflowOptions.newBuilder().setTaskQueue(TASK_QUEUE).setWorkflowId("l09-batch").build());

        // 11 payouts, 3 per run, so 4 runs: 0-2, 3-5, 6-8, 9-10.
        // start() returns the ID of the first run; we need it to read that run's history later.
        WorkflowExecution firstRun = WorkflowClient.start(workflow::run, 0, 11);
        // getResult() blocks until the last run completes: it follows the chain of runs.
        String result = WorkflowStub.fromTyped(workflow).getResult(String.class);

        assertThat(result).isEqualTo("all 11 payouts done");
        assertThat(activities.calls).containsExactly(
                "payout-0", "payout-1", "payout-2", "payout-3", "payout-4", "payout-5", "payout-6", "payout-7",
                "payout-8", "payout-9", "payout-10");

        // The first run's history holds only its own payouts: 3 (BATCH), not 11 and not 4 (runs).
        // It ends by handing over to the next run.
        WorkflowExecutionHistory firstRunHistory = client.fetchHistory("l09-batch", firstRun.getRunId());
        Histories.print("first run of the batch", firstRunHistory);
        List<String> firstRunEvents = Histories.events(firstRunHistory);
        assertThat(Collections.frequency(firstRunEvents, "ActivityTaskScheduled")).isEqualTo(PayoutBatchWorkflow.BATCH);
        assertThat(firstRunEvents).last().isEqualTo("WorkflowExecutionContinuedAsNew");

        // describe() without a run ID shows the latest run. Same workflow ID, a different run ID.
        String lastRunId = client.newUntypedWorkflowStub("l09-batch").describe()
                .getWorkflowExecutionInfo().getExecution().getRunId();
        assertThat(lastRunId).isNotEqualTo(firstRun.getRunId());
    }
}
