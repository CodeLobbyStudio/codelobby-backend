package pl.codelobby.common.security;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;

class RequestBudgetTest {
    @Test
    void enforcesAttemptsWithoutSharingUsersAndRestoresBudgetAfterWindow() {
        var time = new AtomicLong();
        var budget = new RequestBudget(time::get, 100);
        for (int i = 0; i < 10; i++) {
            try (var lease = budget.acquire(RequestBudget.Scope.LOGIN_ACCOUNT, "one")) {
                assertNotNull(lease);
            }
        }
        assertNull(budget.acquire(RequestBudget.Scope.LOGIN_ACCOUNT, "one"));
        try (var other = budget.acquire(RequestBudget.Scope.LOGIN_ACCOUNT, "two")) {
            assertNotNull(other);
        }
        time.addAndGet(Duration.ofMinutes(1).toNanos());
        try (var reset = budget.acquire(RequestBudget.Scope.LOGIN_ACCOUNT, "one")) {
            assertNotNull(reset);
        }
    }

    @Test
    void doesNotReleaseRunningWorkWhenRateWindowRollsOver() {
        var time = new AtomicLong();
        var budget = new RequestBudget(time::get, 100);
        var running = budget.acquire(RequestBudget.Scope.EXECUTION, "one");
        time.addAndGet(Duration.ofMinutes(2).toNanos());
        assertNull(budget.acquire(RequestBudget.Scope.EXECUTION, "one"));
        running.close();
        running.close();
        try (var next = budget.acquire(RequestBudget.Scope.EXECUTION, "one")) {
            assertNotNull(next);
            assertNull(budget.acquire(RequestBudget.Scope.EXECUTION, "one"));
        }
    }

    @Test
    void capsIdentitiesAndOnlyEvictsInactiveExpiredCounters() {
        var time = new AtomicLong();
        var budget = new RequestBudget(time::get, 1);
        var running = budget.acquire(RequestBudget.Scope.EXECUTION, "one");
        time.addAndGet(Duration.ofMinutes(6).toNanos());
        assertNull(budget.acquire(RequestBudget.Scope.EXECUTION, "two"));
        running.close();
        try (var next = budget.acquire(RequestBudget.Scope.EXECUTION, "two")) {
            assertNotNull(next);
        }
    }
}
