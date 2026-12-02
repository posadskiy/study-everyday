package com.posadskiy.orchestration.payment.durableexecution;

import io.temporal.activity.ActivityInterface;
import io.temporal.activity.ActivityOptions;
import io.temporal.workflow.Workflow;

import java.time.Duration;

/**
 * The smallest possible activities, shared by the labs.
 *
 * <p>{@code step("validate")} stands for "do the validate step" and returns {@code "validate:done"},
 * so a test can see which result went back to which call. A real interface has one method per
 * operation ({@code reserveFunds}, {@code submitToPsp}); one generic {@code step(String)} is used
 * here on purpose, because session 4 shows the bug it hides.
 */
@ActivityInterface
public interface StepActivities {

    String step(String name);

    /** A second activity type, used only to show what a changed activity type does to replay. */
    void audit(String name);

    /** The stub a workflow uses to call these activities. Call it only from workflow code. */
    static StepActivities newStub() {
        return Workflow.newActivityStub(
                StepActivities.class,
                ActivityOptions.newBuilder().setStartToCloseTimeout(Duration.ofSeconds(10)).build());
    }
}
