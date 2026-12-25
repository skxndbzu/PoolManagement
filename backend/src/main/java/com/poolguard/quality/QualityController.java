package com.poolguard.quality;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.poolguard.adapter.*;
import com.poolguard.service.AuditService;
import com.poolguard.model.AppSetting;
import com.poolguard.repository.AppSettingRepository;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import static org.springframework.http.HttpStatus.*;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

@RestController
@RequestMapping("/api/quality")
public class QualityController {
    private final JdbcTemplate db;
    private final ObjectMapper mapper;
    private final ProjectAdapterRegistry registry;
    private final AppSettingRepository settings;
    private final AuditService audit;
    private final QualityProbe probe;
    @Value("${poolguard.demo:false}") private boolean demo;
    private final Path snapshot,credentials;
    private final ExecutorService worker=Executors.newSingleThreadExecutor();
    private final AtomicBoolean active=new AtomicBoolean();
    private volatile String status="就绪";
    private static final String POLICY="quality.interval";
    public QualityController(JdbcTemplate db,ObjectMapper mapper,ProjectAdapterRegistry registry,AppSettingRepository settings,
            AuditService audit,QualityProbe probe,@Value("${poolguard.quality.snapshot:quality-public.json}") String output,
            @Value("${poolguard.quality.tokens:data/quality-tokens.json}") String tokens){
        this.db=db;this.mapper=mapper;this.registry=registry;this.settings=settings;this.audit=audit;this.probe=probe;
        snapshot=Path.of(output).toAbsolutePath();credentials=Path.of(tokens);
    }
    record Target(String scope,String target,String name,String groups,List<String> models,boolean enabled){}
    record Request(String scope,String target,String model,boolean full){}
    record Policy(int hours){}
    private JsonNode keys() throws Exception{
        return Files.isRegularFile(credentials)?mapper.readTree(credentials.toFile()):mapper.createObjectNode();
    }
    private List<Target> groupTargets(JsonNode keys){
        List<Target> targets=new ArrayList<>();
        keys.fields().forEachRemaining(e->{
            var entry=e.getValue();
            targets.add(new Target("group",e.getKey(),e.getKey(),e.getKey(),List.of(entry.path("model").asText()),
                entry.path("expires").asLong()>Instant.now().getEpochSecond()&&!entry.path("key").asText().isBlank()));
        });
        return targets;
    }
    private List<Target> targets(ProjectAdapter api,JsonNode keys){
        List<Target> targets=groupTargets(keys);
        if(api.enabled())for(var a:api.listAccounts()){
            var models=a.availableModels()==null?List.<String>of():a.availableModels().stream()
                .filter(m->m.startsWith("gpt-")&&!m.contains("image")).sorted(Comparator.comparing(m->!m.equals("gpt-6.2-sol"))).toList();
            targets.add(new Target("channel",a.id(),a.email(),a.groups(),models,a.schedulable()&&!models.isEmpty()));
        }
        return targets;
    }
    private int interval(){return settings.findById(POLICY).map(v->Integer.parseInt(v.getValue())).orElse(0);}
    @PostMapping("/policy")
    public Policy policy(@RequestBody Policy p){
        if(!List.of(0,2,6,12,24).contains(p.hours()))throw new ResponseStatusException(BAD_REQUEST);
        settings.save(new AppSetting(POLICY,String.valueOf(p.hours()),OffsetDateTime.now()));
        audit.record("QUALITY_POLICY","new-api","检测周期（小时） "+p.hours());
        return p;
    }
    @GetMapping
    public Map<String,Object> view() throws Exception{
        if(demo)return Map.of("targets",List.of(),"history",List.of(),"status","演示环境不接入真实渠道","active",false,"hours",0);
        var keyset=keys();
        var api=registry.forProject("new-api");
        List<Target> directory;
        boolean offline=false;
        try{directory=targets(api,keyset);}catch(RuntimeException e){directory=groupTargets(keyset);offline=true;}
        return Map.of("targets",directory,"offline",offline||!api.enabled(),"hours",interval(),"history",history(false),"active",active.get(),"status",status);
    }
    @GetMapping("/evidence/{id}")
    public JsonNode evidence(@PathVariable UUID id)throws Exception{
        var found=db.queryForList("SELECT evidence FROM quality_observations WHERE id=?",String.class,id.toString());
        if(found.isEmpty())throw new ResponseStatusException(NOT_FOUND);
        return mapper.readTree(found.get(0));
    }
    private List<JsonNode> history(boolean groupsOnly){
        String condition=groupsOnly?" AND scope='group'":"";
        return db.query("SELECT id,scope,target,model,sampled,summary,CASE WHEN summary NOT LIKE '%\"skipped\"%' AND evidence LIKE '%\"skipped\":true%' THEN evidence END AS legacy FROM quality_observations WHERE sampled>=?"+condition+" ORDER BY sampled DESC LIMIT 20000",(rs,i)->{
            try{
                ObjectNode v=(ObjectNode)mapper.readTree(rs.getString("summary"));
                // Early probes counted every skipped question as a failed request.
                String legacy=rs.getString("legacy");
                if(legacy!=null){
                    int skipped=0;
                    for(var row:mapper.readTree(legacy))if(row.path("skipped").asBoolean())skipped++;
                    v.put("skipped",skipped).put("errors",Math.max(0,v.path("errors").asInt()-skipped));
                }
                if(groupsOnly){
                    v.retain("state","ability","passed","formats","flags","errors");
                    v.put("group",rs.getString("target"));
                }else v.put("id",rs.getString("id")).put("scope",rs.getString("scope")).put("target",rs.getString("target"));
                return (JsonNode)v.put("model",rs.getString("model")).put("at",rs.getLong("sampled"));
            }catch(Exception e){throw new IllegalStateException("检测记录无效");}
        },Instant.now().minus(Duration.ofDays(30)).getEpochSecond());
    }
    void publish()throws Exception{
        var records=history(true);
        Path temp=Files.createTempFile(snapshot.getParent(),"quality-",".tmp");
        try{
            mapper.writeValue(temp.toFile(),records);
            Files.move(temp,snapshot,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
        }finally{Files.deleteIfExists(temp);}
    }
    @PostMapping("/run")
    public Map<String,Integer> start(@RequestBody Request request)throws Exception{
        if(demo)throw new ResponseStatusException(BAD_REQUEST);
        if(!active.compareAndSet(false,true))throw new ResponseStatusException(CONFLICT,"检测进行中");
        try{
            var api=registry.forProject("new-api");
            var keys=keys();
            List<Target> eligible=(request.scope().equals("group")?groupTargets(keys):targets(api,keys)).stream()
                .filter(t->t.enabled()&&t.scope().equals(request.scope())&&("*".equals(request.target())||t.target().equals(request.target())))
                .filter(t->"*".equals(request.model())||t.models().contains(request.model())).toList();
            if(eligible.isEmpty()||eligible.size()>100)throw new ResponseStatusException(BAD_REQUEST,"未找到可用检测目标或超过单批上限");
            audit.record("QUALITY_RUN",request.scope(),"目标数 "+eligible.size()+"，标准检测 "+request.full());
            status="准备检测";
            worker.submit(()->execute(api,keys,eligible,request));
            return Map.of("count",eligible.size());
        }catch(Exception e){active.set(false);throw e;}
    }
    private void execute(ProjectAdapter api,JsonNode keys,List<Target> targets,Request request){
        int done=0,errors=0;
        try{
            for(var t:targets){
                status="检测中 "+(done+1)+" / "+targets.size()+" · "+t.name();
                String model="*".equals(request.model())?t.models().get(0):request.model();
                String key=t.scope().equals("group")?keys.path(t.target()).path("key").asText():null;
                var result=probe.measure(api,t.target(),model,key,request.full());
                if(result.summary().path("errors").asInt()>0)errors++;
                db.update("INSERT INTO quality_observations(id,scope,target,model,sampled,summary,evidence) VALUES(?,?,?,?,?,?,?)",
                    UUID.randomUUID().toString(),t.scope(),t.target(),model,Instant.now().getEpochSecond(),result.summary().toString(),result.evidence().toString());
                done++;
                if(key!=null)publish();
            }
            status="检测完成 "+done+" 个目标，存在请求异常 "+errors+" 个";
        }catch(Exception e){status="任务中断，已保存 "+done+" 个目标。检查评分引擎、存储和快照路径。";}
        finally{active.set(false);}
    }
    @Scheduled(fixedDelay=60000,initialDelay=60000)
    public void scheduled()throws Exception{
        if(demo)return;
        int hours=interval();
        if(hours==0||active.get())return;
        for(String scope:List.of("group","channel")){
            Long last=db.queryForObject("SELECT COALESCE(MAX(sampled),0) FROM quality_observations WHERE scope=?",Long.class,scope);
            if(Instant.now().getEpochSecond()-last<hours*3600L)continue;
            try{start(new Request(scope,"*","*",false));return;}
            catch(ResponseStatusException e){if(e.getStatusCode()!=BAD_REQUEST)return;}
        }
    }
    @Scheduled(cron="0 10 3 * * *")
    public void retention(){
        if(demo)return;
        long now=Instant.now().getEpochSecond();
        db.update("DELETE FROM quality_observations WHERE sampled<?",now-90*86400L);
        db.update("UPDATE quality_observations SET evidence='[]' WHERE sampled<? AND evidence<>'[]'",now-7*86400L);
    }
    @PostMapping("/publish")
    public Map<String,Object> republish() throws Exception {
        if(demo)throw new ResponseStatusException(BAD_REQUEST);
        publish();
        audit.record("QUALITY_PUBLISH","new-api","已发布分组质量汇总");
        return Map.of("published",true);
    }
    @GetMapping("/progress")
    public Map<String,Object> progress(){return Map.of("active",active.get(),"status",status);}
    @PreDestroy public void shutdown(){worker.shutdownNow();}
}
