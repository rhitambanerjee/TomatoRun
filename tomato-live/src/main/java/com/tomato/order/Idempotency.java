package com.tomato.order;

import com.tomato.http.ApiException;

import java.util.concurrent.*;
import java.util.*;
import java.util.function.Supplier;

/**
 * Idempotency-Key store. The first request with a key runs the work; concurrent duplicates BLOCK on the same
 * future and receive the identical response; later duplicates replay it. Same key + different body => 422.
 * Failures are not cached (the entry is removed) so a client can retry after fixing the request.
 */
public final class Idempotency {
    public record Result(int status, Object body) {}
    public record Outcome(Result result, boolean replayed) {}

    private static final class Entry {
        final String fingerprint;
        final long createdAt;
        final CompletableFuture<Result> future = new CompletableFuture<>();
        Entry(String fp) { this(fp, System.currentTimeMillis()); }
        Entry(String fp, long createdAt) { fingerprint = fp; this.createdAt = createdAt; }
    }

    private final ConcurrentHashMap<String, Entry> map = new ConcurrentHashMap<>();

    public Outcome execute(String scope, String fingerprint, Supplier<Result> work) {
        Entry mine = new Entry(fingerprint);
        Entry prev = map.putIfAbsent(scope, mine);
        if (prev != null) {
            if (!prev.fingerprint.equals(fingerprint))
                throw new ApiException(422, "IDEMPOTENCY_KEY_REUSED", "This Idempotency-Key was already used with a different request body");
            try {
                return new Outcome(prev.future.get(30, TimeUnit.SECONDS), true);
            } catch (ExecutionException e) {
                if (e.getCause() instanceof ApiException ae) throw ae;
                throw new ApiException(500, "INTERNAL_ERROR", "Original request failed");
            } catch (TimeoutException e) {
                throw new ApiException(409, "IDEMPOTENCY_IN_PROGRESS", "A request with this key is still being processed");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new ApiException(503, "INTERRUPTED", "Interrupted");
            }
        }
        try {
            Result r = work.get();
            mine.future.complete(r);
            return new Outcome(r, false);
        } catch (RuntimeException e) {
            map.remove(scope, mine);
            mine.future.completeExceptionally(e);
            throw e;
        }
    }

    public void sweep(long ttlMs) {
        long cutoff = System.currentTimeMillis() - ttlMs;
        map.entrySet().removeIf(e -> e.getValue().createdAt < cutoff && e.getValue().future.isDone());
    }

    public int size() { return map.size(); }

    /** Completed responses are safe to checkpoint and replay after a process restart. */
    public List<Map<String, Object>> snapshot() {
        List<Map<String, Object>> out = new ArrayList<>();
        map.forEach((scope, e) -> {
            if (e.future.isDone() && !e.future.isCompletedExceptionally()) {
                Result r = e.future.getNow(null);
                if (r != null) out.add(com.tomato.util.Json.map("scope", scope, "fingerprint", e.fingerprint,
                        "created_at", e.createdAt, "status", r.status(), "body", r.body()));
            }
        });
        return out;
    }

    public void restore(List<?> records) {
        for (Object raw : records) {
            if (!(raw instanceof Map<?, ?> m)) continue;
            Object scope = m.get("scope"), fp = m.get("fingerprint"), status = m.get("status");
            if (!(scope instanceof String s) || !(fp instanceof String f) || !(status instanceof Number n)) continue;
            Entry e = new Entry(f, m.get("created_at") instanceof Number at ? at.longValue() : System.currentTimeMillis());
            e.future.complete(new Result(n.intValue(), m.get("body")));
            map.putIfAbsent(s, e);
        }
    }
}
