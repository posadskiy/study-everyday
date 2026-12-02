package com.posadskiy.orchestration.payment.durableexecution;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/** Activity implementation for the labs: remembers every call, so a test can count executions. */
public class RecordingStepActivities implements StepActivities {

    /** Every activity call in the order it ran, e.g. {@code [validate, reserve, psp]}. */
    public final List<String> calls = new CopyOnWriteArrayList<>();

    @Override
    public String step(String name) {
        calls.add(name);
        return name + ":done";
    }

    @Override
    public void audit(String name) {
        calls.add("audit:" + name);
    }
}
