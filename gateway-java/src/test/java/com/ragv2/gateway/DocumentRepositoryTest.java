package com.ragv2.gateway;

import com.ragv2.gateway.model.Dtos;
import com.ragv2.gateway.repository.DocumentRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:repo_test;DB_CLOSE_DELAY=-1",
        "rag.security.exposure=local"
})
class DocumentRepositoryTest {

    @Autowired
    private DocumentRepository repository;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    private void insertAt(String tenantId, String docId, String createdAt) {
        jdbcTemplate.update(
                "INSERT INTO documents (tenant_id, doc_id, filename, content_type, size_bytes, status, "
                        + "chunk_count, error_message, created_at) VALUES (?, ?, ?, ?, ?, 'READY', 1, NULL, ?)",
                tenantId,
                docId,
                docId + ".md",
                "text/markdown",
                10L,
                Timestamp.from(Instant.parse(createdAt))
        );
    }

    @Test
    void persistsLifecycleAndDeletesDocument() {
        repository.insertProcessing("default", "doc-repo-1", "notes.md", "text/markdown", 128L);

        Dtos.DocumentRecord processing = repository.findById("default", "doc-repo-1").orElseThrow();
        assertThat(processing.status()).isEqualTo("PROCESSING");
        assertThat(processing.chunkCount()).isZero();

        repository.markReady("default", "doc-repo-1", 4);
        Dtos.DocumentRecord ready = repository.findById("default", "doc-repo-1").orElseThrow();
        assertThat(ready.status()).isEqualTo("READY");
        assertThat(ready.chunkCount()).isEqualTo(4);
        assertThat(ready.errorMessage()).isNull();

        repository.markFailed("default", "doc-repo-1", "Upstream 402");
        Dtos.DocumentRecord failed = repository.findById("default", "doc-repo-1").orElseThrow();
        assertThat(failed.status()).isEqualTo("FAILED");
        assertThat(failed.errorMessage()).isEqualTo("Upstream 402");

        List<Dtos.DocumentRecord> all = repository.findAll("default");
        assertThat(all).extracting(Dtos.DocumentRecord::docId).contains("doc-repo-1");

        repository.deleteById("default", "doc-repo-1");
        assertThat(repository.findById("default", "doc-repo-1")).isEmpty();
    }

    @Test
    void tenantScopedCrudIsolatesSameDocIdAndCounts() {
        repository.insertProcessing("default", "shared-1", "default.md", "text/markdown", 10L);
        repository.insertProcessing("tenant-a", "shared-1", "a.md", "text/markdown", 20L);
        repository.markReady("tenant-a", "shared-1", 7);

        assertThat(repository.findById("default", "shared-1").orElseThrow().status()).isEqualTo("PROCESSING");
        assertThat(repository.findById("tenant-a", "shared-1").orElseThrow().chunkCount()).isEqualTo(7);
        assertThat(repository.count("default")).isEqualTo(1);
        assertThat(repository.count("tenant-a")).isEqualTo(1);
        assertThat(repository.countAll()).isGreaterThanOrEqualTo(2);
        assertThat(repository.findAll("tenant-a")).extracting(Dtos.DocumentRecord::docId).containsExactly("shared-1");
        assertThat(repository.findAll("tenant-b")).isEmpty();

        int updated = repository.updateReady("tenant-a", "shared-1", "a2.md", "text/markdown", 21L, 8);
        assertThat(updated).isEqualTo(1);
        assertThat(repository.findById("tenant-a", "shared-1").orElseThrow().filename()).isEqualTo("a2.md");
        assertThat(repository.findById("default", "shared-1").orElseThrow().filename()).isEqualTo("default.md");

        assertThat(repository.deleteById("tenant-a", "shared-1")).isEqualTo(1);
        assertThat(repository.findById("tenant-a", "shared-1")).isEmpty();
        assertThat(repository.findById("default", "shared-1")).isPresent();
    }

    @Test
    void storesAndReplacesMetadataJsonPerTenantWithLegacyDefaults() {
        repository.insertProcessing(
                "meta-default", "shared-meta", "a.md", "text/markdown", 10L,
                "{\"source\":\"h2\",\"tier\":\"one\"}"
        );
        repository.insertProcessing(
                "meta-tenant", "shared-meta", "b.md", "text/markdown", 20L,
                "{\"source\":\"other\"}"
        );
        repository.insertProcessing("meta-default", "legacy-overload", "c.md", "text/markdown", 30L);

        assertThat(repository.findById("meta-default", "shared-meta").orElseThrow().metadata())
                .containsEntry("source", "h2")
                .containsEntry("tier", "one");
        assertThat(repository.findById("meta-tenant", "shared-meta").orElseThrow().metadata())
                .containsExactlyEntriesOf(Map.of("source", "other"));
        assertThat(repository.findById("meta-default", "legacy-overload").orElseThrow().metadata()).isEmpty();

        repository.markReady("meta-default", "shared-meta", 3);
        assertThat(repository.findById("meta-default", "shared-meta").orElseThrow().metadata())
                .containsEntry("source", "h2");

        int updated = repository.updateReady(
                "meta-default", "shared-meta", "a2.md", "text/markdown", 11L, 4,
                "{\"source\":\"updated\"}"
        );
        assertThat(updated).isEqualTo(1);
        assertThat(repository.findById("meta-default", "shared-meta").orElseThrow().metadata())
                .containsExactlyEntriesOf(Map.of("source", "updated"));
        assertThat(repository.findById("meta-tenant", "shared-meta").orElseThrow().metadata())
                .containsExactlyEntriesOf(Map.of("source", "other"));

        int legacyUpdated = repository.updateReady("meta-default", "legacy-overload", "c2.md", "text/markdown", 31L, 1);
        assertThat(legacyUpdated).isEqualTo(1);
        assertThat(repository.findById("meta-default", "legacy-overload").orElseThrow().metadata()).isEmpty();

        assertThat(repository.findAll("meta-default"))
                .filteredOn(doc -> doc.docId().equals("shared-meta"))
                .singleElement()
                .satisfies(doc -> assertThat(doc.metadata()).containsExactlyEntriesOf(Map.of("source", "updated")));
    }

    @Test
    void malformedStoredMetadataThrowsIllegalStateWithoutLeakingContent() {
        repository.insertProcessing(
                "meta-bad", "bad-json", "bad.md", "text/markdown", 5L,
                "{\"k\":\"TOP_SECRET_META\""
        );
        assertThatThrownBy(() -> repository.findById("meta-bad", "bad-json"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageNotContaining("TOP_SECRET_META")
                .hasMessageNotContaining("bad-json");

        repository.insertProcessing(
                "meta-bad", "bad-type", "bad2.md", "text/markdown", 5L,
                "{\"k\":42}"
        );
        assertThatThrownBy(() -> repository.findById("meta-bad", "bad-type"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageNotContaining("42");
    }

    @Test
    void findPageOrdersByCreatedAtDescDocIdDescAndAppliesKeysetCursorAndTenantScope() {
        jdbcTemplate.update("DELETE FROM documents WHERE tenant_id IN ('page-a', 'page-b', 'page-c')");
        insertAt("page-a", "b3", "2026-03-01T00:00:00Z");
        insertAt("page-a", "a3", "2026-03-01T00:00:00Z");
        insertAt("page-a", "m2", "2026-02-01T00:00:00Z");
        insertAt("page-a", "z1", "2026-01-01T00:00:00Z");
        insertAt("page-b", "other", "2026-04-01T00:00:00Z");

        List<String> firstPage = repository.findPage("page-a", null, null, 2).stream()
                .map(Dtos.DocumentRecord::docId)
                .toList();
        assertThat(firstPage).containsExactly("b3", "a3");

        List<String> afterA3 = repository.findPage(
                "page-a", Instant.parse("2026-03-01T00:00:00Z"), "a3", 2
        ).stream().map(Dtos.DocumentRecord::docId).toList();
        assertThat(afterA3).containsExactly("m2", "z1");

        List<String> afterB3 = repository.findPage(
                "page-a", Instant.parse("2026-03-01T00:00:00Z"), "b3", 1
        ).stream().map(Dtos.DocumentRecord::docId).toList();
        assertThat(afterB3).containsExactly("a3");

        List<String> afterM2 = repository.findPage(
                "page-a", Instant.parse("2026-02-01T00:00:00Z"), "m2", 5
        ).stream().map(Dtos.DocumentRecord::docId).toList();
        assertThat(afterM2).containsExactly("z1");

        assertThat(repository.findPage(
                "page-a", Instant.parse("2026-01-01T00:00:00Z"), "z1", 5
        )).isEmpty();

        List<Dtos.DocumentRecord> tenantB = repository.findPage("page-b", null, null, 10);
        assertThat(tenantB).extracting(Dtos.DocumentRecord::docId).containsExactly("other");
        assertThat(tenantB.get(0).metadata()).isEmpty();
        assertThat(repository.findPage("page-c", null, null, 10)).isEmpty();
        assertThat(repository.findPage("page-a", null, null, 1)).hasSize(1)
                .allSatisfy(doc -> assertThat(doc.metadata()).isEmpty());

        assertThat(repository.findPage(
                "page-a", Instant.parse("9999-12-31T23:59:59.999999999Z"), "doc", 2
        )).extracting(Dtos.DocumentRecord::docId).containsExactly("b3", "a3");
        assertThat(repository.findPage(
                "page-a", Instant.parse("0000-01-01T00:00:00Z"), "doc", 2
        )).isEmpty();

        assertThatThrownBy(() -> repository.findPage(
                "page-a", Instant.parse("+1000000000-01-01T00:00:00Z"), "doc", 2
        ))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Invalid pagination cursor.");
        assertThatThrownBy(() -> repository.findPage(
                "page-a", Instant.parse("+10000-01-01T00:00:00Z"), "doc", 2
        ))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Invalid pagination cursor.");
    }
}
