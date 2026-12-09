package com.crm.tagtog;

import com.crm.domain.Role;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class TagtogStaffProvisionControllerTest {
    private final TagtogIamClient iam = mock(TagtogIamClient.class);
    private final TagtogInstanceOwnerVerifier owner = mock(TagtogInstanceOwnerVerifier.class);
    private final TagtogAccountManagementService accounts = mock(TagtogAccountManagementService.class);
    private final TagtogStaffProvisionController api = new TagtogStaffProvisionController(iam, owner, accounts);
    private final ObjectMapper json = new ObjectMapper();

    @Test void callerCannotSupplyAnInvalidOrAmbiguousProvisioningRequest() throws Exception {
        for (String body : new String[]{"{\"email\":\"fake@pilot.example\"}","{\"existingUserId\":0}",
                "{\"existingUserId\":\"1\"}","{\"existingUserId\":1,\"role\":\"ADMIN\"}","{\"initialRole\":\"SUPER_ADMIN\"}","{\"initialRole\":null}",
                "{\"initialRole\":\"ADMIN\",\"existingUserId\":7}","[]","null"}) {
            assertThrows(TagtogException.class, () -> api.provision("2", "Bearer fixture", json.readTree(body)));
        }
        verifyNoInteractions(iam, owner, accounts);
    }

    @Test void noTargetAccessPreventsNativeChanges() throws Exception {
        when(iam.crmStaff("Bearer fixture", "2")).thenThrow(new TagtogException(403,"DENIED","Denied"));
        assertThrows(TagtogException.class, () -> api.provision("2","Bearer fixture",
                json.readTree("{\"initialRole\":\"ADMIN\"}")));
        verifyNoInteractions(owner, accounts);
    }

    @Test void explicitConfirmationRequiresVerifiedIamAndOwnedDataset() throws Exception {
        var target = new TagtogIamClient.StaffIdentity(1,"person@pilot.example","Staff");
        when(iam.crmStaff("Bearer fixture", "2")).thenReturn(target);
        api.provision("2","Bearer fixture",json.readTree("{\"existingUserId\":7}"));
        var order = inOrder(iam, owner, accounts);
        order.verify(iam).crmStaff("Bearer fixture","2");
        order.verify(owner).verify();
        order.verify(accounts).onboard("2",target,7L,Role.USER);
    }

    @Test void forwardsVerifiedInitialRoleAndDefaultsExistingCallersToUser() throws Exception {
        var target = new TagtogIamClient.StaffIdentity(1,"person@pilot.example","Staff");
        when(iam.crmStaff("Bearer fixture","2")).thenReturn(target);
        api.provision("2","Bearer fixture",json.readTree("{\"initialRole\":\"ADMIN\"}"));
        api.provision("2","Bearer fixture",json.readTree("{\"initialRole\":\"MANAGER\"}"));
        api.provision("2","Bearer fixture",null);
        verify(accounts).onboard("2",target,null,Role.ADMIN);
        verify(accounts).onboard("2",target,null,Role.MANAGER);
        verify(accounts).onboard("2",target,null,Role.USER);
    }

    @Test void returnsOnlyTheValidatedCallersProfile() {
        when(iam.profileSubject("Bearer fixture")).thenReturn("2");
        var profile = new TagtogAccountManagementService.ProfileReadiness("2", 7, true, true, false);
        when(accounts.profileReadiness("2")).thenReturn(profile);
        var response = api.profileReadiness("Bearer fixture");
        assertEquals(profile, response.getBody());
        assertEquals("no-store", response.getHeaders().getCacheControl());
        var order = inOrder(iam, owner, accounts);
        order.verify(iam).profileSubject("Bearer fixture");
        order.verify(owner).verify();
        order.verify(accounts).profileReadiness("2");
    }

    @Test void readinessDenialNeverReadsNativeProfiles() {
        when(iam.profileSubject("Bearer fixture")).thenThrow(new TagtogException(403,"DENIED","Denied"));
        assertThrows(TagtogException.class, () -> api.profileReadiness("Bearer fixture"));
        verifyNoInteractions(owner, accounts);
    }
}
