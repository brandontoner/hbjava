package com.brandontoner.hbjava;

import java.io.Closeable;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * A thread-safe, access-order LRU cache of {@link Closeable} resources with lease-based eviction.
 *
 * <p>A plain {@code LinkedHashMap} LRU that closes its eldest entry on overflow has a race under
 * concurrent use: thread A can be handed a resource (say, a {@link java.nio.channels.FileChannel})
 * and be mid-read when thread B's insert evicts - and closes - that same resource, so A's read
 * fails with {@link java.nio.channels.ClosedChannelException}. This cache removes that race by
 * <em>leasing</em>: a resource obtained from {@link #lease} is pinned (reference counted) and is
 * never evicted - and so never closed - while at least one lease on it is open. Eviction only
 * reclaims entries whose lease count has drained back to zero; if every entry is pinned the cache
 * temporarily runs over capacity rather than close a resource that is still in use.
 *
 * <p>Every method synchronizes on the cache instance, so the bookkeeping (open, lease, release,
 * evict, close) is atomic against the other threads. Opening a resource runs under that same lock;
 * a resource is opened at most once (afterwards it is cached), so in steady state the lock is only
 * held for a map lookup and a counter bump.
 *
 * <p>Typical use is try-with-resources, which makes the release automatic and exception-safe:
 * <pre>{@code
 * try (LeaseCache<Integer, Bucket>.Lease lease = cache.lease(bucketId)) {
 *     Bucket b = lease.value();   // pinned: safe to read until this lease closes
 *     ...
 * }
 * }</pre>
 *
 * @param <K> cache key type
 * @param <V> cached resource type; must be closable so eviction can release it
 */
final class LeaseCache<K, V extends Closeable> implements Closeable {

    /** Creates the resource for a key that is not yet cached. Runs under the cache lock. */
    @FunctionalInterface
    interface Opener<K, V> {
        V open(K key) throws IOException;
    }

    private static final class Slot<V> {
        final V value;
        int leases; // number of open leases; >0 pins the value against eviction

        Slot(V value) {
            this.value = value;
        }
    }

    private final int capacity;
    private final Opener<K, V> opener;
    // access-order: get() and lease() move the entry to the (newest) tail, so iteration runs
    // eldest-first, which is exactly the eviction order we want.
    private final LinkedHashMap<K, Slot<V>> map = new LinkedHashMap<>(16, 0.75f, true);

    LeaseCache(int capacity, Opener<K, V> opener) {
        this.capacity = capacity;
        this.opener = opener;
    }

    /**
     * Lease the resource for {@code key}, opening it via the opener if it is not cached. The
     * returned lease pins the resource so that eviction cannot close it underneath the borrower.
     * The caller must close the lease (try-with-resources) to release the pin; doing so may make
     * the resource eligible for eviction.
     *
     * @throws IOException if opening a not-yet-cached resource fails
     */
    Lease lease(K key) throws IOException {
        synchronized (this) {
            Slot<V> slot = map.get(key);
            if (slot == null) {
                slot = new Slot<>(opener.open(key));
                map.put(key, slot);
            }
            slot.leases++;
            evictIfNeeded();
            return new Lease(slot);
        }
    }

    private void release(Slot<V> slot) {
        synchronized (this) {
            slot.leases--;
            evictIfNeeded(); // a drain may free an entry that overflow was holding
        }
    }

    /**
     * Evict least-recently-used entries that have no open leases until the cache is back within
     * capacity. The caller must hold the lock. Entries that are still leased are skipped - the
     * cache is allowed to run over capacity rather than close a resource in use.
     */
    private void evictIfNeeded() {
        while (map.size() > capacity) {
            K victimKey = null;
            for (Map.Entry<K, Slot<V>> e : map.entrySet()) { // access order: eldest first
                if (e.getValue().leases == 0) {
                    victimKey = e.getKey();
                    break;
                }
            }
            if (victimKey == null) {
                return; // every remaining entry is leased; stop and overflow
            }
            Slot<V> victim = map.remove(victimKey);
            try {
                victim.value.close();
            } catch (IOException ignored) {
                // best effort; the handle will be reclaimed by the OS
            }
        }
    }

    /** Closes every cached resource, leased or not. */
    @Override
    public void close() throws IOException {
        synchronized (this) {
            IOException first = null;
            for (Slot<V> slot : map.values()) {
                try {
                    slot.value.close();
                } catch (IOException e) {
                    if (first == null) {
                        first = e;
                    }
                }
            }
            map.clear();
            if (first != null) {
                throw first;
            }
        }
    }

    /**
     * A pin on one cached resource. Closing it releases the pin, which may make the resource
     * eligible for eviction. Idempotent: closing twice releases once.
     */
    final class Lease implements AutoCloseable {
        private final Slot<V> slot;
        private boolean closed;

        private Lease(Slot<V> slot) {
            this.slot = slot;
        }

        /** The leased resource. Valid until this lease is closed. */
        V value() {
            return slot.value;
        }

        @Override
        public void close() {
            if (!closed) {
                closed = true;
                release(slot);
            }
        }
    }
}