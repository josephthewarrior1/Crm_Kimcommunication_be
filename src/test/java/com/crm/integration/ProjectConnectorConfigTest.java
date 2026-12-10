package com.crm.integration;

import com.crm.tagtog.TagtogException;
import com.crm.tagtog.TagtogProperties;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;
import java.time.*;
import java.util.*;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ProjectConnectorConfigTest {
    private ProjectConnectorConfig config;private JdbcTemplate jdbc;private TagtogProperties login;
    private static final UUID CRM=UUID.fromString("00000000-0000-4000-8000-000000000001"),PMS=UUID.fromString("00000000-0000-4000-8000-000000000002"),EMS=UUID.fromString("00000000-0000-4000-8000-000000000003");
    private static final String SECRET="local-example-signature-secret-32-characters",TIME="1793764800",PATH="/api/integrations/tagtog/projects/apply",BODY="{\"sourceProjectId\":1}";
    @BeforeEach void setup(){jdbc=mock(JdbcTemplate.class);login=new TagtogProperties();login.enabled=true;login.companyId=3L;config=new ProjectConnectorConfig(login,jdbc);config.enabled=true;config.secret=SECRET;config.pmsDataset=PMS.toString();config.emsDataset=EMS.toString();config.clock=Clock.fixed(Instant.ofEpochSecond(Long.parseLong(TIME)),ZoneOffset.UTC);owner(3,"CRM",CRM);}
    private void owner(long company,String app,UUID dataset){when(jdbc.queryForList(anyString())).thenReturn(List.of(Map.of("id",1,"company_id",company,"application",app,"dataset_id",dataset)));}
    private static String sign(String body,String time,String method,String path)throws Exception{Mac mac=Mac.getInstance("HmacSHA256");mac.init(new SecretKeySpec(SECRET.getBytes(StandardCharsets.UTF_8),"HmacSHA256"));return HexFormat.of().formatHex(mac.doFinal((time+"\n"+method+"\n"+path+"\n"+ProjectConnectorConfig.sha(body)).getBytes(StandardCharsets.UTF_8)));}
    @Test void acceptsExactSignedUtf8BodyAndSeparateEmptyGet()throws Exception{assertDoesNotThrow(()->config.verify(BODY,TIME,sign(BODY,TIME,"POST",PATH),"POST",PATH));String get="/api/integrations/tagtog/projects/1/link";assertDoesNotThrow(()->config.verify("",TIME,sign("",TIME,"GET",get),"GET",get));assertEquals(CRM,config.scope().datasetId());}
    @Test void signatureBindsBodyMethodAndPath()throws Exception{String signature=sign(BODY,TIME,"POST",PATH);for(Runnable attempt:List.<Runnable>of(()->config.verify(BODY+" ",TIME,signature,"POST",PATH),()->config.verify(BODY,TIME,signature,"POST",PATH+"/other"),()->config.verify("",TIME,signature,"GET",PATH)))assertEquals(403,assertThrows(TagtogException.class,attempt::run).status);}
    @Test void clockWindowIsInclusiveAndRejectsStaleFutureAndMalformedTime()throws Exception{for(long offset:new long[]{-300,300}){String time=String.valueOf(Long.parseLong(TIME)+offset);assertDoesNotThrow(()->config.verify(BODY,time,sign(BODY,time,"POST",PATH),"POST",PATH));}for(long offset:new long[]{-301,301}){String time=String.valueOf(Long.parseLong(TIME)+offset);assertEquals(403,assertThrows(TagtogException.class,()->config.verify(BODY,time,sign(BODY,time,"POST",PATH),"POST",PATH)).status);}assertThrows(TagtogException.class,()->config.verify(BODY,"1.5","f".repeat(64),"POST",PATH));}
    @Test void failsClosedForDisabledMissingSecretOrWrongOwner(){config.enabled=false;assertEquals(404,assertThrows(TagtogException.class,config::scope).status);config.enabled=true;config.secret="short";assertEquals(503,assertThrows(TagtogException.class,config::scope).status);config.secret=SECRET;owner(4,"CRM",CRM);assertEquals(503,assertThrows(TagtogException.class,config::scope).status);owner(3,"EMS",CRM);assertThrows(TagtogException.class,config::scope);}
    @Test void rejectsAliasedOrInvalidDatasetNamespaces(){config.pmsDataset=CRM.toString();assertThrows(TagtogException.class,config::scope);config.pmsDataset=PMS.toString();config.emsDataset="invalid";assertThrows(TagtogException.class,config::scope);}
    @Test void rejectsLargePayloadAndNonHexSignature()throws Exception{assertEquals(413,assertThrows(TagtogException.class,()->config.verify("a".repeat(2_000_001),TIME,"f".repeat(64),"POST",PATH)).status);assertEquals(403,assertThrows(TagtogException.class,()->config.verify(BODY,TIME,"G".repeat(64),"POST",PATH)).status);}
    @Test void importDoesNotRequireEmsAndRejectsScopedOrUnsignedRequests() throws Exception {
        config.emsDataset = "";
        String path = "/api/integrations/tagtog/project-import/access";
        assertEquals(PMS, config.verifyImport("",TIME,sign("",TIME,"GET",path),"GET",path).pmsDatasetId());
        assertThrows(TagtogException.class,config::scope);
        assertThrows(TagtogException.class,() -> config.verifyImport("",TIME,"f".repeat(64),"GET",path));
        config.scoped = true;
        assertThrows(TagtogException.class,() -> config.verifyImport("",TIME,sign("",TIME,"GET",path),"GET",path));
    }
    @Test void everyActiveLiquibaseProfileIncludesConnectorTables()throws Exception{String connector="db/changelog/changes/changelog-crm-project-connector.yml";for(String profile:List.of("postgres","prod","test")){var properties=new Properties();try(var input=getClass().getClassLoader().getResourceAsStream("application-"+profile+".properties")){assertNotNull(input,profile);properties.load(input);}String master=properties.getProperty("spring.liquibase.change-log").replace("classpath:","");try(var input=getClass().getClassLoader().getResourceAsStream(master)){assertNotNull(input,master);assertTrue(new String(input.readAllBytes(),StandardCharsets.UTF_8).contains("file: "+connector),profile+" must create connector tables before serving link APIs");}}try(var input=getClass().getClassLoader().getResourceAsStream(connector)){assertNotNull(input);}}
}
