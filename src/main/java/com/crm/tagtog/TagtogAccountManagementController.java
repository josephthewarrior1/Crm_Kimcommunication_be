package com.crm.tagtog;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.Map;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/tagtog/management/users/{subject}/account")
public class TagtogAccountManagementController {
    private final TagtogAccountManagementService accounts;

    public TagtogAccountManagementController(TagtogAccountManagementService accounts) {
        this.accounts = accounts;
    }

    @GetMapping
    public ResponseEntity<TagtogAccountManagementService.Account> read(
            @RequestHeader(value="Authorization", required=false) String auth,
            @RequestHeader(value="X-Tagtog-Company", required=false) String company,
            @RequestHeader(value="X-Tagtog-Actor", required=false) String actor,
            @RequestHeader(value="X-Tagtog-Target-Email", required=false) String email,
            @PathVariable String subject) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(accounts.read(auth,company,actor,subject,email));
    }

    @PutMapping
    public ResponseEntity<TagtogAccountManagementService.Account> save(
            @RequestHeader(value="Authorization", required=false) String auth,
            @RequestHeader(value="X-Tagtog-Company", required=false) String company,
            @RequestHeader(value="X-Tagtog-Actor", required=false) String actor,
            @RequestHeader(value="X-Tagtog-Target-Email", required=false) String email,
            @PathVariable String subject, @RequestBody JsonNode body) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(accounts.save(auth,company,actor,subject,email,body));
    }

    @ExceptionHandler(TagtogException.class)
    public ResponseEntity<Map<String,String>> rejected(TagtogException error) {
        return ResponseEntity.status(error.status).cacheControl(CacheControl.noStore()).body(Map.of("error",error.code,"message",error.getMessage()));
    }
    @ExceptionHandler(DuplicateKeyException.class)
    public ResponseEntity<Map<String,String>> occupied() { return rejected(TagtogAccountManagementService.collision()); }

    @ExceptionHandler(DataAccessException.class)
    public ResponseEntity<Map<String,String>> unavailable() {
        return ResponseEntity.status(503).cacheControl(CacheControl.noStore()).body(Map.of("error","CRM_MANAGEMENT_UNAVAILABLE","message","CRM account management is unavailable"));
    }
}
