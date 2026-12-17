package com.crm.tagtog;

import com.crm.domain.Role;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class TagtogOfficeStaffProvisionTest {
    private static final String AUTH = "Bearer local-office-fixture";
    private static final String PATH = "/api/tagtog/office/staff/41/provision";
    private static final String OWNER = """
            {"id":5,"status":"ACTIVE","officeAdmin":true,"actorType":"HUMAN","company":{"id":7}}
            """;
    private static final String MEMBER = """
            {"id":41,"status":"ACTIVE","officeAdmin":false,"fullName":" QA Staff ",
             "email":" QA.Staff@office.example.test ","packageAccess":{"mode":"RESTRICTED","applications":["CRM"]}}
            """;

    private final List<String> requests = new CopyOnWriteArrayList<>();
    private final TagtogInstanceOwnerVerifier owner = mock(TagtogInstanceOwnerVerifier.class);
    private final TagtogAccountManagementService accounts = mock(TagtogAccountManagementService.class);
    private final ObjectMapper json = new ObjectMapper();
    private HttpServer server;
    private TagtogProperties config;
    private TagtogStaffProvisionController api;
    private volatile String actor = OWNER;
    private volatile String directory = directory(MEMBER, 7, "[\"CRM\"]");
    private volatile int directoryStatus = 200;

    @BeforeEach void setUp() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            requests.add(exchange.getRequestMethod() + " " + path + " " + exchange.getRequestHeaders().getFirst("Authorization"));
            String value = "/api/me".equals(path) ? actor : directory;
            int status = "/api/me".equals(path) ? 200 : directoryStatus;
            byte[] body = ("{\"data\":" + value + "}").getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, body.length);
            try (var output = exchange.getResponseBody()) {
                output.write(body);
            }
        });
        server.start();
        config = new TagtogProperties();
        config.enabled = true;
        config.companyId = 7L;
        config.clientId = "crm-local";
        config.clientSecret = "office-fixture-secret-for-crm-verification";
        config.issuer = "http://127.0.0.1:19820";
        config.iamBaseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
        api = new TagtogStaffProvisionController(new TagtogIamClient(config), owner, accounts);
    }

    @AfterEach void tearDown() {
        if (server != null) server.stop(0);
    }

    @Test void provisionsAPicAfterExactOfficeOwnerAndTargetAreVerified() {
        var identity = new TagtogIamClient.StaffIdentity(5, "qa.staff@office.example.test", "QA Staff");
        var profile = Map.<String,Object>of("subject", "41", "crmUserId", 91, "active", true, "roles", List.of("MANAGER"));
        when(accounts.onboard("41", identity, null, Role.MANAGER)).thenReturn(profile);
        var response = api.provisionOfficeStaff("41", AUTH, Map.of(), null);
        assertEquals(profile, response.getBody());
        assertEquals("no-store", response.getHeaders().getCacheControl());
        assertEquals(List.of("GET /api/me " + AUTH, "GET /api/office/staff " + AUTH), requests);
        var order = inOrder(owner, accounts);
        order.verify(owner).verify();
        order.verify(accounts).onboard("41", identity, null, Role.MANAGER);
    }

    @Test void acceptsFollowPackageAndPreservesNativeReviewOutcome() {
        directory = directory(MEMBER.replace("\"RESTRICTED\"", "\"FOLLOW_PACKAGE\"").replace("[\"CRM\"]", "[]"), 7, "[\"PMS\",\"CRM\"]");
        var identity = new TagtogIamClient.StaffIdentity(5, "qa.staff@office.example.test", "QA Staff");
        var review = Map.<String,Object>of("subject", "41", "state", "review", "candidateId", 91);
        when(accounts.onboard("41", identity, null, Role.MANAGER)).thenReturn(review);
        assertEquals(review, api.provisionOfficeStaff("41", AUTH, Map.of(), json.createObjectNode()).getBody());
        verify(accounts).onboard("41", identity, null, Role.MANAGER);
    }

    @Test void acceptsOnlyOrdinaryInitialRolesAndNeverAcceptsAChosenNativeId() {
        var identity = new TagtogIamClient.StaffIdentity(5, "qa.staff@office.example.test", "QA Staff");
        for (Role role : List.of(Role.USER, Role.MANAGER)) {
            api.provisionOfficeStaff("41", AUTH, Map.of(), json.createObjectNode().put("initialRole", role.name()));
            verify(accounts).onboard("41", identity, null, role);
        }
    }

    @Test void rejectsAdminRoleCandidateAndQueryParametersBeforeAnyIamCall() throws Exception {
        for (String body : List.of("{\"initialRole\":\"ADMIN\"}", "{\"existingUserId\":22}", "[]", "null",
                "{\"initialRole\":\"USER\",\"existingUserId\":22}", "{\"initialRole\":\"SUPER_ADMIN\"}",
                "{\"initialRole\":null}", "{\"initialRole\":true}", "{\"role\":\"MANAGER\"}")) {
            var input = json.readTree(body);
            assertEquals(400, assertThrows(TagtogException.class,
                    () -> api.provisionOfficeStaff("41", AUTH, Map.of(), input)).status);
        }
        assertEquals(400, assertThrows(TagtogException.class,
                () -> api.provisionOfficeStaff("41", AUTH, Map.of("role", "ADMIN"), null)).status);
        assertTrue(requests.isEmpty());
        verify(accounts).canAssignOfficeAdmin();
        verifyNoMoreInteractions(accounts);
        verifyNoInteractions(owner);
    }

    @Test void adminRequiresAnEnabledOfficeAndAnExactOwnerAndStaffMatch() {
        when(accounts.canAssignOfficeAdmin()).thenReturn(true);
        var admin = json.createObjectNode().put("initialRole", "ADMIN");
        var identity = new TagtogIamClient.StaffIdentity(5, "qa.staff@office.example.test", "QA Staff");
        api.provisionOfficeStaff("41", AUTH, Map.of(), admin);
        var order = inOrder(owner, accounts);
        order.verify(owner).verify();
        order.verify(accounts).onboard("41", identity, null, Role.ADMIN);
        actor = OWNER.replace("\"id\":7", "\"id\":8");
        assertEquals(403, assertThrows(TagtogException.class,
                () -> api.provisionOfficeStaff("41", AUTH, Map.of(), admin)).status);
        verify(accounts, times(1)).onboard(anyString(), any(), any(), any());
    }

    @Test void rejectsMissingCredentialsNonOwnersForeignOwnersAndSelf() {
        assertDenied("41", null, 401);
        actor = OWNER.replace("\"officeAdmin\":true", "\"officeAdmin\":false");
        assertDenied("41", AUTH, 403);
        actor = OWNER.replace("\"id\":7", "\"id\":8");
        assertDenied("41", AUTH, 403);
        actor = OWNER.replace("\"HUMAN\"", "\"SERVICE\"");
        assertDenied("41", AUTH, 403);
        actor = OWNER.replace("\"ACTIVE\"", "\"INACTIVE\"");
        assertDenied("41", AUTH, 401);
        actor = OWNER;
        assertDenied("5", AUTH, 403);
        assertEquals(5, requests.size());
        assertTrue(requests.stream().allMatch(request -> request.equals("GET /api/me " + AUTH)));
    }

    @Test void deniesRevokedOfficeOwnerAndNonEntitledOrAmbiguousStaff() {
        directoryStatus = 403;
        assertDenied("41", AUTH, 403);
        directoryStatus = 200;
        directory = directory(MEMBER, 7, "[\"PMS\"]");
        assertDenied("41", AUTH, 403);
        directory = directory(MEMBER, 8, "[\"CRM\"]");
        assertDenied("41", AUTH, 403);
        directory = directory(MEMBER.replace("\"ACTIVE\"", "\"INACTIVE\""), 7, "[\"CRM\"]");
        assertDenied("41", AUTH, 403);
        directory = directory(MEMBER.replace("\"officeAdmin\":false", "\"officeAdmin\":true"), 7, "[\"CRM\"]");
        assertDenied("41", AUTH, 403);
        directory = directory(MEMBER.replace("RESTRICTED", "FOLLOW_PACKAGE"), 7, "[\"CRM\"]");
        assertDenied("41", AUTH, 403);
        directory = directory(MEMBER.replace("[\"CRM\"]", "[\"PMS\"]"), 7, "[\"CRM\"]");
        assertDenied("41", AUTH, 403);
        directory = directory(MEMBER, 7, "[\"CRM\"]");
        assertDenied("42", AUTH, 403);
        directory = directory(MEMBER + "," + MEMBER, 7, "[\"CRM\"]");
        assertDenied("41", AUTH, 503);
    }

    @Test void filterLetsOnlyExactOfficeOperationsUseDedicatedIamAuthentication() throws Exception {
        var nativeSessions = mock(TagtogService.class);
        var filter = new TagtogAccessFilter(config, nativeSessions, json);
        var exact = new MockHttpServletRequest("POST", PATH);
        var chain = new MockFilterChain();
        filter.doFilter(exact, new MockHttpServletResponse(), chain);
        assertSame(exact, chain.getRequest());
        String rolePath = PATH.replace("/provision", "/role");
        for (String method : List.of("GET", "PUT")) {
            var role = new MockHttpServletRequest(method, rolePath);
            var roleChain = new MockFilterChain();
            filter.doFilter(role, new MockHttpServletResponse(), roleChain);
            assertSame(role, roleChain.getRequest());
        }
        verifyNoInteractions(nativeSessions);
        when(nativeSessions.authorize(isNull(), anyString(), anyString()))
                .thenThrow(new TagtogException(401, "CRM_LOGIN_REQUIRED", "A CRM session is required"));

        for (String invalidPath : List.of(PATH + "/", PATH.replace("/41/", "/0/"), PATH + "/extra")) {
            var response = new MockHttpServletResponse();
            filter.doFilter(new MockHttpServletRequest("POST", invalidPath), response, new MockFilterChain());
            assertEquals(401, response.getStatus());
        }
        var response = new MockHttpServletResponse();
        filter.doFilter(new MockHttpServletRequest("GET", PATH), response, new MockFilterChain());
        assertEquals(401, response.getStatus());
        for (String method : List.of("POST", "DELETE", "PATCH")) {
            var denied = new MockHttpServletResponse();
            filter.doFilter(new MockHttpServletRequest(method, rolePath), denied, new MockFilterChain());
            assertEquals(401, denied.getStatus());
        }
        for (String invalid : List.of(rolePath + "/", rolePath + "/update",rolePath.replace("/41/", "/0/"))) {
            var denied = new MockHttpServletResponse();
            filter.doFilter(new MockHttpServletRequest("PUT", invalid), denied, new MockFilterChain());
            assertEquals(401, denied.getStatus());
        }
    }

    private void assertDenied(String subject, String authorization, int expectedStatus) {
        assertEquals(expectedStatus, assertThrows(TagtogException.class,
                () -> api.provisionOfficeStaff(subject, authorization, Map.of(), null)).status);
        verifyNoInteractions(owner, accounts);
    }

    private static String directory(String members, int company, String applications) {
        return "{\"company\":{\"id\":" + company + "},\"applications\":" + applications + ",\"users\":[" + members + "]}";
    }
}
