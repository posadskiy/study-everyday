package com.posadskiy.orchestration.payment.durableexecution;

import io.temporal.api.common.v1.Payloads;
import io.temporal.api.enums.v1.EventType;
import io.temporal.api.history.v1.HistoryEvent;
import io.temporal.client.WorkflowClient;
import io.temporal.common.WorkflowExecutionHistory;

import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;

/**
 * Helpers for reading event histories in the labs.
 *
 * <p>The SDK names event types like {@code EVENT_TYPE_ACTIVITY_TASK_SCHEDULED}; the CLI, the Web UI
 * and the lessons say {@code ActivityTaskScheduled}. {@link #print} uses the short form, so lab output
 * looks like the tables in the lessons.
 */
final class Histories {

    private static final String PREFIX = "EVENT_TYPE_";

    private Histories() {
    }

    static List<EventType> eventTypes(WorkflowExecutionHistory history) {
        return history.getEvents().stream().map(HistoryEvent::getEventType).toList();
    }

    /** Event types of the latest run of {@code workflowId}. */
    static List<EventType> eventTypes(WorkflowClient client, String workflowId) {
        return eventTypes(client.fetchHistory(workflowId));
    }

    static long count(List<EventType> types, EventType type) {
        return types.stream().filter(type::equals).count();
    }

    /** {@code EVENT_TYPE_ACTIVITY_TASK_SCHEDULED} -> {@code ActivityTaskScheduled}. */
    static String shortName(EventType type) {
        return Arrays.stream(type.name().substring(PREFIX.length()).split("_"))
                .map(word -> word.charAt(0) + word.substring(1).toLowerCase())
                .collect(Collectors.joining());
    }

    /** Prints one numbered line per event, like {@code temporal workflow show}. */
    static void print(String title, WorkflowExecutionHistory history) {
        System.out.println();
        System.out.println("--- " + title + " (" + history.getEvents().size() + " events) ---");
        for (HistoryEvent event : history.getEvents()) {
            System.out.printf("%3d  %s%n", event.getEventId(), shortName(event.getEventType()));
        }
    }

    /** The first payload as the JSON text that is stored in the history, e.g. {@code "validate:done"}. */
    static String json(Payloads payloads) {
        return payloads.getPayloads(0).getData().toStringUtf8();
    }
}
