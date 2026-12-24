package com.tomato;

import com.tomato.api.*;
import com.tomato.auth.AuthService;
import com.tomato.dispatch.DispatchService;
import com.tomato.docs.OpenApi;
import com.tomato.geo.RiderLocationIndex;
import com.tomato.http.Res;
import com.tomato.http.Router;
import com.tomato.http.Server;
import com.tomato.order.Idempotency;
import com.tomato.order.OrderService;
import com.tomato.payment.MockPaymentProvider;
import com.tomato.payment.PaymentService;
import com.tomato.ratelimit.RateLimiter;
import com.tomato.rider.RiderService;
import com.tomato.store.Store;
import com.tomato.store.Persistence;
import com.tomato.support.DelayAnalyzer;
import com.tomato.support.SupportService;
import com.tomato.tracking.Eta;
import com.tomato.tracking.TrackingHub;
import com.tomato.util.Log;

import java.io.IOException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/** Composition root: one deployable, clear modules (auth, order, dispatch, rider, tracking, payment, support, docs). */
public final class App {
    public final Config cfg;
    public final Store store = new Store();
    public final RiderLocationIndex index = new RiderLocationIndex();
    public final Idempotency idempotency = new Idempotency();
    public final AuthService auth;
    public final Eta eta;
    public final TrackingHub hub;
    public final DispatchService dispatch;
    public final OrderService orders;
    public final RiderService riders;
    public final PaymentService payments;
    public final MockPaymentProvider psp;
    public final DelayAnalyzer analyzer;
    public final SupportService support;
    public final RateLimiter limiter;
    public final Router router = new Router();
    private final Server server;
    private final Persistence persistence;
    private final ScheduledExecutorService maintenance = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "maintenance"); t.setDaemon(true); return t;
    });

    public App(Config cfg) {
        this.cfg = cfg;
        this.persistence = cfg.dataFile == null || cfg.dataFile.isBlank() ? null : new Persistence(cfg.dataFile, store, idempotency);
        if (persistence != null) persistence.load();
        this.auth = new AuthService(store, cfg);
        this.eta = new Eta(store, cfg);
        this.hub = new TrackingHub(store, eta);
        this.dispatch = new DispatchService(store, cfg, index, hub);
        this.orders = new OrderService(store, cfg, dispatch, hub, eta);
        this.riders = new RiderService(store, cfg, index, dispatch, hub);
        this.payments = new PaymentService(cfg, orders);
        this.psp = new MockPaymentProvider(cfg, payments);
        this.analyzer = new DelayAnalyzer(store, cfg, eta);
        this.support = new SupportService(cfg, store, orders, eta, analyzer);
        this.limiter = new RateLimiter(cfg);

        AuthRoutes.register(router, this);
        OrderRoutes.register(router, this);
        RiderRoutes.register(router, this);
        MiscRoutes.register(router, this);
        router.get("/openapi.json", null, req -> Res.ok(OpenApi.spec(router))).exempt().tag("Docs").summary("OpenAPI 3 document");
        router.get("/docs", null, req -> Res.html(OpenApi.page(router))).exempt().tag("Docs").summary("Interactive API docs");
        router.get("/", null, req -> Res.html("<h1>Tomato Live</h1><p>API docs: <a href='/docs'>/docs</a></p>")).exempt().tag("Docs").summary("Landing");

        this.server = new Server(cfg, router, auth::authenticate, limiter);
        if (persistence != null) persistence.start();
    }

    /** @return the bound port (useful when cfg.port == 0). */
    public int start() throws IOException {
        auth.seedAdmin();
        dispatch.start();
        for (var o : store.orders.values()) if (o.status == com.tomato.domain.OrderStatus.READY && o.riderId == null)
            dispatch.onOrderReady(o);
        long offlineSweepMs = Math.max(500, Math.min(2000, cfg.riderOfflineAfterSec * 250L));
        maintenance.scheduleWithFixedDelay(guard(riders::sweepOffline), offlineSweepMs, offlineSweepMs, TimeUnit.MILLISECONDS);
        maintenance.scheduleWithFixedDelay(guard(() -> {
            long retention = cfg.retentionHours * 3_600_000L;
            limiter.sweep();
            idempotency.sweep(24L * 3_600_000L);
            payments.sweep(7L * 24 * 3_600_000L);
            orders.sweep(retention);
            dispatch.sweepOffers(retention);
        }), 60, 60, TimeUnit.SECONDS);
        int port = server.start();
        Log.info("Tomato Live listening on :" + port + " (docs at /docs, eval hooks " + (cfg.evalHooks ? "ENABLED" : "disabled") + ")");
        return port;
    }

    public void stop() {
        server.stop();
        dispatch.stop();
        maintenance.shutdownNow();
        if (persistence != null) persistence.stop();
    }

    private static Runnable guard(Runnable r) {
        return () -> { try { r.run(); } catch (Throwable t) { Log.error("maintenance task failed", t); } };
    }
}
