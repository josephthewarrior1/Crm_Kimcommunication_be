package com.crm.repository;

/** Small search and sort projection. Full company details are only needed for the selected page. */
public record CompanyListRow(Long id, String name, String brandName, String city, String industry,
                             Long groupId, String groupName, long contactCount) {}
