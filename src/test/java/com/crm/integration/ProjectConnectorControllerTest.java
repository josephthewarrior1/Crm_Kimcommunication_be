package com.crm.integration;

import com.crm.config.GlobalExceptionHandler;
import com.crm.domain.*;
import com.crm.tagtog.TagtogService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.*;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

class ProjectConnectorControllerTest {
    private MockMvc mvc;private ProjectConnectorConfig config;private ProjectConnectorService service;private TagtogService login;private ObjectMapper json;private AppUser actor;private ProjectConnectorBackgroundAccess background;
    private static final String PREFIX="/api/integrations/tagtog/projects";
    @BeforeEach void setup(){config=mock(ProjectConnectorConfig.class);service=mock(ProjectConnectorService.class);login=mock(TagtogService.class);json=new ObjectMapper();actor=AppUser.builder().id(7L).roles(Set.of(Role.ADMIN)).build();when(login.authorize(any(),anyString(),anyString())).thenReturn(actor);when(service.preview(any(),any())).thenReturn(Map.of("canApply",true));background=mock(ProjectConnectorBackgroundAccess.class);mvc=MockMvcBuilders.standaloneSetup(new ProjectConnectorController(config,service,login,json,background)).setControllerAdvice(new GlobalExceptionHandler()).build();}
    private LinkedHashMap<String,Object> body(){var b=new LinkedHashMap<String,Object>();b.put("sourceProjectId",10);b.put("sourceHash","a".repeat(64));b.put("expectedVersion",0);b.put("emsEventId",null);b.put("project",Map.of("name","Example","dateStart","2026-11-04","dateEnd","2026-11-05"));b.put("registrations",List.of());b.put("contactLinks",List.of());return b;}
    private int postStatus(Map<String,Object> body)throws Exception{return mvc.perform(post(PREFIX+"/preview").header("Authorization","Bearer "+"a".repeat(43)).header("X-Tagtog-Connector-Time","1793764800").header("X-Tagtog-Connector-Signature","a".repeat(64)).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body))).andReturn().getResponse().getStatus();}
    @Test void previewAllowsEmptyRosterBeforeEmsCreationAndVerifiesRawSignature()throws Exception{var b=body();assertEquals(200,postStatus(b));verify(config).verify(json.writeValueAsString(b),"1793764800","a".repeat(64),"POST",PREFIX+"/preview");verify(service).preview(any(),same(actor));}
    @Test void rejectsFractionalStringMissingOrOverflowVersionBeforeService()throws Exception{for(Object version:List.of(0.5,"0",new java.math.BigInteger("9223372036854775808"))){var b=body();b.put("expectedVersion",version);assertEquals(400,postStatus(b));}var absent=body();absent.remove("expectedVersion");assertEquals(400,postStatus(absent));verifyNoInteractions(service);}
    @Test void rejectsFractionalNestedRegistrationIds()throws Exception{var b=body();b.put("registrations",List.of(Map.of("registrationId",1.5,"fullName","Example","status","PENDING")));assertEquals(400,postStatus(b));verifyNoInteractions(service);}
    @Test void nativeUserCannotImportEvenIfCentralLoginIsMockedAsAuthorized()throws Exception{actor.setRoles(Set.of(Role.USER));assertEquals(403,postStatus(body()));verifyNoInteractions(service);}
    @Test void unsetLinkReturnsExplicitJsonNullAndRequiresEmptyBodyGetSignature()throws Exception{var response=mvc.perform(get(PREFIX+"/10/link").header("X-Tagtog-Connector-Time","1793764800").header("X-Tagtog-Connector-Signature","a".repeat(64))).andReturn().getResponse();assertEquals(200,response.getStatus());assertEquals("null",response.getContentAsString());assertNotNull(response.getContentType());assertTrue(response.getContentType().startsWith("application/json"));verify(config).verify("","1793764800","a".repeat(64),"GET",PREFIX+"/10/link");verify(service).link(10);}
    @Test void machineBindingDenialStopsExistingConnectorBeforeAnyBusinessCall()throws Exception{doThrow(new com.crm.tagtog.TagtogException(403,"CONNECTOR_SERVICE_SCOPE_DENIED","Denied")).when(background).check(any(),any(),eq(false));assertEquals(403,postStatus(body()));verifyNoInteractions(service);}
}
