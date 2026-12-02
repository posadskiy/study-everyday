package com.posadskiy.orchestration.payment.durableexecution;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Session 1 lab: the problem durable execution solves.
 *
 * <p>A refund written as plain Java, no framework. The "process" dies between two steps, and the
 * tests assert the bad outcome, so the failure stays visible.
 *
 * <p>Run: {@code mvn -q test -Dtest=S01NaiveRefundTest}
 */
class S01NaiveRefundTest {

    /** Stand-in for the outside world: what the PSP paid out and what our ledger recorded. */
    static class World {
        final List<String> pspRefunds = new ArrayList<>();
        final List<String> ledgerEntries = new ArrayList<>();
        boolean crashAfterPsp;
    }

    static class NaiveRefundService {
        private final World world;

        NaiveRefundService(World world) {
            this.world = world;
        }

        void refund(String refundId, long amountMinor) {
            world.pspRefunds.add(refundId + ":" + amountMinor);      // step 1: money leaves
            if (world.crashAfterPsp) {
                throw new IllegalStateException("process killed");   // stand-in for kill -9
            }
            world.ledgerEntries.add(refundId + ":" + amountMinor);   // step 2: we record it
        }
    }

    @Test
    void crashBetweenStepsLeavesMoneyPaidButNotRecorded() {
        World world = new World();
        world.crashAfterPsp = true;
        NaiveRefundService service = new NaiveRefundService(world);

        assertThatThrownBy(() -> service.refund("ref-1", 1999)).isInstanceOf(IllegalStateException.class);

        assertThat(world.pspRefunds).containsExactly("ref-1:1999");  // the customer got the money
        assertThat(world.ledgerEntries).isEmpty();                    // our books say nothing happened
    }

    @Test
    void retryingTheWholeRefundAfterACrashPaysTwice() {
        World world = new World();
        NaiveRefundService service = new NaiveRefundService(world);

        world.crashAfterPsp = true;
        assertThatThrownBy(() -> service.refund("ref-1", 1999)).isInstanceOf(IllegalStateException.class);

        // The process restarts and a scheduler "just retries" the whole refund.
        world.crashAfterPsp = false;
        service.refund("ref-1", 1999);

        assertThat(world.pspRefunds).containsExactly("ref-1:1999", "ref-1:1999");  // paid TWICE
        assertThat(world.ledgerEntries).containsExactly("ref-1:1999");             // recorded once
    }
}
