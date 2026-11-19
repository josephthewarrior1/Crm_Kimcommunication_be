package com.crm.integration;

import com.crm.domain.Company;
import com.crm.domain.CompanyBranch;
import com.crm.domain.Database;
import com.crm.domain.DatabaseDestination;
import com.crm.domain.DatabaseEmail;
import com.crm.domain.FlaggedIdentity;
import com.crm.domain.RemovalRequest;
import com.crm.repository.DatabaseRepository;
import com.crm.repository.DatabaseEmailRepository;
import com.crm.repository.FlaggedIdentityRepository;
import com.crm.repository.RemovalRequestRepository;
import com.crm.tagtog.TagtogException;
import org.springframework.beans.BeanUtils;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/** Copies only an explicitly reviewed profile. It never searches by email, phone, or name. */
@Service
@Transactional(propagation=Propagation.MANDATORY)
public class ProjectConnectorProfileCopier {
    private final DatabaseRepository profiles;
    private final DatabaseEmailRepository emails;
    private final FlaggedIdentityRepository flags;
    private final RemovalRequestRepository removals;
    public ProjectConnectorProfileCopier(DatabaseRepository profiles, DatabaseEmailRepository emails,
            FlaggedIdentityRepository flags, RemovalRequestRepository removals) {
        this.profiles=profiles;this.emails=emails;this.flags=flags;this.removals=removals;
    }
    public record Copied(long profileId, Map<Long,Long> emailIds, Map<Long,Long> flagIds) {}
    public Copied copy(long sourceId, String destination) {
        DatabaseDestination selected=DatabaseDestination.valueOf(destination);
        Database original=profiles.findById(sourceId).orElseThrow(()->new TagtogException(409,"CONNECTOR_CLASSIFICATION_CHANGED","A reviewed contact is no longer available"));
        Database copy=new Database();
        BeanUtils.copyProperties(original,copy,"id","emails","company","branch","databaseDestination","createdAt","updatedAt");
        copy.setDatabaseDestination(selected);
        if(selected==DatabaseDestination.PARTICIPANT) {
            if(blank(copy.getInstitutionName())&&original.getCompany()!=null)copy.setInstitutionName(original.getCompany().getName());
            organization(original,copy);
        } else {copy.setCompany(original.getCompany());copy.setBranch(original.getBranch());}
        copy=profiles.saveAndFlush(copy);
        var emailIds=new LinkedHashMap<Long,Long>();var copiedEmails=new ArrayList<DatabaseEmail>();
        for(DatabaseEmail source:original.getEmails()==null?java.util.List.<DatabaseEmail>of():original.getEmails()) {
            DatabaseEmail target=new DatabaseEmail();BeanUtils.copyProperties(source,target,"id","database","createdAt");target.setDatabase(copy);
            if(selected==DatabaseDestination.PARTICIPANT){target.setEmailType("personal");target.setIsCorporate(false);}
            target=emails.saveAndFlush(target);emailIds.put(source.getId(),target.getId());copiedEmails.add(target);
        }
        copy.setEmails(copiedEmails);
        var flagIds=new LinkedHashMap<Long,Long>();
        for(FlaggedIdentity source:flags.findAll())if(source.getDatabase()!=null&&Objects.equals(source.getDatabase().getId(),sourceId)) {
            FlaggedIdentity target=new FlaggedIdentity();BeanUtils.copyProperties(source,target,"id","database","createdAt","updatedAt");
            target.setDatabase(copy);target.setLinkedFlag(null);target=flags.saveAndFlush(target);flagIds.put(source.getId(),target.getId());
        }
        for(RemovalRequest source:removals.findAll())if(source.getDatabase()!=null&&Objects.equals(source.getDatabase().getId(),sourceId)) {
            RemovalRequest target=new RemovalRequest();BeanUtils.copyProperties(source,target,"id","database","createdAt");target.setDatabase(copy);removals.save(target);
        }
        flags.flush();removals.flush();
        return new Copied(copy.getId(),Map.copyOf(emailIds),Map.copyOf(flagIds));
    }
    public void restoreFlagLinks(Map<Long,Long> copied,java.util.Set<Long> preserved) {
        for(var entry:copied.entrySet()) {
            FlaggedIdentity source=flags.findById(entry.getKey()).orElseThrow(ProjectConnectorProfileCopier::changed);
            if(source.getLinkedFlag()==null)continue;
            Long target=copied.get(source.getLinkedFlag().getId());
            if(target==null&&preserved.contains(source.getLinkedFlag().getId()))target=source.getLinkedFlag().getId();
            if(target==null)throw changed();
            FlaggedIdentity copy=flags.findById(entry.getValue()).orElseThrow(ProjectConnectorProfileCopier::changed);
            copy.setLinkedFlag(flags.getReferenceById(target));flags.save(copy);
        }
        flags.flush();
    }
    private static TagtogException changed(){return new TagtogException(409,"CONNECTOR_CLASSIFICATION_CHANGED","Review the exact linked restrictions before copying a profile");}
    private static void organization(Database original,Database copy) {
        Company company=original.getCompany();if(company==null||!normalized(copy.getInstitutionName()).equals(normalized(company.getName())))return;
        CompanyBranch branch=original.getBranch();if(branch!=null&&!Objects.equals(branch.getCompanyId(),company.getId()))branch=null;
        if(blank(copy.getOrganizationGroupName())&&company.getGroup()!=null)copy.setOrganizationGroupName(company.getGroup().getName());
        if(blank(copy.getOrganizationBrandName()))copy.setOrganizationBrandName(company.getBrandName());
        if(blank(copy.getOrganizationAddress()))copy.setOrganizationAddress(branch!=null&&!blank(branch.getAddress())?branch.getAddress():company.getAddress());
        if(blank(copy.getOrganizationOfficePhone()))copy.setOrganizationOfficePhone(branch!=null&&!blank(branch.getOfficePhone())?branch.getOfficePhone():company.getOfficePhone());
        if(blank(copy.getOrganizationIndustry()))copy.setOrganizationIndustry(company.getIndustry());
        if(blank(copy.getOrganizationSizeRevenue()))copy.setOrganizationSizeRevenue(company.getCompanySizeRevenue());
        if(blank(copy.getOrganizationSizeEmployee()))copy.setOrganizationSizeEmployee(company.getCompanySizeEmployee());
        if(blank(copy.getOrganizationBranchName())&&branch!=null)copy.setOrganizationBranchName(branch.getName());
        if(blank(copy.getOrganizationPostalCode()))copy.setOrganizationPostalCode(branch!=null&&!blank(branch.getPostalCode())?branch.getPostalCode():company.getPostalCode());
        if(blank(copy.getOrganizationWebsite()))copy.setOrganizationWebsite(company.getWebsite());
    }
    private static boolean blank(String value){return value==null||value.isBlank();}
    private static String normalized(String value){return value==null?"":value.trim().replaceAll("(?U)\\s+"," ").toLowerCase(Locale.ROOT);}
}
