package com.crm.tagtog;

import com.crm.controller.CompanyController;
import com.crm.domain.*;
import com.crm.repository.*;
import com.crm.service.SecurityHelper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.*;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Proves central app entry cannot replace native CRM action permissions. */
class TagtogHumanNativeAuthorizationTest {
    final ObjectMapper json = new ObjectMapper();
    final TagtogProperties config = new TagtogProperties();
    final TagtogIamClient iam = mock(TagtogIamClient.class);
    final TagtogIdentityRepository identities = mock(TagtogIdentityRepository.class);
    final SessionTokenRepository sessions = mock(SessionTokenRepository.class);
    final UserRepository users = mock(UserRepository.class);
    final CompanyRepository companies = mock(CompanyRepository.class);
    static final String TOKEN = "t".repeat(43), SID = "s".repeat(43);
    TagtogService service;
    AppUser user;
    SessionToken session;
    ObjectNode grant;
    MockMvc mvc;

    @BeforeEach void setup() throws Exception {
        config.enabled = true; config.companyId = 7L; config.issuer = "http://127.0.0.1:8181";
        config.iamBaseUrl = config.issuer; config.clientId = "crm-local"; config.clientSecret = "test-only-secret-".repeat(3);
        config.redirectUri = "http://127.0.0.1:8188/api/tagtog/callback";
        service = new TagtogService(config, iam, identities, sessions, users, org.mockito.Mockito.mock(com.crm.service.AuditLogService.class));
        user = AppUser.builder().id(17L).username("existing-native-user").roles(Set.of(Role.MANAGER)).allowedEventIds(Set.of(88L)).build();
        var link = new TagtogIdentityLink(); link.setIssuer(config.issuer); link.setSubject("41"); link.setCrmUserId(17L); link.setLinkVersion("00000000-0000-4000-8000-000000000041");
        when(identities.findByIssuerAndSubject(config.issuer, "41")).thenReturn(Optional.of(link));
        session = new SessionToken(); session.setUser(user); session.setTokenHash(TagtogService.digest(TOKEN));
        session.setExpiresAt(LocalDateTime.now(ZoneOffset.UTC).plusMinutes(10)); session.setTagtogExpiresAt(Instant.now().plusSeconds(600));
        session.setTagtogIssuer(config.issuer); session.setTagtogSubject("41"); session.setTagtogSessionId(SID);
        session.setTagtogCompanyId(7L); session.setTagtogMappingVersion(link.getLinkVersion());
        when(sessions.findByTokenHash(TagtogService.digest(TOKEN))).thenReturn(Optional.of(session));
        grant = (ObjectNode) json.readTree("{\"actorType\":\"HUMAN\",\"companyId\":7,\"active\":true,\"hasSystemAccess\":true,\"user\":{\"id\":41},\"permissions\":[{\"systemCode\":\"CRM\",\"featureCode\":\"workspace\",\"canView\":true,\"canCreate\":false,\"canEdit\":false,\"canDelete\":false}]}");
        when(iam.check("41", SID)).thenReturn(grant);
        when(companies.save(any())).thenAnswer(invocation -> { Company c = invocation.getArgument(0); c.setId(42L); return c; });
        var security = new SecurityHelper();
        ReflectionTestUtils.setField(security, "tagtogConfig", config);
        ReflectionTestUtils.setField(security, "tagtogService", service);
        var controller = new CompanyController();
        ReflectionTestUtils.setField(controller, "securityHelper", security);
        ReflectionTestUtils.setField(controller, "companyRepository", companies);
        ReflectionTestUtils.setField(controller, "groupRepository", mock(GroupRepository.class));
        mvc = MockMvcBuilders.standaloneSetup(controller).addFilters(new TagtogAccessFilter(config, service, json)).build();
    }

    @Test void nativeManagerCreatesCompanyWithoutCentralCrudDuplication() throws Exception {
        mvc.perform(post("/api/companies").header("Authorization", "Bearer " + TOKEN).contentType("application/json").content("{\"name\":\"Native business fixture\"}"))
                .andExpect(status().isOk());
        verify(companies).save(any());
    }

    @Test void centralFullCrudCannotPromoteNativeViewer() throws Exception {
        user.setRoles(Set.of(Role.USER)); centralCrud(true);
        assertCompanyDenied(403); verifyNoInteractions(companies);
    }

    @Test void expiredRevokedForeignCompanyAndMissingApplicationStayClosed() throws Exception {
        session.setTagtogExpiresAt(Instant.now().minusSeconds(1)); assertCompanyDenied(401);
        session.setTagtogExpiresAt(Instant.now().plusSeconds(600)); session.setTagtogRevoked(true); assertCompanyDenied(401);
        session.setTagtogRevoked(false); grant.put("companyId", 8); assertCompanyDenied(403);
        grant.put("companyId", 7); grant.put("hasSystemAccess", false); assertCompanyDenied(403);
        grant.put("hasSystemAccess", true); grant.put("active", false); assertCompanyDenied(401);
        verifyNoInteractions(companies);
    }

    @Test void nativeWriterNeedsNoCentralFeatureDefinitionButStillNeedsItsNativeIdentity() throws Exception {
        ((ObjectNode) grant.path("permissions").get(0)).put("canView", false);
        mvc.perform(post("/api/companies").header("Authorization", "Bearer " + TOKEN).contentType("application/json").content("{\"name\":\"Native fixture\"}"))
                .andExpect(status().isOk());
        grant.remove("permissions");
        mvc.perform(post("/api/companies").header("Authorization", "Bearer " + TOKEN).contentType("application/json").content("{\"name\":\"Native fixture\"}"))
                .andExpect(status().isOk());
        user.setRoles(Set.of()); assertCompanyDenied(403);
        verify(companies, times(2)).save(any());
    }

    @Test void mutatingLegacyFlagReadsRetainTheirExistingStrictGate() {
        assertEquals(403, assertThrows(TagtogException.class, () -> service.authorize(TOKEN, "GET", "/api/flagged-identities")).status);
        assertEquals(403, assertThrows(TagtogException.class, () -> service.authorize(TOKEN, "HEAD", "/api/flagged-identities/")).status);
    }

    @Test void nativeAdminCanReadFlagsWithAppEntitlementAndNoCentralCrud() {
        user.setRoles(Set.of(Role.ADMIN));
        grant.remove("permissions");
        for (String method : java.util.List.of("GET", "HEAD")) {
            for (String route : java.util.List.of("/list", "/filter-options", "/snapshot")) {
                assertEquals(user, service.authorize(TOKEN, method, "/api/flagged-identities" + route));
            }
        }

        grant.put("hasSystemAccess", false);
        assertEquals(403, assertThrows(TagtogException.class,
                () -> service.authorize(TOKEN, "GET", "/api/flagged-identities/list")).status);
    }

    @Test void serviceIdentityNeverAcquiresGeneralNativeCrmAccess() throws Exception {
        var machine = TagtogServiceScopeTest.machine("SYNC", 7);
        grant.set("actorType", machine.get("actorType")); grant.set("serviceScope", machine.get("serviceScope"));
        assertEquals(403, assertThrows(TagtogException.class, () -> service.authorize(TOKEN, "POST", "/api/integrations/tagtog/projects/apply")).status);
        centralCrud(true);
        assertEquals(403, assertThrows(TagtogException.class, () -> service.authorize(TOKEN, "POST", "/api/companies")).status);
    }

    void centralCrud(boolean enabled) {
        ObjectNode p = (ObjectNode) grant.path("permissions").get(0);
        p.put("canCreate", enabled); p.put("canEdit", enabled); p.put("canDelete", enabled);
    }
    void assertCompanyDenied(int expected) throws Exception {
        mvc.perform(post("/api/companies").header("Authorization", "Bearer " + TOKEN).contentType("application/json").content("{\"name\":\"Must not be saved\"}"))
                .andExpect(status().is(expected));
    }
}
