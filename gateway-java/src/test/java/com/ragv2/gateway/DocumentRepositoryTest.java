package com.ragv2.gateway;

import com.ragv2.gateway.model.Dtos;
import com.ragv2.gateway.repository.DocumentRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.TestPropertySource;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:repo_test;DB_CLOSE_DELAY=-1",
        "rag.security.exposure=local"
})
class DocumentRepositoryTest {

    @Autowired
    private DocumentRepository repository;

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
}
