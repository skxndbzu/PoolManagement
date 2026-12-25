package com.poolguard.quality;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import com.poolguard.adapter.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import java.io.*;
import java.net.URI;
import java.net.http.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;

@Component
public class QualityProbe {
    private final Path directory;
    private final ObjectMapper json;
    private final HttpClient http=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    public QualityProbe(ObjectMapper json,@Value("${poolguard.quality.engine:quality}") String dir) {
        this.json=json;
        directory=Path.of(dir).toAbsolutePath();
    }
    private JsonNode run(Object input) throws Exception {
        var child=new ProcessBuilder(directory.resolve("node").toString(),"quality-runner.mjs")
            .directory(directory.toFile()).redirectError(ProcessBuilder.Redirect.DISCARD).start();
        try {
            try(var stdin=child.getOutputStream()){json.writeValue(stdin,input);}
            if(!child.waitFor(20,TimeUnit.SECONDS)||child.exitValue()!=0)throw new IOException("离线指纹引擎不可用");
            return json.readTree(child.getInputStream());
        } finally {if(child.isAlive())child.destroyForcibly();}
    }
    static String responseText(JsonNode body){
        if(!body.path("status").asText("completed").equals("completed"))return "";
        StringBuilder out=new StringBuilder();
        for(var item:body.path("output"))for(var text:item.path("content"))
            if("output_text".equals(text.path("type").asText()))out.append(text.path("text").asText(""));
        return out.toString();
    }
    private String relay(String key,String model,String prompt,ObjectNode row) throws Exception {
        var payload=Map.of("model",model,"input",prompt,"stream",false,"max_output_tokens",4096);
        var request=HttpRequest.newBuilder(URI.create("http://127.0.0.1:3000/v1/responses"))
            .header("Authorization","Bearer "+key).header("Content-Type","application/json")
            .timeout(Duration.ofSeconds(120)).POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(payload))).build();
        var result=http.send(request,HttpResponse.BodyHandlers.ofString());
        row.put("requestId",result.headers().firstValue("X-Oneapi-Request-Id").orElse(""));
        row.put("http",result.statusCode());
        if(result.statusCode()!=200)return "";
        return responseText(json.readTree(result.body()));
    }
    record Result(ObjectNode summary,ArrayNode evidence){}
    Result measure(ProjectAdapter adapter,String target,String model,String key,boolean full) throws Exception {
        var rows=(ArrayNode)run(Map.of("full",full));
        boolean stop=false;
        for(var node:rows){
            var row=(ObjectNode)node;
            String prompt=row.path("prompt").asText();
            if(stop){row.put("skipped",true);continue;}
            long start=System.nanoTime();
            try{
                String reply=key==null?adapter.ask(target,model,prompt).text():relay(key,model,prompt,row);
                if(reply==null||reply.isBlank())stop=true;
                else row.put("text",reply.substring(0,Math.min(reply.length(),32768)));
            }catch(Exception e){
                if(e instanceof InterruptedException)throw e;
                row.put("failure",e instanceof AdapterException?e.getMessage():"upstream request failed");
                stop=true;
            }
            row.put("ms",(System.nanoTime()-start)/1000000);
        }
        var summary=(ObjectNode)run(Map.of("model",model,"rows",rows));
        int skipped=0;
        for(var row:rows)if(row.path("skipped").asBoolean())skipped++;
        summary.put("skipped",skipped);
        summary.put("errors",Math.max(0,summary.path("errors").asInt()-skipped));
        Set<Integer> channels=new HashSet<>();
        if(key!=null && adapter instanceof NewApiAdapter api){
            Map<String,Integer> routed=api.qualityChannels(target,key);
            for(var node:rows){
                Integer channel=routed.get(node.path("requestId").asText());
                if(channel!=null&&channel>0){
                    ((ObjectNode)node).put("channel",channel);
                    if(node.path("kind").asText().equals("fingerprint"))channels.add(channel);
                }
            }
        }else if(target.matches("[1-9][0-9]{0,17}")){
            int channel=Integer.parseInt(target);
            channels.add(channel);
            for(var node:rows)if(!node.path("skipped").asBoolean())((ObjectNode)node).put("channel",channel);
        }
        if(channels.size()>1&&!summary.path("state").asText().equals("failed")){
            summary.put("state","unknown");summary.put("mixed",true);
        }
        summary.set("channels",json.valueToTree(channels));
        return new Result(summary,rows);
    }
}
