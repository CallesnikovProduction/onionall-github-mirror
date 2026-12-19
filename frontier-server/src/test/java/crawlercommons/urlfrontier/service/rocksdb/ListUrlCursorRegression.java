// SPDX-License-Identifier: Apache-2.0
package crawlercommons.urlfrontier.service.rocksdb;

import crawlercommons.urlfrontier.Urlfrontier.ListUrlParams;
import crawlercommons.urlfrontier.Urlfrontier.URLItem;
import crawlercommons.urlfrontier.service.QueueInterface;
import crawlercommons.urlfrontier.service.QueueWithinCrawl;
import io.grpc.stub.StreamObserver;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** <b>Проверяет конец диапазона и владение курсором в локальной RocksDB.</b> */
public final class ListUrlCursorRegression {
    private ListUrlCursorRegression() {}

    /** <b>Выполняет проверки без открытия сетевого порта.</b> */
    public static void main(String[] args) throws Exception {
        Path path = Files.createDirectories(Path.of(args[0])).resolve("db");
        String id = "list-cursor";
        AdmissionConformance.base = "http://" + AdmissionConformance.host();
        try (TrackingService service = new TrackingService(path)) {
            service.admissionCommand(AdmissionConformance.open(id, 2, 1));
            reserve(service, id, "/seed", "", 0);

            var all = ListUrlParams.newBuilder().setCrawlID(id).setSize(10).build();
            var observer = new Collector();
            service.listURLs(all, observer);
            AdmissionConformance.check(observer.complete && observer.urls.equals(
                    List.of(AdmissionConformance.base + "/seed")), "singleton EOF lost an item");
            AdmissionConformance.check(service.closed == 1, "EOF left the cursor open");

            reserve(service, id, "/child", "/seed", 1);
            observer = new Collector();
            service.listURLs(all.toBuilder().setSize(1).build(), observer);
            AdmissionConformance.check(observer.complete && observer.urls.size() == 1, "limit ignored");
            AdmissionConformance.check(service.closed == 2, "limit left the cursor open");

            RuntimeException expected = new IllegalStateException("local observer failure");
            try {
                service.listURLs(all, new Collector() {
                    @Override public void onNext(URLItem item) { throw expected; }
                });
                throw new AssertionError("observer failure was not propagated");
            } catch (RuntimeException failure) {
                AdmissionConformance.check(failure == expected, "observer failure was replaced");
            }
            AdmissionConformance.check(service.closed == 3, "observer failure left the cursor open");
        }
        System.out.println("LIST_URL_CURSOR_REGRESSION_PASS");
    }

    private static void reserve(TrackingService service, String id, String path, String source, int depth) {
        AdmissionConformance.check("RESERVED".equals(AdmissionConformance.result(
                service.admissionCommand(AdmissionConformance.reserve(id, path, source, depth)))),
                "fixture reservation failed");
    }

    private static class Collector implements StreamObserver<URLItem> {
        final List<String> urls = new ArrayList<>();
        boolean complete;
        @Override public void onNext(URLItem item) {
            urls.add((item.hasKnown() ? item.getKnown().getInfo() : item.getDiscovered().getInfo()).getUrl());
        }
        @Override public void onError(Throwable error) { throw new AssertionError(error); }
        @Override public void onCompleted() { complete = true; }
    }

    private static final class TrackingService extends RocksDBService {
        int closed;
        TrackingService(Path path) {
            super(Map.of("rocksdb.path", path.toString()), "localhost", 7071);
        }

        @Override public UrlCursor urlIterator(Map.Entry<QueueWithinCrawl, QueueInterface> entry,
                                                long start, long max) {
            UrlCursor cursor = super.urlIterator(entry, start, max);
            return new UrlCursor() {
                @Override public boolean hasNext() { return cursor.hasNext(); }
                @Override public URLItem next() { return cursor.next(); }
                @Override public void close() {
                    cursor.close();
                    closed++;
                }
            };
        }
    }
}
