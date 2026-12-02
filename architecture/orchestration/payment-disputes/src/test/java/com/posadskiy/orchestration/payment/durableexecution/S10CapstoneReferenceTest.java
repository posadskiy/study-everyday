package com.posadskiy.orchestration.payment.durableexecution;

import com.posadskiy.orchestration.payment.refund.RefundActivities;
import com.posadskiy.orchestration.payment.refund.RefundRequest;
import io.temporal.activity.ActivityOptions;
import io.temporal.client.WorkflowClient;
import io.temporal.client.WorkflowOptions;
import io.temporal.client.WorkflowStub;
import io.temporal.testing.TestWorkflowEnvironment;
import io.temporal.testing.WorkflowReplayer;
import io.temporal.worker.Worker;
import io.temporal.workflow.QueryMethod;
import io.temporal.workflow.SignalMethod;
import io.temporal.workflow.Workflow;
import io.temporal.workflow.WorkflowInterface;
import io.temporal.workflow.WorkflowMethod;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

import static io.temporal.api.enums.v1.EventType.EVENT_TYPE_WORKFLOW_EXECUTION_SIGNALED;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Session 10: reference solution for the capstone. Open it only after your own version is green,
 * or after 30 minutes stuck.
 *
 * <p>A copy of the refund workflow with a {@code getStage()} query and a {@code cancel} signal that
 * is honoured only before the PSP call. It lives in test code so that the real
 * {@code RefundWorkflow} stays your exercise. Simplification: it returns the status as a
 * {@code String}; your version should return {@code RefundResult} with a new {@code CANCELLED} status.
 * Test names follow the acceptance table in S10; {@code breakingChangeIsDetected} is left for you.
 *
 * <p>Run: {@code mvn -q test -Dtest=S10CapstoneReferenceTest}
 */
class S10CapstoneReferenceTest {

    private static final String TASK_QUEUE = "s10-capstone";
    private static final RefundRequest REQUEST = new RefundRequest("r-1", "p-1", 1999, "EUR");

    @WorkflowInterface
    public interface CancellableRefundWorkflow {

        @WorkflowMethod
        String process(RefundRequest request);

        @SignalMethod
        void cancel(String reason);

        @QueryMethod
        String getStage();

        class Impl implements CancellableRefundWorkflow {

            /** How long the workflow waits for a cancel before it calls the PSP. */
            static final Duration CANCEL_WINDOW = Duration.ofSeconds(5);

            private final RefundActivities activities = Workflow.newActivityStub(
                    RefundActivities.class,
                    ActivityOptions.newBuilder().setStartToCloseTimeout(Duration.ofSeconds(30)).build());

            private String stage = "STARTED";
            private boolean cancelRequested;

            @Override
            public String process(RefundRequest request) {
                activities.validate(request);
                stage = "VALIDATED";
                String reservationId = activities.reserveFunds(request);
                stage = "RESERVED";

                // Cut-off: once the PSP call starts, money may move, so a cancel is no longer a
                // simple stop (that is the saga problem of module 1.3). Give a cancel a short,
                // deterministic window to arrive before that point.
                Workflow.await(CANCEL_WINDOW, () -> cancelRequested);
                if (cancelRequested) {
                    stage = "CANCELLED";
                    return "CANCELLED";
                }

                String pspReference = activities.submitToPsp(request, reservationId);
                stage = "PSP_SUBMITTED";
                activities.postLedger(request, pspReference);
                stage = "LEDGER_POSTED";
                activities.notifyCustomer(request, pspReference);
                stage = "COMPLETED";
                return "COMPLETED";
            }

            @Override
            public void cancel(String reason) {
                cancelRequested = true;  // only set state; the main flow decides what to do
            }

            @Override
            public String getStage() {
                return stage;
            }
        }
    }

    /** Records the activity calls; {@link #whileInPsp} lets a test act while the PSP call runs. */
    static class RecordingRefundActivities implements RefundActivities {
        final List<String> calls = new CopyOnWriteArrayList<>();
        volatile Consumer<String> whileInPsp = refundId -> {
        };

        @Override
        public void validate(RefundRequest request) {
            calls.add("validate");
        }

        @Override
        public String reserveFunds(RefundRequest request) {
            calls.add("reserve");
            return "res-" + request.refundId();
        }

        @Override
        public String submitToPsp(RefundRequest request, String reservationId) {
            calls.add("psp");
            whileInPsp.accept(request.refundId());
            return "psp-" + request.refundId();
        }

        @Override
        public void postLedger(RefundRequest request, String pspReference) {
            calls.add("ledger");
        }

        @Override
        public void notifyCustomer(RefundRequest request, String pspReference) {
            calls.add("notify");
        }
    }

    private TestWorkflowEnvironment env;
    private WorkflowClient client;
    private RecordingRefundActivities activities;

    @BeforeEach
    void startTestServerAndWorker() {
        env = TestWorkflowEnvironment.newInstance();
        Worker worker = env.newWorker(TASK_QUEUE);
        worker.registerWorkflowImplementationTypes(CancellableRefundWorkflow.Impl.class);
        activities = new RecordingRefundActivities();
        worker.registerActivitiesImplementations(activities);
        env.start();
        client = env.getWorkflowClient();
    }

    @AfterEach
    void stopTestServer() {
        env.close();
    }

    @Test
    void stageAdvancesThroughTheSteps() {
        CancellableRefundWorkflow workflow = startRefund("s10-stage");

        assertThat(resultOf(workflow)).isEqualTo("COMPLETED");
        assertThat(workflow.getStage()).isEqualTo("COMPLETED");  // query on a finished workflow (session 8)
    }

    @Test
    void cancelBeforePspStopsTheRefund() {
        CancellableRefundWorkflow workflow = startRefund("s10-cancel-early");
        workflow.cancel("customer changed their mind");

        assertThat(resultOf(workflow)).isEqualTo("CANCELLED");
        assertThat(activities.calls).containsExactly("validate", "reserve");  // the PSP was never called
        assertThat(workflow.getStage()).isEqualTo("CANCELLED");
    }

    @Test
    void cancelAfterPspIsIgnored() {
        CancellableRefundWorkflow workflow = newRefundStub("s10-cancel-late");
        activities.whileInPsp = refundId -> workflow.cancel("too late");  // arrives during the PSP call
        WorkflowClient.start(workflow::process, REQUEST);

        assertThat(resultOf(workflow)).isEqualTo("COMPLETED");
        assertThat(activities.calls).containsExactly("validate", "reserve", "psp", "ledger", "notify");
        assertThat(Histories.eventTypes(client, "s10-cancel-late"))
                .contains(EVENT_TYPE_WORKFLOW_EXECUTION_SIGNALED);  // recorded, but ignored
    }

    @Test
    void queryLeavesNoTrace() {
        CancellableRefundWorkflow workflow = startRefund("s10-query");
        resultOf(workflow);
        int eventsBefore = Histories.eventTypes(client, "s10-query").size();

        workflow.getStage();
        workflow.getStage();

        assertThat(Histories.eventTypes(client, "s10-query")).hasSize(eventsBefore);
    }

    @Test
    void replayStillWorks() throws Exception {
        CancellableRefundWorkflow workflow = startRefund("s10-replay");
        resultOf(workflow);

        // Throws if the code no longer produces the commands recorded in the history.
        WorkflowReplayer.replayWorkflowExecution(client.fetchHistory("s10-replay"), CancellableRefundWorkflow.Impl.class);
    }

    private CancellableRefundWorkflow newRefundStub(String workflowId) {
        return client.newWorkflowStub(
                CancellableRefundWorkflow.class,
                WorkflowOptions.newBuilder().setTaskQueue(TASK_QUEUE).setWorkflowId(workflowId).build());
    }

    private CancellableRefundWorkflow startRefund(String workflowId) {
        CancellableRefundWorkflow workflow = newRefundStub(workflowId);
        WorkflowClient.start(workflow::process, REQUEST);
        return workflow;
    }

    private static String resultOf(CancellableRefundWorkflow workflow) {
        return WorkflowStub.fromTyped(workflow).getResult(String.class);
    }
}
