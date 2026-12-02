// SPDX-License-Identifier: Apache-2.0
package crawlercommons.urlfrontier.service;

/** Preserves upstream queue identity/encoding while enforcing equals(null) for both overloads.
 * @author Стефан Колесников
 * @author GPT-6.1 Sol
 */
public final class QueueIdentityConformance {
    public static void main(String[] args) throws Exception {
        QueueWithinCrawl queue = QueueWithinCrawl.get("queue_with_underscore", "crawl_id");
        if (queue.equals((QueueWithinCrawl)null) || queue.equals((Object)null))
            throw new AssertionError("Null queue compares equal");
        QueueWithinCrawl copy = QueueWithinCrawl.parseAndDeNormalise(queue + "_http://example.org/a_b");
        if (!queue.equals(copy) || queue.hashCode() != copy.hashCode() || queue.compareTo(copy) != 0)
            throw new AssertionError("Queue identity/legacy encoding changed");
        try (var service = new crawlercommons.urlfrontier.service.memory.MemoryFrontierService("localhost",7071)) {
            var observed = new java.util.concurrent.atomic.AtomicReference<crawlercommons.urlfrontier.Urlfrontier.StringList>();
            io.grpc.stub.StreamObserver<crawlercommons.urlfrontier.Urlfrontier.StringList> observer = new io.grpc.stub.StreamObserver<>() {
                public void onNext(crawlercommons.urlfrontier.Urlfrontier.StringList value) { observed.set(value); }
                public void onError(Throwable failure) { throw new AssertionError(failure); }
                public void onCompleted() { }
            };
            service.listNodes(crawlercommons.urlfrontier.Urlfrontier.Empty.getDefaultInstance(),observer);
            if (!observed.get().getValuesList().equals(java.util.List.of("localhost:7071")))
                throw new AssertionError("Single-node registry missing");
            var input = new java.util.ArrayList<>(java.util.List.of("b:7071","a:7071"));
            service.setNodes(input);input.clear();
            service.listNodes(crawlercommons.urlfrontier.Urlfrontier.Empty.getDefaultInstance(),observer);
            if (!observed.get().getValuesList().equals(java.util.List.of("a:7071","b:7071")))
                throw new AssertionError("Caller mutated published node snapshot");
        }
        System.out.println("QUEUE_IDENTITY_PASS null-overloads persisted-encoding equality hash ordering");
    }
}
