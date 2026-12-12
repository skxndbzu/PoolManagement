package com.poolguard.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.OffsetDateTime;
import java.util.UUID;

@Entity
@Table(name = "check_policies")
@org.hibernate.annotations.SQLRestriction("retired = false")
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class CheckPolicy {
    @Id
    private UUID id;

    @Column(nullable = false, length = 500)
    private String title;

    @Column(name = "expected_answer", nullable = false, columnDefinition = "TEXT")
    private String expectedAnswer;

    @jakarta.persistence.Enumerated(jakarta.persistence.EnumType.STRING)
    @Column(name = "match_mode", nullable = false, length = 16)
    @Builder.Default
    private MatchMode matchMode = MatchMode.FUZZY;

    @Column(name = "capability_tag", nullable = false)
    private String capabilityTag;

    @Column(name = "sort_order", nullable = false)
    private Integer sortOrder;

    @Column(nullable = false)
    private Boolean active;

    @Column(nullable = false)
    private Integer version;

    @Column(name = "created_at", nullable = false, updatable = false)
    private OffsetDateTime createdAt;

    @Column(name = "updated_at", nullable = false)
    private OffsetDateTime updatedAt;

    @Column(columnDefinition="TEXT") private String projectScope;
    @Column(columnDefinition="TEXT") private String modelScope;
    @Column(nullable=false) @Builder.Default private boolean observeOnly=false;
    @Column(nullable=false) @Builder.Default private double tolerance=0;
    @Column(nullable=false) @Builder.Default private boolean retired=false;
    public CheckPolicy(UUID id,String title,String answer,MatchMode mode,String tag,Integer order,Boolean active,Integer version,OffsetDateTime created,OffsetDateTime updated) {
        this(id,title,answer,mode,tag,order,active,version,created,updated,null,null,false,0,false);
    }
}
