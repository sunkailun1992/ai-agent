package com.kellen.agent.database;

import com.kellen.test.containers.PostgresqlSchemaFixture;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Testcontainers;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 本服务的 Flyway 迁移在 CI 起的临时 PostgreSQL 18 上执行：新空库首次启动建出 Seata AT 的 undo_log，不建任何业务表（ai-agent 不放业务表）。
 * 每个测试独占一个 schema；本机没有 Docker 时整类跳过（与其他服务的同名测试一致）。
 */
@Testcontainers(disabledWithoutDocker = true)
class PostgresqlSchemaIT extends PostgresqlSchemaFixture {

    @Test
    void migratesEmptySchemaToOnlyTheSeataUndoLog() throws Exception {
        assertThat(migrate(null).success).isTrue();
        assertThat(appliedVersions()).containsExactly("1");
        assertThat(strings("SELECT table_name FROM information_schema.tables WHERE table_schema = '" + schema
                + "' AND table_name <> 'flyway_schema_history' ORDER BY table_name")).containsExactly("undo_log");
        assertThat(columns("undo_log"))
                .containsExactly("id", "branch_id", "xid", "context", "rollback_info", "log_status", "log_created", "log_modified");
    }
}
