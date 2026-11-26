package com.crm.tagtog;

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

    @PostMapping("/api/tagtog/admin/links/{subject}/provision")
    public Map<String,Object> provision(@PathVariable String subject,
            @RequestHeader(value="Authorization", required=false) String authorization,
            @RequestBody(required=false) JsonNode body) {
        TagtogRoleManagementService.positiveId(subject);
        Long selected = null;
        if (body != null && (!body.isObject() || !body.isEmpty())) {
            JsonNode existing = body.path("existingUserId");
            if (!body.isObject() || body.size() != 1 || !existing.isIntegralNumber() || !existing.canConvertToLong() || existing.longValue() <= 0)
                throw new TagtogException(422, "CRM_STAFF_INPUT_INVALID", "Select a valid matching CRM account");
            selected = existing.longValue();
        }
        var identity = iam.crmStaff(authorization, subject);
        owner.verify();
        return accounts.onboard(subject, identity, selected);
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
