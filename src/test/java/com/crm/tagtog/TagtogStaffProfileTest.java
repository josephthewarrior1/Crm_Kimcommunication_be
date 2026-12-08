package com.crm.tagtog;

import com.crm.domain.Role;
import java.sql.ResultSet;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class TagtogStaffProfileTest {
    private static final String SUBJECT = "26";
    private static final String ISSUER = "https://portal.example.test";
    private static final long CRM_USER_ID = 82L;
    private static final TagtogIamClient.StaffIdentity STAFF =
            new TagtogIamClient.StaffIdentity(10, "staff@example.test", "Fixture Staff");

    private final JdbcTemplate db = mock(JdbcTemplate.class);
    private TagtogAccountManagementService profiles;
    private boolean linked;
    private boolean suspended;
    private List<String> roles = List.of();

    @BeforeEach void setup() {
        var config = new TagtogProperties();
        config.issuer = ISSUER;
        config.companyId = 7L;
        profiles = new TagtogAccountManagementService(db, null, config);
        when(db.query(contains("SELECT crm_user_id, management_suspended"), org.mockito.Mockito.<RowMapper<Object>>any(),
                eq(ISSUER), eq(SUBJECT))).thenAnswer(call -> {
            if (!linked) return List.of();
            ResultSet row = mock(ResultSet.class);
            when(row.getLong(1)).thenReturn(CRM_USER_ID);
            when(row.getBoolean(2)).thenReturn(suspended);
            when(row.getString(3)).thenReturn("fixture-link-version");
            RowMapper<Object> mapper = call.getArgument(1);
            return List.of(mapper.mapRow(row, 0));
        });
        when(db.queryForList(contains("SELECT r.role"), eq(String.class), eq(CRM_USER_ID))).thenAnswer(call -> roles);
    }

    @Test void initialAdminIsOnlyWrittenOnceAndReplayReturnsCurrentRoles() {
        when(db.queryForList("SELECT id FROM public.app_users WHERE lower(btrim(email))=? ORDER BY id",
                Long.class, STAFF.email())).thenReturn(List.of());
        when(db.queryForObject(startsWith("INSERT INTO public.app_users"), eq(Long.class),
                eq("tagtog-" + SUBJECT), eq(STAFF.email()), eq(STAFF.name()))).thenReturn(CRM_USER_ID);
        when(db.update("INSERT INTO public.user_roles(user_id,role) VALUES (?,?)", CRM_USER_ID, "ADMIN")).thenAnswer(call -> {
            roles = List.of("ADMIN");
            return 1;
        });
        when(db.update(startsWith("INSERT INTO public.tagtog_identity_links"), eq(ISSUER), eq(SUBJECT),
                eq(CRM_USER_ID), anyString())).thenAnswer(call -> {
            linked = true;
            return 1;
        });

        assertEquals(Map.of("subject",SUBJECT,"crmUserId",CRM_USER_ID,"active",true,"roles",List.of("ADMIN")),
                profiles.onboard(SUBJECT, STAFF, null, Role.ADMIN));

        roles = List.of("USER");
        assertEquals(List.of("USER"), profiles.onboard(SUBJECT, STAFF, null, Role.ADMIN).get("roles"));
        roles = List.of();
        assertEquals(false, profiles.onboard(SUBJECT, STAFF, null, Role.ADMIN).get("active"));
        verify(db, times(1)).update("INSERT INTO public.user_roles(user_id,role) VALUES (?,?)", CRM_USER_ID, "ADMIN");
        verify(db, times(1)).update(startsWith("INSERT INTO public.tagtog_identity_links"), eq(ISSUER), eq(SUBJECT),
                eq(CRM_USER_ID), anyString());
        verify(db, times(1)).update(startsWith("INSERT INTO public.tagtog_crm_account_changes"), eq(ISSUER), eq(SUBJECT),
                eq(CRM_USER_ID), eq(STAFF.actorId()), eq("create"));
    }

    @Test void existingProfileRequiresConfirmationAndKeepsItsRoles() {
        when(db.queryForList("SELECT id FROM public.app_users WHERE lower(btrim(email))=? ORDER BY id",
                Long.class, STAFF.email())).thenReturn(List.of(CRM_USER_ID));
        when(db.queryForObject("SELECT EXISTS (SELECT FROM public.tagtog_identity_links WHERE crm_user_id=?)",
                Boolean.class, CRM_USER_ID)).thenReturn(false);
        roles = List.of("MANAGER");

        assertEquals(Map.of("subject",SUBJECT,"state","review","candidateId",CRM_USER_ID),
                profiles.onboard(SUBJECT, STAFF, null, Role.ADMIN));
        assertEquals(List.of("MANAGER"), profiles.onboard(SUBJECT, STAFF, CRM_USER_ID, Role.USER).get("roles"));
        verify(db, never()).update(startsWith("INSERT INTO public.user_roles"), anyLong(), anyString());
        verify(db, times(1)).update(startsWith("INSERT INTO public.tagtog_crm_account_changes"), eq(ISSUER), eq(SUBJECT),
                eq(CRM_USER_ID), eq(STAFF.actorId()), eq("link"));
    }

    @Test void readinessRequiresAnActiveLinkAndOnlyNativeAdminCanManageSettings() {
        assertEquals(new TagtogAccountManagementService.ProfileReadiness(SUBJECT,7,false,false,false),
                profiles.profileReadiness(SUBJECT));
        linked = true;
        assertEquals(new TagtogAccountManagementService.ProfileReadiness(SUBJECT,7,true,false,false),
                profiles.profileReadiness(SUBJECT));
        roles = List.of("MANAGER");
        assertEquals(new TagtogAccountManagementService.ProfileReadiness(SUBJECT,7,true,true,false),
                profiles.profileReadiness(SUBJECT));
        roles = List.of("ADMIN");
        assertEquals(new TagtogAccountManagementService.ProfileReadiness(SUBJECT,7,true,true,true),
                profiles.profileReadiness(SUBJECT));
        suspended = true;
        assertEquals(new TagtogAccountManagementService.ProfileReadiness(SUBJECT,7,true,false,false),
                profiles.profileReadiness(SUBJECT));
        verify(db, never()).update(anyString(), any(Object[].class));
    }
}
