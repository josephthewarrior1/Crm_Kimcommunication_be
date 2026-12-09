package com.crm.tagtog;

import com.crm.controller.UserController;
import com.crm.domain.AppUser;
import com.crm.domain.Role;
import com.crm.repository.UserRepository;
import com.crm.service.SecurityHelper;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class CrmAccountRoleListTest {
    @Test void picksTheEffectiveRoleBeforePaginationWithoutChangingAssignments() {
        var admin = account(1L, Role.ADMIN, Role.MANAGER, Role.USER);
        var pic = account(2L, Role.MANAGER, Role.USER);
        var firstClient = account(4L, Role.USER);
        var secondClient = account(8L, Role.USER);
        var accounts = mock(UserRepository.class);
        when(accounts.findAll()).thenReturn(List.of(secondClient, admin, pic, firstClient));
        var security = mock(SecurityHelper.class);
        when(security.getAuthenticatedUser("Bearer fixture")).thenReturn(admin);
        when(security.hasRole(admin, Role.ADMIN)).thenReturn(true);
        var controller = new UserController();
        ReflectionTestUtils.setField(controller, "userRepository", accounts);
        ReflectionTestUtils.setField(controller, "securityHelper", security);

        var clients = list(controller, "USER", 2, 1);
        assertEquals(2, clients.get("total"));
        assertEquals(List.of(secondClient), clients.get("items"));
        assertEquals(List.of(pic), list(controller, "MANAGER", 1, 10).get("items"));
        assertEquals(List.of(admin), list(controller, "ADMIN", 1, 10).get("items"));
        assertEquals(4, list(controller, null, 1, 10).get("total"));
        assertEquals(Set.of(Role.MANAGER, Role.USER), pic.getRoles());
    }

    private static AppUser account(long id, Role... roles) {
        return AppUser.builder().id(id).roles(Set.of(roles)).build();
    }

    private static Map<?, ?> list(UserController controller, String role, int page, int size) {
        var response = controller.getUsersList(null, role, page, size, "Bearer fixture");
        assertEquals(200, response.getStatusCode().value());
        return (Map<?, ?>) response.getBody();
    }
}
