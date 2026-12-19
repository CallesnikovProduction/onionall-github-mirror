// SPDX-License-Identifier: Apache-2.0
package crawlercommons.urlfrontier.service.rocksdb;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.rocksdb.ColumnFamilyDescriptor;
import org.rocksdb.ColumnFamilyHandle;
import org.rocksdb.ColumnFamilyOptions;
import org.rocksdb.DBOptions;
import org.rocksdb.RocksDB;

/** <b>Проверяет освобождение базы при отказе после открытия, но до возврата службы.</b> */
public final class FrontierConstructionRegression {
    private FrontierConstructionRegression() {}

    /** <b>Проверяет отказ по версии схемы и повторное открытие того же локального каталога.</b> */
    public static void main(String[] args) throws Exception {
        Path db = Files.createDirectories(Path.of(args[0])).resolve("db");
        try (RocksDBService initial = AdmissionConformance.service(db)) {
            // Create the regular schema first.
        }
        writeVersion(db, (byte) 2);
        try (RocksDBService unexpected = new RocksDBService(Map.of(
                "rocksdb.path", db.toString(), "rocksdb.stats", "true"), "localhost", 7071)) {
            throw new AssertionError("an unsupported schema was accepted");
        } catch (IllegalStateException failure) {
            AdmissionConformance.check("Unsupported admission schema".equals(failure.getMessage()),
                    "cleanup replaced the schema failure");
        }
        writeVersion(db, (byte) 1);
        try (RocksDBService reopened = AdmissionConformance.service(db)) {
            // A fresh instance must not see the failed constructor holding the DB lock.
        }
        System.out.println("FRONTIER_CONSTRUCTION_REGRESSION_PASS");
    }

    private static void writeVersion(Path dir, byte version) throws Exception {
        var handles = new ArrayList<ColumnFamilyHandle>();
        try (var cf = new ColumnFamilyOptions(); var options = new DBOptions()) {
            var names = List.of(RocksDB.DEFAULT_COLUMN_FAMILY, "queues".getBytes(StandardCharsets.UTF_8),
                    "queueInfos".getBytes(StandardCharsets.UTF_8),
                    "onionallAdmissionV1".getBytes(StandardCharsets.UTF_8));
            var descriptors = new ArrayList<ColumnFamilyDescriptor>();
            for (byte[] name : names) descriptors.add(new ColumnFamilyDescriptor(name, cf));
            try (var db = RocksDB.open(options, dir.toString(), descriptors, handles)) {
                try {
                    db.put(handles.get(3), AdmissionLedger.key("schema"), new byte[]{version});
                } finally {
                    handles.forEach(ColumnFamilyHandle::close);
                }
            }
        }
    }
}
