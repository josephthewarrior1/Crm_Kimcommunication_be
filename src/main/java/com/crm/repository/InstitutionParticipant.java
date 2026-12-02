package com.crm.repository;

import com.crm.domain.PositionLevel;

public record InstitutionParticipant(Long id, String firstName, String lastName, String institutionName,
                                     String jobTitle, PositionLevel positionLevel) {}
