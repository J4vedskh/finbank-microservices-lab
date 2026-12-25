package com.banking.payment.messaging;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DatabaseMetaData;
import java.sql.SQLException;
import java.sql.Types;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

class PaymentOutboxTraceMigrationTest {
    private static final Path MIGRATION = Path.of("docs", "assets", "sql", "payment-outbox-trace-parent.sql");
    private static final String QUEUED_EVENT = """
            select payment_id, topic, event_key, payload, status, attempt_count, next_attempt_at, last_error
            from payment_outbox_event
            where id = 200
            """;

    @Test
    void addsTheNullableTraceColumnWithoutChangingTheQueuedRetry() throws SQLException {
        var database = new EmbeddedDatabaseBuilder()
                .generateUniqueName(true)
                .setType(EmbeddedDatabaseType.H2)
                .addScript("classpath:payment-outbox-before-tracing.sql")
                .build();
        try {
            var jdbc = new JdbcTemplate(database);
            var queuedEvent = jdbc.queryForMap(QUEUED_EVENT);

            new ResourceDatabasePopulator(new FileSystemResource(migrationPath())).execute(database);

            assertThat(jdbc.queryForMap(QUEUED_EVENT)).isEqualTo(queuedEvent);
            assertThat(jdbc.queryForObject(
                    "select trace_parent from payment_outbox_event where id = 200", String.class)).isNull();

            try (var connection = database.getConnection();
                 var columns = connection.getMetaData().getColumns(
                         null, "PUBLIC", "PAYMENT_OUTBOX_EVENT", "TRACE_PARENT")) {
                assertThat(columns.next()).isTrue();
                assertThat(columns.getInt("DATA_TYPE")).isEqualTo(Types.VARCHAR);
                assertThat(columns.getInt("COLUMN_SIZE")).isEqualTo(55);
                assertThat(columns.getInt("NULLABLE")).isEqualTo(DatabaseMetaData.columnNullable);
            }
        } finally {
            database.shutdown();
        }
    }

    private Path migrationPath() {
        Path root = Path.of(System.getProperty("maven.multiModuleProjectDirectory", "."));
        Path migration = root.resolve(MIGRATION);
        return Files.isRegularFile(migration) ? migration : Path.of("..").resolve(MIGRATION).normalize();
    }
}
