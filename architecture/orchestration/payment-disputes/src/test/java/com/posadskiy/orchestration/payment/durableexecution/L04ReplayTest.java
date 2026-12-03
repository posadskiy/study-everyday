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
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Lesson 4 lab: replay a recorded history against workflow code.
 *
 * <p>Each test runs the original {@link ThreeStepWorkflow} (validate, reserve, psp) once and takes
 * its history. Then {@link WorkflowReplayer} replays that history against some code, like a fresh
 * worker does after a crash. The changed versions of the code are at the bottom of the file.
 *
 * <p>Run: {@code mvn -q test -Dtest=L04ReplayTest}
 */
class L04ReplayTest {

    private static final String TASK_QUEUE = "l04-replay";

    private TestWorkflowEnvironment env;
    private WorkflowClient client;
    private RecordingStepActivities activities;

    /** Before each test: an in-memory Temporal server and one worker that polls TASK_QUEUE. */
    @BeforeEach
    void start() {
        env = TestWorkflowEnvironment.newInstance();
        Worker worker = env.newWorker(TASK_QUEUE);
        worker.registerWorkflowImplementationTypes(ThreeStepWorkflow.Impl.class);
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
    void replayRerunsTheWorkflowCodeButNotTheActivities() throws Exception {
        // A real run: the worker runs the code and the three activities. We keep its history.
        WorkflowExecutionHistory history = runOriginalCode("l04-original");
        int runsBefore = ThreeStepWorkflow.BODY_RUNS.get();

        // Replay: run the workflow code again, in this thread, feeding it the recorded results.
        // This is what a new worker does after a crash. No server, no activity worker is involved.
        WorkflowReplayer.replayWorkflowExecution(history, ThreeStepWorkflow.Impl.class);

        assertThat(ThreeStepWorkflow.BODY_RUNS.get()).isGreaterThan(runsBefore);  // the workflow code ran again
        // But each step(...) call got its result from the history, so no activity ran a second time.
        assertThat(activities.calls).containsExactly("validate", "reserve", "psp");
    }

    // Changes that replay catches. Each test records a history with the original code, then replays
    // it against a changed version. The changed code asks for a command the history does not have,
    // so replay throws. Read the messages: they name the recorded event and the new command.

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

    // A change that replay does NOT catch. Both calls are the same activity type, step(...), and
    // replay compares only the type, not the arguments. So the swap passes silently.

    @Test
    void replayDoesNotNoticeSwappedStepsAndHandsResultsToTheWrongCalls() throws Exception {
        WorkflowExecutionHistory history = runOriginalCode("l04-swapped");  // validate, reserve, psp
        SwapsTwoSteps.RESULTS.clear();

        WorkflowReplayer.replayWorkflowExecution(history, SwapsTwoSteps.class);  // no exception

        // The new code calls step("psp") second, but gets the result recorded for step("reserve").
        assertThat(SwapsTwoSteps.RESULTS).containsExactly("validate:done", "reserve:done", "psp:done");
    }

    /** Runs the original ThreeStepWorkflow to the end (run() blocks) and returns its history. */
    private WorkflowExecutionHistory runOriginalCode(String workflowId) {
        ThreeStepWorkflow workflow = client.newWorkflowStub(
                ThreeStepWorkflow.class,
                WorkflowOptions.newBuilder().setTaskQueue(TASK_QUEUE).setWorkflowId(workflowId).build());
        workflow.run("ref-1");
        return client.fetchHistory(workflowId);
    }

    /** Records a history with the original code, replays it against changedCode, expects a failure. */
    private void assertReplayFails(Class<? extends ThreeStepWorkflow> changedCode, String message) {
        WorkflowExecutionHistory history = runOriginalCode("l04-" + changedCode.getSimpleName());

        assertThatThrownBy(() -> WorkflowReplayer.replayWorkflowExecution(history, changedCode))
                .hasMessageContaining("NonDeterministicException")
                .hasMessageContaining(message);
    }

    // Changed versions of ThreeStepWorkflow.Impl.
    // The original is: step("validate"); step("reserve"); step("psp"); return.

    /** The second call is a different activity type: audit instead of step. */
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

    /** No validate: two steps instead of three. */
    public static class RemovesTheFirstStep implements ThreeStepWorkflow {
        private final StepActivities activities = StepActivities.newStub();

        @Override
        public String run(String refundId) {
            activities.step("reserve");
            activities.step("psp");
            return "done:" + refundId;
        }
    }

    /** A one-second timer between the first and the second step. */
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

    /** Reserve and psp swapped. RESULTS records what each call got back, for the test to read. */
    public static class SwapsTwoSteps implements ThreeStepWorkflow {
        static final List<String> RESULTS = new ArrayList<>();
        private final StepActivities activities = StepActivities.newStub();

        @Override
        public String run(String refundId) {
            RESULTS.add(activities.step("validate"));
            RESULTS.add(activities.step("psp"));
            RESULTS.add(activities.step("reserve"));
            return "done:" + refundId;
        }
    }
}
