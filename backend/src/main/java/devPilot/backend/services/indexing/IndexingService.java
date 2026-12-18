package devPilot.backend.services.indexing;

import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.filter.FilterExpressionBuilder;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Async;

import devPilot.backend.entity.IndexStatus;
import devPilot.backend.entity.Repository;
import devPilot.backend.exceptions.BadRequestException;
import devPilot.backend.exceptions.NotFoundException;
import devPilot.backend.repository.RepositoryRepository;
import devPilot.backend.services.UserService;
import devPilot.backend.services.ai.RagSettings;
import devPilot.backend.services.github.GitHubRateLimiter;
import devPilot.backend.services.github.GithubApiClient;
import jakarta.transaction.Transactional;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

@Service
@RequiredArgsConstructor
@Slf4j
public class IndexingService {
    private static final int FETCH_ATTEMPTS = 3;
    private static final int MAX_RATE_LIMIT_RETRIES = 8;

    private final RepositoryRepository repositoryRepository;
    private final UserService userService;
    private final GithubApiClient gitHubApiClient;
    private final CodeFileFilter fileFilter;
    private final CodeChunker codeChunker;
    private final GitHubRateLimiter rateLimiter;
    private final VectorStore vectorStore;
    private final EmbeddingRateLimiter embeddingLimiter;

    @Value("${app.indexing.max-file-bytes:51200}")
    private long maxFileBytes;

    @Value("${app.indexing.max-files:300}")
    private int maxFiles;

    @Value("${app.indexing.embed-batch-size:10}")
    private int embedBatchSize;

    @Value("${app.indexing.fetch-concurrency:4}")
    private int fetchConcurrency;

    public Repository startIndexing(UUID repoId, UUID userId) {
        Repository repo = repositoryRepository.findByIdAndUserId(repoId, userId)
                .orElseThrow(() -> new NotFoundException("Repository not found"));

        if (repo.getIndexStatus() == IndexStatus.INDEXING) {
            throw new BadRequestException("Repository is already being indexed");
        }

        repo.setIndexStatus(IndexStatus.INDEXING);
        repo.setFilesProcessed(0);
        repo.setFilesTotal(0);
        repo.setChunkCount(0);
        repo.setErrorMessage(null);
        repo.setUpdatedAt(Instant.now());
        return repositoryRepository.save(repo);
    }

    @Async("indexingExecutor")
     public void indexAsync(UUID repoId, UUID userId) {
        try {
            doIndex(repoId, userId);
               } catch (Throwable ex) {
            log.error("Indexing failed for repo {}", repoId, ex);
            markFailed(repoId, ex.getClass().getSimpleName() + ": " + ex.getMessage());
        }
    }


    /**
     * Pipeline: download + chunk files in parallel (fast), then embed the chunks in small batches
     * that respect the provider's per-minute quota (the slow part on free tiers).
     */
    private void doIndex(UUID repoId, UUID userId) {
        Repository repo = repositoryRepository.findById(repoId)
                .orElseThrow(() -> new NotFoundException("Repository not found"));
        String token = userService.decryptAccessToken(userService.requiredById(userId));
        String repoKey = repoId.toString();

        deleteExistingVectors(repoKey);

        Map<String, Object> tree = gitHubApiClient.getRepoTree(
                token, repo.getOwner(), repo.getName(), repo.getDefaultBranch());
        List<String> filePaths = listIndexableFiles(tree);

        updateProgress(repoId, filePaths.size(), 0, 0, IndexStatus.INDEXING, null);

        int batchSize = Math.max(1, Math.min(embedBatchSize, embeddingLimiter.maxBatchSize()));
        ExecutorService fetchPool = Executors.newFixedThreadPool(Math.max(1, fetchConcurrency));
        try {
            List<CompletableFuture<List<Document>>> pending = filePaths.stream()
                    .map(path -> CompletableFuture.supplyAsync(
                            () -> fetchAndChunk(token, repo, repoKey, path), fetchPool))
                    .toList();

            List<Document> buffer = new ArrayList<>();
            Deque<Long> fileEnds = new ArrayDeque<>();
            long chunksQueued = 0;
            int embedded = 0;
            int filesDone = 0;

            for (CompletableFuture<List<Document>> future : pending) {
                List<Document> chunks = future.join();
                buffer.addAll(chunks);
                chunksQueued += chunks.size();
                fileEnds.addLast(chunksQueued);

                while (buffer.size() >= batchSize) {
                    List<Document> slice = new ArrayList<>(buffer.subList(0, batchSize));
                    embedBatch(slice);
                    buffer.subList(0, batchSize).clear();
                    embedded += slice.size();
                    filesDone += drainCompletedFiles(fileEnds, embedded);
                    updateProgress(repoId, filePaths.size(), filesDone, embedded, IndexStatus.INDEXING, null);
                }
            }

            if (!buffer.isEmpty()) {
                embedBatch(new ArrayList<>(buffer));
                embedded += buffer.size();
            }

            markReady(repoId, filePaths.size(), filePaths.size(), embedded, repo.getFullName());
        } finally {
            fetchPool.shutdownNow();
        }
    }

    /** Downloads one file and splits it into chunks. Never throws: a bad file is skipped, not fatal. */
    private List<Document> fetchAndChunk(String token, Repository repo, String repoKey, String path) {
        for (int attempt = 1; attempt <= FETCH_ATTEMPTS; attempt++) {
            if (Thread.currentThread().isInterrupted()) {
                return List.of();
            }
            try {
                rateLimiter.pause();
                String content = gitHubApiClient.getFileContent(
                        token, repo.getOwner(), repo.getName(), path);
                return codeChunker.chunkFile(repoKey, path, content);
            } catch (Exception ex) {
                if (attempt == FETCH_ATTEMPTS) {
                    log.warn("Skipping file {} in {}: {}", path, repo.getFullName(), ex.getMessage());
                    return List.of();
                }
                try {
                    sleep(attempt * 1000L);
                } catch (IllegalStateException interrupted) {
                    return List.of();
                }
            }
        }
        return List.of();
    }

    /** Embeds and stores one batch, waiting for quota first and retrying politely on HTTP 429. */
    private void embedBatch(List<Document> docs) {
        for (int attempt = 0;; attempt++) {
            embeddingLimiter.acquire(docs.size());
            try {
                vectorStore.add(docs);
                return;
            } catch (RuntimeException ex) {
                long delayMs = RateLimitErrors.retryDelayMs(ex);
                if (delayMs < 0 || attempt >= MAX_RATE_LIMIT_RETRIES) {
                    throw ex;
                }
                log.warn("Embedding rate limit reached; waiting {}s before retry {}/{}",
                        delayMs / 1000, attempt + 1, MAX_RATE_LIMIT_RETRIES);
                sleep(delayMs);
            }
        }
    }

    /** Counts files whose chunks have all been embedded already, and removes them from the queue. */
    private static int drainCompletedFiles(Deque<Long> fileEnds, long embedded) {
        int completed = 0;
        while (!fileEnds.isEmpty() && fileEnds.peekFirst() <= embedded) {
            fileEnds.pollFirst();
            completed++;
        }
        return completed;
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Indexing interrupted", e);
        }
    }

    /** If the server stopped mid-indexing, those repos would stay "INDEXING" forever; let the user retry. */
    @EventListener(ApplicationReadyEvent.class)
    public void failInterruptedJobs() {
        for (Repository repo : repositoryRepository.findByIndexStatus(IndexStatus.INDEXING)) {
            repo.setIndexStatus(IndexStatus.FAILED);
            repo.setErrorMessage("Indexing was interrupted because the server restarted. Click Retry indexing.");
            repo.setUpdatedAt(Instant.now());
            repositoryRepository.save(repo);
        }
    }


    @SuppressWarnings("unchecked")
    private List<String> listIndexableFiles(Map<String, Object> tree) {
        if (tree == null || tree.get("tree") == null) {
            return List.of();
        }

        List<Map<String, Object>> entries = (List<Map<String, Object>>) tree.get("tree");
        List<String> eligible = entries.stream()
                .filter(entry -> "blob".equals(String.valueOf(entry.get("type"))))
                .filter(entry -> {
                    String path = String.valueOf(entry.get("path"));
                    long size = entry.get("size") instanceof Number n ? n.longValue() : 0L;
                    return fileFilter.isEligible(path, size, maxFileBytes);
                })
                .map(entry -> String.valueOf(entry.get("path")))
                .sorted(Comparator.<String>comparingInt(fileFilter::priority)
                        .thenComparing(Comparator.<String>naturalOrder()))
                .toList();

        if (eligible.size() > maxFiles) {
            log.warn("Repository has {} indexable files; indexing the {} most relevant "
                    + "(raise app.indexing.max-files to include more)", eligible.size(), maxFiles);
            return eligible.subList(0, maxFiles);
        }
        return eligible;
    }

     private void deleteExistingVectors(String repoId) {
        try {
            var filter = new FilterExpressionBuilder().eq(RagSettings.METADATA_REPO_ID, repoId).build();
            vectorStore.delete(filter);
        } catch (Exception ex) {
            log.warn("Could not delete existing vectors for repo {}: {}", repoId, ex.getMessage());
        }
    };

      @Transactional
    protected void updateProgress(
            UUID repoId,
            int total,
            int processed,
            int chunks,
            IndexStatus status,
            String error) {
        repositoryRepository.findById(repoId).ifPresent(repo -> {
            repo.setFilesTotal(total);
            repo.setFilesProcessed(processed);
            repo.setChunkCount(chunks);
            repo.setIndexStatus(status);
            repo.setErrorMessage(error);
            repo.setUpdatedAt(Instant.now());
            repositoryRepository.save(repo);
        });
    }

      @Transactional
    protected void markReady(UUID repoId, int totalFiles, int processedFiles, int totalChunks, String fullName) {
        repositoryRepository.findById(repoId).ifPresent(repo -> {
            repo.setIndexStatus(IndexStatus.READY);
            repo.setFilesTotal(totalFiles);
            repo.setFilesProcessed(processedFiles);
            repo.setChunkCount(totalChunks);
            repo.setIndexedAt(Instant.now());
            repo.setErrorMessage(null);
            repo.setUpdatedAt(Instant.now());
            repositoryRepository.save(repo);
        });
        log.info("Indexed {} files ({} chunks) for {}", processedFiles, totalChunks, fullName);
    }

     @Transactional
    protected void markFailed(UUID repoId, String message) {
        repositoryRepository.findById(repoId).ifPresent(repo -> {
            repo.setIndexStatus(IndexStatus.FAILED);
            repo.setErrorMessage(message != null && message.length() > 2000
                    ? message.substring(0, 2000)
                    : message);
            repo.setUpdatedAt(Instant.now());
            repositoryRepository.save(repo);
        });
    }

}
