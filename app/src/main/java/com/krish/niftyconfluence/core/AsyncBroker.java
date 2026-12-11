package com.krish.niftyconfluence.core;

import java.io.IOException;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;

/**
 * Runs a slow broker (Dhan over the internet) on its own worker thread, so the engine thread
 * never waits on the network. Without this, one slow order call (up to 8 s) froze the engine
 * and no stop was checked meanwhile.
 *
 * submit() and cancel() return at once; the real call runs in the background. status()
 * returns the latest known answer at once and asks Dhan again in the background (at most once
 * a second per order). The engine already polls every second, so it picks the answer up on its
 * next step. When a submit's outcome is unknown (timeout), NOT_FOUND is held back for 30 s in
 * case the order is still on its way, exactly like the order runner did before.
 */
public final class AsyncBroker implements Broker {
    public interface Clock { long now(); }

    private static final class Entry {
        volatile OrderUpdate last;
        volatile boolean sending = true, unknown, refreshing;
        volatile long sentAt, lastAsk;
        volatile String error;
    }

    private final Broker inner;
    private final Executor worker;
    private final Clock clock;
    private final Map<String, Entry> orders = new ConcurrentHashMap<>();

    public AsyncBroker(Broker inner, Executor worker, Clock clock) {
        this.inner = inner;
        this.worker = worker;
        this.clock = clock;
    }

    @Override public OrderUpdate submit(OrderRequest r) {
        Entry e = new Entry();
        e.sentAt = clock.now();
        e.lastAsk = e.sentAt;
        e.last = new OrderUpdate("", Status.PENDING, 0, 0, "sending to the broker");
        orders.put(r.correlationId, e);
        worker.execute(() -> {
            try {
                e.last = inner.submit(r);
            } catch (IOException | RuntimeException x) {
                e.unknown = true;
                e.last = new OrderUpdate("", Status.PENDING, 0, 0, "outcome unknown (" + x.getMessage() + ") — checking");
            } finally {
                e.lastAsk = clock.now();
                e.sending = false;
            }
        });
        return e.last;
    }

    @Override public OrderUpdate status(String correlationId) throws IOException {
        Entry e = orders.get(correlationId);
        if (e == null) {
            // Not sent through this broker (e.g. after a reconnect): look it up in the background.
            e = new Entry();
            e.sending = false;
            e.unknown = true;
            e.sentAt = clock.now();
            e.last = new OrderUpdate("", Status.PENDING, 0, 0, "checking");
            Entry had = orders.putIfAbsent(correlationId, e);
            if (had != null) e = had;
            else ask(correlationId, e);
            return e.last;
        }
        String err = e.error;
        if (err != null) { e.error = null; throw new IOException(err); }
        if (e.sending || e.last.isFinal()) return e.last;
        if (!e.refreshing && clock.now() - e.lastAsk >= 1_000) ask(correlationId, e);
        return e.last;
    }

    private void ask(String correlationId, Entry e) {
        e.refreshing = true;
        e.lastAsk = clock.now();
        worker.execute(() -> {
            try {
                OrderUpdate u = inner.status(correlationId);
                boolean waitMore = u.status == Status.NOT_FOUND && e.unknown && clock.now() - e.sentAt < 30_000;
                if (!waitMore) e.last = u;
                if (u.status != Status.NOT_FOUND) e.unknown = false;
            } catch (IOException | RuntimeException x) {
                e.error = x.getMessage() == null ? x.toString() : x.getMessage();
            } finally {
                e.lastAsk = clock.now();
                e.refreshing = false;
            }
        });
    }

    @Override public void cancel(String orderId) {
        for (Entry e : orders.values())
            if (e.last != null && orderId.equals(e.last.orderId)) e.lastAsk = 0;   // ask again soon after the cancel
        worker.execute(() -> {
            try { inner.cancel(orderId); } catch (IOException | RuntimeException ignored) {
                // the order runner sees the order still working and reports it if it stays stuck
            }
        });
    }

    @Override public boolean isLive() { return inner.isLive(); }

    /** Orders whose answer is still being fetched (for tests and the status screen). */
    public int inFlight() {
        int n = 0;
        for (Entry e : orders.values()) if (e.sending || e.refreshing) n++;
        return n;
    }
}
