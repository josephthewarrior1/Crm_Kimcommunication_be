package com.crm.integration;

import java.util.List;

public record ProjectConnectorRequest(Long sourceProjectId, String sourceHash, Long expectedVersion, Long emsEventId,
    Long targetEventId, Long crmClientCompanyId, Project project, List<Registration> registrations, List<ContactLink> contactLinks,
    String destination) {
    public ProjectConnectorRequest(Long sourceProjectId,String sourceHash,Long expectedVersion,Long emsEventId,Long targetEventId,
        Long crmClientCompanyId,Project project,List<Registration> registrations,List<ContactLink> contactLinks) {
        this(sourceProjectId,sourceHash,expectedVersion,emsEventId,targetEventId,crmClientCompanyId,project,registrations,contactLinks,null);
    }
    public record Project(String name,String dateStart,String dateEnd) {}
    public record Registration(Long registrationId,Long participantId,String fullName,String email,String phone,String company,
                               String jobTitle,String industry,String status,Attendance attendance,
                               String institutionName,String participantCategory,Organization organization,String registeredAt) {
        public Registration(Long registrationId,Long participantId,String fullName,String email,String phone,String company,
            String jobTitle,String industry,String status,Attendance attendance,String institutionName,String participantCategory,Organization organization) {
            this(registrationId,participantId,fullName,email,phone,company,jobTitle,industry,status,attendance,institutionName,participantCategory,organization,null);
        }
        public Registration(Long registrationId,Long participantId,String fullName,String email,String phone,String company,
            String jobTitle,String industry,String status,Attendance attendance) {
            this(registrationId,participantId,fullName,email,phone,company,jobTitle,industry,status,attendance,null,null,null,null);
        }
    }
    public record Organization(String groupName,String brandName,String address,String officePhone,String industry,
                               String sizeRevenue,String sizeEmployee,String branchName,String postalCode,String website) {}
    public record Attendance(String status,String checkedInAt,String checkedOutAt) {}
    public record ContactLink(String sourcePersonKey,Long contactId) {}
}
