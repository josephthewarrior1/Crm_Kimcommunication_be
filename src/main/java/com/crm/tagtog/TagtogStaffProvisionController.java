package com.crm.tagtog;

import com.crm.domain.Role;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import java.util.Map;

@RestController
public class TagtogStaffProvisionController {
    private final TagtogIamClient iam;
    private final TagtogInstanceOwnerVerifier owner;
    private final TagtogAccountManagementService accounts;

    public TagtogStaffProvisionController(TagtogIamClient iam, TagtogInstanceOwnerVerifier owner, TagtogAccountManagementService accounts) {
        this.iam = iam;
        this.owner = owner;
        this.accounts = accounts;
    }

    @GetMapping("/api/tagtog/profile-readiness")
    public ResponseEntity<TagtogAccountManagementService.ProfileReadiness> profileReadiness(
            @RequestHeader(value="Authorization", required=false) String authorization) {
        String subject = iam.profileSubject(authorization);
        owner.verify();
        return ResponseEntity.ok().header("Cache-Control", "no-store").body(accounts.profileReadiness(subject));
    }

    @GetMapping("/api/tagtog/admin/links/{subject}/role")
    public ResponseEntity<TagtogAccountManagementService.StaffRole> staffRole(@PathVariable String subject,
            @RequestHeader(value="Authorization", required=false) String authorization,
            @RequestParam Map<String,String> query) {
        TagtogRoleManagementService.positiveId(subject);
        if (!query.isEmpty()) throw invalidRole();
        iam.staffRoleActor(authorization, subject, false);
        owner.verify();
        return ResponseEntity.ok().header("Cache-Control", "no-store").body(accounts.staffRole(subject));
    }

    @PutMapping("/api/tagtog/admin/links/{subject}/role")
    public ResponseEntity<TagtogAccountManagementService.StaffRole> updateStaffRole(@PathVariable String subject,
            @RequestHeader(value="Authorization", required=false) String authorization,
            @RequestParam Map<String,String> query, @RequestBody(required=false) JsonNode body) {
        TagtogRoleManagementService.positiveId(subject);
        Role role = requestedStaffRole(query, body);
        long actor = iam.staffRoleActor(authorization, subject, true);
        owner.verify();
        return ResponseEntity.ok().header("Cache-Control", "no-store")
                .body(accounts.updateStaffRole(subject, actor, role, body.get("version").textValue()));
    }

    @GetMapping("/api/tagtog/office/staff/{subject}/role")
    public ResponseEntity<TagtogAccountManagementService.StaffRole> officeStaffRole(@PathVariable String subject,
            @RequestHeader(value="Authorization", required=false) String authorization,
            @RequestParam Map<String,String> query) {
        TagtogRoleManagementService.positiveId(subject);
        if (!query.isEmpty()) throw invalidRole();
        iam.officeStaffRoleActor(authorization, subject, false);
        owner.verify();
        return ResponseEntity.ok().header("Cache-Control", "no-store").body(accounts.officeStaffRole(subject));
    }

    @PutMapping("/api/tagtog/office/staff/{subject}/role")
    public ResponseEntity<TagtogAccountManagementService.StaffRole> updateOfficeStaffRole(@PathVariable String subject,
            @RequestHeader(value="Authorization", required=false) String authorization,
            @RequestParam Map<String,String> query, @RequestBody(required=false) JsonNode body) {
        TagtogRoleManagementService.positiveId(subject);
        Role role = requestedStaffRole(query, body);
        long actor = iam.officeStaffRoleActor(authorization, subject, true);
        owner.verify();
        return ResponseEntity.ok().header("Cache-Control", "no-store")
                .body(accounts.updateOfficeStaffRole(subject, actor, role, body.get("version").textValue()));
    }

    private static Role requestedStaffRole(Map<String,String> query, JsonNode body) {
        if (!query.isEmpty() || body == null || !body.isObject() || body.size() != 2
                || !body.path("version").isTextual() || !body.path("version").asText().matches("[a-f0-9]{64}")) {
            throw invalidRole();
        }
        String role = body.path("role").textValue();
        if (!TagtogAccountManagementService.supportsStaffRole(role)) throw invalidRole();
        return Role.valueOf(role);
    }

    private static TagtogException invalidRole() {
        return new TagtogException(422, "CRM_STAFF_ROLE_INVALID", "Select an available CRM role and use the current version");
    }

    @PostMapping("/api/tagtog/admin/links/{subject}/provision")
    public Map<String,Object> provision(@PathVariable String subject,
            @RequestHeader(value="Authorization", required=false) String authorization,
            @RequestBody(required=false) JsonNode body) {
        TagtogRoleManagementService.positiveId(subject);
        Long selected = null;
        Role initialRole = Role.USER;
        if (body != null && (!body.isObject() || !body.isEmpty())) {
            if (!body.isObject() || body.size() != 1) throw invalid();
            if (body.has("initialRole")) {
                String role = body.path("initialRole").textValue();
                if (!TagtogAccountManagementService.supportsStaffRole(role)) throw invalid();
                initialRole = Role.valueOf(role);
            } else {
                JsonNode existing = body.path("existingUserId");
                if (!existing.isIntegralNumber() || !existing.canConvertToLong() || existing.longValue() <= 0) throw invalid();
                selected = existing.longValue();
            }
        }
        var identity = iam.crmStaff(authorization, subject);
        owner.verify();
        return accounts.onboard(subject, identity, selected, initialRole);
    }

    @PostMapping("/api/tagtog/office/staff/{subject}/provision")
    public ResponseEntity<Map<String,Object>> provisionOfficeStaff(@PathVariable String subject,
            @RequestHeader(value="Authorization", required=false) String authorization,
            @RequestParam Map<String,String> query, @RequestBody(required=false) JsonNode body) {
        TagtogRoleManagementService.positiveId(subject);
        String role = body == null || body.isObject() && body.isEmpty()
                ? Role.MANAGER.name() : body.path("initialRole").textValue();
        if (!query.isEmpty() || (body != null && (!body.isObject() || body.size() > 1))
                || !(TagtogAccountManagementService.supportsOfficeStaffRole(role)
                || Role.ADMIN.name().equals(role) && accounts.canAssignOfficeAdmin())) {
            throw new TagtogException(400, "CRM_OFFICE_PROFILE_INPUT_INVALID", "Select an available CRM role for this office");
        }
        var identity = iam.crmOfficeStaff(authorization, subject);
        owner.verify();
        return ResponseEntity.ok().header("Cache-Control", "no-store")
                .body(accounts.onboard(subject, identity, null, Role.valueOf(role)));
    }

    private static TagtogException invalid() {
        return new TagtogException(422, "CRM_STAFF_INPUT_INVALID", "Select a valid matching CRM account or an initial CRM role");
    }

    @ExceptionHandler(TagtogException.class)
    public ResponseEntity<?> error(TagtogException error) {
        return ResponseEntity.status(error.status).header("Cache-Control", "no-store")
                .body(Map.of("error", error.code, "message", error.getMessage()));
    }

    @ExceptionHandler(DataIntegrityViolationException.class)
    public ResponseEntity<?> conflict() {
        return ResponseEntity.status(409).header("Cache-Control", "no-store").body(Map.of("error", "CRM_LINK_CONFLICT",
                "message", "CRM identity changed or is already linked. Review the existing account."));
    }
}
