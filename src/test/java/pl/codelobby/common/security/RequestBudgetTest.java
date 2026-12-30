package pl.codelobby.common.security;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;

class RequestBudgetTest {

    /** Forty people of one school press the same button at the same moment: they wait, nobody is refused. */
    @Test
    void twoGroupsBehindOneAddressMayAllAskAtOnce() {
        for (var scope : new RequestBudget.Scope[] {RequestBudget.Scope.EMAIL_START, RequestBudget.Scope.LOGIN,
                RequestBudget.Scope.SESSION}) {
            var budget = new RequestBudget(() -> 0, 100);
            for (int i = 0; i < 40; i++) assertNotNull(budget.acquire(scope, "school"), scope + " " + i);
        }
        var budget = new RequestBudget(() -> 0, 100);
        for (int i = 0; i < 20; i++) assertNotNull(budget.acquire(RequestBudget.Scope.REGISTER, "school"));
        // One account is still guessed at two at a time.
        for (int i = 0; i < 2; i++) assertNotNull(budget.acquire(RequestBudget.Scope.LOGIN_ACCOUNT, "one"));
        assertNull(budget.acquire(RequestBudget.Scope.LOGIN_ACCOUNT, "one"));
    }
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
    void executionIsATokenBucketOfFiveRefillingTwentyPerMinute() {
        var time = new AtomicLong();
        var budget = new RequestBudget(time::get, 100);
        for (int i = 0; i < 5; i++) {
            try (var run = budget.acquire(RequestBudget.Scope.EXECUTION, "one")) {
                assertNotNull(run, "Burst of five");
            }
        }
        assertNull(budget.acquire(RequestBudget.Scope.EXECUTION, "one"));
        // One token every three seconds.
        assertEquals(3, budget.retryAfterSeconds(RequestBudget.Scope.EXECUTION, "one"));
        time.addAndGet(Duration.ofSeconds(2).toNanos());
        assertNull(budget.acquire(RequestBudget.Scope.EXECUTION, "one"));
        assertEquals(1, budget.retryAfterSeconds(RequestBudget.Scope.EXECUTION, "one"));
        time.addAndGet(Duration.ofSeconds(1).toNanos());
        try (var refilled = budget.acquire(RequestBudget.Scope.EXECUTION, "one")) {
            assertNotNull(refilled);
        }
        assertNull(budget.acquire(RequestBudget.Scope.EXECUTION, "one"));
        // A long pause refills the bucket to five, never more.
        time.addAndGet(Duration.ofMinutes(10).toNanos());
        for (int i = 0; i < 5; i++) {
            try (var run = budget.acquire(RequestBudget.Scope.EXECUTION, "one")) {
                assertNotNull(run);
            }
        }
        assertNull(budget.acquire(RequestBudget.Scope.EXECUTION, "one"));
        try (var other = budget.acquire(RequestBudget.Scope.EXECUTION, "two")) {
            assertNotNull(other, "Buckets are per user");
        }
    }

    @Test
    void concurrencyRefusalsKeepTheirTokensAndRetrySoon() {
        var time = new AtomicLong();
        var budget = new RequestBudget(time::get, 100);
        var running = budget.acquire(RequestBudget.Scope.EXECUTION, "one");
        for (int i = 0; i < 10; i++) assertNull(budget.acquire(RequestBudget.Scope.EXECUTION, "one"));
        assertEquals(1, budget.retryAfterSeconds(RequestBudget.Scope.EXECUTION, "one"));
        running.close();
        for (int i = 0; i < 4; i++) {
            try (var run = budget.acquire(RequestBudget.Scope.EXECUTION, "one")) {
                assertNotNull(run, "Refused attempts did not spend tokens");
            }
        }
    }

    @Test
    void windowRefusalsRetryWhenTheWindowEnds() {
        var time = new AtomicLong();
        var budget = new RequestBudget(time::get, 100);
        for (int i = 0; i < 10; i++) budget.acquire(RequestBudget.Scope.LOGIN_ACCOUNT, "one").close();
        time.addAndGet(Duration.ofSeconds(15).toNanos() + 1);
        assertNull(budget.acquire(RequestBudget.Scope.LOGIN_ACCOUNT, "one"));
        assertEquals(45, budget.retryAfterSeconds(RequestBudget.Scope.LOGIN_ACCOUNT, "one"));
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
