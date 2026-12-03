package com.posadskiy.orchestration.payment.durableexecution;

import io.temporal.api.common.v1.Payloads;
import io.temporal.api.history.v1.HistoryEvent;
import io.temporal.client.WorkflowClient;
import io.temporal.common.WorkflowExecutionHistory;

import java.util.ArrayList;
import java.util.List;

/**
 * Reads event histories in the labs. Event names look like in the Web UI and the lessons:
 * {@code ActivityTaskScheduled}, not the SDK's {@code EVENT_TYPE_ACTIVITY_TASK_SCHEDULED}.
 */
final class Histories {

    private Histories() {
    }

    /** Event names of the workflow's latest run, in order. */
    static List<String> events(WorkflowClient client, String workflowId) {
        return events(client.fetchHistory(workflowId));
    }

    static List<String> events(WorkflowExecutionHistory history) {
        return history.getEvents().stream().map(Histories::name).toList();
    }

    /** Every input and result stored in the history, as the JSON text the server keeps. */
    static List<String> payloads(WorkflowExecutionHistory history) {
        List<String> payloads = new ArrayList<>();
        for (HistoryEvent event : history.getEvents()) {
            String payload = payload(event);
            if (!payload.isEmpty()) {
                payloads.add(payload);
            }
        }
        return payloads;
    }

    /** Prints one line per event, like {@code temporal workflow show}, with its payload if it has one. */
    static void print(String title, WorkflowExecutionHistory history) {
        System.out.println();
        System.out.println("--- " + title + " ---");
        for (HistoryEvent event : history.getEvents()) {
            System.out.printf("%3d  %-32s %s%n", event.getEventId(), name(event), payload(event));
        }
    }

    /** EVENT_TYPE_ACTIVITY_TASK_SCHEDULED -> ActivityTaskScheduled */
    private static String name(HistoryEvent event) {
        StringBuilder name = new StringBuilder();
        for (String word : event.getEventType().name().replace("EVENT_TYPE_", "").split("_")) {
            name.append(word.charAt(0)).append(word.substring(1).toLowerCase());
        }
        return name.toString();
    }

    private static String payload(HistoryEvent event) {
        if (event.hasWorkflowExecutionStartedEventAttributes()) {
            return json(event.getWorkflowExecutionStartedEventAttributes().getInput());
        }
        if (event.hasActivityTaskScheduledEventAttributes()) {
            return json(event.getActivityTaskScheduledEventAttributes().getInput());
        }
        if (event.hasActivityTaskCompletedEventAttributes()) {
            return json(event.getActivityTaskCompletedEventAttributes().getResult());
        }
        if (event.hasWorkflowExecutionCompletedEventAttributes()) {
            return json(event.getWorkflowExecutionCompletedEventAttributes().getResult());
        }
        return "";
    }

    private static String json(Payloads payloads) {
        return payloads.getPayloadsCount() == 0 ? "" : payloads.getPayloads(0).getData().toStringUtf8();
    }
}
