package com.openrec.ab;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.HexFormat;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.http.HttpStatus;
import jakarta.annotation.PreDestroy;
import io.micrometer.core.instrument.MeterRegistry;
import com.openrec.util.JsonUtil;
import com.openrec.service.rec.ServingGraphService;

/** Only publishers and the refresh loop access storage. Requests capture a compiled local plan. */
@Service
public final class RuntimeCoordinator {
    private static final Logger log = LoggerFactory.getLogger(RuntimeCoordinator.class);
    @org.springframework.beans.factory.annotation.Autowired
    private com.openrec.service.rec.RecommendationReadiness readiness;
    private final AbExperimentService service;
    private final String url;
    private final Properties options = new Properties();
    private final java.util.concurrent.ScheduledExecutorService executor =
        Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().daemon().name("runtime-sync").factory());
    private volatile long revision;
    private volatile long lastSync;
    private volatile long desired;
    private boolean initialized;
    private boolean snapshotSeen;
    private Class<?> lastFailure;

    public RuntimeCoordinator(AbExperimentService service, MeterRegistry metrics,
        @Value("${OPENREC_RUNTIME_JDBC:}") String url, @Value("${OPENREC_METADATA_USER:}") String user,
        @Value("${OPENREC_METADATA_PASSWORD:}") String password) {
        this.service = service;
        this.url = url;
        if (url.isBlank()) {
            log.info("Runtime storage disabled, starting with local serving graphs");
            return;
        }
        if (url.startsWith("jdbc:postgresql:")) {
            options.setProperty("user", user);
            options.setProperty("password", password);
            options.setProperty("connectTimeout", "3");
            options.setProperty("socketTimeout", "5");
        } else if (!url.startsWith("jdbc:sqlite:"))
            throw new IllegalArgumentException("Invalid runtime JDBC backend");
        service.synchronizedRuntime(false);
        metrics.gauge("openrec_runtime_revision", this, c -> c.revision);
        metrics.gauge("openrec_runtime_pending", this, c -> c.service.runtimeSynchronized() ? 0 : 1);
        metrics.gauge("openrec_runtime_last_sync_seconds", this, c -> c.lastSync);
    }

    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        if (!url.isBlank())
            executor.scheduleWithFixedDelay(this::poll, 0, 2, TimeUnit.SECONDS);
    }

    synchronized void poll() {
        try {
            refresh();
            if (lastFailure != null)
                log.info("Runtime synchronization recovered at revision {}", revision);
            lastFailure = null;
        } catch (Exception e) {
            // Only an unavailable store before the first snapshot permits local defaults.
            if (e instanceof SQLException && !snapshotSeen) {
                if (lastFailure == null)
                    log.warn("Runtime storage unavailable, starting with local serving graphs and retrying");
                service.useLocalDefaults();
            } else if (lastFailure != e.getClass()) {
                log.warn("Runtime synchronization failed at revision {} ({})", revision, e.getClass().getSimpleName());
            }
            lastFailure = e.getClass();
        }
    }

    public Map<String, Object> status() {
        return Map.of("managed", !url.isBlank(), "current", revision, "desired", desired, "lastSync", lastSync,
            "synchronized", service.runtimeSynchronized(), "usingDefaults", service.usingDefaults());
    }

    private static String digest(String data) {
        try {
            return HexFormat.of()
                .formatHex(MessageDigest.getInstance("SHA-256").digest(data.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private void initialize(Connection db) throws SQLException {
        try (var sql = db.createStatement()) {
            sql.execute(
                "CREATE TABLE IF NOT EXISTS openrec_runtime (revision BIGINT PRIMARY KEY, snapshot TEXT NOT NULL, digest TEXT NOT NULL)");
        }
        var graphs = new ServingGraphService(service);
        graphs.overview("item");
        graphs.overview("user");
        try (var s = db.createStatement(); var rows = s.executeQuery("SELECT 1 FROM openrec_runtime LIMIT 1")) {
            if (rows.next())
                return;
        }
        if (insert(db, 1, service))
            log.info("No runtime published, initializing revision 1 from local serving graphs");
    }

    // A unique, append-only successor implements compare-and-set even across publishers.
    private boolean insert(Connection db, long version, AbExperimentService source) throws SQLException {
        String data = JsonUtil.objToJson(source.exportState());
        try (var write = db.prepareStatement(
            "INSERT INTO openrec_runtime(revision,snapshot,digest) VALUES (?,?,?) ON CONFLICT (revision) DO NOTHING")) {
            write.setLong(1, version);
            write.setString(2, data);
            write.setString(3, digest(data));
            return write.executeUpdate() == 1;
        }
    }

    synchronized void refresh() throws SQLException {
        if (url.isBlank())
            return;
        AbExperimentService.RuntimeState state;
        try (var db = DriverManager.getConnection(url, options)) {
            if (!initialized) {
                initialize(db);
                initialized = true;
            }
            try (var s = db.createStatement(); var rows = s.executeQuery(
                "SELECT revision, snapshot, digest FROM openrec_runtime ORDER BY revision DESC LIMIT 1")) {
                if (!rows.next()) {
                    service.synchronizedRuntime(false);
                    throw new IllegalStateException("missing runtime snapshot");
                }
                snapshotSeen = true;
                long latest = rows.getLong(1);
                if (latest <= 0 || latest < desired) {
                    service.synchronizedRuntime(false);
                    throw new IllegalStateException("runtime revision regressed");
                }
                desired = latest;
                if (desired == revision) {
                    lastSync = System.currentTimeMillis() / 1000;
                    service.synchronizedRuntime(true);
                    return;
                }
                service.synchronizedRuntime(false);
                String data = rows.getString(2);
                if (!digest(data).equals(rows.getString(3)))
                    throw new IllegalStateException("invalid runtime snapshot");
                if (revision == 0 && data.equals(JsonUtil.objToJson(service.exportState()))) {
                    log.info("Runtime revision {} matches local serving graphs", desired);
                    markSynchronized(desired);
                    return;
                }
                state = JsonUtil.jsonToObj(data, AbExperimentService.RuntimeState.class);
            }
        }
        var candidate = service.restore(state);
        adopt(candidate, desired, prepare(candidate));
    }

    private Runnable prepare(AbExperimentService candidate) {
        candidate.prepareChangedRoutes();
        return readiness == null ? () -> {
        } : readiness.prepare(candidate);
    }

    private void adopt(AbExperimentService candidate, long version, Runnable verified) {
        service.commit(candidate);
        verified.run();
        markSynchronized(version);
    }

    private void markSynchronized(long version) {
        desired = revision = version;
        lastSync = System.currentTimeMillis() / 1000;
        service.synchronizedRuntime(true);
    }

    public synchronized Map<String, Object> update(Function<AbExperimentService, Map<String, Object>> operation) {
        if (url.isBlank()) {
            var candidate = service.fork();
            var result = operation.apply(candidate);
            var verified = prepare(candidate);
            service.commit(candidate);
            verified.run();
            return result;
        }
        try {
            refresh();
            var candidate = service.fork();
            var result = operation.apply(candidate);
            var verified = prepare(candidate);
            try (var db = DriverManager.getConnection(url, options)) {
                if (!insert(db, revision + 1, candidate)) {
                    service.synchronizedRuntime(false);
                    throw new ResponseStatusException(HttpStatus.CONFLICT,
                        "Concurrent publication; refresh before retrying");
                }
            }
            adopt(candidate, revision + 1, verified);
            return result;
        } catch (SQLException e) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Runtime storage unavailable");
        }
    }

    @PreDestroy
    public void close() {
        executor.shutdownNow();
    }
}
