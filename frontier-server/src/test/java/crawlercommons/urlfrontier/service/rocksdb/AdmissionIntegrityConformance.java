// SPDX-License-Identifier: Apache-2.0
package crawlercommons.urlfrontier.service.rocksdb;

import com.google.gson.*;
import crawlercommons.urlfrontier.Urlfrontier.*;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.lang.reflect.*;
import java.util.*;
import org.rocksdb.*;

/** Disposable-store postcommit/readback integrity checks; no production stores.
 * @author Стефан Колесников
 * @author GPT-6.1 Sol
 */
public final class AdmissionIntegrityConformance {
    static final String HOST="aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaam2dqd.onion";
    static final String BASE="http://"+HOST;
    static void check(boolean ok,String message){if(!ok)throw new AssertionError(message);}
    static JsonObject command(String action){JsonObject c=new JsonObject();c.addProperty("action",action);c.addProperty("session_id","integrity");return c;}
    static JsonObject open(){JsonObject c=command("open");c.addProperty("origin",BASE);c.addProperty("max_pages",3);c.addProperty("max_depth",2);c.addProperty("approved",true);JsonArray seeds=new JsonArray();seeds.add(BASE+"/seed");c.add("seeds",seeds);return c;}
    static JsonObject reserve(){JsonObject c=command("reserve");c.addProperty("url",BASE+"/seed");c.addProperty("source_url","");c.addProperty("depth",0);return c;}
    static RocksDBService service(Path path){return new RocksDBService(Map.of("rocksdb.path",path.toString()),"localhost",7071);}
    static void checkProjection(RocksDBService s){
        JsonObject counts=s.admissionCommand(command("counts")).getAsJsonObject("counts");
        check(counts.get("reserved").getAsInt()==1 && counts.get("pending").getAsInt()==1,"durable reservation and live projection diverged");
    }
    static void postcommit(Path path)throws Exception {
        try(RocksDBService s=service(path)){
            s.admissionCommand(open());s.admission.afterCommit=()->{throw new IllegalStateException("injected postcommit hook");};
            try{s.admissionCommand(reserve());throw new AssertionError("hook not invoked");}catch(IllegalStateException expected){check(expected.getMessage().contains("injected"),"wrong failure");}
            s.admission.afterCommit=null;
            check(s.admissionCommand(reserve()).get("outcome").getAsString().equals("ALREADY_RESERVED"),"replay changed identity");
            checkProjection(s);check(s.getQueues().values().iterator().next().countActive()==1,"queue counter not published exactly once");
        }
        try(RocksDBService s=service(path)){checkProjection(s);}
    }
    static final class FailingPublication extends RocksDBService {
        boolean fail, partial, repairFail;
        @Override void reconcileAdmissionProjection(String id,String host) {
            if(repairFail)throw new IllegalStateException("injected repair failure");
            super.reconcileAdmissionProjection(id,host);
        }
        FailingPublication(Path path){super(Map.of("rocksdb.path",path.toString()),"localhost",7071);}
        @Override void publishAdmission(URLInfo info) {
            if(partial) super.publishAdmission(info);
            if(fail)throw new IllegalStateException("injected publication failure");
            if(!partial)super.publishAdmission(info);
        }
    }
    static void publication(Path path,boolean partial)throws Exception {
        try(FailingPublication s=new FailingPublication(path)) {
            s.admissionCommand(open());s.fail=true;s.partial=partial;
            try{s.admissionCommand(reserve());throw new AssertionError("publication fault not invoked");}
            catch(IllegalStateException expected){check(expected.getMessage().contains("publication"),"wrong publication failure");}
            checkProjection(s);
            check(s.admissionCommand(reserve()).get("outcome").getAsString().equals("ALREADY_RESERVED"),"publication replay charged quota");
            check(s.getQueues().values().iterator().next().countActive()==1,"partial publication double-counted");
        }
    }
    static void failedRepair(Path path)throws Exception {
        try(FailingPublication s=new FailingPublication(path)) {
            s.admissionCommand(open());s.fail=true;s.repairFail=true;
            try{s.admissionCommand(reserve());throw new AssertionError("publication fault not invoked");}
            catch(IllegalStateException expected){check(expected.getSuppressed().length==1,"lost repair failure");}
            try{s.admissionCommand(command("session"));throw new AssertionError("dirty projection returned success");}
            catch(IllegalStateException expected){check(expected.getMessage().contains("repair"),"wrong dirty failure");}
            try{s.admission.ensureHealthyProjection("integrity");throw new AssertionError("dirty projection allowed scheduler");}catch(IllegalStateException expected){}
            s.repairFail=false;s.admission.ensureHealthyProjection("integrity");checkProjection(s);
            check(s.admissionCommand(reserve()).get("outcome").getAsString().equals("ALREADY_RESERVED"),"dirty replay spent quota");
        }
    }
    static void corrupt(Path path,String scenario)throws Exception {
        try(RocksDBService s=service(path)){
            s.admissionCommand(open());JsonObject row=s.admissionCommand(reserve());
            Field f=AdmissionLedger.class.getDeclaredField("db");f.setAccessible(true);RocksDB db=(RocksDB)f.get(s.admission);
            f=AdmissionLedger.class.getDeclaredField("cf");f.setAccessible(true);ColumnFamilyHandle cf=(ColumnFamilyHandle)f.get(s.admission);
            if(scenario.equals("fractional"))row.addProperty("ordinal",1.5);
            if(scenario.equals("wrong-url"))row.addProperty("url",BASE+"/different");
            if(scenario.equals("wrong-id"))row.addProperty("reservation_id",UUID.randomUUID().toString());
            byte[] corruptKey=AdmissionLedger.key("reservation","integrity",BASE+"/seed");
            if(scenario.equals("fractional-count")) {
                corruptKey=AdmissionLedger.key("session","integrity");
                row=s.admissionCommand(command("session"));row.addProperty("reserved_count",1.5);
            }
            byte[] corrupted=row.toString().getBytes(StandardCharsets.UTF_8);
            db.put(cf,corruptKey,corrupted);
            try{s.admissionCommand(command("list"));throw new AssertionError("accepted persisted corruption: "+scenario);}
            catch(IllegalStateException expected){}
            try{s.admissionCommand(reserve());throw new AssertionError("replayed corrupt reservation: "+scenario);}
            catch(IllegalStateException expected){}
            check(Arrays.equals(db.get(cf,corruptKey),corrupted),"rejected corruption mutated authoritative rows");
        }
    }
    static void rejectedReopen(Path path) {
        for(int i=0;i<2;i++) {
            try(RocksDBService s=service(path)){throw new AssertionError("corrupt ledger reopened");}
            catch(IllegalStateException expected){check(!expected.toString().contains("LOCK"),"startup failure leaked native lock");}
            catch(java.io.IOException failure){throw new AssertionError(failure);}
        }
    }
    static void undercount(Path path)throws Exception {
        try(RocksDBService s=service(path)) {
            JsonObject spec=open();spec.addProperty("max_pages",2);s.admissionCommand(spec);s.admissionCommand(reserve());
            JsonObject child=reserve();child.addProperty("url",BASE+"/child");child.addProperty("source_url",BASE+"/seed");child.addProperty("depth",1);s.admissionCommand(child);
            Field field=AdmissionLedger.class.getDeclaredField("db");field.setAccessible(true);RocksDB db=(RocksDB)field.get(s.admission);
            field=AdmissionLedger.class.getDeclaredField("cf");field.setAccessible(true);ColumnFamilyHandle cf=(ColumnFamilyHandle)field.get(s.admission);
            JsonObject state=s.admissionCommand(command("session"));state.addProperty("reserved_count",1);
            byte[] key=AdmissionLedger.key("session","integrity"),corrupt=state.toString().getBytes(StandardCharsets.UTF_8);db.put(cf,key,corrupt);
            child.addProperty("url",BASE+"/third");
            try{s.admissionCommand(child);throw new AssertionError("integer undercount bypassed quota");}catch(IllegalStateException expected){}
            check(s.getQueues().values().iterator().next().countActive()==2,"rejected undercount enqueued a third URL");
            check(Arrays.equals(db.get(cf,key),corrupt),"rejection rewrote authoritative session");
        }
        rejectedReopen(path);
    }
    static void malformedKeys(Path path,boolean orphan)throws Exception {
        try(RocksDBService s=service(path)) {
            Field field=AdmissionLedger.class.getDeclaredField("db");field.setAccessible(true);RocksDB db=(RocksDB)field.get(s.admission);
            field=AdmissionLedger.class.getDeclaredField("cf");field.setAccessible(true);ColumnFamilyHandle cf=(ColumnFamilyHandle)field.get(s.admission);
            db.put(cf,orphan?AdmissionLedger.key("reservation","missing",BASE+"/seed"):AdmissionLedger.key("unknown","x"),"{}".getBytes(StandardCharsets.UTF_8));
            try{s.admission.validateStoredState();throw new AssertionError("orphan/unknown ledger key accepted");}catch(IllegalStateException expected){}
        }
        rejectedReopen(path);
    }
    static void unicodeCompatibility(Path path)throws Exception {
        String raw=BASE+"/"+"é".repeat(500);
        try(RocksDBService s=service(path)) {
            JsonObject spec=open();JsonArray seeds=new JsonArray();seeds.add(raw);spec.add("seeds",seeds);
            s.admissionCommand(spec);JsonObject request=reserve();request.addProperty("url",raw);
            JsonObject row=s.admissionCommand(request);
            check(row.get("url").getAsString().length()>2048,"Unicode canonical expansion setup");
            checkProjection(s);s.admissionCommand(command("list"));
            check(s.admissionCommand(request).get("outcome").getAsString().equals("ALREADY_RESERVED"),"Unicode replay");
        }
        try(RocksDBService s=service(path)){checkProjection(s);}
        try(RocksDBService s=service(path)) {
            URLInfo info=URLInfo.newBuilder().setCrawlID("integrity").setKey(HOST).setUrl(AdmissionLedger.canonical(raw)).build();
            check(s.putURLItem(URLItem.newBuilder().setKnown(KnownURLItem.newBuilder().setInfo(info)
                    .setRefetchableFromDate(0)).build())==AckMessage.Status.OK,"canonical Unicode completion rejected");
            check(s.admissionCommand(command("counts")).getAsJsonObject("counts").get("unscheduled").getAsInt()==1,"Unicode completion state");
        }
        try{AdmissionLedger.canonical(BASE+"/"+"a".repeat(2048));throw new AssertionError("raw command URL bound weakened");}
        catch(IllegalArgumentException expected){}
    }
    static void schedulingMembership(Path path,boolean foreign)throws Exception {
        try(RocksDBService s=service(path)) {
            s.admissionCommand(open());s.admissionCommand(reserve());
            Field field=RocksDBService.class.getDeclaredField("storage");field.setAccessible(true);
            FrontierStorage store=(FrontierStorage)field.get(s);
            UrlIndex index=new UrlIndex(store.db,store.urls,store.scheduled,store.metadata);
            String url=foreign?"http://example.org/foreign":BASE+"/unreserved";
            String host=java.net.URI.create(url).getHost();
            var queue=crawlercommons.urlfrontier.service.QueueWithinCrawl.get(host,"integrity");
            URLInfo info=URLInfo.newBuilder().setCrawlID("integrity").setKey(host).setUrl(url).build();
            try(WriteBatch batch=new WriteBatch();WriteOptions options=new WriteOptions().setSync(true)) {
                byte[] key=index.schedulingKey(queue,1,url);
                batch.put(store.urls,index.existenceKey(queue,url),key);
                batch.put(store.scheduled,key,info.toByteArray());store.db.write(options,batch);
            }
            s.reconcileAdmissionProjection("integrity",host);
            var observer=(crawlercommons.urlfrontier.service.SynchronizedStreamObserver<URLInfo>)
                    crawlercommons.urlfrontier.service.SynchronizedStreamObserver.<URLInfo>wrapping(
                        new io.grpc.stub.StreamObserver<URLInfo>() {
                            public void onNext(URLInfo value){throw new AssertionError("unadmitted URL issued");}
                            public void onError(Throwable error){throw new AssertionError(error);}
                            public void onCompleted(){}
                        },1);
            try{s.sendURLsForQueue(s.getQueues().get(queue),queue,10,30,
                    java.time.Instant.now().getEpochSecond(),observer);
                throw new AssertionError("unadmitted scheduling row accepted");}
            catch(IllegalStateException expected){}
            check(((QueueMetadata)s.getQueues().get(queue)).getInProcess(java.time.Instant.now().getEpochSecond())==0,
                    "rejected membership published leases");
        }
        rejectedReopen(path);
    }

    public static void main(String[] args)throws Exception{
        Path root=Files.createTempDirectory(Path.of(args[0]),"admission-integrity-");
        if(args.length>1&&args[1].equals("postcommit")){postcommit(root);return;}
        if(args.length>1){corrupt(root,args[1]);return;}
        postcommit(root.resolve("hook"));publication(root.resolve("publication-before"),false);publication(root.resolve("publication-after"),true);failedRepair(root.resolve("repair-failure"));undercount(root.resolve("integer-undercount"));malformedKeys(root.resolve("orphan"),true);malformedKeys(root.resolve("unknown-key"),false);unicodeCompatibility(root.resolve("unicode"));schedulingMembership(root.resolve("membership"),false);schedulingMembership(root.resolve("foreign-membership"),true);for(String s:List.of("fractional","wrong-url","wrong-id","fractional-count"))corrupt(root.resolve(s),s);
        System.out.println("ADMISSION_INTEGRITY_PASS hook-replay-live-projection publication-before-after-repair reopen fractional-ordinal key-value-identity reservation-id integer-undercount startup-orphan-unknown-key unicode-canonical-compatibility");
    }
}
