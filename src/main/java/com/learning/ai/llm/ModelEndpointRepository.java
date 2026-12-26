package com.learning.ai.llm;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.OffsetDateTime;
import java.util.List;

/**
 * model_endpoint 表的 Spring Data JPA 仓储（取代手写 JdbcTemplate SQL）。
 */
public interface ModelEndpointRepository extends JpaRepository<ModelEndpointEntity, String> {

    List<ModelEndpointEntity> findAllByOrderByRoleAscIsDefaultDescPriorityAscIdAsc();

    List<ModelEndpointEntity> findByRoleAndEnabledTrueOrderByIsDefaultDescPriorityAscIdAsc(String role);

    long countByRoleAndEnabledTrue(String role);

    @Modifying
    @Query("UPDATE ModelEndpointEntity m SET m.isDefault = false, m.updatedAt = :now WHERE m.role = :role")
    int clearDefaultByRole(@Param("role") String role, @Param("now") OffsetDateTime now);
}
