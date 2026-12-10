package com.hotel.backend.models;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.index.Indexed;
import org.springframework.data.mongodb.core.mapping.Document;

import java.time.Instant;
import java.util.Map;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@Document(collection = "audit_logs")
public class AuditLog {

    @Id
    private String id;

    @Indexed
    private String actorUsername;

    private String actorName;

    private String actorRole;

    @Indexed
    private String action;

    @Indexed
    private String entityType;

    private String entityId;

    private String summary;

    private Map<String, Object> details;

    private String ipAddress;

    @Indexed
    private Instant createdAt;
}
