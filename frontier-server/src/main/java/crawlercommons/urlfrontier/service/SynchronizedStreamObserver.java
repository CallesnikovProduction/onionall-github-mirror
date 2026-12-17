// SPDX-FileCopyrightText: 2020 Crawler-commons
// SPDX-License-Identifier: Apache-2.0

package crawlercommons.urlfrontier.service;

import io.grpc.Context;
import io.grpc.stub.ServerCallStreamObserver;
import io.grpc.stub.StreamObserver;

/**
 * A {@link StreamObserver} which provides synchronous access to an underlying {@link
 * StreamObserver}.
 *
 * <p>The underlying {@link StreamObserver} must not be used by any other clients.
 */
public class SynchronizedStreamObserver<V> implements StreamObserver<V> {
    private final StreamObserver<V> underlying;

    private int tokens;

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

    /** Проверка транспорта может вызвать внешнюю реализацию; вызывать вне блокировок очереди. */
    boolean isCancelled() {
        return Context.current().isCancelled()
                || (underlying instanceof ServerCallStreamObserver
                        && ((ServerCallStreamObserver<?>) underlying).isCancelled());
    }

    /** При противодавлении не резервируем следующую запись: её заберёт новый запрос. */
    public boolean canDeliver() {
        if (isCancelled()) return false;
        if (!(underlying instanceof ServerCallStreamObserver)) return true;
        return ((ServerCallStreamObserver<?>) underlying).isReady() && !isCancelled();
    }

    public boolean tryTakingToken() {
        synchronized (this) {
            // deactivated
            if (tokens < 0) {
                return true;
            } else if (tokens > 0) {
                tokens--;
                return true;
            }
            return false;
        }
    }

    @Override
    public void onNext(V value) {
        synchronized (this) {
            underlying.onNext(value);
        }
    }

    @Override
    public synchronized void onError(Throwable t) {
        synchronized (this) {
            underlying.onError(t);
        }
    }

    @Override
    public synchronized void onCompleted() {
        synchronized (this) {
            underlying.onCompleted();
        }
    }
}
