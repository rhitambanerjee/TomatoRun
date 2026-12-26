package com.tomato.order;

import com.tomato.http.ApiException;

import java.util.concurrent.*;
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
        final long createdAt = System.currentTimeMillis();
        final CompletableFuture<Result> future = new CompletableFuture<>();
        Entry(String fp) { fingerprint = fp; }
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
}
