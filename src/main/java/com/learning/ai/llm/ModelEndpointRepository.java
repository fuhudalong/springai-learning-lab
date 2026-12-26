package com.learning.ai.llm;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;

/**
 * model_endpoint 表的 JDBC 仓储（建表见 sql/03_llm_models.sql）。
 */
@Repository
public class ModelEndpointRepository {

    public record Record(
            String id,
            String role,
            String provider,
            String displayName,
            String baseUrl,
            String completionsPath,
            String modelName,
            String apiKeyEnv,
            String apiKeyCipher,
            boolean supportsThinking,
            boolean supportsVision,
            boolean enabled,
            boolean isDefault,
            int priority,
            OffsetDateTime updatedAt
    ) {
    }

    private static final RowMapper<Record> ROW_MAPPER = ModelEndpointRepository::mapRow;

    private final JdbcTemplate jdbcTemplate;

    public ModelEndpointRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public List<Record> findAll() {
        String sql = """
                SELECT id, role, provider, display_name, base_url, completions_path,
                       model_name, api_key_env, api_key_cipher, supports_thinking, supports_vision,
                       enabled, is_default, priority, updated_at
                FROM model_endpoint
                ORDER BY role ASC, is_default DESC, priority ASC, id ASC
                """;
        return jdbcTemplate.query(sql, ROW_MAPPER);
    }

    public Optional<Record> findById(String id) {
        String sql = """
                SELECT id, role, provider, display_name, base_url, completions_path,
                       model_name, api_key_env, api_key_cipher, supports_thinking, supports_vision,
                       enabled, is_default, priority, updated_at
                FROM model_endpoint
                WHERE id = ?
                """;
        List<Record> list = jdbcTemplate.query(sql, ROW_MAPPER, id);
        return list.isEmpty() ? Optional.empty() : Optional.of(list.get(0));
    }

    public List<Record> findEnabledByRole(ModelRole role) {
        String sql = """
                SELECT id, role, provider, display_name, base_url, completions_path,
                       model_name, api_key_env, api_key_cipher, supports_thinking, supports_vision,
                       enabled, is_default, priority, updated_at
                FROM model_endpoint
                WHERE role = ? AND enabled = TRUE
                ORDER BY is_default DESC, priority ASC, id ASC
                """;
        return jdbcTemplate.query(sql, ROW_MAPPER, role.name());
    }

    public int countEnabledByRole(ModelRole role) {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM model_endpoint WHERE role = ? AND enabled = TRUE",
                Integer.class,
                role.name()
        );
        return count != null ? count : 0;
    }

    @Transactional
    public void upsert(Record r, boolean clearCipherOnBaseUrlChange) {
        if (r.isDefault()) {
            jdbcTemplate.update("UPDATE model_endpoint SET is_default = FALSE, updated_at = NOW() WHERE role = ?", r.role());
        }
        // 【P0 安全坑】旧写法无条件 COALESCE 保留原密文：
        // 如果有人只把 baseUrl 改成恶意地址、不填 apiKey，旧密文会被保留并在下次调用/测速时把真实 Key 发给恶意地址！
        // api_key_cipher = COALESCE(EXCLUDED.api_key_cipher, model_endpoint.api_key_cipher),
        // 改法：当检测到 baseUrl 变化且未重新传入新 Key 时，强制清空密文（CASE WHEN ? THEN NULL ...）
        String sql = """
                INSERT INTO model_endpoint
                    (id, role, provider, display_name, base_url, completions_path,
                     model_name, api_key_env, api_key_cipher, supports_thinking, supports_vision,
                     enabled, is_default, priority, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, NOW())
                ON CONFLICT (id) DO UPDATE SET
                    role = EXCLUDED.role,
                    provider = EXCLUDED.provider,
                    display_name = EXCLUDED.display_name,
                    base_url = EXCLUDED.base_url,
                    completions_path = EXCLUDED.completions_path,
                    model_name = EXCLUDED.model_name,
                    api_key_env = EXCLUDED.api_key_env,
                    api_key_cipher = CASE
                        WHEN ? THEN NULL
                        ELSE COALESCE(EXCLUDED.api_key_cipher, model_endpoint.api_key_cipher)
                    END,
                    supports_thinking = EXCLUDED.supports_thinking,
                    supports_vision = EXCLUDED.supports_vision,
                    enabled = EXCLUDED.enabled,
                    is_default = EXCLUDED.is_default,
                    priority = EXCLUDED.priority,
                    updated_at = NOW()
                """;
        jdbcTemplate.update(sql,
                r.id(), r.role(), r.provider(), r.displayName(), r.baseUrl(), r.completionsPath(),
                r.modelName(), r.apiKeyEnv(), r.apiKeyCipher(), r.supportsThinking(), r.supportsVision(),
                r.enabled(), r.isDefault(), r.priority(),
                clearCipherOnBaseUrlChange);
    }

    @Transactional
    public boolean setDefault(String id) {
        Optional<Record> target = findById(id);
        if (target.isEmpty()) {
            return false;
        }
        String role = target.get().role();
        jdbcTemplate.update("UPDATE model_endpoint SET is_default = FALSE, updated_at = NOW() WHERE role = ?", role);
        jdbcTemplate.update("UPDATE model_endpoint SET is_default = TRUE, enabled = TRUE, updated_at = NOW() WHERE id = ?", id);
        return true;
    }

    public boolean toggleEnabled(String id) {
        int rows = jdbcTemplate.update(
                "UPDATE model_endpoint SET enabled = NOT enabled, updated_at = NOW() WHERE id = ?",
                id
        );
        return rows > 0;
    }

    public boolean deleteById(String id) {
        return jdbcTemplate.update("DELETE FROM model_endpoint WHERE id = ?", id) > 0;
    }

    private static Record mapRow(ResultSet rs, int rowNum) throws SQLException {
        return new Record(
                rs.getString("id"),
                rs.getString("role"),
                rs.getString("provider"),
                rs.getString("display_name"),
                rs.getString("base_url"),
                rs.getString("completions_path"),
                rs.getString("model_name"),
                rs.getString("api_key_env"),
                rs.getString("api_key_cipher"),
                rs.getBoolean("supports_thinking"),
                rs.getBoolean("supports_vision"),
                rs.getBoolean("enabled"),
                rs.getBoolean("is_default"),
                rs.getInt("priority"),
                rs.getObject("updated_at", OffsetDateTime.class)
        );
    }
}
