package com.crm.domain;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import jakarta.persistence.*;
import lombok.*;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.UUID;

@Entity
@Table(name = "events")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
@JsonIgnoreProperties({"hibernateLazyInitializer", "handler"})
public class Event {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false)
    private String name;

    @Enumerated(EnumType.STRING)
    @Column(name = "event_type")
    private EventType eventType;

    @Column(name = "client_name")
    private String clientName;

    @Column(name = "date_start")
    private LocalDate dateStart;

    @Column(name = "date_end")
    private LocalDate dateEnd;

    private String notes;

    @com.fasterxml.jackson.annotation.JsonProperty(access = com.fasterxml.jackson.annotation.JsonProperty.Access.READ_ONLY)
    @Setter(AccessLevel.NONE)
    @Column(name = "pms_import_add_on", length = 100, insertable = false, updatable = false)
    private String addOn;

    @Column(name = "target_participants")
    @Builder.Default
    private Integer targetParticipants = 0;

    // ponytail: mapping link to EMS event ID
    @Column(name = "ems_event_id")
    private Long emsEventId;

    @com.fasterxml.jackson.annotation.JsonProperty(access = com.fasterxml.jackson.annotation.JsonProperty.Access.READ_ONLY)
    @Column(name = "tagtog_ems_dataset_id")
    private UUID tagtogEmsDatasetId;

    @Column(name = "pms_event_id", unique = true)
    private Long pmsEventId;

    @Enumerated(EnumType.STRING)
    @Column(name = "ems_source", length = 16)
    private EmsSource emsSource;

    @Enumerated(EnumType.STRING)
    @Column(name = "sync_destination", length = 16)
    private DatabaseDestination syncDestination;

    @Column(name = "created_at", nullable = false, updatable = false)
    private LocalDateTime createdAt;

    @Column(name = "updated_at", nullable = false)
    private LocalDateTime updatedAt;

    @Transient
    private Integer registeredCount;

    @Transient
    private Integer onLocationCount;

    @Transient
    private Boolean targetAchieved;

    @PrePersist
    protected void onCreate() {
        createdAt = LocalDateTime.now();
        updatedAt = LocalDateTime.now();
    }

    @PreUpdate
    protected void onUpdate() {
        updatedAt = LocalDateTime.now();
    }
}
