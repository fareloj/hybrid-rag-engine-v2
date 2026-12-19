package com.ragv2.gateway;

import com.ragv2.gateway.repository.DocumentRepository;
import org.flywaydb.core.Flyway;
import org.h2.Driver;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.SimpleDriverDataSource;

import javax.sql.DataSource;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

class FlywayMigrationTest {

    private static final String LEGACY_DDL = """
            CREATE TABLE IF NOT EXISTS documents (
                doc_id VARCHAR(64) PRIMARY KEY,
                filename VARCHAR(255) NOT NULL,
                content_type VARCHAR(128),
                size_bytes BIGINT NOT NULL,
                status VARCHAR(32) NOT NULL,
                chunk_count INT NOT NULL DEFAULT 0,
                error_message TEXT,
                created_at TIMESTAMP WITH TIME ZONE NOT NULL
            )
            """;

    private static DataSource dataSource(String url) {
        SimpleDriverDataSource ds = new SimpleDriverDataSource();
        ds.setDriverClass(Driver.class);
        ds.setUrl(url);
        ds.setUsername("sa");
        ds.setPassword("");
        return ds;
    }

    private static Flyway flyway(DataSource ds) {
        return Flyway.configure()
                .dataSource(ds)
                .locations("classpath:db/migration")
                .load();
    }

    @Test
    void freshDatabaseMigratesToLatestAndIsolatesTenants() {
        String url = "jdbc:h2:mem:flyway_fresh_test;DB_CLOSE_DELAY=-1";
        DataSource ds = dataSource(url);
        flyway(ds).migrate();

        DocumentRepository repository = new DocumentRepository(JdbcClient.create(ds));
        repository.insertProcessing("default", "dup-1", "a.md", "text/markdown", 10L);
        repository.insertProcessing("tenant-a", "dup-1", "b.md", "text/markdown", 20L);
        repository.markReady("default", "dup-1", 2);
        repository.markReady("tenant-a", "dup-1", 5);

        assertThat(repository.findById("default", "dup-1").orElseThrow().filename()).isEqualTo("a.md");
        assertThat(repository.findById("default", "dup-1").orElseThrow().chunkCount()).isEqualTo(2);
        assertThat(repository.findById("default", "dup-1").orElseThrow().metadata()).isEmpty();
        assertThat(repository.findById("tenant-a", "dup-1").orElseThrow().filename()).isEqualTo("b.md");
        assertThat(repository.findById("tenant-a", "dup-1").orElseThrow().chunkCount()).isEqualTo(5);
        assertThat(repository.count("default")).isEqualTo(1);
        assertThat(repository.count("tenant-a")).isEqualTo(1);
        assertThat(repository.countAll()).isEqualTo(2);
        assertThat(repository.findAll("default")).hasSize(1);
        assertThat(repository.findAll("tenant-a")).hasSize(1);

        assertThat(repository.deleteById("tenant-a", "dup-1")).isEqualTo(1);
        assertThat(repository.findById("tenant-a", "dup-1")).isEmpty();
        assertThat(repository.findById("default", "dup-1")).isPresent();
        assertThat(repository.countAll()).isEqualTo(1);
    }

    @Test
    void legacyDatabaseBaselinesAndRetainsRowsUnderDefaultTenant(@TempDir Path tempDir) throws Exception {
        Path dbFile = tempDir.resolve("legacy");
        String url = "jdbc:h2:file:" + dbFile.toAbsolutePath() + ";AUTO_SERVER=TRUE";
        try (Connection conn = DriverManager.getConnection(url, "sa", "");
             Statement stmt = conn.createStatement()) {
            stmt.execute(LEGACY_DDL);
            try (var ps = conn.prepareStatement(
                    "INSERT INTO documents (doc_id, filename, content_type, size_bytes, status, chunk_count, error_message, created_at) "
                            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?)")) {
                ps.setString(1, "legacy-1");
                ps.setString(2, "old.md");
                ps.setString(3, "text/markdown");
                ps.setLong(4, 42L);
                ps.setString(5, "READY");
                ps.setInt(6, 3);
                ps.setString(7, null);
                ps.setTimestamp(8, Timestamp.from(Instant.parse("2026-01-01T00:00:00Z")));
                ps.executeUpdate();
            }
        }

        DataSource ds = dataSource(url);
        Flyway.configure()
                .dataSource(ds)
                .locations("classpath:db/migration")
                .baselineOnMigrate(true)
                .baselineVersion("1")
                .load()
                .migrate();

        DocumentRepository repository = new DocumentRepository(JdbcClient.create(ds));
        var retained = repository.findById("default", "legacy-1").orElseThrow();
        assertThat(retained.filename()).isEqualTo("old.md");
        assertThat(retained.status()).isEqualTo("READY");
        assertThat(retained.chunkCount()).isEqualTo(3);
        assertThat(retained.metadata()).isEmpty();
        assertThat(repository.countAll()).isEqualTo(1);

        try (Connection conn = DriverManager.getConnection(url, "sa", "");
             Statement stmt = conn.createStatement();
             var rs = stmt.executeQuery("SELECT metadata_json FROM documents WHERE doc_id = 'legacy-1'")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getString(1)).isEqualTo("{}");
        }

        repository.insertProcessing("tenant-a", "legacy-1", "other.md", "text/markdown", 9L);
        assertThat(repository.findById("tenant-a", "legacy-1")).isPresent();
        assertThat(repository.findById("default", "legacy-1")).isPresent();
        assertThat(repository.countAll()).isEqualTo(2);
    }
}
