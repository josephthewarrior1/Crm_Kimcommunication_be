package com.crm.controller;

import com.crm.config.GlobalExceptionHandler;
import com.crm.domain.AppUser;
import com.crm.domain.Company;
import com.crm.domain.Database;
import com.crm.domain.DatabaseDestination;
import com.crm.domain.PositionLevel;
import com.crm.domain.Role;
import com.crm.repository.CompanyRepository;
import com.crm.repository.DatabaseRepository;
import com.crm.repository.InstitutionParticipant;
import com.crm.service.AuditLogService;
import com.crm.service.SecurityHelper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class InstitutionAffiliationControllerTest {
    private static final String COMPANY_PARTICIPANTS = "/api/companies/1/participants";
    private static final String UPDATE_INSTITUTION = "/api/databases/3/institution";
    private static final String OFFICIAL_NAME = "Universitas Nusa Putra";

    private final CompanyRepository companies = mock(CompanyRepository.class);
    private final DatabaseRepository databases = mock(DatabaseRepository.class);
    private final SecurityHelper security = mock(SecurityHelper.class);
    private final AuditLogService auditLog = mock(AuditLogService.class);
    private final AppUser manager = AppUser.builder().id(2L).roles(Set.of(Role.MANAGER)).build();
    private final Company campus = Company.builder().id(1L).name(OFFICIAL_NAME).build();
    private MockMvc mvc;

    @BeforeEach
    void setup() {
        AppUser user = AppUser.builder().id(1L).roles(Set.of(Role.USER)).build();
        AppUser admin = AppUser.builder().id(3L).roles(Set.of(Role.ADMIN)).build();
        when(security.getAuthenticatedUser("USER")).thenReturn(user);
        when(security.getAuthenticatedUser("MANAGER")).thenReturn(manager);
        when(security.getAuthenticatedUser("ADMIN")).thenReturn(admin);
        when(security.hasAnyRole(manager, Role.ADMIN, Role.MANAGER)).thenReturn(true);
        when(security.hasRole(admin, Role.ADMIN)).thenReturn(true);

        CompanyController companyController = new CompanyController();
        ReflectionTestUtils.setField(companyController, "companyRepository", companies);
        ReflectionTestUtils.setField(companyController, "databaseRepository", databases);
        ReflectionTestUtils.setField(companyController, "securityHelper", security);
        mvc = MockMvcBuilders.standaloneSetup(companyController,
                        new InstitutionAffiliationController(companies, databases, security, auditLog))
                .setControllerAdvice(new GlobalExceptionHandler()).build();
    }

    @Test
    void companyParticipantsArePagedForAuthenticatedUsers() throws Exception {
        PageRequest pageable = PageRequest.of(1, 100);
        InstitutionParticipant item = new InstitutionParticipant(3L, "Budi", null, OFFICIAL_NAME,
                "Rektor", PositionLevel.C_LEVEL_GM_DIRECTOR);
        when(companies.existsById(1L)).thenReturn(true);
        when(databases.findVisibleInstitutionParticipants(1L, pageable))
                .thenReturn(new PageImpl<>(List.of(item), pageable, 101));

        mvc.perform(get(COMPANY_PARTICIPANTS)).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/companies/99/participants").header("Authorization", "USER"))
                .andExpect(status().isNotFound());
        mvc.perform(get(COMPANY_PARTICIPANTS).header("Authorization", "USER").param("page", "2").param("size", "500"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].id").value(3))
                .andExpect(jsonPath("$.items[0].institutionName").value(OFFICIAL_NAME))
                .andExpect(jsonPath("$.items[0].jobTitle").value("Rektor"))
                .andExpect(jsonPath("$.items[0].positionLevel").value("C-level//GM/Director"))
                .andExpect(jsonPath("$.items[0].mobilePhone").doesNotExist())
                .andExpect(jsonPath("$.page").value(2))
                .andExpect(jsonPath("$.total").value(101))
                .andExpect(jsonPath("$.totalPages").value(2));
    }

    @Test
    void affiliationUsesOfficialNameAndKeepsItAfterUnlinking() throws Exception {
        Database profile = Database.builder().id(3L).databaseDestination(DatabaseDestination.PARTICIPANT)
                .institutionName("Nusa Putra University").firstName("Budi").build();
        when(companies.findByIdForUpdate(1L)).thenReturn(Optional.of(campus));
        when(databases.findByIdForInstitutionUpdate(3L)).thenReturn(Optional.of(profile));

        mvc.perform(put(UPDATE_INSTITUTION).header("Authorization", "MANAGER")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"companyId\":1,\"preservePreviousName\":true}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.institutionCompanyId").value(1))
                .andExpect(jsonPath("$.institutionName").value(OFFICIAL_NAME));
        var writeOrder = inOrder(companies, databases, auditLog);
        writeOrder.verify(companies).findByIdForUpdate(1L);
        writeOrder.verify(databases).findByIdForInstitutionUpdate(3L);
        writeOrder.verify(databases).updateInstitution(eq(3L), eq(1L), eq(OFFICIAL_NAME), eq("Nusa Putra University"), any());
        writeOrder.verify(auditLog).recordUserAction(eq(manager), eq("DATABASE"), eq("UPDATE"), eq(3L), eq("Budi"), anyString());

        profile.setInstitutionCompanyId(1L);
        profile.setInstitutionName(OFFICIAL_NAME);
        mvc.perform(put(UPDATE_INSTITUTION).header("Authorization", "MANAGER")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"companyId\":null}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.institutionCompanyId").hasJsonPath())
                .andExpect(jsonPath("$.institutionCompanyId").isEmpty())
                .andExpect(jsonPath("$.institutionName").value(OFFICIAL_NAME));
        verify(databases).updateInstitution(eq(3L), isNull(), eq(OFFICIAL_NAME), isNull(), any());
    }

    @Test
    void ordinaryLinkDoesNotPreserveAnUnverifiedName() throws Exception {
        Database profile = Database.builder().id(3L).databaseDestination(DatabaseDestination.PARTICIPANT)
                .institutionName("Different Campus").build();
        when(companies.findByIdForUpdate(1L)).thenReturn(Optional.of(campus));
        when(databases.findByIdForInstitutionUpdate(3L)).thenReturn(Optional.of(profile));

        mvc.perform(put(UPDATE_INSTITUTION).header("Authorization", "MANAGER")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"companyId\":1}"))
                .andExpect(status().isOk());
        verify(databases).updateInstitution(eq(3L), eq(1L), eq(OFFICIAL_NAME), isNull(), any());
    }

    @Test
    void affiliationRejectsInvalidRequestsWithoutWriting() throws Exception {
        mvc.perform(put(UPDATE_INSTITUTION).contentType(MediaType.APPLICATION_JSON).content("{\"companyId\":1}"))
                .andExpect(status().isUnauthorized());
        mvc.perform(put(UPDATE_INSTITUTION).header("Authorization", "USER")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"companyId\":1}"))
                .andExpect(status().isForbidden());

        for (String body : List.of("{}", "{", "{\"companyId\":1.2}", "{\"companyId\":\"1\"}",
                "{\"companyId\":1,\"preservePreviousName\":\"old name\"}",
                "{\"companyId\":null,\"preservePreviousName\":true}")) {
            mvc.perform(put(UPDATE_INSTITUTION).header("Authorization", "MANAGER")
                            .contentType(MediaType.APPLICATION_JSON).content(body))
                    .andExpect(status().isBadRequest());
        }
        mvc.perform(put(UPDATE_INSTITUTION).header("Authorization", "MANAGER")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"companyId\":1}"))
                .andExpect(status().isNotFound());

        when(databases.findByIdForInstitutionUpdate(3L)).thenReturn(Optional.of(Database.builder()
                .id(3L).databaseDestination(DatabaseDestination.COMPANY).build()));
        mvc.perform(put(UPDATE_INSTITUTION).header("Authorization", "MANAGER")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"companyId\":null}"))
                .andExpect(status().isConflict());
        verify(databases, never()).updateInstitution(any(), any(), any(), any(), any());
        verifyNoInteractions(auditLog);
    }

    @Test
    void companyWithAffiliationsCannotBeDeleted() throws Exception {
        when(companies.findByIdForUpdate(1L)).thenReturn(Optional.of(campus));
        when(databases.existsByInstitutionCompanyId(1L)).thenReturn(true);

        mvc.perform(delete("/api/companies/1").header("Authorization", "ADMIN"))
                .andExpect(status().isConflict());
        verify(companies, never()).deleteById(any());
        verify(databases, never()).findAll();
    }
}
