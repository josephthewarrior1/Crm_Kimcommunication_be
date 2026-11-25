package com.crm.tagtog;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RestController;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class TagtogRoleManagementTest {
    private static final String ISSUER = "https://iam.example.test";
    private static final String TOKEN = "Bearer " + "q".repeat(42);
    private static final String PATH = "/api/tagtog/management/users/26/permissions";
    private static final long NATIVE_USER = 82;

    private final ObjectMapper mapper = new ObjectMapper();
    private final Fixture db = new Fixture();
    private TagtogProperties config;
    private TagtogRoleManagementService service;
    private MockMvc http;

    @BeforeEach
    void setup() {
        config = new TagtogProperties();
        config.enabled = true;
        config.issuer = ISSUER;
        config.clientId = "crm-fixture";
        config.clientSecret = "x".repeat(42);
        config.companyId = 7L;
        config.roleManagementEnabled = true;
        config.roleManagementSecret = "q".repeat(42);
        config.roleManagementDatasetId = "cf79b5b4-5b54-4331-a5b2-9d2fbb34e412";
        service = new TagtogRoleManagementService(config, db);
        http = MockMvcBuilders.standaloneSetup(new TagtogRoleManagementController(service), new LegacyNativeController())
                .addFilters(new TagtogAccessFilter(config, mock(TagtogService.class), mapper)).build();
    }

    @Test
    void listsNativeRolesAndCompanyEventOptionsWithoutReturningUserData() throws Exception {
        http.perform(get(PATH).header("Authorization", TOKEN)
                        .header("X-Tagtog-Company", "7").header("X-Tagtog-Actor", "10"))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.version").isString())
                .andExpect(jsonPath("$.fields[0].options[0].value").value("ADMIN"))
                .andExpect(jsonPath("$.fields[1].options[0].value").value("21"))
                .andExpect(jsonPath("$.values.roles[0]").value("USER"))
                .andExpect(jsonPath("$.values.allowedEventIds[0]").value("21"))
                .andExpect(jsonPath("$.email").doesNotExist())
                .andExpect(jsonPath("$.nativeUserId").doesNotExist());
    }

    @Test
    void validatesBearerAndCompanyBeforeReadingAnyNativeData() throws Exception {
        http.perform(get(PATH).header("X-Tagtog-Company", "7").header("X-Tagtog-Actor", "10"))
                .andExpect(status().isUnauthorized());
        http.perform(get(PATH).header("Authorization", TOKEN)
                        .header("X-Tagtog-Company", "8").header("X-Tagtog-Actor", "10"))
                .andExpect(status().isForbidden());
        assertEquals(0, db.reads);
    }

    @Test
    void rejectsSharedSsoSecretAndWrongOwnedDataset() {
        config.roleManagementSecret = config.clientSecret;
        assertEquals(503, assertThrows(TagtogException.class, () -> read()).status);
        assertEquals(0, db.reads);

        config.roleManagementSecret = "q".repeat(42);
        db.owned = false;
        assertEquals(503, assertThrows(TagtogException.class, () -> read()).status);
        assertEquals(1, db.reads);
    }

    @Test
    void requiresExactIssuerAndSubjectMappingWithoutNativeIdFallback() {
        assertEquals(404, assertThrows(TagtogException.class, () ->
                service.read(TOKEN, "7", "10", "82")).status);
        config.issuer = "https://other-iam.example.test";
        assertEquals(404, assertThrows(TagtogException.class, () -> read()).status);
    }

    @Test
    void updatesExistingScopeAtomicallyAndRotatesVersionForSessionRevocation() throws Exception {
        String version = read().version();
        http.perform(put(PATH).header("Authorization", TOKEN)
                        .header("X-Tagtog-Company", "7").header("X-Tagtog-Actor", "10")
                        .contentType("application/json").content(mapper.writeValueAsString(
                                body(version, List.of("MANAGER"), List.of("23")))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.values.roles[0]").value("MANAGER"))
                .andExpect(jsonPath("$.values.allowedEventIds[0]").value("23"));
        assertEquals(List.of("MANAGER"), db.roles);
        assertEquals(List.of(23L), db.events);
        assertNotEquals("original-link-version", db.linkVersion);
        assertNotEquals(version, read().version());

        int writes = db.writes;
        assertEquals(409, assertThrows(TagtogException.class, () ->
                service.replace(TOKEN, "7", "10", "26", body(version, List.of("USER"), List.of("21")))).status);
        assertEquals(writes, db.writes);
    }

    @Test
    void revokesNativeAccessWithoutRemovingTheMappingOrChangingUnrelatedEvents() {
        var after = service.replace(TOKEN, "7", "10", "26",
                body(read().version(), List.of(), List.of("21")));
        assertTrue(after.values().get("roles").isEmpty());
        assertEquals(List.of("21"), after.values().get("allowedEventIds"));
        assertEquals(List.of(21L), db.events);
        assertTrue(read().values().get("roles").isEmpty());
        assertNotEquals("original-link-version", db.linkVersion);
    }

    @Test
    void rejectsSelfElevationPlatformRolesAndUnknownEvents() {
        var current = read();
        assertEquals(403, assertThrows(TagtogException.class, () ->
                service.replace(TOKEN, "7", "26", "26", body(current.version(), List.of("ADMIN"), List.of()))).status);
        assertEquals(400, assertThrows(TagtogException.class, () ->
                service.replace(TOKEN, "7", "10", "26", body(current.version(), List.of("SUPER_ADMIN"), List.of()))).status);
        assertEquals(400, assertThrows(TagtogException.class, () ->
                service.replace(TOKEN, "7", "10", "26", body(current.version(), List.of("ADMIN"), List.of("99")))).status);
        assertEquals(0, db.writes);
    }

    @Test
    void preservesUnchangedAndLegacyEventScopesButCannotNewlyAssignMissingEvents() {
        db.events.add(99L);
        var current = read();
        assertTrue(current.fields().get(1).options().stream().anyMatch(option -> option.value().equals("99")));
        var unchanged = service.replace(TOKEN, "7", "10", "26",
                body(current.version(), List.of("USER"), List.of("99", "21")));
        assertEquals(current.version(), unchanged.version());
        assertEquals(0, db.writes);

        var changed = service.replace(TOKEN, "7", "10", "26",
                body(current.version(), List.of("USER"), List.of("21")));
        assertNotEquals(current.version(), changed.version());
        assertEquals(400, assertThrows(TagtogException.class, () ->
                service.replace(TOKEN, "7", "10", "26",
                        body(changed.version(), List.of("USER"), List.of("99", "21")))).status);
    }

    @Test
    void centralModeGatesStaleNativePermissionChangesAndPreservesDisabledMode() throws Exception {
        http.perform(put("/api/users/82/role")).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error").value("CRM_MANAGEMENT_CENTRALIZED"));
        http.perform(put("/api/users/82/allowed-events")).andExpect(status().isForbidden());
        http.perform(delete("/api/users/82")).andExpect(status().isForbidden());

        config.roleManagementEnabled = false;
        http.perform(put("/api/users/82/role")).andExpect(status().isOk());
        http.perform(get(PATH).header("Authorization", TOKEN)
                        .header("X-Tagtog-Company", "7").header("X-Tagtog-Actor", "10"))
                .andExpect(status().isNotFound());
    }

    private TagtogRoleManagementService.Permissions read() {
        return service.read(TOKEN, "7", "10", "26");
    }

    private JsonNode body(String version, List<String> roles, List<String> events) {
        return mapper.valueToTree(Map.of("version", version, "values", Map.of("roles", roles, "allowedEventIds", events)));
    }

    @RestController
    static class LegacyNativeController {
        @PutMapping("/api/users/82/role")
        String mutate() { return "native"; }
    }

    private static class Fixture extends JdbcTemplate {
        boolean owned = true;
        int reads;
        int writes;
        String linkVersion = "original-link-version";
        final List<String> roles = new ArrayList<>(List.of("USER"));
        final List<Long> events = new ArrayList<>(List.of(21L));

        @Override
        public <T> T queryForObject(String sql, Class<T> type, Object... args) {
            assertTrue(sql.contains("tagtog.instance_owner"));
            assertEquals(7L, args[0]);
            reads++;
            return type.cast(owned);
        }

        @Override
        public <T> List<T> queryForList(String sql, Class<T> type, Object... args) {
            assertEquals(NATIVE_USER, args[0]);
            reads++;
            return (sql.contains("user_roles") ? roles : events).stream().map(type::cast).toList();
        }

        @Override
        public <T> List<T> query(String sql, RowMapper<T> mapper, Object... args) {
            reads++;
            assertTrue(sql.contains("WHERE l.issuer = ? AND l.subject = ?"));
            if (!ISSUER.equals(args[0]) || !"26".equals(args[1])) return List.of();
            try {
                ResultSet row = mock(ResultSet.class);
                when(row.getLong(1)).thenReturn(3L);
                when(row.getLong(2)).thenReturn(NATIVE_USER);
                when(row.getString(3)).thenReturn(linkVersion);
                return List.of(mapper.mapRow(row, 0));
            } catch (SQLException error) {
                throw new AssertionError(error);
            }
        }

        @Override
        public <T> List<T> query(String sql, RowMapper<T> mapper) {
            reads++;
            assertTrue(sql.contains("SELECT id,name FROM public.events"));
            try {
                ResultSet row = mock(ResultSet.class);
                when(row.getLong(1)).thenReturn(21L, 23L);
                when(row.getString(2)).thenReturn("Training Demo");
                return List.of(mapper.mapRow(row, 0), mapper.mapRow(row, 1));
            } catch (SQLException error) {
                throw new AssertionError(error);
            }
        }

        @Override
        public int update(String sql, Object... args) {
            writes++;
            if (sql.contains("UPDATE public.tagtog_identity_links")) {
                assertEquals(3L, args[1]);
                assertEquals(linkVersion, args[2]);
                linkVersion = (String) args[0];
            } else {
                assertEquals(NATIVE_USER, args[0]);
                if (sql.contains("DELETE FROM public.user_roles")) roles.clear();
                else if (sql.contains("DELETE FROM public.user_allowed_events")) events.clear();
                else fail("Unexpected statement");
            }
            return 1;
        }

        @Override
        public int[] batchUpdate(String sql, List<Object[]> args) {
            writes++;
            for (Object[] row : args) {
                assertEquals(NATIVE_USER, row[0]);
                if (sql.contains("INSERT INTO public.user_roles")) roles.add((String) row[1]);
                else if (sql.contains("INSERT INTO public.user_allowed_events")) events.add((Long) row[1]);
                else fail("Unexpected statement");
            }
            return new int[args.size()];
        }
    }
}
