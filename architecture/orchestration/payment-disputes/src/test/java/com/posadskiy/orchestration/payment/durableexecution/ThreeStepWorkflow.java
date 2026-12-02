package com.posadskiy.orchestration.payment.durableexecution;

import io.temporal.workflow.WorkflowInterface;
import io.temporal.workflow.WorkflowMethod;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * The refund cut down to three activities (validate, reserve, psp). Used in sessions 3, 4 and 5.
 *
 * <p>{@link #BODY_RUNS} counts how many times {@code run} starts executing. A static counter is
 * exactly what real workflow code must NOT have (session 4: it differs between runs). Here it is a
 * read-only probe for tests and never influences what the workflow does.
 */
@WorkflowInterface
public interface ThreeStepWorkflow {

    AtomicInteger BODY_RUNS = new AtomicInteger();

    @WorkflowMethod
    String run(String refundId);

    class Impl implements ThreeStepWorkflow {

        private final StepActivities activities = StepActivities.newStub();

        @Override
        public String run(String refundId) {
            BODY_RUNS.incrementAndGet();
            activities.step("validate");
            activities.step("reserve");
            activities.step("psp");
            return "done:" + refundId;
        }
    }
}
