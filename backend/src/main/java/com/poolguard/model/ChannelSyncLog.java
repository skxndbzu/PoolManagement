package com.poolguard.model;

import jakarta.persistence.*;
import lombok.*;
import java.time.OffsetDateTime;
import java.util.UUID;

@Entity
@Table(name = "channel_sync_log")
@Getter @NoArgsConstructor @AllArgsConstructor
public class ChannelSyncLog {
    @Id private UUID id;
    @Column(nullable = false) private OffsetDateTime syncedAt;
    @Column(nullable = false) private boolean success;
    @Column(columnDefinition = "TEXT", nullable = false) private String summary;
    @Column(columnDefinition = "TEXT", nullable = false) private String changes;
}
