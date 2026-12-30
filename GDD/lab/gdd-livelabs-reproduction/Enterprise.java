import java.sql.*;
import java.nio.file.*;
import java.io.IOException;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import oracle.jdbc.pool.OracleDataSource;

public class Enterprise {
    static final Path DIR = Path.of(System.getProperty("gdd.clientDir"));
    static final String TABLE = "enterprise_events";
    static final String JDBC = "jdbc:oracle:thin:@(DESCRIPTION=(CONNECT_TIMEOUT=5)(TRANSPORT_CONNECT_TIMEOUT=2)(RETRY_COUNT=1)(ADDRESS_LIST=(ADDRESS=(PROTOCOL=TCP)(HOST=gsm1)(PORT=1522))(ADDRESS=(PROTOCOL=TCP)(HOST=gsm2)(PORT=1522)))(CONNECT_DATA=(SERVICE_NAME=oltp_rw_svc.sdb_sys_raft.oradbcloud)))";
    static final ThreadLocal<OracleDataSource> SOURCES = ThreadLocal.withInitial(() -> {
        try {
            OracleDataSource d = new OracleDataSource();
            d.setURL(JDBC);
            d.setUser(System.getProperty("gdd.schema"));
            d.setPassword(Files.readString(DIR.resolve("password")).strip());
            Properties props = new Properties();
            props.setProperty("oracle.jdbc.ReadTimeout", "9000");
            d.setConnectionProperties(props);
            d.setLoginTimeout(10);
            return d;
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    });
    record Row(long val, String state) {}
    record Attempt(String id, String state, long ms) {}
    interface Action<T> { T apply(Connection conn) throws Exception; }

    static void log(String text) { System.out.println(Instant.now() + " " + text); }
    static void require(boolean ok, String message) {
        if (!ok) throw new IllegalStateException(message);
    }
    static boolean transientFailure(SQLException ex) {
        return ex instanceof SQLRecoverableException || ex instanceof SQLTransientException ||
          Set.of(28, 1012, 1033, 1034, 1089, 3113, 3114, 3135, 12170, 12514, 12516,
                 12520, 12528, 12537, 12541, 12545, 12547, 17002, 17008, 17370, 44787,
                 26820).contains(ex.getErrorCode());
    }
    static Connection connect(String entity) throws SQLException {
        OracleDataSource d = SOURCES.get();
        var key = d.createShardingKeyBuilder().subkey(entity, JDBCType.VARCHAR).build();
        Connection c = d.createConnectionBuilder().shardingKey(key).build();
        c.setAutoCommit(false);
        return c;
    }
    static <T> T tx(String entity, Action<T> fn) throws Exception {
        for (int attempt = 0; ; attempt++) {
            try (Connection c = connect(entity)) {
                T result = fn.apply(c);
                c.commit();
                return result;
            } catch (SQLException ex) {
                if (attempt >= 15 || !transientFailure(ex)) throw ex;
                log("DB_RETRY " + entity + " ORA/JDBC=" + ex.getErrorCode());
                Thread.sleep(Math.min(1200L, 400L * (attempt + 1)));
            }
        }
    }
    static PreparedStatement stmt(Connection c, String sql, Object... args) throws SQLException {
        PreparedStatement p = c.prepareStatement(sql);
        for (int i = 0; i < args.length; i++) p.setObject(i + 1, args[i]);
        return p;
    }
    static int mutate(Connection c, String sql, Object... args) throws SQLException {
        try (var p = stmt(c, sql, args)) { return p.executeUpdate(); }
    }
    static Row row(Connection c, String key, String id, boolean lock) throws SQLException {
        try (var p = stmt(c, "select val,state from "+TABLE+" where entity=? and event_id=?"+(lock?" for update":""),key,id);
             var r = p.executeQuery()) {
            return r.next() ? new Row(r.getLong(1),r.getString(2)) : null;
        }
    }
    static Map<String,Row> all(Connection c, String key) throws SQLException {
        Map<String,Row> out = new TreeMap<>();
        try (var p = stmt(c, "select event_id,val,state from "+TABLE+" where entity=?", key);
             var r=p.executeQuery()) {
            while(r.next()) out.put(r.getString(1), new Row(r.getLong(2),r.getString(3)));
        }
        return out;
    }
    static String database(Connection c) throws SQLException {
        try (var p = c.createStatement();
             var r = p.executeQuery("select sys_context('userenv','con_name') from dual")) {
            r.next(); return r.getString(1);
        }
    }
    static void put(Connection c, String key, String id, long val, String state) throws SQLException {
        mutate(c, "insert into "+TABLE+" (entity,event_id,val,state) values (?,?,?,?)",key,id,val,state);
    }
    static void set(Connection c, String key, String id, long val, String state) throws SQLException {
        require(mutate(c,"update "+TABLE+" set val=?, state=? where entity=? and event_id=?",
            val,state,key,id)==1,"expected one event row");
    }
    static void seed(String key, String id, long val, String state) throws Exception {
        tx(key,c->{ require(row(c,key,id,false)==null,"seed exists"); put(c,key,id,val,state); return null; });
    }
    static String effect(String name, String content) throws IOException {
        Path file = DIR.resolve("effects").resolve(name);
        try {
            Files.writeString(file,content,StandardOpenOption.CREATE_NEW,StandardOpenOption.WRITE,StandardOpenOption.SYNC);
            return "APPLIED";
        } catch (FileAlreadyExistsException ex) {
            require(Files.readString(file).equals(content),"inconsistent idempotency payload");
            return "DEDUPED";
        }
    }
    static void journal(String key, String text) throws IOException {
        Files.writeString(DIR.resolve("journal-"+key),text+"\n",StandardOpenOption.CREATE,
            StandardOpenOption.APPEND,StandardOpenOption.WRITE,StandardOpenOption.SYNC);
    }
    static void pay(String key, String id, int amount, boolean lost) throws Exception {
        boolean newPayment = tx(key,c->{
            require(row(c,key,"ACCOUNT",true)!=null,"missing account");
            Row old = row(c,key,"P-"+id,false);
            if (old!=null) {
                require(old.val==amount,"payment key payload mismatch");
                return false;
            }
            put(c,key,"P-"+id,amount,"COMMITTED");
            put(c,key,"D-"+id,-amount,"DEBIT");
            put(c,key,"C-"+id,amount,"CREDIT");
            return true;
        });
        String sink = effect("PAY-"+key+"-"+id,Integer.toString(amount));
        journal(key,id+" "+amount+" "+(lost?"ACK_WITHHELD":"ACK")+" db="+newPayment+" processor="+sink);
        if (lost || !newPayment) log("PAY "+key+" "+id+" "+(lost?"ACK_WITHHELD":"ACK")+" db_new="+newPayment+" processor="+sink);
    }
    static void payVerify(String key, int expected) throws Exception {
        Map<String,Row> rows = tx(key,c->all(c,key));
        Set<String> acked=new HashSet<>();
        int lost=0, dedup=0;
        for (String line : Files.readAllLines(DIR.resolve("journal-"+key))) {
            String[] f=line.split(" ");
            if (f[2].equals("ACK")) acked.add(f[0]); else lost++;
            if (line.contains("processor=DEDUPED")) dedup++;
        }
        long payments=rows.keySet().stream().filter(s->s.startsWith("P-")).count();
        long debits=rows.keySet().stream().filter(s->s.startsWith("D-")).count();
        long credits=rows.keySet().stream().filter(s->s.startsWith("C-")).count();
        long net=0, missing=0, pairErrors=0, processorCount;
        try(var files=Files.list(DIR.resolve("effects"))) {
            processorCount=files.filter(x->x.getFileName().toString().startsWith("PAY-"+key+"-")).count();
        }
        for(String id:acked) {
            Row p=rows.get("P-"+id), d=rows.get("D-"+id), c=rows.get("C-"+id);
            if(p==null) {missing++; continue;}
            if(d==null || c==null || -d.val!=p.val || c.val!=p.val) pairErrors++;
            Path effect=DIR.resolve("effects").resolve("PAY-"+key+"-"+id);
            require(Files.readString(effect).equals(Long.toString(p.val)),"processor value mismatch");
        }
        for(var item:rows.entrySet()) if(item.getKey().startsWith("D-")||item.getKey().startsWith("C-")) net+=item.getValue().val;
        log("PAYMENT RECON "+key+" unique_ack="+acked.size()+" ledger_payments="+payments+
            " debits="+debits+" credits="+credits+" processor_effects="+processorCount);
        log("PAYMENT INVARIANTS missing_ack="+missing+" duplicate_debits="+(debits-payments)+
            " bad_pairs="+pairErrors+" net_cents="+net+" withheld="+lost+" dedup="+dedup);
        require(acked.size()==expected && payments==expected && debits==expected && credits==expected &&
            processorCount==expected && missing==0 && pairErrors==0 && net==0 && (lost==0 || dedup>=lost),
            "payment reconciliation");
    }
    static Attempt reserve(String key,String id) throws Exception {
        long t=System.nanoTime();
        String status=tx(key,c->{
            Row stock=row(c,key,"STOCK",true);
            require(stock!=null,"missing stock");
            Row existing=row(c,key,"R-"+id,false);
            if(existing!=null) return "REPLAY_"+existing.state;
            if(stock.val<=0) {
                put(c,key,"R-"+id,0,"REJECT");
                return "REJECT";
            }
            set(c,key,"STOCK",stock.val-1,"AVAILABLE");
            put(c,key,"R-"+id,1,"ACCEPT");
            return "ACCEPT";
        });
        return new Attempt(id,status,(System.nanoTime()-t)/1000000);
    }
    static void batch(String key,int first,int count,int workers) throws Exception {
        var pool=Executors.newFixedThreadPool(workers);
        List<Future<Attempt>> jobs=new ArrayList<>();
        try {
            for(int i=0;i<count;i++) {
                String id=""+(first+i);
                jobs.add(pool.submit(()->reserve(key,id)));
            }
            int yes=0,no=0,replayYes=0,replayNo=0,errors=0;
            var timings=new ArrayList<Long>();
            for(var job:jobs) {
                try {
                    Attempt a=job.get();
                    timings.add(a.ms);
                    switch(a.state) {
                      case "ACCEPT" -> yes++;
                      case "REJECT" -> no++;
                      case "REPLAY_ACCEPT" -> replayYes++;
                      case "REPLAY_REJECT" -> replayNo++;
                      default -> throw new IllegalStateException("unexpected reservation result");
                    }
                } catch(ExecutionException ex) {errors++; log("REQUEST_ERROR "+ex.getCause());}
            }
            Collections.sort(timings);
            long p95=timings.isEmpty()?-1:timings.get((int)Math.ceil(.95*timings.size())-1);
            log("RESERVATION BATCH "+key+" first="+first+" requests="+count+" workers="+workers+
              " accepted="+yes+" sold_out="+no+" replay_accepted="+replayYes+" replay_sold_out="+replayNo+" errors="+errors+" p95_ms="+p95);
            require(errors==0,"reservation batch errors");
        } finally {pool.shutdownNow();}
    }
    static void invVerify(String key,int expected,int capacity,int expectedAccept) throws Exception {
        Map<String,Row> rows=tx(key,c->all(c,key));
        long accepted=rows.entrySet().stream().filter(e->e.getKey().startsWith("R-")&&e.getValue().state.equals("ACCEPT")).count();
        long rejected=rows.entrySet().stream().filter(e->e.getKey().startsWith("R-")&&e.getValue().state.equals("REJECT")).count();
        long units=rows.entrySet().stream().filter(e->e.getKey().startsWith("R-")).mapToLong(e->e.getValue().val).sum();
        long available=rows.get("STOCK").val;
        log("INVENTORY RECON "+key+" stock_start="+capacity+" accepted="+accepted+" sold_out="+rejected+
            " stock_remaining="+available+" unit_sum="+units+" unique_requests="+(accepted+rejected));
        require(accepted==expectedAccept && accepted+rejected==expected && available>=0 &&
            accepted==units && available+units==capacity,"inventory reconciliation");
        for(int i=0;i<expected;i++) require(rows.containsKey("R-"+i),"missing request row "+i);
    }
    static String workflow(String key,int step,boolean crash) throws Exception {
        boolean created=tx(key,c->{
            Row state=row(c,key,"WF",true);
            require(state!=null,"missing workflow");
            String event="W-"+step;
            if(state.val>=step) {
                require(row(c,key,event,false)!=null,"missing durable outbox event");
                return false;
            }
            require(state.val==step-1,"invalid checkpoint transition");
            put(c,key,event,step,"OUTBOX");
            set(c,key,"WF",step,step==3?"COMPLETE":"RUNNING");
            return true;
        });
        String output=effect("WF-"+key+"-"+step,"step="+step);
        log("WORKFLOW "+key+" step="+step+" checkpoint_new="+created+" external_effect="+output+
            " ACK="+(crash?"WITHHELD":"ACKED"));
        if(crash) Runtime.getRuntime().halt(75);
        return output;
    }
    static void wfVerify(String key) throws Exception {
        Map<String,Row> rows=tx(key,c->all(c,key));
        require(rows.get("WF").equals(new Row(3,"COMPLETE")),"final state");
        long sinkCount;
        try(var files=Files.list(DIR.resolve("effects"))) {
            sinkCount=files.filter(x->x.getFileName().toString().startsWith("WF-"+key+"-")).count();
        }
        for(int i=1;i<=3;i++) {
            require(rows.get("W-"+i).equals(new Row(i,"OUTBOX")),"outbox event mismatch");
            require(Files.readString(DIR.resolve("effects/WF-"+key+"-"+i)).equals("step="+i),"sink mismatch");
        }
        require(sinkCount==3,"expected one effect per step");
        log("WORKFLOW RECON final=COMPLETE version=3 durable_events=3 distinct_sink_effects="+sinkCount+
            " missing=0 duplicate=0");
    }
    public static void main(String[] args) throws Exception {
        Files.createDirectories(DIR.resolve("effects"));
        String mode=args[0], key=args[1];
        switch(mode) {
            case "route" -> {
                for(int i=1;i<args.length;i++) {
                    String k=args[i];
                    log("ROUTE "+k+" "+tx(k,Enterprise::database));
                }
            }
            case "seed" -> seed(key,args[2],Long.parseLong(args[3]),args[4]);
            case "payBatch" -> {
                String phase=args[2];
                int n=Integer.parseInt(args[3]);
                for(int i=0;i<n;i++) {
                    pay(key,phase+i,104+i,phase.equals("DROP"));
                    if(phase.equals("TRANS")) Thread.sleep(315);
                }
                log("PAYMENT BATCH "+key+" phase="+phase+" requests="+n+" served_on="+tx(key,Enterprise::database));
            }
            case "payReplay" -> pay(key,args[2],Integer.parseInt(args[3]),false);
            case "payVerify" -> payVerify(key,Integer.parseInt(args[2]));
            case "reserve" -> batch(key,Integer.parseInt(args[2]),Integer.parseInt(args[3]),Integer.parseInt(args[4]));
            case "inventoryVerify" -> invVerify(key,Integer.parseInt(args[2]),Integer.parseInt(args[3]),Integer.parseInt(args[4]));
            case "wf" -> {
                String result=workflow(key,Integer.parseInt(args[2]),args.length>3&&args[3].equals("crash"));
                if(args.length>3&&args[3].equals("replay")) require(result.equals("DEDUPED"),"replay duplicated effect");
            }
            case "wfRead" -> tx(key,c->{
                long step=Long.parseLong(args[2]);
                Row state=row(c,key,"WF",false);
                require(state!=null&&state.val==step&&row(c,key,"W-"+step,false)!=null,"lost checkpoint or outbox");
                log("WORKFLOW READ "+key+" checkpoint="+step+" served_on="+database(c));
                return null;
            });
            case "wfVerify" -> wfVerify(key);
            default -> throw new IllegalArgumentException(mode);
        }
    }
}
