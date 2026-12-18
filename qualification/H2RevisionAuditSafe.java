import java.lang.management.ManagementFactory;
import java.sql.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.*;
import java.util.regex.*;

public final class H2RevisionAuditSafe {
  static final String PAGE="10000000-0000-0000-0000-000000000001", OTHER="10000000-0000-0000-0000-000000000002", JOB="20000000-0000-0000-0000-000000000001";
  static final String UTC_CAST="CAST(recorded_at AS TIMESTAMP(9) WITH TIME ZONE)";
  static final String PARAM="CAST(? AS TIMESTAMP(9) WITH TIME ZONE)";
  static final int LIMIT=101;
  static final String[] APP_SCHEMA = {
    "CREATE TABLE IF NOT EXISTS crawl_plans (id VARCHAR(36) PRIMARY KEY, seeds_json CLOB NOT NULL, origin VARCHAR(256) NOT NULL, max_depth INT NOT NULL CHECK(max_depth BETWEEN 0 AND 5), max_pages INT NOT NULL CHECK(max_pages BETWEEN 1 AND 100), provider VARCHAR(256) NOT NULL, approved BOOLEAN NOT NULL DEFAULT FALSE, created_at VARCHAR(40) NOT NULL)",
    "CREATE TABLE IF NOT EXISTS pages (id VARCHAR(36) PRIMARY KEY, job_id VARCHAR(36) NOT NULL REFERENCES crawl_plans(id), canonical_url VARCHAR(2048) NOT NULL, latest_snapshot VARCHAR(36), last_seen VARCHAR(40), UNIQUE(job_id,canonical_url))",
    "CREATE TABLE IF NOT EXISTS snapshots (id VARCHAR(36) PRIMARY KEY, page_id VARCHAR(36) NOT NULL REFERENCES pages(id), content_hash VARCHAR(64) NOT NULL, content_size INT NOT NULL CHECK(content_size BETWEEN 1 AND 131072), http_status INT NOT NULL CHECK(http_status=0 OR http_status BETWEEN 200 AND 299), content_type VARCHAR(64) NOT NULL, fetched_at VARCHAR(40), recorded_at VARCHAR(40) NOT NULL, source_kind VARCHAR(16) NOT NULL, discovery_depth INT NOT NULL CHECK(discovery_depth BETWEEN 0 AND 5), source_url VARCHAR(2048) NOT NULL, title VARCHAR(2048) NOT NULL, extracted_text CLOB NOT NULL, UNIQUE(page_id,content_hash,source_kind))",
    "CREATE INDEX IF NOT EXISTS pages_job_idx ON pages(job_id)",
    "CREATE INDEX IF NOT EXISTS snapshots_page_idx ON snapshots(page_id,recorded_at)",
    "CREATE TABLE IF NOT EXISTS archive_document_pages_v1 (id VARCHAR(36) PRIMARY KEY, job_id VARCHAR(36) NOT NULL REFERENCES crawl_plans(id), canonical_url VARCHAR(2048) NOT NULL, latest_version VARCHAR(36), last_seen VARCHAR(40), UNIQUE(job_id,canonical_url))",
    "CREATE TABLE IF NOT EXISTS archive_document_versions_v1 (id VARCHAR(36) PRIMARY KEY, page_id VARCHAR(36) NOT NULL REFERENCES archive_document_pages_v1(id), content_hash VARCHAR(64) NOT NULL, content_size INT NOT NULL CHECK(content_size BETWEEN 1 AND 131072), content_type VARCHAR(64) NOT NULL CHECK(content_type IN ('text/plain','text/markdown')), document_format VARCHAR(16) NOT NULL CHECK(document_format IN ('PLAIN_TEXT','MARKDOWN')), source_kind VARCHAR(16) NOT NULL CHECK(source_kind IN ('CRAWLER','MANUAL_IMPORT')), source_url VARCHAR(2048) NOT NULL, discovery_depth INT NOT NULL CHECK(discovery_depth BETWEEN 0 AND 5), http_status INT NOT NULL CHECK(http_status=0 OR http_status BETWEEN 200 AND 299), fetched_at VARCHAR(40), recorded_at VARCHAR(40) NOT NULL, title VARCHAR(2048) NOT NULL, extracted_text CLOB NOT NULL, links_json CLOB NOT NULL, UNIQUE(page_id,content_hash,source_kind,document_format), UNIQUE(page_id,id))",
    "ALTER TABLE archive_document_pages_v1 ADD CONSTRAINT IF NOT EXISTS document_latest_owner_v1 FOREIGN KEY(id,latest_version) REFERENCES archive_document_versions_v1(page_id,id)",
    "CREATE INDEX IF NOT EXISTS archive_documents_job_v1 ON archive_document_pages_v1(job_id)"
  };
  static final String ID="'30000000-0000-0000-0000-' || LPAD(CAST(X AS VARCHAR),12,'0')";
  static final String TIME="(CASE WHEN MOD(X,2)=0 THEN '2023-12-31T19:00:00.' ELSE '2024-01-01T00:00:00.' END) || LPAD(CAST(X-MOD(X,4) AS VARCHAR),9,'0') || (CASE WHEN MOD(X,2)=0 THEN '-05:00' ELSE 'Z' END)";
  static final String DIGEST="LPAD(CAST(X AS VARCHAR),64,'0')";
  static final Pattern SCAN=Pattern.compile("scanCount: (\\d+)");
  static final com.sun.management.ThreadMXBean BEAN=(com.sun.management.ThreadMXBean)ManagementFactory.getThreadMXBean();
  static final long THREAD=Thread.currentThread().threadId();
  record Cursor(String id,String recorded) {}
  record HistRow(String id,Instant instant) {}

  public static void main(String[] args) throws Exception {
    Locale.setDefault(Locale.ROOT);
    if (args.length!=3) throw new IllegalArgumentException("Usage: <max-profile-size> <html|text|both> <baseline|candidate|ordered-probe>");
    int max=Integer.parseInt(args[0]);
    String medium=args[1], experiment=args[2];
    if (!Set.of(100,1000,10000,100000,1000000).contains(max) ||
        !Set.of("html","text","both").contains(medium) ||
        !Set.of("baseline","candidate","ordered-probe").contains(experiment))
      throw new IllegalArgumentException("Unsupported fixture configuration");
    // Accept no file/URL path from callers; the DB is always owned by this invocation.
    Path sandbox=Files.createTempDirectory("onionall-h2-revision-audit-").toRealPath();
    System.out.println("Temporary fixture directory name: "+sandbox.getFileName());
    for(boolean text:new boolean[]{false,true}){
      if (!medium.equals("both") && (text!=medium.equals("text"))) continue;
      String db=sandbox.resolve(text?"text-history":"html-history").toString().replace('\\','/');
      if (db.contains(";")) throw new IllegalArgumentException("Unsupported temporary directory name");
      run("baseline",db,max,text);
      if (!experiment.equals("baseline")) run(experiment,db,max,text);
    }
  }

  private static void run(String mode,String db,int max,boolean text) throws Exception {
    String table=text?"archive_document_versions_v1":"snapshots";
    String pageTable=text?"archive_document_pages_v1":"pages";
    try(Connection c=DriverManager.getConnection("jdbc:h2:file:"+db+";AUTO_SERVER=FALSE;DB_CLOSE_ON_EXIT=FALSE;CACHE_SIZE=65536","sa","")){
      try(Statement st=c.createStatement()){st.execute("SET OPTIMIZE_REUSE_RESULTS FALSE");}
      System.out.printf("RUN %s %s H2=%s Java=%s heap_max=%d bytes cpus=%d%n",
        mode,table,c.getMetaData().getDatabaseProductVersion(),System.getProperty("java.version"),Runtime.getRuntime().maxMemory(),Runtime.getRuntime().availableProcessors());
      chooseSchema(c,pageTable);
      int existing=count(c,table,PAGE);
      if(existing==0) seed(c,table,text,OTHER,1,100);
      if(mode.equals("baseline")&&existing!=0)throw new IllegalArgumentException("Baseline requires a fresh target table");
      if(mode.equals("baseline")){
        for(int n:new int[]{100,1000,10000,100000,1000000}){
          if(n>max)break;
          seed(c,table,text,PAGE,existing+1,n);
          existing=n;
          measure(c,table,text,n,"original-first",null);
          measure(c,table,text,n,"original-deep",ordinal(c,table,n-52));
        }
      } else {
        if(existing!=max)throw new IllegalArgumentException("Use the finished baseline database");
        long start=System.nanoTime();
        try(Statement st=c.createStatement()){
          st.execute("ALTER TABLE "+table+" ADD COLUMN IF NOT EXISTS revision_utc TIMESTAMP(9) WITH TIME ZONE GENERATED ALWAYS AS ("+UTC_CAST+")");
          st.execute("CREATE INDEX IF NOT EXISTS audit_revision_tuple ON "+table+"(page_id,revision_utc,id)");
        }
        System.out.printf("DDL ms=%.3f%n",(System.nanoTime()-start)/1e6);
        String suffix=mode.equals("ordered-probe")?"-ordered":"";
        measure(c,table,text,max,"indexed-first"+suffix,null);
        measure(c,table,text,max,"indexed-or-deep"+suffix,ordinal(c,table,max-52));
        measure(c,table,text,max,"indexed-bounded-seeks-deep"+suffix,ordinal(c,table,max-52));
      }
      try(Statement st=c.createStatement()){st.execute("SHUTDOWN");}
    }
  }
  static int count(Connection c,String table,String page) throws SQLException {
    try(var p=c.prepareStatement("SELECT COUNT(*) FROM "+table+" WHERE page_id=?")){
      p.setString(1,page);
      try(var rs=p.executeQuery()){rs.next();return rs.getInt(1);}
    }
  }
  static void chooseSchema(Connection c,String pageTable) throws SQLException {
    try(Statement st=c.createStatement()){
      for(String ddl:APP_SCHEMA)st.execute(ddl);
      st.execute("MERGE INTO crawl_plans KEY(id) VALUES ('"+JOB+"','[]','https://example.invalid',0,2,'fixture',TRUE,'2024-01-01T00:00:00Z')");
      for(String page:new String[]{PAGE,OTHER}){
        st.execute("MERGE INTO "+pageTable+" KEY(id) VALUES ('"+page+"','"+JOB+"','https://example.invalid/"+page+"',NULL,NULL)");
      }
    }
  }
  static void seed(Connection c,String table,boolean text,String page,int min,int max) throws SQLException {
    String id=page.equals(PAGE)?ID:ID.replace("30000000","40000000");
    String projection=text
      ? id+",'"+page+"',"+DIGEST+",10,'text/markdown','MARKDOWN','MANUAL_IMPORT','https://example.invalid',0,0,NULL,"+TIME+",'fixture','fixture','[]'"
      : id+",'"+page+"',"+DIGEST+",10,0,'text/html',NULL,"+TIME+",'MANUAL_IMPORT',0,'https://example.invalid','fixture','fixture'";
    String columns=text?"id,page_id,content_hash,content_size,content_type,document_format,source_kind,source_url,discovery_depth,http_status,fetched_at,recorded_at,title,extracted_text,links_json"
     :"id,page_id,content_hash,content_size,http_status,content_type,fetched_at,recorded_at,source_kind,discovery_depth,source_url,title,extracted_text";
    long start=System.nanoTime();
    // Bounded commits so even a synthetic million-row run does not hold one huge transaction.
    try(Statement st=c.createStatement()){
      for(int begin=min;begin<=max;begin+=20000){
        try{
          st.executeUpdate("INSERT INTO "+table+"("+columns+") SELECT "+projection+" FROM SYSTEM_RANGE("+begin+","+Math.min(max,begin+19999)+")");
        }catch(SQLException e){throw new SQLException("seed scale "+max+": "+e.getMessage(),e);}
      }
      st.execute("CHECKPOINT");
    }
    System.out.printf("SEED %s min=%d max=%d ms=%.3f%n",page.equals(PAGE)?"target":"neighbor",min,max,(System.nanoTime()-start)/1e6);
  }
  static Cursor ordinal(Connection c,String table,int x) throws SQLException {
    String id=String.format(Locale.ROOT,"30000000-0000-0000-0000-%012d",x);
    try(var ps=c.prepareStatement("SELECT recorded_at FROM "+table+" WHERE page_id=? AND id=?")){
      ps.setString(1,PAGE);ps.setString(2,id);
      try(ResultSet rs=ps.executeQuery()){
        if(!rs.next())throw new SQLException("missing synthetic cursor");
        return new Cursor(id,rs.getString(1));
      }
    }
  }
  static void measure(Connection c,String table,boolean text,int n,String variant,Cursor cur) throws SQLException {
    String projection="SELECT id,content_hash,recorded_at"+(text?",document_format":"")+" FROM "+table+" WHERE page_id=?";
    String sort=variant.startsWith("original")?UTC_CAST:"revision_utc";
    boolean split=variant.contains("bounded-seeks");
    String ordered=" ORDER BY "+(variant.endsWith("-ordered")?"page_id,":"")+sort+",id LIMIT ?";
    String query=projection+(cur==null?"":split?" AND "+sort+"="+PARAM+" AND id>?"
      :" AND ("+sort+">"+PARAM+" OR ("+sort+"="+PARAM+" AND id>?))")+ordered;
    String second=split?projection+" AND "+sort+">"+PARAM+ordered:null;
    for(int i=0;i<(n>=100000?2:4);i++)one(c,query,second,cur,false);
    long[] dt=new long[7],allocs=new long[7];
    List<HistRow> rows=null;
    for(int i=0;i<dt.length;i++){
      long alloc0=BEAN.isThreadAllocatedMemoryEnabled()?BEAN.getThreadAllocatedBytes(THREAD): -1;
      long start=System.nanoTime();
      rows=one(c,query,second,cur,false);
      dt[i]=System.nanoTime()-start;
      allocs[i]=alloc0<0?-1:BEAN.getThreadAllocatedBytes(THREAD)-alloc0;
    }
    if(rows==null||rows.isEmpty()||rows.size()!=(cur==null?Math.min(n,LIMIT):52))throw new IllegalStateException("Unexpected result "+rows);
    HistRow prev=cur==null?null:new HistRow(cur.id(),Instant.parse(cur.recorded()));
    for(HistRow r:rows){
      if(prev!=null&&(r.instant().compareTo(prev.instant())<0 || (r.instant().equals(prev.instant())&&r.id().compareTo(prev.id())<=0)))
        throw new IllegalStateException("Non-strict chronological tuple");
      prev=r;
    }
    Arrays.sort(dt);Arrays.sort(allocs);
    String plan=plan(c,query,cur,split?2:1,LIMIT);
    if(split)plan+="\n"+plan(c,second,cur,3,LIMIT-ties(c,query,cur));
    int scan=0;
    var m=SCAN.matcher(plan);
    while(m.find())scan+=Integer.parseInt(m.group(1));
    System.out.printf("RESULT %d %s scan=%d returned=%d p50_ms=%.3f p95_ms=%.3f alloc_p50_bytes=%d first=%s last=%s%n",
      n,variant,scan,rows.size(),dt[3]/1e6,dt[6]/1e6,allocs[3],rows.getFirst().id(),rows.getLast().id());
    System.out.println(plan);
  }
  static int ties(Connection c,String q,Cursor cur) throws SQLException {
    var result=new ArrayList<HistRow>();collect(c,q,cur,2,LIMIT,result);return result.size();
  }
  static List<HistRow> one(Connection c,String q,String second,Cursor cur,boolean ignored) throws SQLException {
    var result=new ArrayList<HistRow>(LIMIT);
    collect(c,q,cur,second!=null?2:1,LIMIT,result);
    if(second!=null&&result.size()<LIMIT)collect(c,second,cur,3,LIMIT-result.size(),result);
    return result;
  }
  static void collect(Connection c,String q,Cursor cur,int kind,int limit,List<HistRow> rows) throws SQLException {
    try(var p=bind(c,q,cur,kind,limit);var rs=p.executeQuery()){
      while(rs.next()){
        rows.add(new HistRow(rs.getString(1),Instant.parse(rs.getString(3))));
        rs.getString(2); // Consume projected digest as production does.
      }
    }
  }
  static String plan(Connection c,String q,Cursor cur,int kind,int limit) throws SQLException {
    try(var p=bind(c,"EXPLAIN ANALYZE "+q,cur,kind,limit);var rs=p.executeQuery()){rs.next();return rs.getString(1);}
  }
  static PreparedStatement bind(Connection c,String q,Cursor cur,int kind,int limit) throws SQLException {
    var p=c.prepareStatement(q);
    p.setString(1,PAGE);
    int i=2;
    if(cur!=null){
      p.setString(i++,cur.recorded());
      if(kind==1)p.setString(i++,cur.recorded());
      if(kind!=3)p.setString(i++,cur.id());
    }
    p.setInt(i,limit);
    return p;
  }
}
