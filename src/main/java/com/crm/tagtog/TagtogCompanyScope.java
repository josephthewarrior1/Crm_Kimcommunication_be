package com.crm.tagtog;

import com.fasterxml.jackson.databind.JsonNode;

/** A server-configured company boundary, never selected by a request parameter or local role. */
final class TagtogCompanyScope {
    private TagtogCompanyScope() {}

    static void requireAccess(TagtogProperties config, JsonNode access) {
        requireId(config, access == null ? null : access.get("companyId"));
    }

    static void requireIdentity(TagtogProperties config, JsonNode user) {
        requireId(config, user == null ? null : user.path("company").get("id"));
    }

    private static void requireId(TagtogProperties config, JsonNode id) {
        config.requireEnabled();
        if (id == null || !id.isIntegralNumber() || !id.canConvertToLong() || id.longValue() <= 0
                || !config.companyId.equals(id.longValue())) {
            throw new TagtogException(403, "CRM_COMPANY_MISMATCH", "This CRM workspace belongs to another company");
        }
    }
}
