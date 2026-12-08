package com.crm.controller;

import com.crm.domain.Database;
import com.crm.domain.DatabaseDestination;
import com.crm.domain.DatabaseEmail;
import com.crm.domain.FlagStatus;
import com.crm.repository.DatabaseRepository;
import com.crm.repository.DatabaseSearchRow;
import com.crm.repository.FlaggedIdentityRepository;

import java.util.List;
import java.util.Objects;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.when;

final class DatabaseSearchFixture {
    private DatabaseSearchFixture() {}

    static void stubReadQueries(DatabaseRepository databases, FlaggedIdentityRepository flags) {
        when(databases.findVisibleSearchRows()).thenAnswer(call -> {
            var confirmed = flags.findAll().stream().filter(flag -> flag.getStatus() == FlagStatus.confirmed)
                    .map(flag -> flag.getDatabase() == null ? null : flag.getDatabase().getId())
                    .filter(Objects::nonNull).collect(Collectors.toSet());
            return databases.findAllWithSearchDetails().stream()
                    .filter(contact -> !Boolean.FALSE.equals(contact.getIsActive()))
                    .filter(contact -> contact.getDatabaseDestination() != DatabaseDestination.BOTH)
                    .filter(contact -> !confirmed.contains(contact.getId()))
                    .flatMap(contact -> {
                        if (contact.getEmails() == null || contact.getEmails().isEmpty()) {
                            return Stream.of(project(contact, null));
                        }
                        return contact.getEmails().stream().map(email -> project(contact, email));
                    }).toList();
        });
        when(databases.findSearchDetailsByIdIn(anyList())).thenAnswer(call -> {
            List<Long> ids = call.getArgument(0);
            return databases.findAllWithSearchDetails().stream()
                    .filter(contact -> ids.contains(contact.getId())).toList();
        });
    }

    private static DatabaseSearchRow project(Database contact, DatabaseEmail email) {
        var company = contact.getCompany();
        var group = company == null ? null : company.getGroup();
        var branch = contact.getBranch();
        return new DatabaseSearchRow(contact.getId(), contact.getDatabaseDestination(), contact.getSalutation(),
                contact.getFirstName(), contact.getLastName(), contact.getJobTitle(), contact.getPositionLevel(),
                contact.getSpecialityDivision(), contact.getMobilePhone(), contact.getNormalizedPhone(),
                contact.getSource(), contact.getInstitutionName(), contact.getParticipantCategory(),
                contact.getOrganizationGroupName(), contact.getOrganizationBrandName(), contact.getOrganizationAddress(),
                contact.getOrganizationOfficePhone(), contact.getOrganizationIndustry(), contact.getOrganizationSizeRevenue(),
                contact.getOrganizationSizeEmployee(), contact.getOrganizationBranchName(), contact.getOrganizationPostalCode(),
                contact.getOrganizationWebsite(), company == null ? null : company.getId(),
                company == null ? null : company.getName(), company == null ? null : company.getBrandName(),
                company == null ? null : company.getIndustry(), company == null ? null : company.getWebsite(),
                company == null ? null : company.getCity(), company == null ? null : company.getAddress(),
                company == null ? null : company.getOfficePhone(),
                group == null ? null : group.getId(), group == null ? null : group.getName(),
                branch == null ? null : branch.getId(), branch == null ? null : branch.getCompanyId(),
                branch == null ? null : branch.getName(), branch == null ? null : branch.getCity(),
                branch == null ? null : branch.getAddress(), branch == null ? null : branch.getOfficePhone(),
                email == null ? null : email.getEmail(), email == null ? null : email.getEmailType(),
                email == null ? null : email.getIsCorporate());
    }
}
