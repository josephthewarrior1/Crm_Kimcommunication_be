package com.crm.controller;

import com.crm.domain.AppUser;
import com.crm.domain.Role;
import com.crm.repository.UserRepository;
import com.crm.service.SecurityHelper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.http.ResponseEntity;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class UserRoleResponseTest {
    @ParameterizedTest
    @EnumSource(Role.class)
    void savingRolePreservesCredentialOnManagedUserAndOmitsItFromResponse(Role newRole) {
        UserRepository users = mock(UserRepository.class);
        SecurityHelper security = mock(SecurityHelper.class);
        UserController controller = new UserController();
        ReflectionTestUtils.setField(controller, "userRepository", users);
        ReflectionTestUtils.setField(controller, "securityHelper", security);
        AppUser admin = AppUser.builder().id(1L).roles(Set.of(Role.ADMIN)).build();
        AppUser member = AppUser.builder().id(2L).password("stored-test-hash").build();
        when(security.getAuthenticatedUser("session")).thenReturn(admin);
        when(security.hasRole(admin, Role.ADMIN)).thenReturn(true);
        when(users.findById(2L)).thenReturn(Optional.of(member));
        when(users.save(member)).thenReturn(member);

        ResponseEntity<?> result = controller.updateUserRole(2L, newRole.name(), "session");

        assertEquals(200, result.getStatusCode().value());
        assertEquals(Set.of(newRole), member.getRoles());
        assertEquals("stored-test-hash", member.getPassword());
        JsonNode json = new ObjectMapper().valueToTree(result.getBody());
        assertEquals(newRole.name(), json.path("roles").get(0).asText());
        assertFalse(json.has("password"));
    }
}
