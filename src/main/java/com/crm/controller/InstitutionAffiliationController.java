package com.crm.controller;

import com.crm.domain.AppUser;
import com.crm.domain.Company;
import com.crm.domain.Database;
import com.crm.domain.DatabaseDestination;
import com.crm.domain.Role;
import com.crm.repository.CompanyRepository;
import com.crm.repository.DatabaseRepository;
import com.crm.repository.InstitutionParticipant;
import com.crm.service.AuditLogService;
import com.crm.service.SecurityHelper;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;

@RestController
@RequestMapping("/api")
public class InstitutionAffiliationController {
    private final CompanyRepository companies;
    private final DatabaseRepository databases;
    private final SecurityHelper security;
    private final AuditLogService auditLog;

    public InstitutionAffiliationController(CompanyRepository companies, DatabaseRepository databases,
                                            SecurityHelper security, AuditLogService auditLog) {
        this.companies = companies;
        this.databases = databases;
        this.security = security;
        this.auditLog = auditLog;
    }

    public record ParticipantPage(List<InstitutionParticipant> items, int page, long total, int totalPages) {}

    public record InstitutionSelection(Long institutionCompanyId, String institutionName) {}

    @GetMapping("/companies/{id}/participants")
    @Transactional(readOnly = true)
    public ParticipantPage participants(@PathVariable Long id,
                                        @RequestParam(defaultValue = "1") int page,
                                        @RequestParam(defaultValue = "10") int size,
                                        @RequestHeader(value = "Authorization", required = false) String authHeader) {
        authenticatedUser(authHeader);
        if (!companies.existsById(id)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Master instansi tidak ditemukan");
        }

        int safePage = Math.max(page, 1);
        int safeSize = Math.max(1, Math.min(size, 100));
        if ((safePage - 1L) * safeSize > Integer.MAX_VALUE) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Nomor halaman terlalu besar");
        }
        Page<InstitutionParticipant> result = databases.findVisibleInstitutionParticipants(id,
                PageRequest.of(safePage - 1, safeSize));
        return new ParticipantPage(result.getContent(), safePage, result.getTotalElements(), result.getTotalPages());
    }

    @PutMapping("/databases/{id}/institution")
    @Transactional
    public InstitutionSelection updateInstitution(@PathVariable Long id, @RequestBody(required = false) JsonNode body,
                                                   @RequestHeader(value = "Authorization", required = false) String authHeader) {
        AppUser actor = authenticatedUser(authHeader);
        if (!security.hasAnyRole(actor, Role.ADMIN, Role.MANAGER)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Hanya ADMIN atau MANAGER yang dapat mengubah afiliasi instansi");
        }

        JsonNode companyId = body == null ? null : body.get("companyId");
        if (companyId == null || (!companyId.isNull() && (!companyId.isIntegralNumber()
                || !companyId.canConvertToLong() || companyId.longValue() <= 0))) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "companyId harus berupa bilangan bulat positif atau null");
        }
        JsonNode preservePreviousName = body.get("preservePreviousName");
        if (preservePreviousName != null && (!preservePreviousName.isBoolean()
                || companyId.isNull() && preservePreviousName.booleanValue())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "preservePreviousName hanya berlaku saat menautkan instansi");
        }

        // Match the lock order of company deletion and rename propagation.
        Company company = companyId.isNull() ? null : companies.findByIdForUpdate(companyId.longValue())
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Master instansi tidak ditemukan"));
        if (company != null && (company.getName() == null || company.getName().isBlank())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Master instansi belum memiliki nama");
        }
        Database participant = databases.findByIdForInstitutionUpdate(id)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Profil peserta tidak ditemukan"));
        if (participant.getDatabaseDestination() != DatabaseDestination.PARTICIPANT) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Afiliasi instansi hanya berlaku untuk profil Peserta");
        }

        Long newId = company != null ? company.getId() : null;
        String newName = company != null ? company.getName() : participant.getInstitutionName();
        if (!Objects.equals(participant.getInstitutionCompanyId(), newId)
                || !Objects.equals(participant.getInstitutionName(), newName)) {
            String previousName = participant.getInstitutionName();
            boolean keepPrevious = preservePreviousName != null && preservePreviousName.booleanValue()
                    && participant.getInstitutionCompanyId() == null && previousName != null
                    && !previousName.isBlank() && !Objects.equals(previousName, newName);
            databases.updateInstitution(id, newId, newName, keepPrevious ? previousName : null, LocalDateTime.now());
            String description = "Afiliasi instansi diubah dari master " + participant.getInstitutionCompanyId()
                    + " ke master " + newId;
            String participantName = (Objects.toString(participant.getFirstName(), "") + " "
                    + Objects.toString(participant.getLastName(), "")).trim();
            auditLog.recordUserAction(actor, "DATABASE", "UPDATE", id, participantName, description);
        }
        return new InstitutionSelection(newId, newName);
    }

    private AppUser authenticatedUser(String authHeader) {
        AppUser user = security.getAuthenticatedUser(authHeader);
        if (user == null) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Unauthorized");
        }
        return user;
    }

    @ExceptionHandler({HttpMessageNotReadableException.class, MethodArgumentTypeMismatchException.class})
    public ResponseEntity<String> invalidRequest() {
        return ResponseEntity.badRequest().body("Format permintaan tidak valid");
    }
}
