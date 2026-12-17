package com.crm.controller;

import com.crm.domain.AppUser;
import com.crm.domain.SessionToken;
import com.crm.repository.SessionTokenRepository;
import com.crm.repository.UserRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.web.bind.annotation.*;
import java.time.LocalDateTime;
import java.util.Optional;
import java.util.UUID;

import com.crm.service.SecurityHelper;
import com.crm.domain.Role;

@RestController
@RequestMapping("/api/auth")
public class AuthController {

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private SessionTokenRepository sessionTokenRepository;

    @Autowired private com.crm.service.AuditLogService auditLogService;

    @Autowired
    private SecurityHelper securityHelper;

    @Autowired private com.crm.tagtog.TagtogProperties tagtogConfig;
    @Autowired private com.crm.tagtog.TagtogService tagtogService;

    private final BCryptPasswordEncoder passwordEncoder = new BCryptPasswordEncoder();

    @PostMapping("/register")
    public ResponseEntity<?> register(
            @RequestBody RegisterRequest request,
            @RequestHeader(value = "Authorization", required = false) String authHeader) {
        
        if (tagtogConfig != null && tagtogConfig.enabled) return centralLoginRequired();
        long userCount = userRepository.count();
        if (userCount > 0) {
            AppUser currentUser = securityHelper.getAuthenticatedUser(authHeader);
            if (currentUser == null) {
                return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body("Unauthorized: Registering new accounts requires an admin session");
            }
            if (!securityHelper.hasRole(currentUser, Role.ADMIN)) {
                return ResponseEntity.status(HttpStatus.FORBIDDEN).body("Forbidden: Only ADMIN users can register new accounts");
            }
        }

        if (request.getUsername() == null || request.getUsername().trim().isEmpty() ||
            request.getEmail() == null || request.getEmail().trim().isEmpty() ||
            request.getPassword() == null || request.getPassword().trim().isEmpty()) {
            return ResponseEntity.badRequest().body("Username, email, and password are required");
        }

        String username = request.getUsername().trim();
        String email = request.getEmail().trim();

        if (userRepository.findByUsernameIgnoreCase(username).isPresent()) {
            return ResponseEntity.badRequest().body("Username is already taken");
        }

        if (userRepository.findByEmailIgnoreCase(email).isPresent()) {
            return ResponseEntity.badRequest().body("Email is already registered");
        }

        java.util.Set<com.crm.domain.Role> roles = new java.util.HashSet<>();
        if (request.getRoles() != null && !request.getRoles().isEmpty()) {
            for (String rStr : request.getRoles()) {
                try {
                    roles.add(com.crm.domain.Role.valueOf(rStr.toUpperCase().trim()));
                } catch (IllegalArgumentException e) {
                    // Ignore invalid roles
                }
            }
        }
        if (roles.isEmpty()) {
            if (userRepository.count() == 0) {
                roles.add(com.crm.domain.Role.ADMIN);
            } else {
                roles.add(com.crm.domain.Role.USER);
            }
        }

        AppUser user = AppUser.builder()
                .username(username)
                .email(email)
                .fullName(request.getFullName() != null ? request.getFullName().trim() : username)
                .password(passwordEncoder.encode(request.getPassword()))
                .roles(roles)
                .build();

        AppUser savedUser = userRepository.save(user);
        return ResponseEntity.status(HttpStatus.CREATED).body(savedUser);
    }

    @PostMapping("/login")
    @org.springframework.transaction.annotation.Transactional
    public ResponseEntity<?> login(@RequestBody LoginRequest request) {
        if (tagtogConfig != null && tagtogConfig.enabled) return centralLoginRequired();
        String identifier = request.getUsernameOrEmail();
        String rawPassword = request.getPassword();

        if (identifier == null || identifier.trim().isEmpty() ||
            rawPassword == null || rawPassword.isEmpty()) {
            return ResponseEntity.badRequest().body("Username/Email and password are required");
        }

        identifier = identifier.trim();
        Optional<AppUser> userOpt;

        if (identifier.contains("@")) {
            userOpt = userRepository.findByEmail(identifier);
        } else {
            userOpt = userRepository.findByUsername(identifier);
        }

        if (userOpt.isEmpty()) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body("Invalid username/email or password");
        }

        AppUser user = userOpt.get();

        // If user has no roles assigned yet (from schema migration), assign defaults
        if (user.getRoles() == null || user.getRoles().isEmpty()) {
            java.util.Set<com.crm.domain.Role> fallbackRoles = new java.util.HashSet<>();
            java.util.List<AppUser> allUsers = userRepository.findAll();
            if (!allUsers.isEmpty() && allUsers.get(0).getId().equals(user.getId())) {
                fallbackRoles.add(com.crm.domain.Role.ADMIN);
            } else {
                fallbackRoles.add(com.crm.domain.Role.USER);
            }
            user.setRoles(fallbackRoles);
            user = userRepository.save(user);
        }

        // Check password matching
        if (!passwordEncoder.matches(rawPassword, user.getPassword())) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body("Invalid username/email or password");
        }

        // Create Session Token
        SessionToken sessionToken = SessionToken.builder()
                .user(user)
                .expiresAt(LocalDateTime.now().plusDays(7))
                .build();
        SessionToken savedToken = sessionTokenRepository.save(sessionToken);
        auditLogService.recordUserAction(user, "AUTH", "LOGIN", null, "Session Login",
                "Pengguna '" + user.getUsername() + "' berhasil login ke sistem CRM.");

        return ResponseEntity.ok(LoginResponse.builder()
                .token(savedToken.getId().toString())
                .expiresAt(savedToken.getExpiresAt())
                .userId(user.getId())
                .username(user.getUsername())
                .email(user.getEmail())
                .fullName(user.getFullName())
                .roles(user.getRoles().stream().map(Enum::name).collect(java.util.stream.Collectors.toSet()))
                .allowedEventIds(user.getAllowedEventIds())
                .build());
    }

    @GetMapping("/me")
    public ResponseEntity<?> getCurrentUser(
            @RequestHeader(value = "Authorization", required = false) String authHeader) {
        if (tagtogConfig != null && tagtogConfig.enabled) {
            var profile = tagtogService.currentUser(com.crm.tagtog.TagtogService.bearer(authHeader));
            return ResponseEntity.ok().header("Cache-Control", "no-store").body(profile);
        }
        AppUser currentUser = securityHelper.getAuthenticatedUser(authHeader);
        if (currentUser == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body("Unauthorized");
        }

        return ResponseEntity.ok(currentUser);
    }

    @PostMapping("/logout")
    public ResponseEntity<?> logout(
            @RequestHeader(value = "Authorization", required = false) String authHeader,
            @RequestParam(required = false) String token) {
        
        if (tagtogConfig != null && tagtogConfig.enabled) {
            tagtogService.logout(com.crm.tagtog.TagtogService.bearer(authHeader));
            return ResponseEntity.ok(java.util.Map.of("message", "CRM session signed out"));
        }
        String tokenStr = null;
        if (authHeader != null && authHeader.startsWith("Bearer ")) {
            tokenStr = authHeader.substring(7);
        } else if (token != null) {
            tokenStr = token;
        }

        if (tokenStr == null || tokenStr.trim().isEmpty()) {
            return ResponseEntity.badRequest().body(java.util.Collections.singletonMap("error", "Token is required in Authorization header or query param"));
        }

        try {
            Long tokenLong = Long.parseLong(tokenStr.trim());
            if (sessionTokenRepository.existsById(tokenLong)) {
                sessionTokenRepository.deleteById(tokenLong);
                return ResponseEntity.ok(java.util.Collections.singletonMap("message", "Logged out successfully"));
            } else {
                return ResponseEntity.ok(java.util.Collections.singletonMap("message", "Session not found or already logged out"));
            }
        } catch (NumberFormatException e) {
            return ResponseEntity.badRequest().body(java.util.Collections.singletonMap("error", "Invalid token format"));
        }
    }

    private ResponseEntity<?> centralLoginRequired() {
        return ResponseEntity.status(403).body(java.util.Map.of("error", "CENTRAL_LOGIN_REQUIRED", "message", "Use TAGTOG to manage your login"));
    }

    @lombok.Data
    public static class RegisterRequest {
        private String username;
        private String email;
        private String fullName;
        private String password;
        private java.util.List<String> roles;
    }

    @lombok.Data
    public static class LoginRequest {
        private String usernameOrEmail;
        private String password;
    }

    @lombok.Data
    @lombok.Builder
    public static class LoginResponse {
        private String token;
        private LocalDateTime expiresAt;
        private Long userId;
        private String username;
        private String email;
        private String fullName;
        private java.util.Set<String> roles;
        private java.util.Set<Long> allowedEventIds;
    }
}
