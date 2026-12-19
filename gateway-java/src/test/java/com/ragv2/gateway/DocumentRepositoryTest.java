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
        repository.insertProcessing("doc-repo-1", "notes.md", "text/markdown", 128L);

        Dtos.DocumentRecord processing = repository.findById("doc-repo-1").orElseThrow();
        assertThat(processing.status()).isEqualTo("PROCESSING");
        assertThat(processing.chunkCount()).isZero();

        repository.markReady("doc-repo-1", 4);
        Dtos.DocumentRecord ready = repository.findById("doc-repo-1").orElseThrow();
        assertThat(ready.status()).isEqualTo("READY");
        assertThat(ready.chunkCount()).isEqualTo(4);
        assertThat(ready.errorMessage()).isNull();

        repository.markFailed("doc-repo-1", "Upstream 402");
        Dtos.DocumentRecord failed = repository.findById("doc-repo-1").orElseThrow();
        assertThat(failed.status()).isEqualTo("FAILED");
        assertThat(failed.errorMessage()).isEqualTo("Upstream 402");

        List<Dtos.DocumentRecord> all = repository.findAll();
        assertThat(all).extracting(Dtos.DocumentRecord::docId).contains("doc-repo-1");

        repository.deleteById("doc-repo-1");
        assertThat(repository.findById("doc-repo-1")).isEmpty();
    }
}
