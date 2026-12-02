// SPDX-FileCopyrightText: 2020 Crawler-commons
// SPDX-License-Identifier: Apache-2.0

package crawlercommons.urlfrontier.service;

import io.grpc.stub.StreamObserver;

/**
 * A {@link StreamObserver} which provides synchronous access to an underlying {@link
 * StreamObserver}.
 *
 * <p>Exactly one terminal event is forwarded; later data and queue tokens are ignored.
 *
 * <p>The underlying {@link StreamObserver} must not be used by any other clients.
 */
public class SynchronizedStreamObserver<V> implements StreamObserver<V> {
    private final StreamObserver<V> underlying;

    private int tokens;
    private boolean terminated;

    SynchronizedStreamObserver(StreamObserver<V> underlying, int startTokens) {
        this.underlying = underlying;
        this.tokens = startTokens;
    }

    /**
     * Create a new {@link SynchronizedStreamObserver} which will delegate all calls to the
     * underlying {@link StreamObserver}, synchronizing access to that observer.
     */
    public static <V> StreamObserver<V> wrapping(StreamObserver<V> underlying, int startTokens) {
        return new SynchronizedStreamObserver<>(underlying, startTokens);
    }

    public synchronized boolean tryTakingToken() {
        if (terminated) return false;
        if (tokens < 0) return true;
        if (tokens == 0) return false;
        tokens--;
        return true;
    }

    @Override
    public synchronized void onNext(V value) {
        if (!terminated) underlying.onNext(value);
    }

    @Override
    public synchronized void onError(Throwable error) {
        if (terminated) return;
        terminated = true;
        underlying.onError(error);
    }

    @Override
    public synchronized void onCompleted() {
        if (terminated) return;
        terminated = true;
        underlying.onCompleted();
    }
}
