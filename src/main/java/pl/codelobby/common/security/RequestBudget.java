package pl.codelobby.common.security;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.function.LongSupplier;

/** Per-instance abuse controls. Caller identities never come from forwarding headers. */
final class RequestBudget {
    enum Scope {
        READ(600, 8),
        LOGIN(120, 8),
        REGISTER(60, 4),
        LOGIN_ACCOUNT(10, 2),
        EXECUTION(20, 1),
        JOIN(20, 2),
        WRITE(60, 4);

        final int attempts;
        final int concurrent;

        Scope(int attempts, int concurrent) {
            this.attempts = attempts;
            this.concurrent = concurrent;
        }
    }

    private record Key(Scope scope, String identity) {}

    private static final long WINDOW = Duration.ofMinutes(1).toNanos();
    private static final long RETENTION = Duration.ofMinutes(5).toNanos();
    private final Map<Key, Counter> counters = new HashMap<>();
    private final LongSupplier clock;
    private final int capacity;

    RequestBudget() {
        this(System::nanoTime, 10_000);
    }

    RequestBudget(LongSupplier clock, int capacity) {
        this.clock = clock;
        this.capacity = capacity;
    }

    synchronized Lease acquire(Scope scope, String identity) {
        long now = clock.getAsLong();
        Key key = new Key(scope, identity);
        Counter counter = counters.get(key);
        if (counter == null) {
            // A full table fails closed; varying usernames cannot grow memory indefinitely.
            counters.values()
                    .removeIf(value -> value.active == 0 && now - value.lastUsed >= RETENTION);
            if (counters.size() >= capacity) return null;
            counter = new Counter(now);
            counters.put(key, counter);
        }
        counter.lastUsed = now;
        if (now - counter.started >= WINDOW) {
            counter.started = now;
            counter.attempts = 0;
        }
        if (counter.attempts >= scope.attempts || counter.active >= scope.concurrent) return null;
        counter.attempts++;
        counter.active++;
        return new Lease(counter);
    }

    private static final class Counter {
        long started, lastUsed;
        int attempts, active;

        Counter(long now) {
            started = lastUsed = now;
        }
    }

    final class Lease implements AutoCloseable {
        private final Counter counter;
        private boolean closed;

        private Lease(Counter counter) {
            this.counter = counter;
        }

        @Override
        public void close() {
            synchronized (RequestBudget.this) {
                if (!closed) {
                    counter.active--;
                    closed = true;
                }
            }
        }
    }
}
