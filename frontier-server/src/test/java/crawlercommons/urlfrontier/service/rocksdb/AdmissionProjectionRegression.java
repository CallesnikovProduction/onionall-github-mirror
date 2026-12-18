// SPDX-License-Identifier: Apache-2.0
package crawlercommons.urlfrontier.service.rocksdb;

import com.google.gson.JsonObject;
import java.nio.file.Files;
import java.nio.file.Path;

/** Exercises the local post-commit/pre-publication boundary and normal reopen. */
public final class AdmissionProjectionRegression {
    private AdmissionProjectionRegression() {}

    /** Runs against a fresh database inside the supplied disposable directory. */
    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory(Files.createDirectories(Path.of(args[0])), "projection-regression-");
        String id = "projection-regression";
        AdmissionConformance.base = "http://" + AdmissionConformance.host();
        JsonObject seed = AdmissionConformance.reserve(id, "/seed", "", 0);
        JsonObject child = AdmissionConformance.reserve(id, "/child", "/seed", 1);
        RuntimeException fault = new IllegalStateException("synthetic projection interruption");

        try (RocksDBService service = AdmissionConformance.service(root.resolve("db"))) {
            service.admissionCommand(AdmissionConformance.open(id, 2, 1));
            AdmissionConformance.check("RESERVED".equals(AdmissionConformance.result(
                    service.admissionCommand(seed))), "setup seed reservation");
            service.admission.afterCommit = () -> { throw fault; };
            try {
                service.admissionCommand(child);
                throw new AssertionError("post-commit fault not surfaced");
            } catch (RuntimeException failure) {
                AdmissionConformance.check(failure == fault, "unexpected reservation failure");
            }
            AdmissionConformance.check(AdmissionConformance.dequeue(service, id).isEmpty(),
                    "must not issue from stale live projection");
            try {
                service.admissionCommand(child);
                throw new AssertionError("stale live instance accepted replay");
            } catch (IllegalStateException expected) {
                // Reopen before making new admission decisions.
            }
        }

        String reservationId = null;
        for (int reopen = 0; reopen < 2; reopen++) {
            try (RocksDBService service = AdmissionConformance.service(root.resolve("db"))) {
                AdmissionConformance.noMutation(service, id, 2);
                JsonObject replay = service.admissionCommand(child);
                AdmissionConformance.check("ALREADY_RESERVED".equals(AdmissionConformance.result(replay)),
                        "durable reservation was treated as rolled back");
                String currentIdentity = replay.get("reservation_id").getAsString();
                if (reservationId == null) reservationId = currentIdentity;
                AdmissionConformance.check(reservationId.equals(currentIdentity), "reservation identity changed");
                AdmissionConformance.noMutation(service, id, 2);
                AdmissionConformance.check(AdmissionConformance.dequeue(service, id).size() == 2,
                        "reopen did not recover exactly two queued reservations");
            }
        }
        System.out.println("ADMISSION_PROJECTION_REGRESSION_PASS");
    }
}
