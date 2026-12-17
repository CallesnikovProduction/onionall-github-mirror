// SPDX-FileCopyrightText: 2020 Crawler-commons
// SPDX-License-Identifier: Apache-2.0

package crawlercommons.urlfrontier.service;

import io.grpc.Context;
import io.grpc.stub.ServerCallStreamObserver;
import io.grpc.stub.StreamObserver;

/**
 * <b>Последовательный доступ к получателю RPC.</b>
 *
 * <p>A {@link StreamObserver} which provides synchronous access to an underlying {@link
 * StreamObserver}.
 *
 * <p>The underlying {@link StreamObserver} must not be used by any other clients.
 * Сериализует вызовы получателя; не делает доставку долговечной.
 *
 * @param <V> параметр типа
 * @author Stephan Kolesnikov
 * @author GPT-6.3 Astra
 */
public class SynchronizedStreamObserver<V> implements StreamObserver<V> {
    /**
     * <b>Вложенный получатель потока.</b>
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    private final StreamObserver<V> underlying;

    /**
     * <b>Доступный бюджет выдачи.</b>
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    private int tokens;

    /**
     * <b>Создание экземпляра SynchronizedStreamObserver.</b>
     *
     * @param underlying вложенный получатель потока
     * @param startTokens начальное число токенов
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    SynchronizedStreamObserver(StreamObserver<V> underlying, int startTokens) {
        this.underlying = underlying;
        this.tokens = startTokens;
    }

    /**
     * <b>Последовательный доступ к получателю потока.</b>
     *
     * <p>Create a new {@link SynchronizedStreamObserver} which will delegate all calls to the
     * underlying {@link StreamObserver}, synchronizing access to that observer.
     *
     * @param <V> параметр типа
     * @param underlying вложенный получатель потока
     * @param startTokens начальное число токенов
     * @return синхронизированный получатель ответов
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    public static <V> StreamObserver<V> wrapping(StreamObserver<V> underlying, int startTokens) {
        return new SynchronizedStreamObserver<>(underlying, startTokens);
    }

    /**
     * <b>Проверка транспорта может вызвать внешнюю реализацию; вызывать вне блокировок очереди.</b>
     *
     * @return true при отмене контекста или самого потока
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    boolean isCancelled() {
        return Context.current().isCancelled()
                || (underlying instanceof ServerCallStreamObserver
                        && ((ServerCallStreamObserver<?>) underlying).isCancelled());
    }

    /**
     * <b>При противодавлении не резервируем следующую запись: её заберёт новый запрос.</b>
     *
     * @return true, если получатель готов и отмена не обнаружена
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    public boolean canDeliver() {
        if (isCancelled()) return false;
        if (!(underlying instanceof ServerCallStreamObserver)) return true;
        return ((ServerCallStreamObserver<?>) underlying).isReady() && !isCancelled();
    }

    /**
     * <b>Списание одного токена при наличии остатка.</b>
     *
     * <p>Отрицательное значение отключает лимит. При нуле новый токен не выдаётся.
     *
     * @return true, если передача разрешена текущим бюджетом
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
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

    /**
     * <b>Обработка очередного элемента потока.</b>
     *
     * <p>Передаёт элемент по текущему потоку; не подменяет терминальный сигнал.
     *
     * @param value передаваемое значение
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    @Override
    public void onNext(V value) {
        synchronized (this) {
            underlying.onNext(value);
        }
    }

    /**
     * <b>Обработка аварийного завершения потока.</b>
     *
     * <p>Сообщает об отказе текущего потока; не означает успешного подтверждения.
     *
     * @param t причина завершения потока
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    @Override
    public synchronized void onError(Throwable t) {
        synchronized (this) {
            underlying.onError(t);
        }
    }

    /**
     * <b>Обработка штатного завершения потока.</b>
     *
     * <p>Отмечает конец потока; не является подтверждением отдельной транзакции.
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    @Override
    public synchronized void onCompleted() {
        synchronized (this) {
            underlying.onCompleted();
        }
    }
}
