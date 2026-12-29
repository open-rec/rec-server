package com.openrec.ab;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BiFunction;

/** Single replica volume. Commit before sending; a crash before deletion can repeat a traceId/kind. */
final class ExperimentOutbox implements AutoCloseable {
    private record Row(long id, String trace, String body) {
    }

    private final Connection db;
    private final int capacity;
    private volatile long pending;
    private volatile long lost;

    ExperimentOutbox(String file, int capacity) throws SQLException {
        if (capacity < 1)
            throw new IllegalArgumentException("outbox capacity");
        this.capacity = capacity;
        db = DriverManager.getConnection("jdbc:sqlite:" + file);
        try (var s = db.createStatement()) {
            s.execute("PRAGMA journal_mode=WAL");
            s.execute("PRAGMA synchronous=FULL");
            s.execute(
                "CREATE TABLE IF NOT EXISTS facts(id INTEGER PRIMARY KEY AUTOINCREMENT,trace TEXT NOT NULL,body TEXT NOT NULL)");
            s.execute("CREATE TABLE IF NOT EXISTS delivery(id INTEGER PRIMARY KEY,lost INTEGER NOT NULL)");
            s.execute("INSERT OR IGNORE INTO delivery VALUES(1,0)");
            try (var r = s.executeQuery("SELECT count(*) FROM facts")) {
                pending = r.getLong(1);
            }
            try (var r = s.executeQuery("SELECT lost FROM delivery WHERE id=1")) {
                lost = r.getLong(1);
            }
        }
    }

    synchronized boolean append(String trace, String body) throws SQLException {
        if (pending >= capacity) {
            lost++;
            try (var s = db.createStatement()) {
                s.executeUpdate("UPDATE delivery SET lost=lost+1 WHERE id=1");
            }
            return false;
        }
        try (var s = db.prepareStatement("INSERT INTO facts(trace,body) VALUES(?,?)")) {
            s.setString(1, trace);
            s.setString(2, body);
            s.executeUpdate();
        }
        pending++;
        return true;
    }

    private synchronized List<Row> batch() throws SQLException {
        List<Row> rows = new ArrayList<>();
        try (var s = db.createStatement();
            var r = s.executeQuery("SELECT id,trace,body FROM facts ORDER BY id LIMIT 128")) {
            while (r.next())
                rows.add(new Row(r.getLong(1), r.getString(2), r.getString(3)));
        }
        return rows;
    }

    // Never wait for Kafka under the SQLite lock.
    void drain(BiFunction<String, String, CompletableFuture<?>> send) throws Exception {
        var rows = batch();
        if (rows.isEmpty())
            return;
        CompletableFuture
            .allOf(rows.stream().map(row -> send.apply(row.trace, row.body)).toArray(CompletableFuture[]::new))
            .get(60, TimeUnit.SECONDS);
        synchronized (this) {
            try (var s = db.prepareStatement("DELETE FROM facts WHERE id<=?")) {
                s.setLong(1, rows.getLast().id);
                pending -= s.executeUpdate();
            }
        }
    }

    long pending() {
        return pending;
    }

    long lost() {
        return lost;
    }

    @Override
    public synchronized void close() throws SQLException {
        db.close();
    }
}
