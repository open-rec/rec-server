package com.openrec.ab;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Service;

import com.openrec.proto.biz.recommend.RecommendRes;
import com.openrec.proto.model.Event;
import com.openrec.proto.model.ScoreResult;
import com.openrec.util.JsonUtil;
import io.micrometer.core.instrument.MeterRegistry;

/** Separate from the user behavior stream. Never put assignment or failure records into training data. */
@Service
public class ExperimentFacts {
    private final KafkaTemplate<String, String> kafka;
    private final String topic;
    private final ExperimentOutbox outbox;
    private final Thread pump;
    private final MeterRegistry metrics;
    private final ArrayDeque<Map<String, Object>> recent = new ArrayDeque<>();
    private final AtomicLong lost = new AtomicLong();
    private final ThreadPoolExecutor sender = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS,
        new ArrayBlockingQueue<>(4096), Thread.ofPlatform().daemon().name("experiment-facts").factory());

    public ExperimentFacts(ObjectProvider<KafkaTemplate<String, String>> provider,
        @Value("${openrec.experiment.topic:experiment}") String topic, MeterRegistry metrics,
        org.springframework.core.env.Environment environment) {
        this.kafka = environment.matchesProfiles("cluster") ? provider.getObject() : null;
        this.topic = topic;
        this.metrics = metrics;
        String path = environment.getProperty("OPENREC_EXPERIMENT_OUTBOX", "");
        try {
            outbox = kafka == null || path.isBlank() ? null : new ExperimentOutbox(path,
                environment.getProperty("OPENREC_EXPERIMENT_CAPACITY", Integer.class, 100000));
        } catch (java.sql.SQLException e) {
            throw new IllegalStateException("Cannot open experiment outbox", e);
        }
        if (outbox != null) {
            lost.set(outbox.lost());
            metrics.gauge("openrec_experiment_outbox_pending", outbox, ExperimentOutbox::pending);
            metrics.gauge("openrec_experiment_outbox_lost", lost);
            pump = Thread.ofPlatform().daemon().name("experiment-outbox").start(this::deliver);
        } else
            pump = null;
    }

    private void deliver() {
        long delay = 200;
        while (!Thread.currentThread().isInterrupted()) {
            try {
                if (outbox.pending() == 0)
                    Thread.sleep(50);
                else
                    outbox.drain((trace, body) -> kafka.send(topic, trace, body));
                delay = 200;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (Exception e) {
                metrics.counter("openrec_experiment_delivery", "result", "retry").increment();
                try {
                    Thread.sleep(delay);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
                delay = Math.min(30000, delay * 2);
            }
        }
    }

    private static String subject(String user) {
        return HexFormat.of().formatHex(ExperimentPlan.digest(user));
    }

    private void failed() {
        lost.incrementAndGet();
        metrics.counter("openrec_experiment_delivery", "result", "lost").increment();
    }

    private synchronized void append(Map<String, Object> row) {
        expire();
        if (recent.size() >= 10000) {
            recent.removeFirst();
            lost.incrementAndGet();
        }
        recent.addLast(row);
    }

    private void expire() {
        long start = System.currentTimeMillis() - 86400000L;
        while (!recent.isEmpty() && (long)recent.getFirst().get("loggedAt") < start)
            recent.removeFirst();
    }

    public synchronized Map<String, Object> snapshot() {
        expire();
        return Map.of("pending", outbox == null ? 0L : outbox.pending(), "lost", lost.get(), "rows",
            List.copyOf(recent), "cluster", kafka != null);
    }

    private void record(ServingDecision selected, String kind, Map<String, Object> values) {
        var context = selected.context();
        Map<String, Object> row = new HashMap<>(values);
        row.put("schema", 1);
        row.put("targetType", context.getTargetType());
        row.put("source", context.getSource());
        row.put("kind", kind);
        row.put("traceId", context.getTraceId());
        row.put("requestId", context.getRequestId());
        row.put("ab_id", context.getAb_id());
        row.put("revision", context.getRevision());
        row.put("group_id", context.getGroup_id());
        row.put("runtime", context.getRuntime());
        row.put("graphVersion", context.getGraphVersion());
        row.put("checksum", context.getChecksum());
        row.put("scene", context.getScene());
        row.put("placement", context.getPlacement());
        row.put("loggedAt", System.currentTimeMillis());
        metrics.counter("openrec_experiment_records", "kind", kind, "arm", context.getGroup_id()).increment();
        if (kafka == null) {
            append(row);
            return;
        }
        if (outbox != null) {
            try {
                if (!outbox.append(context.getTraceId(), JsonUtil.objToJson(row)))
                    failed();
            } catch (java.sql.SQLException e) {
                failed();
            }
            return;
        }
        try {
            sender.execute(() -> {
                try {
                    kafka.send(topic, context.getTraceId(), JsonUtil.objToJson(row)).whenComplete((ok, error) -> {
                        if (error != null)
                            failed();
                    });
                } catch (RuntimeException e) {
                    failed();
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException e) {
            failed();
        }
    }

    public void decision(ServingDecision selected, String userId) {
        record(selected, "decision", Map.of("subject", subject(userId)));
    }

    public void outcome(ServingDecision selected, long start, RecommendRes<?> response, String outcome) {
        List<String> ids = response == null || response.getResults() == null ? List.of()
            : response.getResults().stream().map(ScoreResult::getId).toList();
        record(selected, "outcome",
            Map.of("status", outcome, "items", ids, "degraded", selected.context().isDegraded(), "timedOut",
                selected.context().isTimedOut(), "elapsedMs",
                TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)));
    }

    /** Standalone-only diagnostic buffer. Cluster events already flow through the regular event topic. */
    public void retract(Event event) {
        if (event.getEventId() != null && !event.getEventId().isBlank())
            append(Map.of("kind", "retraction", "eventId", event.getEventId(), "loggedAt", System.currentTimeMillis()));
    }

    public void feedback(Event event) {
        if (kafka != null || event.getEventId() == null || event.getTraceId() == null || event.getUserId() == null
            || event.getTime() == null || event.getPosition() < 1 || event.getItemId() == null
            || event.getScene() == null || event.getType() == null)
            return;
        var row = new HashMap<String, Object>();
        row.put("kind", "event");
        row.put("eventId", event.getEventId());
        row.put("traceId", event.getTraceId());
        row.put("subject", subject(event.getUserId()));
        row.put("requestId", event.getRequestId());
        row.put("scene", event.getScene());
        row.put("itemId", event.getItemId());
        row.put("position", event.getPosition());
        row.put("type", event.getType());
        try {
            row.put("time", Long.parseLong(event.getTime()));
        } catch (NumberFormatException ignored) {
            return;
        }
        row.put("loggedAt", System.currentTimeMillis());
        append(row);
    }

    @PreDestroy
    public void close() {
        sender.shutdown();
        if (pump != null) {
            pump.interrupt();
            try {
                pump.join(5000);
                outbox.close();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (java.sql.SQLException e) {
                throw new IllegalStateException(e);
            }
        }
    }
}
