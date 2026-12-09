package com.crm.tagtog;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class SharedOfficeMembershipTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test void officeAndRoleComeFromTypedActiveMembership() {
        var claims=json.createObjectNode().put("companyId",19).put("actorType","HUMAN")
                .put("active",true).put("hasSystemAccess",true).put("officeMemberRole","OWNER");
        assertEquals(19L,OfficeMembership.company(claims));
        assertEquals("ADMIN",OfficeMembership.nativeRole(claims));
        assertEquals("MANAGER",OfficeMembership.nativeRole(claims.put("officeMemberRole","STAFF")));
        assertThrows(TagtogException.class,()->OfficeMembership.company(claims.put("companyId","19")));
        assertThrows(TagtogException.class,()->OfficeMembership.nativeRole(claims.put("active", false)));
    }
}
