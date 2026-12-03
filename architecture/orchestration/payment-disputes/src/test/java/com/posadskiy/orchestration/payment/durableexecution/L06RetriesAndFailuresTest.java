package com.posadskiy.orchestration.payment.durableexecution;

import io.temporal.activity.Activity;
import io.temporal.activity.ActivityInterface;
import io.temporal.activity.ActivityOptions;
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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Lesson 6 lab: what the engine does when an activity fails.
 *
 * <p>Run: {@code mvn -q test -Dtest=L06RetriesAndFailuresTest}
 */
class L06RetriesAndFailuresTest {

    private static final String TASK_QUEUE = "l06-retries";

    @ActivityInterface
    public interface PspActivities {
        String refund(String refundId);
    }

    /** A fake PSP. A test sets it to fail the first N calls, or to fail every call for good. */
    static class FakePsp implements PspActivities {
        final List<Integer> attempts = new CopyOnWriteArrayList<>();  // 1, 2, 3, ...
        int failFirst;
        boolean cardClosed;

        @Override
        public String refund(String refundId) {
            // The server tells each attempt its number. We record it to see the retries from outside.
            attempts.add(Activity.getExecutionContext().getInfo().getAttempt());
            if (cardClosed) {
                throw ApplicationFailure.newNonRetryableFailure("card closed", "CardClosed");  // never retry
            }
            if (attempts.size() <= failFirst) {
                throw new IllegalStateException("PSP returned 503");  // any other exception is retried
            }
            return "psp-" + refundId;
        }
    }

    /** Calls the PSP. A failure fails the workflow. Up to 4 attempts: 1 s, then x2. */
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
                                    .setMaximumAttempts(4)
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

    /** Calls the PSP, and turns a failure into a normal result. */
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
                    // After the retries end, the failure reaches the workflow as an ActivityFailure.
                    // Its cause is the ApplicationFailure the activity threw, with our type "CardClosed".
                    return "REFUND_FAILED:" + ((ApplicationFailure) failure.getCause()).getType();
                }
            }
        }
    }

    private TestWorkflowEnvironment env;
    private WorkflowClient client;
    private FakePsp psp;

    /** Before each test: an in-memory Temporal server and one worker that polls TASK_QUEUE. */
    @BeforeEach
    void start() {
        env = TestWorkflowEnvironment.newInstance();
        Worker worker = env.newWorker(TASK_QUEUE);
        worker.registerWorkflowImplementationTypes(PspWorkflow.Impl.class, PspWorkflowThatHandlesFailure.Impl.class);
        psp = new FakePsp();
        worker.registerActivitiesImplementations(psp);
        env.start();
        client = env.getWorkflowClient();
    }

    @AfterEach
    void stop() {
        env.close();
    }

    @Test
    void transientFailuresAreRetriedAndOnlyTheSuccessIsRecorded() {
        psp.failFirst = 2;  // attempts 1 and 2 throw, attempt 3 succeeds

        // run() blocks until the workflow ends. The test server skips the 1 s and 2 s backoff waits.
        assertThat(pspWorkflow("l06-transient").run("r-1")).isEqualTo("psp-r-1");

        // The server retried twice; our workflow code has no retry loop.
        assertThat(psp.attempts).containsExactly(1, 2, 3);

        // Failed attempts are not events. The history has one Scheduled, one Started (attempt 3)
        // and one Completed. The Started event carries the attempt number and the last failure.
        Histories.print("two failures, then success", client.fetchHistory("l06-transient"));
        assertThat(Histories.events(client, "l06-transient")).doesNotContain("ActivityTaskFailed");
    }

    @Test
    void nonRetryableFailureIsNotRetriedAndFailsTheWorkflow() {
        psp.cardClosed = true;  // every attempt throws a non-retryable failure

        // The workflow does not catch the failure, so the workflow fails and run() throws.
        assertThatThrownBy(() -> pspWorkflow("l06-card-closed").run("r-2"))
                .isInstanceOf(WorkflowFailedException.class)
                .rootCause().hasMessageContaining("CardClosed");

        assertThat(psp.attempts).containsExactly(1);  // non-retryable: the server did not retry
        // ActivityTaskFailed is written once, when the server gives up on the activity.
        assertThat(Histories.events(client, "l06-card-closed")).contains("ActivityTaskFailed");
    }

    @Test
    void retriesStopAtMaximumAttemptsAndTheFailureReachesTheWorkflow() {
        psp.failFirst = Integer.MAX_VALUE;  // the PSP never recovers

        assertThatThrownBy(() -> pspWorkflow("l06-exhausted").run("r-3"))
                .isInstanceOf(WorkflowFailedException.class);

        assertThat(psp.attempts).containsExactly(1, 2, 3, 4);  // setMaximumAttempts(4), then the server gives up
        assertThat(Histories.events(client, "l06-exhausted")).contains("ActivityTaskFailed");
    }

    @Test
    void workflowCanCatchTheActivityFailureAndReturnABusinessResult() {
        psp.cardClosed = true;
        // Same failing PSP, but this workflow catches ActivityFailure and returns a normal result.
        PspWorkflowThatHandlesFailure workflow = client.newWorkflowStub(
                PspWorkflowThatHandlesFailure.class,
                WorkflowOptions.newBuilder().setTaskQueue(TASK_QUEUE).setWorkflowId("l06-handled").build());

        assertThat(workflow.run("r-4")).isEqualTo("REFUND_FAILED:CardClosed");  // completed, not failed
    }

    /** A client-side handle for a new PspWorkflow with this ID. Creating it starts nothing. */
    private PspWorkflow pspWorkflow(String workflowId) {
        return client.newWorkflowStub(
                PspWorkflow.class,
                WorkflowOptions.newBuilder().setTaskQueue(TASK_QUEUE).setWorkflowId(workflowId).build());
    }
}
