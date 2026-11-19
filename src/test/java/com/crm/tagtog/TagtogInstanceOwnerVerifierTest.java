package com.crm.tagtog;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class TagtogInstanceOwnerVerifierTest {
    private TagtogProperties config;
    private JdbcTemplate database;
    private TagtogInstanceOwnerVerifier verifier;
    @BeforeEach void setup() {
        config=new TagtogProperties();config.enabled=true;config.companyId=7L;
        config.clientId="crm-test";config.clientSecret="test-secret-".repeat(4);config.issuer="https://iam.example.test";
        database=mock(JdbcTemplate.class);verifier=new TagtogInstanceOwnerVerifier(config,database);
    }
    @Test void exactDatabaseCompanyAndApplicationAreRequiredWithoutClaimingTheDatabase() {
        when(database.queryForList(TagtogInstanceOwnerVerifier.QUERY)).thenReturn(List.of(owner(7,"CRM")));
        assertDoesNotThrow(()->verifier.verify());
        for(var rows:List.of(List.<Map<String,Object>>of(),List.of(owner(8,"CRM")),List.of(owner(7,"PMS")),List.of(owner(7,"CRM"),owner(7,"CRM")))) {
            when(database.queryForList(TagtogInstanceOwnerVerifier.QUERY)).thenReturn(rows);
            assertThrows(IllegalStateException.class,()->verifier.verify());
        }
        verify(database,never()).execute(anyString());
    }
    @Test void missingMarkerOrUnconfiguredCompanyFailsClosed() {
        when(database.queryForList(TagtogInstanceOwnerVerifier.QUERY)).thenThrow(new RuntimeException("sensitive database detail"));
        var failure=assertThrows(IllegalStateException.class,()->verifier.verify());
        assertFalse(failure.getMessage().contains("sensitive"));
        config.companyId=0L;assertThrows(TagtogException.class,()->verifier.verify());
    }
    @Test void standaloneModeDoesNotClaimOrReadAnyCompanyMarker() {
        config.enabled=false;verifier.verify();verifyNoInteractions(database);
    }
    private Map<String,Object> owner(long company,String application) {
        return Map.of("id",1,"application",application,"company_id",company,"dataset_id",UUID.fromString("96eb963f-12cc-4e70-9221-c2f68be618cf"));
    }
}
