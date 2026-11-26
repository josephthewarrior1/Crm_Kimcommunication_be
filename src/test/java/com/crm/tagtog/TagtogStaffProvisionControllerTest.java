package com.crm.tagtog;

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

    @Test void callerCannotSupplyIdentityRolesOrOtherAccountFields() throws Exception {
        for (String body : new String[]{"{\"email\":\"fake@pilot.example\"}","{\"existingUserId\":0}",
                "{\"existingUserId\":\"1\"}","{\"existingUserId\":1,\"role\":\"ADMIN\"}","[]","null"}) {
            assertThrows(TagtogException.class, () -> api.provision("2", "Bearer fixture", json.readTree(body)));
        }
        verifyNoInteractions(iam, owner, accounts);
    }

    @Test void noTargetAccessPreventsNativeChanges() {
        when(iam.crmStaff("Bearer fixture", "2")).thenThrow(new TagtogException(403,"DENIED","Denied"));
        assertThrows(TagtogException.class, () -> api.provision("2","Bearer fixture",null));
        verifyNoInteractions(owner, accounts);
    }

    @Test void explicitConfirmationRequiresVerifiedIamAndOwnedDataset() throws Exception {
        var target = new TagtogIamClient.StaffIdentity(1,"person@pilot.example","Staff");
        when(iam.crmStaff("Bearer fixture", "2")).thenReturn(target);
        api.provision("2","Bearer fixture",json.readTree("{\"existingUserId\":7}"));
        var order = inOrder(iam, owner, accounts);
        order.verify(iam).crmStaff("Bearer fixture","2");
        order.verify(owner).verify();
        order.verify(accounts).onboard("2",target,7L);
    }
}
