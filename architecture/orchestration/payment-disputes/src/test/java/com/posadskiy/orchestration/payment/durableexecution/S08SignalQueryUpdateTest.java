package com.posadskiy.orchestration.payment.durableexecution;

import io.temporal.api.enums.v1.EventType;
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
import java.util.List;

import static io.temporal.api.enums.v1.EventType.EVENT_TYPE_WORKFLOW_EXECUTION_SIGNALED;
import static io.temporal.api.enums.v1.EventType.EVENT_TYPE_WORKFLOW_EXECUTION_UPDATE_ACCEPTED;
import static io.temporal.api.enums.v1.EventType.EVENT_TYPE_WORKFLOW_EXECUTION_UPDATE_COMPLETED;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Session 8 lab: signal, query and update on one running workflow.
 *
 * <p>A review case waits up to 7 days for approval. Evidence arrives as a signal, anyone can ask
 * for the stage with a query, and a reviewer approves with an update that returns an answer and
 * is checked by a validator first.
 *
 * <p>Run: {@code mvn -q test -Dtest=S08SignalQueryUpdateTest}
 */
class S08SignalQueryUpdateTest {

    private static final String TASK_QUEUE = "s08-messages";
    private static final String WORKFLOW_ID = "s08-review-case";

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

    @BeforeEach
    void startReviewWorkflowAndWaitUntilItIsWaiting() {
        env = TestWorkflowEnvironment.newInstance();
        Worker worker = env.newWorker(TASK_QUEUE);
        worker.registerWorkflowImplementationTypes(ReviewWorkflow.Impl.class);
        env.start();
        client = env.getWorkflowClient();
        workflow = client.newWorkflowStub(
                ReviewWorkflow.class,
                WorkflowOptions.newBuilder().setTaskQueue(TASK_QUEUE).setWorkflowId(WORKFLOW_ID).build());
        WorkflowClient.start(workflow::run, "case-1");
        waitForTheFirstWorkflowTask();
    }

    @AfterEach
    void stopTestServer() {
        env.close();
    }

    @Test
    void signalChangesStateAndIsRecordedInHistory() {
        workflow.addEvidence("tracking-123");
        workflow.addEvidence("delivery-photo");

        assertThat(workflow.evidenceCount()).isEqualTo(2);
        assertThat(Histories.count(history(), EVENT_TYPE_WORKFLOW_EXECUTION_SIGNALED)).isEqualTo(2);
    }

    @Test
    void queryReadsStateAndAddsNoEvents() {
        int eventsBefore = history().size();

        assertThat(workflow.stage()).isEqualTo("WAITING_FOR_REVIEW");
        assertThat(workflow.stage()).isEqualTo("WAITING_FOR_REVIEW");

        assertThat(history()).hasSize(eventsBefore);  // two queries, zero new events
    }

    @Test
    void updateReturnsAnAnswerAndIsRecordedInHistory() {
        workflow.addEvidence("tracking-123");

        String answer = workflow.approve("alice");

        assertThat(answer).isEqualTo("approved by alice with 1 evidence item(s)");
        assertThat(WorkflowStub.fromTyped(workflow).getResult(String.class)).isEqualTo("APPROVED");
        assertThat(history()).contains(
                EVENT_TYPE_WORKFLOW_EXECUTION_UPDATE_ACCEPTED,
                EVENT_TYPE_WORKFLOW_EXECUTION_UPDATE_COMPLETED);
    }

    @Test
    void validatorRejectsABadUpdateBeforeAnythingIsRecorded() {
        assertThatThrownBy(() -> workflow.approve(" ")).isInstanceOf(WorkflowUpdateException.class);

        assertThat(workflow.stage()).isEqualTo("WAITING_FOR_REVIEW");  // state untouched
        // The validator is workflow code, so it runs inside a workflow task and an empty
        // WorkflowTask{Scheduled,Started,Completed} may appear. No update event is recorded.
        assertThat(history()).doesNotContain(
                EVENT_TYPE_WORKFLOW_EXECUTION_UPDATE_ACCEPTED,
                EVENT_TYPE_WORKFLOW_EXECUTION_UPDATE_COMPLETED);
    }

    @Test
    void updateAfterTheWorkflowFinishedIsRefused() {
        workflow.approve("alice");
        WorkflowStub.fromTyped(workflow).getResult(String.class);

        // The validator never runs: a closed workflow accepts no updates, so the client is told
        // there is no running workflow to update.
        assertThatThrownBy(() -> workflow.approve("bob")).isInstanceOf(WorkflowNotFoundException.class);
    }

    @Test
    void queryStillWorksAfterTheWorkflowFinished() {
        workflow.approve("alice");
        WorkflowStub.fromTyped(workflow).getResult(String.class);

        assertThat(workflow.stage()).isEqualTo("APPROVED");
    }

    @Test
    void withoutApprovalTheSevenDayTimerExpiresTheReview() {
        // Nobody signals or approves; the test server skips the 7 days.
        String result = WorkflowStub.fromTyped(workflow).getResult(String.class);

        assertThat(result).isEqualTo("EXPIRED");
    }

    private List<EventType> history() {
        return Histories.eventTypes(client, WORKFLOW_ID);
    }

    /**
     * A query fails until a worker has run the workflow's first workflow task, so poll until it
     * answers. (Real clients treat "workflow just started" the same way: retry the query.)
     */
    private void waitForTheFirstWorkflowTask() {
        long deadline = System.currentTimeMillis() + 10_000;
        while (System.currentTimeMillis() < deadline) {
            try {
                if ("WAITING_FOR_REVIEW".equals(workflow.stage())) {
                    return;
                }
            } catch (RuntimeException firstTaskHasNotRunYet) {
                // try again
            }
            try {
                Thread.sleep(20);  // test code, not workflow code: a real sleep is fine here
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        }
        throw new IllegalStateException("workflow never reached WAITING_FOR_REVIEW");
    }
}
