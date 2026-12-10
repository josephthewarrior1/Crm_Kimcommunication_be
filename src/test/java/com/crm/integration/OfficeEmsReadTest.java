package com.crm.integration;

import com.crm.domain.AppUser;
import com.crm.domain.Role;
import com.crm.tagtog.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class OfficeEmsReadTest {
    final ObjectMapper json = new ObjectMapper();
    final TagtogService login = mock(TagtogService.class);
    final ProjectConnectorConfig config = mock(ProjectConnectorConfig.class);
    final OfficeEmsReadClient.Office scope = new OfficeEmsReadClient.Office(2, UUID.randomUUID(), UUID.randomUUID());
    final org.springframework.jdbc.core.JdbcTemplate jdbc = mock(org.springframework.jdbc.core.JdbcTemplate.class);
    final OfficeEmsReadClient client = new OfficeEmsReadClient(login, config, json, jdbc);

    OfficeEmsReadTest() {
        config.emsDataset = scope.emsDatasetId().toString();
        when(jdbc.queryForList("SELECT id,application,company_id,dataset_id FROM tagtog.instance_owner"))
                .thenReturn(List.of(Map.of("id",1,"application","CRM","company_id",2,"dataset_id",scope.datasetId())));
        client.sharedRegistry = "";
        client.secret = "a".repeat(40);
        config.clock = java.time.Clock.systemUTC();
    }
    void identity(Role role, long office, String... apps) {
        var user = AppUser.builder().id(9L).roles(Set.of(role)).build();
        var access = json.valueToTree(Map.of("actorType","HUMAN","active",true,"hasSystemAccess",true,
                "user", Map.of("id",15), "companyId",office, "officeApplications",apps));
        when(login.identity("t".repeat(43))).thenReturn(new TagtogService.NativeIdentity(user, null, access, "15"));
    }

    @Test void adminNeedsBothActiveOfficeProductsAndTheSameOffice() {
        identity(Role.ADMIN,2,"CRM","EMS");
        assertEquals(9L, client.authorize("Bearer " + "t".repeat(43)).actorId());
        identity(Role.ADMIN,2,"CRM"); assertEquals("EMS_PACKAGE_REQUIRED", denialCode());
        identity(Role.MANAGER,2,"CRM","EMS"); assertEquals("CRM_ADMIN_REQUIRED", denialCode());
        identity(Role.ADMIN,3,"CRM","EMS"); assertEquals("CRM_OFFICE_ACCESS_DENIED", denialCode());
        identity(Role.ADMIN,2); assertEquals("EMS_READ_UNAVAILABLE", denialCode());
    }

    private String denialCode() {
        return assertThrows(TagtogException.class, () -> client.authorize("Bearer " + "t".repeat(43))).code;
    }

    @Test void checksReturnedTenantDatasetAndSelectedEventBeforeExposingParticipants() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        String path = "/api/integrations/tagtog/crm-admin/ems-read";
        var source = new java.util.concurrent.atomic.AtomicReference<Map<String,Object>>(Map.of("companyId",2,"datasetId",scope.emsDatasetId(),
                "event", Map.of("id",42), "registrations",List.of(Map.of("registrationId",3,"fullName","Fixture QA","status","ACCEPTED"))));
        server.createContext(path,exchange -> {
            byte[] response = json.writeValueAsBytes(Map.of("data",source.get()));
            exchange.sendResponseHeaders(200,response.length);
            try(var out=exchange.getResponseBody()){out.write(response);}
        });
        server.start();
        try {
            client.readUrl = "http://127.0.0.1:" + server.getAddress().getPort()+path;
            var actor = new OfficeEmsReadClient.Access(scope,9);
            assertEquals(1,client.registrations(actor,scope.emsDatasetId(),42).size());
            assertThrows(TagtogException.class, () -> client.registrations(actor, UUID.randomUUID(),42));
            assertThrows(TagtogException.class, () -> client.registrations(actor,scope.emsDatasetId(),41));
            source.set(Map.of("companyId",3,"datasetId",scope.emsDatasetId(),"event",Map.of("id",42),"registrations",List.of()));
            assertThrows(TagtogException.class, () -> client.registrations(actor,scope.emsDatasetId(),42));
        } finally { server.stop(0); }
    }
}
