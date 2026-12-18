package pl.codelobby.common.security;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.function.LongSupplier;

/** Per-instance abuse controls. Caller identities never come from forwarding headers. */
final class RequestBudget {
    enum Scope {
        READ(600, 8),
        /**
         * Signing in, by address. Guessing is held back by the count (and by LOGIN_ACCOUNT); how many go on at once
         * only keeps a crowd in line: checking a password takes a third of a second on purpose, and with eight at a
         * time a class signing in together was told "too many attempts" instead of waiting a moment.
         */
        LOGIN(120, 48),
        /**
         * Renewing a session when a page opens, and signing out: counted by address like signing in, but every
         * opened page asks, and a school's groups are all one address. There is nothing to guess here (the cookie
         * holds a long random key), and a sign-out refused for the crowd would leave the session open.
         */
        SESSION(600, 64),
        REGISTER(60, 24),
        /** The address typed on the first sign-in screen: a class signs in at once, from one network. */
        EMAIL_START(120, 48),
        LOGIN_ACCOUNT(10, 2),
        /** Code runs: a token bucket of five that refills at twenty a minute, one at a time. */
        EXECUTION(20, 1, 5),
        JOIN(20, 2),
        WRITE(60, 4),
        DRAFT(180, 2),
        /** Open lobby event streams: they live for minutes, so they never hold READ permits. */
        STREAM(30, 4);

        /** Requests per minute: a fixed window, or the refill rate of a bucket. */
        final int attempts;
        final int concurrent;
        /** Bucket capacity; zero for a fixed one-minute window. */
        final int burst;

        Scope(int attempts, int concurrent) {
            this(attempts, concurrent, 0);
        }

        Scope(int attempts, int concurrent, int burst) {
            this.attempts = attempts;
            this.concurrent = concurrent;
            this.burst = burst;
        }
    }

    private record Key(Scope scope, String identity) {}

    private static final long WINDOW = Duration.ofMinutes(1).toNanos();
    private static final long SECOND = Duration.ofSeconds(1).toNanos();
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
        refresh(scope, counter, now);
        if (counter.active >= scope.concurrent) return null;
        if (scope.burst > 0) {
            // GCRA: one token per interval, up to burst ahead of time.
            long due = Math.max(counter.started, now);
            if (due - now > (scope.burst - 1) * interval(scope)) return null;
            counter.started = due + interval(scope);
        } else {
            if (counter.attempts >= scope.attempts) return null;
            counter.attempts++;
        }
        counter.active++;
        return new Lease(counter);
    }

    /**
     * Whole seconds until the identity may try again, for the Retry-After header of a refusal: the
     * next token or the next window, or one second while only the concurrency limit applies.
     */
    synchronized long retryAfterSeconds(Scope scope, String identity) {
        long now = clock.getAsLong();
        Counter counter = counters.get(new Key(scope, identity));
        if (counter == null) return WINDOW / SECOND; // the table was full
        refresh(scope, counter, now);
        long wait = 0;
        if (scope.burst > 0) {
            wait = Math.max(counter.started, now) - now - (scope.burst - 1) * interval(scope);
        } else if (counter.attempts >= scope.attempts) {
            wait = counter.started + WINDOW - now;
        }
        return Math.clamp((wait + SECOND - 1) / SECOND, 1, WINDOW / SECOND);
    }

    private static long interval(Scope scope) {
        return WINDOW / scope.attempts;
    }

    private static void refresh(Scope scope, Counter counter, long now) {
        if (scope.burst == 0 && now - counter.started >= WINDOW) {
            counter.started = now;
            counter.attempts = 0;
        }
    }

    private static final class Counter {
        /** Window start; for a bucket the time its next token is due (full when in the past). */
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
