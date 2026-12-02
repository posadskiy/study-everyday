package com.posadskiy.orchestration.payment.durableexecution;

import io.temporal.client.WorkflowClient;
import io.temporal.client.WorkflowOptions;
import io.temporal.common.WorkflowExecutionHistory;
import io.temporal.testing.TestWorkflowEnvironment;
import io.temporal.testing.WorkflowReplayer;
import io.temporal.worker.Worker;
import io.temporal.workflow.Workflow;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Session 4 lab: replay a recorded history against workflow code.
 *
 * <p>Every test first runs the original {@link ThreeStepWorkflow} (validate, reserve, psp) and
 * records its 23-event history. Then it replays that history with {@link WorkflowReplayer}: the
 * same thing a fresh worker does after a crash. Replaying against the original code shows what
 * replay does; replaying against changed code (the nested classes at the bottom) shows which
 * changes the SDK catches and which it does not.
 *
 * <p>Run: {@code mvn -q test -Dtest=S04ReplayTest}
 */
class S04ReplayTest {

    private static final String TASK_QUEUE = "s04-replay";

    private TestWorkflowEnvironment env;
    private WorkflowClient client;
    private RecordingStepActivities activities;

    @BeforeEach
    void startTestServerAndWorker() {
        env = TestWorkflowEnvironment.newInstance();
        Worker worker = env.newWorker(TASK_QUEUE);
        worker.registerWorkflowImplementationTypes(ThreeStepWorkflow.Impl.class);
        activities = new RecordingStepActivities();
        worker.registerActivitiesImplementations(activities);
        env.start();
        client = env.getWorkflowClient();
        ThreeStepWorkflow.BODY_RUNS.set(0);
        SwapsTwoSteps.RESULTS_RECEIVED.clear();
    }

    @AfterEach
    void stopTestServer() {
        env.close();
    }

    // --- Replay against the original code -----------------------------------------------------

    @Test
    void replayRerunsTheWorkflowCodeButNotTheActivities() throws Exception {
        WorkflowExecutionHistory history = recordHistoryOfTheOriginalCode("s04-replay-original");
        assertThat(activities.calls).containsExactly("validate", "reserve", "psp");
        int bodyRunsBefore = ThreeStepWorkflow.BODY_RUNS.get();

        WorkflowReplayer.replayWorkflowExecution(history, ThreeStepWorkflow.Impl.class);

        assertThat(ThreeStepWorkflow.BODY_RUNS.get()).isGreaterThan(bodyRunsBefore);  // the code ran again
        assertThat(activities.calls).containsExactly("validate", "reserve", "psp");   // no activity did
    }

    // --- Replay against changed code: caught --------------------------------------------------

    @Test
    void replayFailsWhenTheCodeCallsADifferentActivity() {
        assertReplayFails(CallsADifferentActivity.class, "doesn't match event");
    }

    @Test
    void replayFailsWhenAStepIsAppendedAfterTheRecordedEnd() {
        assertReplayFails(AppendsAStep.class,
                "Event 23 of type EVENT_TYPE_WORKFLOW_EXECUTION_COMPLETED"
                        + " does not match command type COMMAND_TYPE_SCHEDULE_ACTIVITY_TASK");
    }

    @Test
    void replayFailsWhenTheFirstStepIsRemoved() {
        assertReplayFails(RemovesTheFirstStep.class,
                "Event 17 of type EVENT_TYPE_ACTIVITY_TASK_SCHEDULED"
                        + " does not match command type COMMAND_TYPE_COMPLETE_WORKFLOW_EXECUTION");
    }

    @Test
    void replayFailsWhenATimerIsInserted() {
        assertReplayFails(InsertsATimer.class,
                "Event 11 of type EVENT_TYPE_ACTIVITY_TASK_SCHEDULED"
                        + " does not match command type COMMAND_TYPE_START_TIMER");
    }

    // --- Replay against changed code: NOT caught ----------------------------------------------

    @Test
    void replayDoesNotNoticeSwappedStepsAndHandsResultsToTheWrongCalls() throws Exception {
        WorkflowExecutionHistory history = recordHistoryOfTheOriginalCode("s04-swapped-steps");

        // No exception: replay compares activity *types* (Step, Step, Step), never the arguments.
        WorkflowReplayer.replayWorkflowExecution(history, SwapsTwoSteps.class);

        // The new code called step("psp") second, but got the result recorded for step("reserve").
        assertThat(SwapsTwoSteps.RESULTS_RECEIVED)
                .containsExactly("validate:done", "reserve:done", "psp:done");
    }

    // --- Helpers ------------------------------------------------------------------------------

    private WorkflowExecutionHistory recordHistoryOfTheOriginalCode(String workflowId) {
        ThreeStepWorkflow workflow = client.newWorkflowStub(
                ThreeStepWorkflow.class,
                WorkflowOptions.newBuilder().setTaskQueue(TASK_QUEUE).setWorkflowId(workflowId).build());
        workflow.run("ref-1");
        return client.fetchHistory(workflowId);
    }

    private void assertReplayFails(Class<? extends ThreeStepWorkflow> changedCode, String expectedMessage) {
        WorkflowExecutionHistory history = recordHistoryOfTheOriginalCode("s04-" + changedCode.getSimpleName());

        assertThatThrownBy(() -> WorkflowReplayer.replayWorkflowExecution(history, changedCode))
                .hasMessageContaining("NonDeterministicException")
                .hasMessageContaining(expectedMessage);
    }

    // --- Changed versions of ThreeStepWorkflow.Impl -------------------------------------------
    // Original: step("validate"); step("reserve"); step("psp"); return

    /** Second call is a different activity type: audit instead of step. */
    public static class CallsADifferentActivity implements ThreeStepWorkflow {
        private final StepActivities activities = StepActivities.newStub();

        @Override
        public String run(String refundId) {
            activities.step("validate");
            activities.audit("reserve");
            activities.step("psp");
            return "done:" + refundId;
        }
    }

    /** A fourth step after the last one. */
    public static class AppendsAStep implements ThreeStepWorkflow {
        private final StepActivities activities = StepActivities.newStub();

        @Override
        public String run(String refundId) {
            activities.step("validate");
            activities.step("reserve");
            activities.step("psp");
            activities.step("notify");
            return "done:" + refundId;
        }
    }

    /** "validate" removed: two steps instead of three. */
    public static class RemovesTheFirstStep implements ThreeStepWorkflow {
        private final StepActivities activities = StepActivities.newStub();

        @Override
        public String run(String refundId) {
            activities.step("reserve");
            activities.step("psp");
            return "done:" + refundId;
        }
    }

    /** A one-second durable timer between the first and second step. */
    public static class InsertsATimer implements ThreeStepWorkflow {
        private final StepActivities activities = StepActivities.newStub();

        @Override
        public String run(String refundId) {
            activities.step("validate");
            Workflow.sleep(Duration.ofSeconds(1));
            activities.step("reserve");
            activities.step("psp");
            return "done:" + refundId;
        }
    }

    /** "reserve" and "psp" swapped. Records what each call received, so the test can show it. */
    public static class SwapsTwoSteps implements ThreeStepWorkflow {
        /** Read-only probe for the test, like BODY_RUNS. Not something real workflow code does. */
        static final List<String> RESULTS_RECEIVED = new CopyOnWriteArrayList<>();

        private final StepActivities activities = StepActivities.newStub();

        @Override
        public String run(String refundId) {
            RESULTS_RECEIVED.add(activities.step("validate"));
            RESULTS_RECEIVED.add(activities.step("psp"));
            RESULTS_RECEIVED.add(activities.step("reserve"));
            return "done:" + refundId;
        }
    }
}
