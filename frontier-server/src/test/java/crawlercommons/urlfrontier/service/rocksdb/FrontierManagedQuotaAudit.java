package crawlercommons.urlfrontier.service.rocksdb;
import com.google.gson.JsonObject;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;

public final class FrontierManagedQuotaAudit {
    private static final String ID="ordinary-quota-audit";
    private static void require(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
    public static void main(String[] args) throws Exception {
        Path root=Files.createTempDirectory(Path.of(args[0]),"quota-clean-");
        Path database=root.resolve("db");
        AdmissionConformance.base="http://"+AdmissionConformance.host();
        Map<String,String> accepted=new HashMap<>();
        try(RocksDBService s=AdmissionConformance.service(database)) {
            s.admissionCommand(AdmissionConformance.open(ID,10,1));
            JsonObject seed=s.admissionCommand(AdmissionConformance.reserve(ID,"/seed","",0));
            require("RESERVED".equals(AdmissionConformance.result(seed)),"seed");
            accepted.put("/seed",seed.get("reservation_id").getAsString());
            CountDownLatch start=new CountDownLatch(1);
            ExecutorService pool=Executors.newFixedThreadPool(8);
            List<Future<JsonObject>> outputs=new ArrayList<>();
            try {
                for(int i=0;i<64;i++) {
                    int n=i%16;
                    outputs.add(pool.submit(()->{
                        require(start.await(5,TimeUnit.SECONDS),"start");
                        return s.admissionCommand(AdmissionConformance.reserve(ID,"/entry"+n,"/seed",1));
                    }));
                }
                start.countDown();
                int created=0,replay=0,remaining=0;
                for(int i=0;i<outputs.size();i++) {
                    JsonObject reply=outputs.get(i).get(5,TimeUnit.SECONDS);
                    String outcome=AdmissionConformance.result(reply);
                    if ("LIMIT_REJECTED".equals(outcome)) {remaining++; continue;}
                    if ("RESERVED".equals(outcome)) {created++;}
                    else if ("ALREADY_RESERVED".equals(outcome)) {replay++;}
                    else throw new AssertionError("Unexpected ordinary outcome "+outcome);
                    String url="/entry"+(i%16);
                    String id=reply.get("reservation_id").getAsString();
                    String previous=accepted.putIfAbsent(url,id);
                    require(previous==null||previous.equals(id),"Identity changed on replay");
                }
                require(created==9&&replay==27&&remaining==28&&accepted.size()==10,"bounded quota");
                AdmissionConformance.noMutation(s,ID,10);
                System.out.println("COUNTS ordinary64 new="+created+" replay="+replay+" limit="+remaining+" total="+accepted.size());
            } finally {
                pool.shutdownNow();
                require(pool.awaitTermination(5,TimeUnit.SECONDS),"fixture threads");
            }
        }
        for(int n=0;n<2;n++) {
            try(RocksDBService s=AdmissionConformance.service(database)) {
                AdmissionConformance.noMutation(s,ID,10);
                for(Map.Entry<String,String> e:accepted.entrySet()) {
                    String path=e.getKey();
                    JsonObject r=s.admissionCommand(AdmissionConformance.reserve(ID,path,path.equals("/seed")?"":"/seed",path.equals("/seed")?0:1));
                    require("ALREADY_RESERVED".equals(AdmissionConformance.result(r))&&e.getValue().equals(r.get("reservation_id").getAsString()),"clean restart stable ID");
                }
                require(AdmissionConformance.dequeue(s,ID).size()==10,"clean restart scheduled rows");
            }
        }
        System.out.println("FRONTIER_ORDINARY_QUOTA_PASS 64 admitted/replayed/rejected stable IDs two clean reopen/schedule checks");
    }
}
