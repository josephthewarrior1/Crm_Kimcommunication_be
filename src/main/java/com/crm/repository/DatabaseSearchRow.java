package com.crm.repository;

import com.crm.domain.Company;
import com.crm.domain.CompanyBranch;
import com.crm.domain.Database;
import com.crm.domain.DatabaseDestination;
import com.crm.domain.DatabaseEmail;
import com.crm.domain.DatabaseSource;
import com.crm.domain.Group;
import com.crm.domain.PositionLevel;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public record DatabaseSearchRow(
        Long id, DatabaseDestination destination, String salutation,
        String firstName, String lastName, String jobTitle, PositionLevel positionLevel,
        String specialityDivision, String mobilePhone, String normalizedPhone, DatabaseSource source,
        String institutionName, String participantCategory, String organizationGroupName, String organizationBrandName,
        String organizationAddress, String organizationOfficePhone, String organizationIndustry,
        String organizationSizeRevenue, String organizationSizeEmployee, String organizationBranchName,
        String organizationPostalCode, String organizationWebsite,
        Long companyId, String companyName, String companyBrand, String companyIndustry, String companyWebsite,
        String companyCity, String companyAddress, String companyOfficePhone, Long groupId, String groupName,
        Long branchId, Long branchCompanyId, String branchName, String branchCity, String branchAddress,
        String branchOfficePhone, String email, String emailType, Boolean isCorporate) {

    /**
     * Build request-local values for the existing search and completeness rules.
     * Only fully fetched contacts may be returned as list items.
     */
    public static List<Database> searchContacts(List<DatabaseSearchRow> rows) {
        Map<Long, Database> contacts = new LinkedHashMap<>();
        for (DatabaseSearchRow row : rows) {
            Database contact = contacts.computeIfAbsent(row.id(), id -> row.toSearchContact());
            if (row.email() != null) {
                contact.getEmails().add(DatabaseEmail.builder()
                        .email(row.email()).emailType(row.emailType()).isCorporate(row.isCorporate()).build());
            }
        }
        return new ArrayList<>(contacts.values());
    }

    private Database toSearchContact() {
        Group group = groupId == null ? null : Group.builder().id(groupId).name(groupName).build();
        Company company = companyId == null ? null : Company.builder().id(companyId).name(companyName)
                .brandName(companyBrand).industry(companyIndustry).website(companyWebsite).city(companyCity)
                .address(companyAddress).officePhone(companyOfficePhone).group(group).build();
        CompanyBranch branch = branchId == null ? null : CompanyBranch.builder().id(branchId).companyId(branchCompanyId)
                .name(branchName).city(branchCity).address(branchAddress).officePhone(branchOfficePhone).build();
        return Database.builder().id(id).databaseDestination(destination).salutation(salutation)
                .firstName(firstName).lastName(lastName).jobTitle(jobTitle).positionLevel(positionLevel)
                .specialityDivision(specialityDivision).mobilePhone(mobilePhone).normalizedPhone(normalizedPhone).source(source)
                .institutionName(institutionName).participantCategory(participantCategory)
                .organizationGroupName(organizationGroupName).organizationBrandName(organizationBrandName)
                .organizationAddress(organizationAddress).organizationOfficePhone(organizationOfficePhone)
                .organizationIndustry(organizationIndustry).organizationSizeRevenue(organizationSizeRevenue)
                .organizationSizeEmployee(organizationSizeEmployee).organizationBranchName(organizationBranchName)
                .organizationPostalCode(organizationPostalCode).organizationWebsite(organizationWebsite)
                .company(company).branch(branch).emails(new ArrayList<>()).build();
    }
}
