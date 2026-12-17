package com.crm.tagtog;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.annotation.EnableTransactionManagement;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

public class TagtogStaffRoleTest {
    private static final String PATH = "/api/tagtog/admin/links/26/role";
    private static final String AUTH = "Bearer portal-admin";
    private static final String OFFICE_PATH = "/api/tagtog/office/staff/26/role";
    private static final String OFFICE_AUTH = "Bearer office-owner";
    private static final String OWNER = """
            {"id":2,"status":"ACTIVE","officeAdmin":true,"actorType":"HUMAN","company":{"id":7}}
            """;
    private static final String DIRECTORY = """
            {"company":{"id":7},"applications":["CRM","PMS"],"users":[
              {"id":26,"status":"ACTIVE","officeAdmin":false,"fullName":"QA staff","email":"qa@example.test",
              "packageAccess":{"mode":"RESTRICTED","applications":["CRM"]}}]}
            """;
    private static final String ADMIN = """
            {"active":true,"platformAdmin":true,"hasSystemAccess":true,"companyId":null,
             "user":{"id":10,"roles":[{"code":"SUPER_ADMIN"}]}}
            """;
    private static final String STAFF = """
            {"subject":"26","companyId":7,"applications":["CRM"]}
            """;
    private final ObjectMapper json = new ObjectMapper();
    private final AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
    private final DriverManagerDataSource source = new DriverManagerDataSource(
            "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1", "sa", "");
    private final JdbcTemplate db = new JdbcTemplate(source);
    private final TagtogProperties config = new TagtogProperties();
    private HttpServer iam;
    private MockMvc http;
    private volatile String caller = ADMIN;
    private volatile String staff = STAFF;
    private volatile int staffStatus = 200;
    private volatile String officeOwner = OWNER;
    private volatile String directory = DIRECTORY;

    @Configuration(proxyBeanMethods = false)
    @EnableTransactionManagement
    static class Transactions {}

    // H2 has no PostgreSQL advisory locks. This fixture exercises single-transaction behavior.
    public static void advisoryLock(int namespace, int key) {}
    public static void lockUsers() {}

    @BeforeEach void setup() throws Exception {
        iam = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        iam.createContext("/", exchange -> {
            String request = exchange.getRequestMethod() + " " + exchange.getRequestURI();
            boolean introspect = "POST /api/sso/introspect".equals(request)
                    && "portal-admin".equals(json.readTree(exchange.getRequestBody()).path("token").asText());
            boolean target = "GET /api/users/26/staff-entitlements?companyId=7".equals(request)
                    && AUTH.equals(exchange.getRequestHeaders().getFirst("Authorization"));
            boolean office = OFFICE_AUTH.equals(exchange.getRequestHeaders().getFirst("Authorization"));
            boolean me = office && "GET /api/me".equals(request);
            boolean roster = office && "GET /api/office/staff".equals(request);
            String content = me ? officeOwner : roster ? directory : introspect ? caller : staff;
            byte[] data = ("{\"data\":" + content + "}").getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(introspect || me || roster ? 200 : target ? staffStatus : 401, data.length);
            try (var out = exchange.getResponseBody()) { out.write(data); }
        });
        iam.start();
        config.enabled = true;
        config.companyId = 7L;
        config.clientId = "crm-local";
        config.clientSecret = "x".repeat(42);
        config.issuer = "fixture";
        config.iamBaseUrl = "http://127.0.0.1:" + iam.getAddress().getPort();
        config.roleManagementEnabled = true;
        context.register(Transactions.class);
        context.registerBean(DataSourceTransactionManager.class, () -> new DataSourceTransactionManager(source));
        context.registerBean(TagtogAccountManagementService.class, () -> new TagtogAccountManagementService(db, null, config));
        context.refresh();
        var api = new TagtogStaffProvisionController(new TagtogIamClient(config),
                new TagtogInstanceOwnerVerifier(config, db), context.getBean(TagtogAccountManagementService.class));
        http = MockMvcBuilders.standaloneSetup(api)
                .addFilters(new TagtogAccessFilter(config, mock(TagtogService.class), json)).build();
        db.execute("CREATE ALIAS pg_advisory_xact_lock FOR 'com.crm.tagtog.TagtogStaffRoleTest.advisoryLock'");
        db.execute("CREATE ALIAS crm_tagtog_lock_native_users FOR 'com.crm.tagtog.TagtogStaffRoleTest.lockUsers'");
        db.execute("CREATE SCHEMA tagtog");
        db.execute("CREATE TABLE tagtog.instance_owner(id bigint, application varchar, company_id bigint, dataset_id uuid)");
        db.update("INSERT INTO tagtog.instance_owner VALUES (1,'CRM',7,RANDOM_UUID())");
        db.execute("CREATE TABLE app_users(id bigint PRIMARY KEY)");
        db.execute("CREATE TABLE tagtog_identity_links(issuer varchar, subject varchar, crm_user_id bigint UNIQUE, " +
                "link_version varchar, management_suspended boolean, updated_at timestamp, PRIMARY KEY(issuer,subject))");
        db.execute("CREATE TABLE user_roles(user_id bigint, role varchar, PRIMARY KEY(user_id,role))");
        db.execute("CREATE TABLE user_allowed_events(user_id bigint, event_id bigint)");
        db.execute("CREATE TABLE tagtog_crm_account_changes(issuer varchar, subject varchar, native_id bigint, actor_subject bigint, action varchar)");
        db.update("INSERT INTO app_users VALUES (82),(83),(84)");
        db.update("INSERT INTO tagtog_identity_links VALUES ('fixture','26',82,'original',false,CURRENT_TIMESTAMP)," +
                "('fixture','27',83,'another',true,CURRENT_TIMESTAMP),('foreign','26',84,'other',false,CURRENT_TIMESTAMP)");
        db.update("INSERT INTO user_roles VALUES (82,'MANAGER'),(82,'USER'),(83,'ADMIN'),(84,'ADMIN')");
        db.update("INSERT INTO user_allowed_events VALUES (82,21),(82,22)");
    }

    @AfterEach void close() {
        if (iam != null) iam.stop(0);
        context.close();
    }

    @Test void officeAdminCanReadBeforeGrantButWritesRecheckGrantsAndVersions() throws Exception {
        directory = DIRECTORY.replace("[\"CRM\"]", "[]");
        var before = officeRead();
        assertEquals("MANAGER", before.path("role").asText());
        assertEquals(json.readTree("""
            [{"code":"USER","label":"User klien"},{"code":"MANAGER","label":"PIC kantor"}]
            """), before.path("options"));
        officeUpdate(before, "USER").andExpect(status().isForbidden());
        assertUnchanged();
        directory = DIRECTORY;
        officeUpdate(before, "MANAGER").andExpect(status().isOk());
        assertUnchanged();
        officeUpdate(before, "USER").andExpect(status().isOk())
                .andExpect(jsonPath("$.role").value("USER")).andExpect(jsonPath("$.options.length()").value(2));
        var after = officeRead();
        assertNotEquals(before.path("version"), after.path("version"));
        officeUpdate(before, "MANAGER").andExpect(status().isConflict());
        directory = DIRECTORY.replace("[\"CRM\"]", "[\"PMS\"]");
        officeUpdate(after, "MANAGER").andExpect(status().isForbidden());
        assertEquals(List.of("USER"), roles());
        directory = DIRECTORY;
        officeUpdate(after, "MANAGER").andExpect(status().isOk());
        assertEquals(List.of("MANAGER"), roles());
        assertEquals(List.of(21L,22L), db.queryForList("SELECT event_id FROM user_allowed_events WHERE user_id=82 ORDER BY event_id", Long.class));
        assertEquals(2, db.queryForObject("SELECT COUNT(*) FROM tagtog_crm_account_changes WHERE issuer='fixture' AND subject='26' AND native_id=82 AND actor_subject=2 AND action='role'", Integer.class));
    }

    @Test void enabledOfficePickerRetainsOnlyCurrentSessionsOfThisIdentityAndRequiresAnotherAdmin() throws Exception {
        config.officeAppAdmins = true;
        db.execute("""
                CREATE TABLE session_tokens(id int PRIMARY KEY, tagtog_issuer varchar, tagtog_subject varchar,
                    user_id bigint, tagtog_company_id bigint, tagtog_mapping_version varchar, tagtog_revoked boolean,
                    tagtog_session_id varchar, tagtog_expires_at timestamp with time zone, expires_at timestamp)
                """);
        for (int id=1; id<=10; id++) {
            db.update("""
                    INSERT INTO session_tokens VALUES (?,?,?,?,?,?,?,?,DATEADD('DAY',?,CURRENT_TIMESTAMP),
                      DATEADD('DAY',?,CURRENT_TIMESTAMP))
                    """,id,id==2?"other":"fixture",id==3?"31":"26",id==4?83:82,id==5?8:7,id==6?"stale":"original",
                    id==7,id==8?null:"fixture-session-"+id,id==9?-1:1,id==10?-1:1);
        }
        var before = officeRead();
        assertEquals(3,before.path("options").size());
        officeUpdate(before,"ADMIN").andExpect(status().isOk()).andExpect(jsonPath("$.role").value("ADMIN"));
        assertEquals(List.of("ADMIN"),roles());
        String version = db.queryForObject("SELECT link_version FROM tagtog_identity_links WHERE crm_user_id=82",String.class);
        assertNotEquals("original",version);
        assertEquals(List.of(1),db.queryForList("SELECT id FROM session_tokens WHERE tagtog_mapping_version=?",Integer.class,version));
        officeUpdate(before,"USER").andExpect(status().isConflict());
        var promoted = officeRead();
        officeUpdate(promoted,"MANAGER").andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("CRM_LAST_ADMIN"));
        db.update("UPDATE tagtog_identity_links SET management_suspended=false WHERE crm_user_id=83");
        officeUpdate(promoted,"MANAGER").andExpect(status().isOk());
        assertEquals(List.of("MANAGER"),roles());
        String next = db.queryForObject("SELECT link_version FROM tagtog_identity_links WHERE crm_user_id=82",String.class);
        assertNotEquals(version,next);
        assertEquals(List.of(1),db.queryForList("SELECT id FROM session_tokens WHERE tagtog_mapping_version=?",Integer.class,next));
        assertEquals(List.of(21L,22L), db.queryForList("SELECT event_id FROM user_allowed_events WHERE user_id=82 ORDER BY event_id",Long.class));
    }

    @Test void officeAdminCannotPromoteOrChangeProtectedProfiles() throws Exception {
        var before = officeRead();
        officeUpdate(before, "ADMIN").andExpect(status().isForbidden());
        assertUnchanged();
        db.update("INSERT INTO user_roles VALUES (82,'ADMIN')");
        db.update("UPDATE tagtog_identity_links SET management_suspended=false WHERE crm_user_id=83");
        var protectedProfile = officeRead();
        assertEquals("conflict", protectedProfile.path("state").asText());
        assertEquals("ADMIN", protectedProfile.path("role").asText());
        assertTrue(protectedProfile.path("options").isEmpty());
        officeUpdate(before, "MANAGER").andExpect(status().isForbidden());
        officeUpdate(protectedProfile, "USER").andExpect(status().isForbidden());
        assertEquals("ready", read().path("state").asText());
        assertEquals(List.of("ADMIN","MANAGER","USER"), roles());
    }

    @Test void officeProvisionDoesNotOverwriteExistingProfileAndMissingProfilesCanBePreviewed() throws Exception {
        http.perform(post(OFFICE_PATH.replace("/role","/provision")).header("Authorization", OFFICE_AUTH)
                        .contentType("application/json").content("{\"initialRole\":\"USER\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.crmUserId").value(82));
        assertUnchanged();
        db.update("UPDATE tagtog_identity_links SET management_suspended=true WHERE crm_user_id=82");
        var suspended = officeRead();
        assertEquals("inactive", suspended.path("state").asText());
        officeUpdate(suspended, "USER").andExpect(status().isConflict());
        db.update("DELETE FROM tagtog_identity_links WHERE crm_user_id=82");
        var missing = officeRead();
        assertEquals("missing", missing.path("state").asText());
        assertEquals(2, missing.path("options").size());
        officeUpdate(missing, "MANAGER").andExpect(status().isConflict());
        directory = DIRECTORY.replace("[\"CRM\"]", "[]");
        assertEquals(missing, officeRead());
    }

    @Test void officeRoleDeniesSelfPeersInactivePlatformForeignAndMissingOfficeScopes() throws Exception {
        var before = officeRead();
        for (String denied : List.of(OWNER.replace("true","false"), OWNER.replace("\"id\":2","\"id\":26"),
                OWNER.replace("\"id\":7","\"id\":8"), OWNER.replace("HUMAN","SERVICE"),
                OWNER.replace("\"officeAdmin\"", "\"platformAdmin\":true,\"officeAdmin\""))) {
            officeOwner = denied;
            assertOfficeForbidden(before);
        }
        officeOwner = OWNER;
        for (String denied : List.of(DIRECTORY.replace("false","true"), DIRECTORY.replace("ACTIVE","INACTIVE"),
                DIRECTORY.replace("\"id\":7","\"id\":8"), DIRECTORY.replace("\"id\":26","\"id\":28"),
                DIRECTORY.replace("\"id\":26","\"id\":26,\"companyId\":8"),
                DIRECTORY.replace("\"id\":26","\"id\":26,\"platformAdmin\":true"),
                DIRECTORY.replace("\"id\":26","\"id\":26,\"actorType\":\"SERVICE\""),
                DIRECTORY.replace("[\"CRM\",\"PMS\"]","[\"PMS\"]"))) {
            directory = denied;
            assertOfficeForbidden(before);
        }
        directory = DIRECTORY;
        http.perform(get(OFFICE_PATH)).andExpect(status().isUnauthorized());
        http.perform(get(OFFICE_PATH).header("Authorization", AUTH)).andExpect(status().isUnauthorized());
        http.perform(get(PATH).header("Authorization", OFFICE_AUTH)).andExpect(status().isUnauthorized());
        http.perform(get(OFFICE_PATH).header("Authorization", OFFICE_AUTH).param("companyId","7"))
                .andExpect(status().isUnprocessableEntity());
        http.perform(put(OFFICE_PATH).header("Authorization", OFFICE_AUTH).contentType("application/json")
                .content("{\"role\":\"USER\"}")).andExpect(status().isUnprocessableEntity());
        assertUnchanged();
    }

    private JsonNode officeRead() throws Exception {
        var result = http.perform(get(OFFICE_PATH).header("Authorization", OFFICE_AUTH))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store")).andReturn();
        return json.readTree(result.getResponse().getContentAsByteArray());
    }

    private ResultActions officeUpdate(JsonNode before, String role) throws Exception {
        return http.perform(put(OFFICE_PATH).header("Authorization", OFFICE_AUTH).contentType("application/json")
                .content(json.createObjectNode().put("role", role).set("version", before.path("version")).toString()));
    }

    private void assertOfficeForbidden(JsonNode before) throws Exception {
        http.perform(get(OFFICE_PATH).header("Authorization", OFFICE_AUTH)).andExpect(status().isForbidden());
        officeUpdate(before, "USER").andExpect(status().isForbidden());
    }

    @Test void readsImportedEffectiveRoleBeforeEnrollmentAndRechecksCrmAccessOnWrite() throws Exception {
        staff = STAFF.replace("[\"CRM\"]", "[]");
        var before = read();
        assertEquals("26", before.path("subject").asText());
        assertEquals("ready", before.path("state").asText());
        assertEquals("MANAGER", before.path("role").asText());
        assertEquals(json.readTree("""
                [{"code":"USER","label":"User klien"},{"code":"MANAGER","label":"PIC kantor"},{"code":"ADMIN","label":"Admin CRM"}]
                """), before.path("options"));
        update(before, "ADMIN").andExpect(status().isForbidden());
        assertUnchanged();
    }

    @Test void noOpPreservesSecondaryRolesAndAChangeInvalidatesSessionsWithoutAffectingEventsOrLinks() throws Exception {
        var before = read();
        update(before, "MANAGER").andExpect(status().isOk());
        assertUnchanged();
        var changed = update(before, "ADMIN").andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.role").value("ADMIN"))
                .andReturn().getResponse();
        var after = read();
        assertEquals(after, json.readTree(changed.getContentAsByteArray()));
        assertNotEquals(before.path("version"), after.path("version"));
        update(before, "USER").andExpect(status().isConflict());
        assertEquals(List.of("ADMIN"), roles());
        assertEquals(List.of(21L,22L), db.queryForList("SELECT event_id FROM user_allowed_events WHERE user_id=82 ORDER BY event_id", Long.class));
        assertNotEquals("original", db.queryForObject("SELECT link_version FROM tagtog_identity_links WHERE issuer='fixture' AND subject='26' AND crm_user_id=82", String.class));
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM tagtog_crm_account_changes WHERE issuer='fixture' AND subject='26' AND native_id=82 AND actor_subject=10 AND action='role'", Integer.class));
    }

    @Test void blocksLastActiveAdminDemotionEvenWithSuspendedAndForeignAdmins() throws Exception {
        db.update("INSERT INTO user_roles VALUES (82,'ADMIN')");
        var before = read();
        update(before, "USER").andExpect(status().isConflict()).andExpect(jsonPath("$.error").value("CRM_LAST_ADMIN"));
        assertEquals(before, read());
        db.update("UPDATE tagtog_identity_links SET management_suspended=false WHERE crm_user_id=83");
        update(before, "USER").andExpect(status().isOk());
        assertEquals(List.of("USER"), roles());
    }

    @Test void missingSuspendedRevokedAndAmbiguousProfilesCannotBeChangedOrRelinked() throws Exception {
        db.update("UPDATE tagtog_identity_links SET management_suspended=true WHERE crm_user_id=82");
        assertBlocked("inactive");
        db.update("UPDATE tagtog_identity_links SET management_suspended=false WHERE crm_user_id=82");
        db.update("INSERT INTO user_roles VALUES (82,'UNKNOWN')");
        assertBlocked("conflict");
        db.update("DELETE FROM user_roles WHERE user_id=82");
        assertBlocked("inactive");
        db.update("DELETE FROM tagtog_identity_links WHERE crm_user_id=82");
        assertBlocked("missing");
        assertTrue(roles().isEmpty());
        assertEquals(2, db.queryForObject("SELECT COUNT(*) FROM tagtog_identity_links", Integer.class));
    }

    @Test void malformedBodiesQueriesAndNonSuperAdminsNeverWrite() throws Exception {
        var before = read();
        String version = before.path("version").asText();
        for (String value : List.of("{}", "[]", "{\"role\":\"USER\"}", "{\"role\":\"SUPER_ADMIN\",\"version\":\"" + version + "\"}",
                "{\"role\":\"ADMIN\",\"version\":\"" + version + "\",\"allowedEventIds\":[]}")) {
            http.perform(put(PATH).header("Authorization", AUTH).contentType("application/json").content(value))
                    .andExpect(status().isUnprocessableEntity());
        }
        http.perform(get(PATH).header("Authorization", AUTH).param("companyId","8")).andExpect(status().isUnprocessableEntity());
        http.perform(get(PATH)).andExpect(status().isUnauthorized());
        for (String denied : List.of(ADMIN.replace("SUPER_ADMIN","USER"), ADMIN.replace("\"id\":10","\"id\":26"))) {
            caller = denied;
            assertForbidden(before);
        }
        caller = ADMIN;
        staff = STAFF.replace("\"companyId\":7", "\"companyId\":8");
        assertForbidden(before);
        staff = STAFF.replace("\"26\"", "\"27\"");
        assertForbidden(before);
        staff = STAFF;
        staffStatus = 403; // IAM refuses protected/inactive accounts.
        assertForbidden(before);
        assertUnchanged();
    }

    @Test void detectsNativeChangesWithoutLinkRotationAndRollsBackFailedAudit() throws Exception {
        var before = read();
        db.update("DELETE FROM user_roles WHERE user_id=82 AND role='USER'");
        update(before, "ADMIN").andExpect(status().isConflict());
        db.update("INSERT INTO user_roles VALUES (82,'USER')");
        db.execute("ALTER TABLE tagtog_crm_account_changes ADD CONSTRAINT reject_role CHECK(action <> 'role')");
        update(before, "ADMIN").andExpect(status().isConflict());
        assertUnchanged();
    }

    private JsonNode read() throws Exception {
        var result = http.perform(get(PATH).header("Authorization", AUTH))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store")).andReturn();
        return json.readTree(result.getResponse().getContentAsByteArray());
    }

    private ResultActions update(JsonNode before, String role) throws Exception {
        return http.perform(put(PATH).header("Authorization", AUTH).contentType("application/json")
                .content(json.createObjectNode().put("role", role).set("version", before.path("version")).toString()));
    }

    private void assertForbidden(JsonNode before) throws Exception {
        http.perform(get(PATH).header("Authorization", AUTH)).andExpect(status().isForbidden());
        update(before, "ADMIN").andExpect(status().isForbidden());
    }

    private void assertBlocked(String state) throws Exception {
        var before = read();
        assertEquals(state, before.path("state").asText());
        assertEquals(3, before.path("options").size());
        update(before, "USER").andExpect(status().isConflict());
        assertEquals(before, read());
    }

    private List<String> roles() {
        return db.queryForList("SELECT role FROM user_roles WHERE user_id=82 ORDER BY role", String.class);
    }

    private void assertUnchanged() {
        assertEquals(List.of("MANAGER","USER"), roles());
        assertEquals("original", db.queryForObject("SELECT link_version FROM tagtog_identity_links WHERE crm_user_id=82", String.class));
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM tagtog_crm_account_changes", Integer.class));
    }
}
