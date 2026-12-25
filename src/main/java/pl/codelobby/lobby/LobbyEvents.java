package pl.codelobby.lobby;

import com.zaxxer.hikari.HikariDataSource;
import org.postgresql.PGConnection;
import org.postgresql.PGNotification;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.SmartLifecycle;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.http.MediaType;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyEmitter;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import tools.jackson.databind.json.JsonMapper;

import javax.sql.DataSource;
import java.io.IOException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Fans the database's lobby_events notifications out to the open event streams. One dedicated
 * JDBC connection outside the pool LISTENs (and reconnects after failures); every stream gets the
 * current version when it opens, one event per new version and a heartbeat comment.
 */
@Component
class LobbyEvents implements SmartLifecycle {
    static final String CHANNEL = "lobby_events";
    private static final Logger log = LoggerFactory.getLogger(LobbyEvents.class);
    private static final long RECONNECT_MS = 3000;
    private static final long MAX_BACKOFF_MS = 30_000;
    private static final int POLL_MS = 5000;

    private final DataSource dataSource;
    private final JdbcTemplate jdbc;
    private final JsonMapper json;
    private final Duration ping;
    private final Duration timeout;
    private final Map<Long, Set<SseEmitter>> streams = new ConcurrentHashMap<>();
    private volatile boolean running;
    private volatile boolean listening;
    private Thread listener;
    private ScheduledExecutorService heartbeat;

    LobbyEvents(DataSource dataSource, JdbcTemplate jdbc, JsonMapper json,
            @Value("${app.lobby-events.ping:PT20S}") Duration ping,
            @Value("${app.lobby-events.timeout:PT30M}") Duration timeout) {
        this.dataSource = dataSource;
        this.jdbc = jdbc;
        this.json = json;
        this.ping = ping;
        this.timeout = timeout;
    }

    /** Opens a stream for a member, whose access the caller has checked. */
    SseEmitter subscribe(long lobbyId) {
        var emitter = new SseEmitter(timeout.toMillis());
        emitter.onCompletion(() -> remove(lobbyId, emitter));
        emitter.onTimeout(() -> {
            remove(lobbyId, emitter);
            emitter.complete();
        });
        emitter.onError(ignored -> remove(lobbyId, emitter));
        // Registered before the version is read, so no change between the two goes unannounced; the
        // emitter's lock makes such a change wait until the first frame (retry + snapshot) is out.
        synchronized (emitter) {
            streams.compute(lobbyId, (ignored, open) -> {
                var watching = open == null ? ConcurrentHashMap.<SseEmitter>newKeySet() : open;
                watching.add(emitter);
                return watching;
            });
            Long version = currentVersion(lobbyId);
            if (version == null) {
                remove(lobbyId, emitter);
                emitter.complete();
                return emitter;
            }
            send(lobbyId, emitter, "retry: 3000\n" + event(lobbyId, version));
        }
        return emitter;
    }

    /** Open streams of a lobby; for tests and diagnostics. */
    int streams(long lobbyId) {
        var open = streams.get(lobbyId);
        return open == null ? 0 : open.size();
    }

    boolean listening() {
        return listening;
    }

    void publish(long lobbyId, long version) {
        var open = streams.get(lobbyId);
        if (open == null) return;
        for (var emitter : open) {
            send(lobbyId, emitter, event(lobbyId, version));
        }
    }

    private void heartbeat() {
        try {
            streams.forEach((lobbyId, open) -> {
                for (var emitter : open) send(lobbyId, emitter, ": ping\n\n");
            });
        } catch (RuntimeException unexpected) {
            // A failed beat must not cancel the schedule.
            log.warn("Lobby event heartbeat failed", unexpected);
        }
    }

    /** Writes a complete frame as it is: "event: lobby", "id: 7", "data: {...}". */
    private void send(long lobbyId, SseEmitter emitter, String frame) {
        try {
            synchronized (emitter) {
                emitter.send(Set.of(new ResponseBodyEmitter.DataWithMediaType(frame, MediaType.TEXT_PLAIN)));
            }
        } catch (IOException | IllegalStateException gone) {
            // The client left (or the stream already ended): forget it; the container ends the request.
            remove(lobbyId, emitter);
            try {
                emitter.completeWithError(gone);
            } catch (RuntimeException ignored) {
                // Already completed.
            }
        }
    }

    private void remove(long lobbyId, SseEmitter emitter) {
        streams.computeIfPresent(lobbyId, (ignored, open) -> {
            open.remove(emitter);
            return open.isEmpty() ? null : open;
        });
    }

    private static String event(long lobbyId, long version) {
        return "event: lobby\nid: " + version + "\ndata: {\"lobbyId\":" + lobbyId + ",\"version\":" + version + "}\n\n";
    }

    private void listen() {
        long backoff = RECONNECT_MS;
        int failures = 0;
        while (running) {
            try (Connection connection = connect()) {
                try (var statement = connection.createStatement()) {
                    statement.execute("LISTEN " + CHANNEL);
                }
                var notifications = connection.unwrap(PGConnection.class);
                listening = true;
                if (failures > 0) log.info("Lobby event listener reconnected");
                backoff = RECONNECT_MS;
                failures = 0;
                // Changes made while the connection was down were never announced: announce the
                // current versions of every watched lobby once.
                catchUp();
                long quiet = 0;
                while (running) {
                    PGNotification[] received = notifications.getNotifications(POLL_MS);
                    if (received != null && received.length > 0) {
                        quiet = 0;
                        for (var notification : received) dispatch(notification.getParameter());
                    } else if ((quiet += POLL_MS) >= 30_000) {
                        // Detects a silently dropped connection.
                        quiet = 0;
                        try (var statement = connection.createStatement()) {
                            statement.execute("SELECT 1");
                        }
                    }
                }
            } catch (SQLException | RuntimeException failure) {
                listening = false;
                if (!running) return;
                // Streams stay open meanwhile; clients fall back to their slower polling.
                if (failures++ % 20 == 0) {
                    log.warn("Lobby event listener disconnected ({}); reconnecting in {} ms",
                            failure.getMessage(), backoff);
                }
                try {
                    Thread.sleep(backoff);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return;
                }
                backoff = Math.min(backoff * 2, MAX_BACKOFF_MS);
            }
        }
        listening = false;
    }

    private Connection connect() throws SQLException {
        // A plain connection outside the pool: LISTEN state belongs to one session for its lifetime.
        var hikari = dataSource.unwrap(HikariDataSource.class);
        var properties = new Properties();
        properties.putAll(hikari.getDataSourceProperties());
        if (hikari.getUsername() != null) properties.setProperty("user", hikari.getUsername());
        if (hikari.getPassword() != null) properties.setProperty("password", hikari.getPassword());
        properties.setProperty("ApplicationName", "codelobby-lobby-events");
        properties.setProperty("tcpKeepAlive", "true");
        properties.setProperty("connectTimeout", "10");
        properties.setProperty("socketTimeout", "60");
        var connection = DriverManager.getConnection(hikari.getJdbcUrl(), properties);
        connection.setAutoCommit(true);
        return connection;
    }

    private void catchUp() {
        for (var lobbyId : streams.keySet()) {
            Long version = currentVersion(lobbyId);
            if (version != null) publish(lobbyId, version);
            else end(lobbyId);
        }
    }

    private Long currentVersion(long lobbyId) {
        return jdbc.query("SELECT version FROM lobbies WHERE id = ?",
                rows -> rows.next() ? rows.getLong(1) : null, lobbyId);
    }

    private void dispatch(String payload) {
        try {
            var event = json.readTree(payload);
            long lobbyId = event.get("lobbyId").asLong();
            publish(lobbyId, event.get("version").asLong());
            // The page asks for the lobby once more and gets 404; nothing will ever come again.
            if (event.path("deleted").asBoolean(false)) end(lobbyId);
        } catch (RuntimeException invalid) {
            log.warn("Ignoring an invalid lobby event");
        }
    }

    /** The lobby was deleted: its streams end, and opening one again answers 404. */
    private void end(long lobbyId) {
        var open = streams.remove(lobbyId);
        if (open == null) return;
        for (var emitter : open) {
            try {
                emitter.complete();
            } catch (RuntimeException ignored) {
                // Already completed.
            }
        }
    }

    @Override
    public synchronized void start() {
        if (running) return;
        running = true;
        listener = Thread.ofPlatform().daemon().name("lobby-events-listener").start(this::listen);
        heartbeat = Executors.newSingleThreadScheduledExecutor(task ->
                Thread.ofPlatform().daemon().name("lobby-events-heartbeat").unstarted(task));
        heartbeat.scheduleAtFixedRate(this::heartbeat, ping.toMillis(), ping.toMillis(), TimeUnit.MILLISECONDS);
    }

    @Override
    public synchronized void stop() {
        if (!running) return;
        running = false;
        listener.interrupt();
        heartbeat.shutdownNow();
        streams.values().forEach(open -> open.forEach(emitter -> {
            try {
                emitter.complete();
            } catch (RuntimeException ignored) {
                // Already completed.
            }
        }));
        streams.clear();
    }

    @Override
    public boolean isRunning() {
        return running;
    }
}
