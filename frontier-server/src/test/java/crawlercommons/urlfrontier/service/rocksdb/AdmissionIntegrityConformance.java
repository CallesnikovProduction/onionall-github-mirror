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
            s.repairFail=false;checkProjection(s);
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
    public static void main(String[] args)throws Exception{
        Path root=Files.createTempDirectory(Path.of(args[0]),"admission-integrity-");
        if(args.length>1&&args[1].equals("postcommit")){postcommit(root);return;}
        if(args.length>1){corrupt(root,args[1]);return;}
        postcommit(root.resolve("hook"));publication(root.resolve("publication-before"),false);publication(root.resolve("publication-after"),true);failedRepair(root.resolve("repair-failure"));for(String s:List.of("fractional","wrong-url","wrong-id","fractional-count"))corrupt(root.resolve(s),s);
        System.out.println("ADMISSION_INTEGRITY_PASS hook-replay-live-projection publication-before-after-repair reopen fractional-ordinal key-value-identity reservation-id");
    }
}
