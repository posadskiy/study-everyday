package com.posadskiy.orchestration.payment.durableexecution;

import io.temporal.client.WorkflowClient;
import io.temporal.client.WorkflowNotFoundException;
import io.temporal.client.WorkflowOptions;
import io.temporal.client.WorkflowStub;
import io.temporal.client.WorkflowUpdateException;
import io.temporal.testing.TestWorkflowEnvironment;
import io.temporal.worker.Worker;
import io.temporal.workflow.QueryMethod;
import io.temporal.workflow.SignalMethod;
import io.temporal.workflow.UpdateMethod;
import io.temporal.workflow.UpdateValidatorMethod;
import io.temporal.workflow.Workflow;
import io.temporal.workflow.WorkflowInterface;
import io.temporal.workflow.WorkflowMethod;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Lesson 8 lab: signal, query and update on one running workflow.
 *
 * <p>A review case waits up to 7 days for approval. Evidence arrives as a signal, anyone can ask
 * for the stage with a query, and a reviewer approves with an update that returns an answer and
 * is checked by a validator first.
 *
 * <p>Run: {@code mvn -q test -Dtest=L08SignalQueryUpdateTest}
 */
class L08SignalQueryUpdateTest {

    private static final String TASK_QUEUE = "l08-messages";
    private static final String WORKFLOW_ID = "l08-review-case";

    @WorkflowInterface
    public interface ReviewWorkflow {

        @WorkflowMethod
        String run(String caseId);

        @SignalMethod
        void addEvidence(String note);

        @QueryMethod
        String stage();

        @QueryMethod
        int evidenceCount();

        @UpdateMethod
        String approve(String reviewer);

        @UpdateValidatorMethod(updateName = "approve")
        void validateApprove(String reviewer);

        class Impl implements ReviewWorkflow {

            private final List<String> evidence = new ArrayList<>();
            private String stage = "STARTED";
            private String approvedBy;

            @Override
            public String run(String caseId) {
                stage = "WAITING_FOR_REVIEW";
                boolean approved = Workflow.await(Duration.ofDays(7), () -> approvedBy != null);
                stage = approved ? "APPROVED" : "EXPIRED";
                return stage;
            }

            @Override
            public void addEvidence(String note) {
                evidence.add(note);
            }

            @Override
            public String stage() {
                return stage;
            }

            @Override
            public int evidenceCount() {
                return evidence.size();
            }

            @Override
            public String approve(String reviewer) {
                approvedBy = reviewer;
                return "approved by " + reviewer + " with " + evidence.size() + " evidence item(s)";
            }

            @Override
            public void validateApprove(String reviewer) {
                if (reviewer == null || reviewer.isBlank()) {
                    throw new IllegalArgumentException("reviewer is required");
                }
                if (approvedBy != null) {
                    throw new IllegalStateException("already approved by " + approvedBy);
                }
            }
        }
    }

    private TestWorkflowEnvironment env;
    private WorkflowClient client;
    private ReviewWorkflow workflow;

    /**
     * Before each test: an in-memory server, one worker, and one review workflow already started.
     * The workflow then waits in Workflow.await(...) for an approval, up to 7 days.
     */
    @BeforeEach
    void start() {
        env = TestWorkflowEnvironment.newInstance();
        Worker worker = env.newWorker(TASK_QUEUE);
        worker.registerWorkflowImplementationTypes(ReviewWorkflow.Impl.class);
        env.start();
        client = env.getWorkflowClient();
        workflow = client.newWorkflowStub(
                ReviewWorkflow.class,
                WorkflowOptions.newBuilder().setTaskQueue(TASK_QUEUE).setWorkflowId(WORKFLOW_ID).build());
        WorkflowClient.start(workflow::run, "case-1");  // returns at once; the workflow keeps running
    }

    @AfterEach
    void stop() {
        env.close();
    }

    @Test
    void signalChangesStateAndIsRecordedInHistory() {
        // A signal returns as soon as the server has recorded it. It gives no answer back.
        workflow.addEvidence("tracking-123");
        workflow.addEvidence("delivery-photo");

        assertThat(workflow.evidenceCount()).isEqualTo(2);  // a query shows the workflow's list grew
        // Each signal is an event. After a crash, replay feeds both signals again and rebuilds the list.
        assertThat(Collections.frequency(history(), "WorkflowExecutionSignaled")).isEqualTo(2);
    }

    @Test
    void queryReadsStateAndAddsNoEvents() {
        // The first query also waits until the worker has run the workflow's first task.
        // After that the history stops growing while the workflow waits.
        assertThat(workflow.stage()).isEqualTo("WAITING_FOR_REVIEW");
        int eventsBefore = history().size();

        // A query runs the query method on the worker and reads the answer. It records nothing.
        workflow.stage();
        workflow.stage();

        assertThat(history()).hasSize(eventsBefore);  // two queries, zero new events
    }

    @Test
    void updateReturnsAnAnswerAndIsRecordedInHistory() {
        workflow.addEvidence("tracking-123");
        // The signal call returns once the server has recorded it, maybe before the worker has run
        // addEvidence(). A query waits for that, so the update below sees 1 evidence item.
        assertThat(workflow.evidenceCount()).isEqualTo(1);

        // An update blocks until the workflow has run approve() and returns its answer.
        String answer = workflow.approve("alice");

        assertThat(answer).isEqualTo("approved by alice with 1 evidence item(s)");
        // approve() set approvedBy, so the await in run() ends and the workflow completes.
        assertThat(WorkflowStub.fromTyped(workflow).getResult(String.class)).isEqualTo("APPROVED");
        assertThat(history()).contains("WorkflowExecutionUpdateAccepted", "WorkflowExecutionUpdateCompleted");
    }

    @Test
    void validatorRejectsABadUpdateBeforeAnythingIsRecorded() {
        // validateApprove(" ") throws, so the update is rejected and approve() never runs.
        assertThatThrownBy(() -> workflow.approve(" ")).isInstanceOf(WorkflowUpdateException.class);

        assertThat(workflow.stage()).isEqualTo("WAITING_FOR_REVIEW");  // state untouched
        // The validator runs inside a workflow task, so empty WorkflowTask events may appear,
        // but no update event is recorded.
        assertThat(history()).doesNotContain("WorkflowExecutionUpdateAccepted", "WorkflowExecutionUpdateCompleted");
    }

    @Test
    void updateAfterTheWorkflowFinishedIsRefused() {
        workflow.approve("alice");                                  // the workflow completes
        WorkflowStub.fromTyped(workflow).getResult(String.class);  // wait until it has

        // A closed workflow takes no updates: the validator never runs.
        assertThatThrownBy(() -> workflow.approve("bob")).isInstanceOf(WorkflowNotFoundException.class);
    }

    @Test
    void queryStillWorksAfterTheWorkflowFinished() {
        workflow.approve("alice");
        WorkflowStub.fromTyped(workflow).getResult(String.class);  // the workflow has completed

        // The worker rebuilds the state by replaying the history, then runs the query method.
        assertThat(workflow.stage()).isEqualTo("APPROVED");
    }

    @Test
    void withoutApprovalTheSevenDayTimerExpiresTheReview() {
        // Nobody signals or approves. getResult() blocks; the test server skips the 7 days, the
        // await times out and returns false, and run() returns "EXPIRED".
        String result = WorkflowStub.fromTyped(workflow).getResult(String.class);

        assertThat(result).isEqualTo("EXPIRED");
    }

    /** Event names of the review workflow's history. */
    private List<String> history() {
        return Histories.events(client, WORKFLOW_ID);
    }
}
