package com.harness.llm.persistence;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.OffsetDateTime;
import java.util.List;

/**
 * model_endpoint 表的 Spring Data JPA 仓储（取代手写 JdbcTemplate SQL）。
 * Spring Data JPA 会按方法名自动解析生成对应 SQL，无需手写实现类。
 */
public interface ModelEndpointRepository extends JpaRepository<ModelEndpointEntity, String> {

    /**
     * 查询全部模型端点，排序规则：
     * 按角色升序 → 默认模型置顶（is_default DESC）→ 优先级数字小的在前（priority ASC）→ id 升序。
     */
    List<ModelEndpointEntity> findAllByOrderByRoleAscIsDefaultDescPriorityAscIdAsc();

    /**
     * 查询某个角色下所有“已启用”的候选端点（ModelRouter 路由挑模型时使用），
     * 排序规则：默认模型优先 → priority 升序 → id 升序。
     */
    List<ModelEndpointEntity> findByRoleAndEnabledTrueOrderByIsDefaultDescPriorityAscIdAsc(String role);

    /**
     * 统计某个角色下“已启用”的端点数量（删除保护用：防止删光最后一个可用 SMART 主模型）。
     */
    long countByRoleAndEnabledTrue(String role);

    /**
     * 将指定角色下的所有端点取消默认标记（在把某个新端点设为默认前先调用，保证同角色只有一个默认）。
     * 注：@Modifying 表示这是 UPDATE/DELETE 语句，必须在 @Transactional 事务中调用。
     */
    @Modifying
    @Query("UPDATE ModelEndpointEntity m SET m.isDefault = false, m.updatedAt = :now WHERE m.role = :role")
    int clearDefaultByRole(@Param("role") String role, @Param("now") OffsetDateTime now);
}
