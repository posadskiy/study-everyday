package com.posadskiy.orchestration.payment.durableexecution;

import io.temporal.activity.Activity;
import io.temporal.activity.ActivityInterface;
import io.temporal.activity.ActivityOptions;
import io.temporal.api.enums.v1.EventType;
import io.temporal.client.WorkflowClient;
import io.temporal.client.WorkflowFailedException;
import io.temporal.client.WorkflowOptions;
import io.temporal.common.RetryOptions;
import io.temporal.failure.ActivityFailure;
import io.temporal.failure.ApplicationFailure;
import io.temporal.testing.TestWorkflowEnvironment;
import io.temporal.worker.Worker;
import io.temporal.workflow.Workflow;
import io.temporal.workflow.WorkflowInterface;
import io.temporal.workflow.WorkflowMethod;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static io.temporal.api.enums.v1.EventType.EVENT_TYPE_ACTIVITY_TASK_COMPLETED;
import static io.temporal.api.enums.v1.EventType.EVENT_TYPE_ACTIVITY_TASK_FAILED;
import static io.temporal.api.enums.v1.EventType.EVENT_TYPE_ACTIVITY_TASK_SCHEDULED;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Session 6 lab: what the engine does when an activity fails.
 *
 * <p>One activity, a fake PSP that can fail on purpose. Shows automatic retries and the attempt
 * counter, a non-retryable failure, the retry limit, a workflow that handles the failure itself,
 * and what each of them leaves in the history.
 *
 * <p>Run: {@code mvn -q test -Dtest=S06RetriesAndFailuresTest}
 */
class S06RetriesAndFailuresTest {

    private static final String TASK_QUEUE = "s06-retries";
    private static final int MAXIMUM_ATTEMPTS = 4;

    @ActivityInterface
    public interface PspActivities {
        String refund(String refundId);
    }

    /** A fake PSP. Configure it per test: fail the first N calls, or fail every call permanently. */
    static class FakePsp implements PspActivities {
        /** The attempt number Temporal reported for each call: 1, 2, 3, ... */
        final List<Integer> attempts = new CopyOnWriteArrayList<>();
        volatile int transientFailuresBeforeSuccess;
        volatile boolean cardClosed;

        @Override
        public String refund(String refundId) {
            attempts.add(Activity.getExecutionContext().getInfo().getAttempt());
            if (cardClosed) {
                // Retrying will never help: tell the engine not to.
                throw ApplicationFailure.newNonRetryableFailure("card closed", "CardClosed");
            }
            if (attempts.size() <= transientFailuresBeforeSuccess) {
                // Any other exception counts as retryable.
                throw new IllegalStateException("PSP returned 503");
            }
            return "psp-" + refundId;
        }
    }

    /** Calls the PSP once and lets any failure fail the workflow. */
    @WorkflowInterface
    public interface PspWorkflow {
        @WorkflowMethod
        String run(String refundId);

        class Impl implements PspWorkflow {
            private final PspActivities psp = Workflow.newActivityStub(
                    PspActivities.class,
                    ActivityOptions.newBuilder()
                            .setStartToCloseTimeout(Duration.ofSeconds(10))
                            .setRetryOptions(RetryOptions.newBuilder()
                                    .setMaximumAttempts(MAXIMUM_ATTEMPTS)
                                    .setInitialInterval(Duration.ofSeconds(1))
                                    .setBackoffCoefficient(2.0)
                                    .build())
                            .build());

            @Override
            public String run(String refundId) {
                return psp.refund(refundId);
            }
        }
    }

    /** Calls the PSP and turns a failure into a business result instead of failing. */
    @WorkflowInterface
    public interface PspWorkflowThatHandlesFailure {
        @WorkflowMethod
        String run(String refundId);

        class Impl implements PspWorkflowThatHandlesFailure {
            private final PspActivities psp = Workflow.newActivityStub(
                    PspActivities.class,
                    ActivityOptions.newBuilder().setStartToCloseTimeout(Duration.ofSeconds(10)).build());

            @Override
            public String run(String refundId) {
                try {
                    return psp.refund(refundId);
                } catch (ActivityFailure failure) {
                    ApplicationFailure cause = (ApplicationFailure) failure.getCause();
                    return "REFUND_FAILED:" + cause.getType();
                }
            }
        }
    }

    private TestWorkflowEnvironment env;
    private WorkflowClient client;
    private FakePsp psp;

    @BeforeEach
    void startTestServerAndWorker() {
        env = TestWorkflowEnvironment.newInstance();
        Worker worker = env.newWorker(TASK_QUEUE);
        worker.registerWorkflowImplementationTypes(PspWorkflow.Impl.class, PspWorkflowThatHandlesFailure.Impl.class);
        psp = new FakePsp();
        worker.registerActivitiesImplementations(psp);
        env.start();
        client = env.getWorkflowClient();
    }

    @AfterEach
    void stopTestServer() {
        env.close();
    }

    @Test
    void transientFailuresAreRetriedAndOnlyTheSuccessIsRecorded() {
        psp.transientFailuresBeforeSuccess = 2;

        String result = newPspWorkflow("s06-transient").run("r-1");

        assertThat(result).isEqualTo("psp-r-1");
        assertThat(psp.attempts).containsExactly(1, 2, 3);  // two failures, then success; no retry code of ours
        List<EventType> history = Histories.eventTypes(client, "s06-transient");
        assertThat(Histories.count(history, EVENT_TYPE_ACTIVITY_TASK_SCHEDULED)).isEqualTo(1);
        assertThat(Histories.count(history, EVENT_TYPE_ACTIVITY_TASK_COMPLETED)).isEqualTo(1);
        assertThat(history).doesNotContain(EVENT_TYPE_ACTIVITY_TASK_FAILED);  // failed attempts are not events
    }

    @Test
    void nonRetryableFailureIsNotRetriedAndFailsTheWorkflow() {
        psp.cardClosed = true;

        assertThatThrownBy(() -> newPspWorkflow("s06-card-closed").run("r-2"))
                .isInstanceOf(WorkflowFailedException.class)
                .cause().isInstanceOf(ActivityFailure.class)
                .cause().isInstanceOfSatisfying(ApplicationFailure.class,
                        failure -> assertThat(failure.getType()).isEqualTo("CardClosed"));

        assertThat(psp.attempts).containsExactly(1);  // no retry
        assertThat(Histories.eventTypes(client, "s06-card-closed")).contains(EVENT_TYPE_ACTIVITY_TASK_FAILED);
    }

    @Test
    void retriesStopAtMaximumAttemptsAndTheFailureReachesTheWorkflow() {
        psp.transientFailuresBeforeSuccess = Integer.MAX_VALUE;  // the PSP never recovers

        assertThatThrownBy(() -> newPspWorkflow("s06-exhausted").run("r-3"))
                .isInstanceOf(WorkflowFailedException.class)
                .cause().isInstanceOf(ActivityFailure.class);

        assertThat(psp.attempts).containsExactly(1, 2, 3, 4);  // MAXIMUM_ATTEMPTS, then give up
        assertThat(Histories.eventTypes(client, "s06-exhausted")).contains(EVENT_TYPE_ACTIVITY_TASK_FAILED);
    }

    @Test
    void workflowCanCatchTheActivityFailureAndReturnABusinessResult() {
        psp.cardClosed = true;
        PspWorkflowThatHandlesFailure workflow = client.newWorkflowStub(
                PspWorkflowThatHandlesFailure.class,
                WorkflowOptions.newBuilder().setTaskQueue(TASK_QUEUE).setWorkflowId("s06-handled").build());

        String result = workflow.run("r-4");

        assertThat(result).isEqualTo("REFUND_FAILED:CardClosed");  // the workflow completed, it did not fail
    }

    private PspWorkflow newPspWorkflow(String workflowId) {
        return client.newWorkflowStub(
                PspWorkflow.class,
                WorkflowOptions.newBuilder().setTaskQueue(TASK_QUEUE).setWorkflowId(workflowId).build());
    }
}
