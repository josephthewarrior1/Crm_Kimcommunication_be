package com.crm.tagtog;

/** Records an administrator explicitly confirming a native CRM administrator. */
public interface NativeAdminGrant {
    void confirm(long userId);
}
