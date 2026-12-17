// SPDX-FileCopyrightText: 2020 Crawler-commons
// SPDX-License-Identifier: Apache-2.0

package crawlercommons.urlfrontier.service.rocksdb;

import crawlercommons.urlfrontier.Urlfrontier.AckMessage.Status;
import crawlercommons.urlfrontier.Urlfrontier.ListUrlParams;
import crawlercommons.urlfrontier.Urlfrontier.URLInfo;
import crawlercommons.urlfrontier.Urlfrontier.URLItem;
import crawlercommons.urlfrontier.Urlfrontier.URLStatusRequest;
import crawlercommons.urlfrontier.service.QueueInterface;
import crawlercommons.urlfrontier.service.QueueWithinCrawl;
import crawlercommons.urlfrontier.service.SynchronizedStreamObserver;
import crawlercommons.urlfrontier.service.cluster.DistributedFrontierService;
import io.grpc.stub.StreamObserver;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;

/**
 * <b>Разделение очередей по узлам.</b>
 *
 * <p>Started with a pre-set and definitive list of nodes, forwards incoming data to each node based on
 * a hash of the queue
 * Делегирует операции своему экземпляру хранилища; не доказывает согласие других узлов.
 *
 * @author Stephan Kolesnikov
 * @author GPT-6.3 Astra
 */
public class ShardedRocksDBService extends DistributedFrontierService {

    /**
     * <b>Локальный экземпляр службы.</b>
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    private final RocksDBService instance;

    /**
     * <b>Создание экземпляра ShardedRocksDBService.</b>
     *
     * @param configuration параметры компонента
     * @param host имя узла
     * @param port номер порта
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    public ShardedRocksDBService(final Map<String, String> configuration, String host, int port) {
        super(host, port);

        instance = new RocksDBService(configuration, host, port);
        // take coordinates of the nodes + able to identify itself in the list
        final String snodes = configuration.get("nodes");
        if (snodes == null) {
            throw new RuntimeException(
                    "ShardedRocksDBService requires configuration 'nodes' to be set");
        }
        // comma separated
        final List<String> lnodes = new ArrayList<>();
        for (String n : snodes.split(",")) {
            lnodes.add(n.trim());
        }
        if (lnodes.size() > 1) {
            clusterMode = true;
        }
        setNodes(lnodes);
    }

    /**
     * <b>Удаление очереди текущего узла.</b>
     *
     * @param qc состояние очереди
     * @return число удалённых локальных записей
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    @Override
    protected int deleteLocalQueue(QueueWithinCrawl qc) {
        return instance.deleteLocalQueue(qc);
    }

    /**
     * <b>Удаление локальной части задания.</b>
     *
     * @param crawlID идентификатор задания
     * @return результат удаления локальных очередей задания
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    @Override
    protected long deleteLocalCrawl(String crawlID) {
        return instance.deleteLocalCrawl(crawlID);
    }

    /**
     * <b>Передача доступных записей одной очереди.</b>
     *
     * @param queue очередь
     * @param key ключ записи
     * @param maxURLsPerQueue предел выдачи на очередь
     * @param secsUntilRequestable интервал в секундах
     * @param now момент наблюдения
     * @param responseObserver получатель ответа RPC
     * @return число переданных записей
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    @Override
    protected int sendURLsForQueue(
            QueueInterface queue,
            QueueWithinCrawl key,
            int maxURLsPerQueue,
            int secsUntilRequestable,
            long now,
            SynchronizedStreamObserver<URLInfo> responseObserver) {
        return instance.sendURLsForQueue(
                queue, key, maxURLsPerQueue, secsUntilRequestable, now, responseObserver);
    }

    /**
     * <b>Освобождение принадлежащих экземпляру ресурсов.</b>
     *
     * @throws IOException при ошибке ввода-вывода или проверки данных
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    @Override
    public void close() throws IOException {
        super.close();
        instance.close();
    }

    /**
     * <b>Обработка одной входящей записи.</b>
     *
     * @param item обрабатываемая запись
     * @return статус обработки входящей записи
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    @Override
    protected Status putURLItem(URLItem item) {
        return instance.putURLItem(item);
    }

    /**
     * <b>Доступ к реестру очередей.</b>
     *
     * @return доступ к реестру очередей
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    @Override
    public Map<QueueWithinCrawl, QueueInterface> getQueues() {
        return instance.getQueues();
    }

    /**
     * <b>Сведения о состоянии одного адреса.</b>
     *
     * @param request входящий запрос
     * @param responseObserver получатель ответа RPC
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    @Override
    // TODO Implementation of getURLStatus for ShardedRocksDB
    public void getURLStatus(URLStatusRequest request, StreamObserver<URLItem> responseObserver) {
        responseObserver.onError(io.grpc.Status.UNIMPLEMENTED.asException());
    }

    /**
     * <b>Выборка адресов с ограничениями запроса.</b>
     *
     * @param request входящий запрос
     * @param responseObserver получатель ответа RPC
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    @Override
    // TODO Implementation of listURLs for ShardedRocksDB
    public void listURLs(ListUrlParams request, StreamObserver<URLItem> responseObserver) {
        responseObserver.onError(io.grpc.Status.UNIMPLEMENTED.asException());
    }

    /**
     * <b>Итератор по выбранному диапазону адресов.</b>
     *
     * @param qentry запись реестра очередей
     * @param start начало диапазона
     * @param max верхняя граница
     * @return итератор указанного диапазона
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    @Override
    // TODO Implementation of urlIterator for ShardedRocksDB
    protected Iterator<URLItem> urlIterator(
            Entry<QueueWithinCrawl, QueueInterface> qentry, long start, long max) {
        throw new UnsupportedOperationException(
                "Feature not implemented for ShardedRocksDB backend");
    }
}
