// SPDX-License-Identifier: Apache-2.0
package crawlercommons.urlfrontier.service.memory;

import crawlercommons.urlfrontier.Urlfrontier.*;
import crawlercommons.urlfrontier.service.QueueWithinCrawl;
import java.time.Instant;

/** Characterizes discovery/status conversion without starting a scheduler or network request.
 * @author Стефан Колесников
 * @author GPT-6.1 Sol
 */
public final class MemoryConversionConformance {
    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    public static void main(String[] args) throws Exception {
        check(java.io.ObjectStreamClass.lookup(InternalURL.class).getSerialVersionUID()
                == -5236652182334996991L, "upstream serialization identity");
        URLInfo info = URLInfo.newBuilder().setUrl("http://example.org/a")
                .setKey("queue").setCrawlID("crawl").putMetadata("source", StringList.newBuilder().addValues("test").build()).build();
        long before = Instant.now().getEpochSecond();
        InternalURL.Parsed discovered = InternalURL.from(URLItem.newBuilder()
                .setDiscovered(DiscoveredURLItem.newBuilder().setInfo(info)).build());
        InternalURL fresh = discovered.url;
        check(discovered.key.equals("queue") && discovered.discovered, "discovery identity");
        check(fresh.nextFetchDate >= before && fresh.nextFetchDate <= Instant.now().getEpochSecond(), "discovery time");
        check(fresh.leaseExpiresAt() == -1, "initial lease");
        for (long due : new long[] {0, 123456789}) {
            InternalURL.Parsed known = InternalURL.from(URLItem.newBuilder()
                    .setKnown(KnownURLItem.newBuilder().setInfo(info).setRefetchableFromDate(due)).build());
            InternalURL item = known.url;
            check(known.key.equals("queue") && !known.discovered, "known identity");
            check(item.nextFetchDate == due, "known refetch/completion time");
            var bytes = new java.io.ByteArrayOutputStream();
            try (var out = new java.io.ObjectOutputStream(bytes)) { out.writeObject(item); }
            try (var in = new java.io.ObjectInputStream(new java.io.ByteArrayInputStream(bytes.toByteArray()))) {
                InternalURL copy = (InternalURL) in.readObject();
                check(copy.nextFetchDate == due && copy.url.equals(item.url)
                        && copy.crawlID.equals(item.crawlID) && copy.leaseExpiresAt() == item.leaseExpiresAt()
                        && copy.toURLInfo(new QueueWithinCrawl("queue", "crawl")).equals(item.toURLInfo(new QueueWithinCrawl("queue", "crawl"))), "serialization roundtrip");
            }
            check(item.toURLInfo(new QueueWithinCrawl("queue", "crawl")).equals(info), "original bytes");
            URLInfo restored = item.toURLInfo(new QueueWithinCrawl("new-queue", "new-crawl"));
            check(restored.getKey().equals("new-queue") && restored.getCrawlID().equals("new-crawl"), "queue identity");
            check(restored.getUrl().equals(info.getUrl()) && restored.getMetadataMap().equals(info.getMetadataMap()), "metadata roundtrip");
        }
        check(InternalURL.from(URLItem.newBuilder().setDiscovered(DiscoveredURLItem.newBuilder()
                .setInfo(info.toBuilder().clearKey())).build()).key.equals(""), "empty key retained for service fallback");
        System.out.println("MEMORY_CONVERSION_PASS discovered known completed metadata queue-identity empty-key");
    }
}
