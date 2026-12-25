package com.poolguard.quality;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.embedded.*;
import java.nio.file.*;
import java.time.Instant;
import static org.assertj.core.api.Assertions.*;

class QualityTest {
    @Test void publishesOnlyGroupCounts(@TempDir Path dir)throws Exception{
        var source=new EmbeddedDatabaseBuilder().setType(EmbeddedDatabaseType.H2).generateUniqueName(true)
            .addScript("classpath:db/migration/V34__quality_observations.sql").build();
        try{
            var jdbc=new JdbcTemplate(source);
            var mapper=new ObjectMapper();
            var path=dir.resolve("snapshot.json");
            var controller=new QualityController(jdbc,mapper,null,null,null,null,path.toString(),"unused");
            for(String scope:new String[]{"group","channel"}){
                jdbc.update("INSERT INTO quality_observations VALUES (?,?,?,?,?,?,?)",scope,scope,"test","gpt-x",Instant.now().getEpochSecond(),
                    "{\"state\":\"match\",\"errors\":2,\"channels\":[7654],\"private\":\"secret\"}","[{\"http\":503},{\"skipped\":true}]");
            }
            controller.publish();
            var data=mapper.readTree(path.toFile());
            assertThat(data.size()).isEqualTo(1);
            assertThat(data.get(0).path("group").asText()).isEqualTo("test");
            assertThat(data.toString()).contains("\"errors\":1").doesNotContain("7654","private","secret","channel");
        }finally{source.shutdown();}
    }
    @Test void acceptsOnlyCompleteResponses()throws Exception{
        var j=new ObjectMapper();
        var response=j.createObjectNode();
        response.putArray("output").addObject().putArray("content").addObject().put("type","output_text").put("text","42");
        assertThat(QualityProbe.responseText(response)).isEqualTo("42");
        assertThat(QualityProbe.responseText(response.put("status","incomplete"))).isEmpty();
    }
}
