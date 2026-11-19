package com.crm.integration;

import com.crm.config.GlobalExceptionHandler;
import com.crm.domain.AppUser;
import com.crm.domain.Role;
import com.crm.tagtog.TagtogService;
import com.crm.tagtog.TagtogServiceScope;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

class ProjectConnectorClassificationControllerTest {
    private final ProjectConnectorConfig config=mock(ProjectConnectorConfig.class);
    private final ProjectConnectorClassificationService service=mock(ProjectConnectorClassificationService.class);
    private final TagtogService login=mock(TagtogService.class);private final ObjectMapper json=new ObjectMapper();
    private final AppUser actor=AppUser.builder().id(7L).roles(Set.of(Role.ADMIN)).build();
    private MockMvc mvc;private static final String BASE="/api/integrations/tagtog/projects/101/classification";
    @BeforeEach void setup(){when(login.authorize(any(),anyString(),anyString())).thenReturn(actor);when(login.identity(any())).thenReturn(new TagtogService.NativeIdentity(actor,null,null,"7"));when(service.preview(anyLong(),anyString(),any())).thenReturn(Map.of("canApply",true));mvc=MockMvcBuilders.standaloneSetup(new ProjectConnectorClassificationController(config,service,login,json)).setControllerAdvice(new GlobalExceptionHandler()).build();}
    private int status(String path,Object body)throws Exception{return mvc.perform(post(BASE+path).header("Authorization","Bearer "+"t".repeat(43)).header("X-Tagtog-Connector-Time","1794484800").header("X-Tagtog-Connector-Signature","a".repeat(64)).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body))).andReturn().getResponse().getStatus();}
    @Test void humanAdministratorPreviewVerifiesExactSignedBodyAndRoute()throws Exception{var body=Map.of("destination","PARTICIPANT");assertEquals(200,status("/preview",body));verify(config).verify(json.writeValueAsString(body),"1794484800","a".repeat(64),"POST",BASE+"/preview");verify(service).preview(101,"PARTICIPANT",actor);}
    @Test void managersViewersAndMachineAdministratorsCannotChooseHumanClassification()throws Exception{for(Role role:List.of(Role.MANAGER,Role.USER)){actor.setRoles(Set.of(role));assertEquals(403,status("/preview",Map.of("destination","COMPANY")));}actor.setRoles(Set.of(Role.ADMIN));when(login.identity(any())).thenReturn(new TagtogService.NativeIdentity(actor,mock(TagtogServiceScope.class),null,"7"));assertEquals(403,status("/preview",Map.of("destination","COMPANY")));verifyNoInteractions(service);}
    @Test void wrongCaseUnknownCompanyAndMissingOrNonintegerVersionAreRejectedBeforeBusinessService()throws Exception{for(Object destination:List.of("company","BOTH",List.of("COMPANY"),1)){assertEquals(400,status("/preview",Map.of("destination",destination)));}assertEquals(400,status("/preview",Map.of("destination","COMPANY","companyId",8)));for(Object version:List.of("1",1.5,new java.math.BigInteger("9223372036854775808"))){assertEquals(400,status("/apply",Map.of("destination","COMPANY","expectedVersion",version,"reviewHash","a".repeat(64),"expiresAt","2026-11-12T10:05:00Z")));}assertEquals(400,status("/apply",Map.of("destination","COMPANY")));verifyNoInteractions(service);}
}
