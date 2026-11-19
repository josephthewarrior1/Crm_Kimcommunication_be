package com.crm.integration;

import com.crm.domain.*;
import com.crm.domain.Database;
import com.crm.repository.*;
import com.crm.tagtog.TagtogException;
import org.junit.jupiter.api.Test;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ProjectConnectorProfileCopierTest {
    @Test void reviewedParticipantCopyPreservesSourceAttributionRestrictionsAndOrganizationWithoutMerging() {
        Fixture f=new Fixture();Database source=f.source;
        source.setIsActive(false);source.setCreatedByUserId(19L);source.setEntryMethod("manual");source.setMobilePhone("081200001111, 081300002222");
        source.getCompany().setGroup(Group.builder().id(80L).name("Original Holding").build());source.getCompany().setBrandName("Original Brand");
        source.getCompany().setIndustry("Education");source.getCompany().setCompanySizeRevenue("Revenue band");source.getCompany().setCompanySizeEmployee("Employee band");source.getCompany().setWebsite("https://synthetic.invalid");
        source.setBranch(CompanyBranch.builder().id(81L).companyId(20L).name("Original Campus").address("Campus Address").officePhone("021-111 ext 7").postalCode("12345").build());
        FlaggedIdentity flag=FlaggedIdentity.builder().id(31L).database(source).flagReason(FlagReason.duplicate_email).status(FlagStatus.confirmed).evidenceNotes("Retain evidence").build();f.flagRows.put(31L,flag);
        RemovalRequest removal=RemovalRequest.builder().id(41L).database(source).reason(RemovalReason.requested_takeout).status(RemovalStatus.done).requestedBy("Synthetic operator").sourceDb("Legacy import").notes("Retain takeout").build();f.removalRows.add(removal);
        var result=f.copier.copy(1,"PARTICIPANT");Database copy=f.profileRows.get(result.profileId());
        assertNotSame(source,copy);assertEquals(DatabaseDestination.PARTICIPANT,copy.getDatabaseDestination());assertNull(copy.getCompany());assertNull(copy.getBranch());
        assertFalse(copy.getIsActive());assertEquals(19L,copy.getCreatedByUserId());assertEquals("manual",copy.getEntryMethod());assertEquals(source.getMobilePhone(),copy.getMobilePhone());
        assertEquals("Original Company",copy.getInstitutionName());assertEquals("Original Holding",copy.getOrganizationGroupName());assertEquals("Original Brand",copy.getOrganizationBrandName());
        assertEquals("Original Campus",copy.getOrganizationBranchName());assertEquals("Campus Address",copy.getOrganizationAddress());assertEquals("021-111 ext 7",copy.getOrganizationOfficePhone());
        assertEquals("Education",copy.getOrganizationIndustry());assertEquals("Revenue band",copy.getOrganizationSizeRevenue());assertEquals("Employee band",copy.getOrganizationSizeEmployee());assertEquals("12345",copy.getOrganizationPostalCode());assertEquals("https://synthetic.invalid",copy.getOrganizationWebsite());
        assertEquals(DatabaseDestination.COMPANY,source.getDatabaseDestination());assertEquals(20L,source.getCompany().getId());assertEquals(81L,source.getBranch().getId());
        assertEquals(1,copy.getEmails().size());DatabaseEmail copiedEmail=copy.getEmails().get(0);assertNotSame(source.getEmails().get(0),copiedEmail);assertEquals("personal",copiedEmail.getEmailType());assertFalse(copiedEmail.getIsCorporate());assertEquals("corporate",source.getEmails().get(0).getEmailType());assertTrue(source.getEmails().get(0).getIsCorporate());
        assertEquals(copiedEmail.getId(),result.emailIds().get(11L));assertSame(source,flag.getDatabase());assertSame(source,removal.getDatabase());
        FlaggedIdentity copiedFlag=f.flagRows.get(result.flagIds().get(31L));assertSame(copy,copiedFlag.getDatabase());assertEquals(flag.getStatus(),copiedFlag.getStatus());assertEquals(flag.getEvidenceNotes(),copiedFlag.getEvidenceNotes());
        RemovalRequest copiedRemoval=f.removalRows.stream().filter(r->r.getDatabase()==copy).findFirst().orElseThrow();assertEquals(removal.getStatus(),copiedRemoval.getStatus());assertEquals(removal.getRequestedBy(),copiedRemoval.getRequestedBy());assertEquals(removal.getNotes(),copiedRemoval.getNotes());
        verify(f.profiles,never()).findAll();verify(f.emails,never()).findAllByEmailIgnoreCase(anyString());verify(f.profiles,never()).saveAndFlush(same(source));
    }
    @Test void differentInstitutionDoesNotAcquireEmployerDetailsAndCompanyCopyInventsNoMaster() {
        Fixture f=new Fixture();f.source.setInstitutionName("Different Campus");f.source.getCompany().setAddress("Employer Address");
        var participant=f.copier.copy(1,"PARTICIPANT");Database copy=f.profileRows.get(participant.profileId());assertEquals("Different Campus",copy.getInstitutionName());assertNull(copy.getOrganizationAddress());
        var company=f.copier.copy(copy.getId(),"COMPANY");Database corporate=f.profileRows.get(company.profileId());assertNull(corporate.getCompany());assertNull(corporate.getBranch());assertEquals("Different Campus",corporate.getInstitutionName());assertEquals("Employer Address",f.source.getCompany().getAddress());
    }
    @Test void linkedRestrictionGraphUsesExactCopiedOrPreservedIdsAndNeverDropsAnUnreviewedReference() {
        Fixture f=new Fixture();FlaggedIdentity a=FlaggedIdentity.builder().id(31L).database(f.source).status(FlagStatus.confirmed).build(),b=FlaggedIdentity.builder().id(32L).database(f.source).status(FlagStatus.confirmed).build();a.setLinkedFlag(b);b.setLinkedFlag(a);f.flagRows.put(31L,a);f.flagRows.put(32L,b);
        var copied=f.copier.copy(1,"PARTICIPANT");f.copier.restoreFlagLinks(copied.flagIds(),Set.of());
        FlaggedIdentity ca=f.flagRows.get(copied.flagIds().get(31L)),cb=f.flagRows.get(copied.flagIds().get(32L));assertSame(cb,ca.getLinkedFlag());assertSame(ca,cb.getLinkedFlag());assertSame(b,a.getLinkedFlag());assertSame(a,b.getLinkedFlag());
        assertEquals(409,assertThrows(TagtogException.class,()->f.copier.restoreFlagLinks(Map.of(31L,ca.getId()),Set.of())).status);
        f.copier.restoreFlagLinks(Map.of(31L,ca.getId()),Set.of(32L));assertSame(b,ca.getLinkedFlag());
    }
    private static final class Fixture {
        final DatabaseRepository profiles=mock(DatabaseRepository.class);final DatabaseEmailRepository emails=mock(DatabaseEmailRepository.class);final FlaggedIdentityRepository flags=mock(FlaggedIdentityRepository.class);final RemovalRequestRepository removals=mock(RemovalRequestRepository.class);
        final Map<Long,Database> profileRows=new LinkedHashMap<>();final Map<Long,FlaggedIdentity> flagRows=new LinkedHashMap<>();final List<RemovalRequest> removalRows=new ArrayList<>();final AtomicLong ids=new AtomicLong(100);
        final Database source=Database.builder().id(1L).firstName("Synthetic").lastName("Original").databaseDestination(DatabaseDestination.COMPANY).company(Company.builder().id(20L).name("Original Company").build()).build();
        final ProjectConnectorProfileCopier copier=new ProjectConnectorProfileCopier(profiles,emails,flags,removals);
        Fixture(){source.setEmails(new ArrayList<>(List.of(DatabaseEmail.builder().id(11L).database(source).email("same@example.test").emailType("corporate").isCorporate(true).isPrimary(true).isVerified(true).build())));profileRows.put(1L,source);
            when(profiles.findById(anyLong())).thenAnswer(c->Optional.ofNullable(profileRows.get(c.getArgument(0))));
            when(profiles.saveAndFlush(any())).thenAnswer(c->{Database p=c.getArgument(0);if(p.getId()==null)p.setId(ids.incrementAndGet());profileRows.put(p.getId(),p);return p;});
            when(emails.saveAndFlush(any())).thenAnswer(c->{DatabaseEmail e=c.getArgument(0);if(e.getId()==null)e.setId(ids.incrementAndGet());return e;});
            when(flags.findAll()).thenAnswer(c->new ArrayList<>(flagRows.values()));when(flags.findById(anyLong())).thenAnswer(c->Optional.ofNullable(flagRows.get(c.getArgument(0))));when(flags.getReferenceById(anyLong())).thenAnswer(c->flagRows.get(c.getArgument(0)));
            when(flags.saveAndFlush(any())).thenAnswer(c->{FlaggedIdentity flag=c.getArgument(0);if(flag.getId()==null)flag.setId(ids.incrementAndGet());flagRows.put(flag.getId(),flag);return flag;});
            when(removals.findAll()).thenAnswer(c->new ArrayList<>(removalRows));when(removals.save(any())).thenAnswer(c->{RemovalRequest r=c.getArgument(0);if(r.getId()==null)r.setId(ids.incrementAndGet());removalRows.add(r);return r;});
        }
    }
}
