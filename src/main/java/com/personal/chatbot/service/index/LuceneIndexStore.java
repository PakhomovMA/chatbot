package com.personal.chatbot.service.index;

import com.embabel.agent.rag.ingestion.ChunkTransformer;
import com.embabel.agent.rag.lucene.LuceneSearchOperations;
import com.embabel.agent.rag.model.Chunk;
import com.embabel.agent.rag.model.ContentElement;
import com.embabel.agent.rag.model.ContentRoot;
import com.embabel.agent.rag.model.NavigableDocument;
import com.embabel.agent.rag.service.CoreSearchOperations;
import com.embabel.agent.rag.service.ResultExpander;
import com.embabel.agent.rag.store.EmbeddingIncompleteException;
import com.embabel.common.ai.model.EmbeddingService;
import com.personal.chatbot.exceptions.IndexUnavailableException;
import com.personal.chatbot.exceptions.IndexWriteException;
import com.personal.chatbot.models.embedding.EmbeddingFingerprint;
import com.personal.chatbot.models.index.IndexInfo;
import com.personal.chatbot.models.index.IndexManifest;
import com.personal.chatbot.models.index.IndexState;
import com.personal.chatbot.observability.RetrievalObservations;
import com.personal.chatbot.utils.Directories;
import com.personal.chatbot.utils.EmbeddingAudit;
import org.apache.lucene.util.Version;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Owns the Embabel Lucene store (docs/system-plan.md D4): opens it from {@code <index-dir>/lucene}
 * or in memory, keeps the {@code manifest.json} that pins the embedding fingerprint and chunker
 * (INV-05), serialises writers behind a read/write lock (INV-11), verifies that every chunk got a
 * vector (INV-09), recovers from a corrupt directory and rebuilds on demand. Every operation that may
 * change what a search finds moves {@link #revision()}, which the result caches are scoped by
 * (docs/cache-plan.md §3.1).
 *
 * <p>Two locks, each with its own job (docs/concurrency-plan.md C09). The read/write lock keeps
 * writers, rebuilds and {@link #close()} apart from everything else; searches take it for read and
 * so run alongside each other as far as this class is concerned. The search monitor inside it is
 * what actually serialises queries: the Embabel store closes and reopens one shared reader per
 * query, so two concurrent queries would pull the reader out from under each other.
 */
public class LuceneIndexStore implements KnowledgeIndexWriter, IndexStatus, AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(LuceneIndexStore.class);

    static final String LUCENE_DIR = "lucene";
    static final String STORE_NAME = "knowledge";
    /** How long {@link #close()} waits for a write or a search in flight (docs/concurrency-plan.md C08). */
    static final Duration CLOSE_WAIT = Duration.ofSeconds(5);

    private final @Nullable Path indexDir;
    private final EmbeddingFingerprint fingerprint;
    private final IndexManifest.Chunker chunkerSpec;
    private final LuceneStoreFactory stores;
    private final IndexManifestFile manifestFile;
    private final ReentrantReadWriteLock lock = new ReentrantReadWriteLock();
    private final Object searchMonitor = new Object();
    /** Bumped under the write lock, once per operation that may change the content; see {@link #revision()}. */
    private final AtomicLong revision = new AtomicLong();

    private @Nullable LuceneSearchOperations operations;
    private @Nullable IndexManifest manifest;
    private volatile IndexState state = IndexState.EMPTY;
    private volatile @Nullable String incompatibilityReason;
    private volatile @Nullable String recoveredFrom;

    /**
     * @param indexDir root for {@code lucene/} and {@code manifest.json}; null for an in-memory index (tests)
     */
    public LuceneIndexStore(@Nullable Path indexDir, EmbeddingService embeddingService, EmbeddingFingerprint fingerprint,
                            IndexManifest.Chunker chunkerSpec, int embeddingBatchSize, ChunkTransformer chunkTransformer) {
        this.indexDir = indexDir;
        this.fingerprint = fingerprint;
        this.chunkerSpec = chunkerSpec;
        this.stores = new LuceneStoreFactory(embeddingService, chunkerSpec, embeddingBatchSize, chunkTransformer);
        this.manifestFile = new IndexManifestFile(indexDir);
    }

    /** Opens (or creates) the index and loads existing content. Must be called exactly once before use. */
    public LuceneIndexStore open() {
        lock.writeLock().lock();
        try {
            if (indexDir == null) {
                manifest = newManifest();
                operations = stores.inMemory();
                refreshState();
                log.info("In-memory Lucene index opened ({})", fingerprint.value());
                return this;
            }
            Path lucenePath = indexDir.resolve(LUCENE_DIR);
            Files.createDirectories(lucenePath);
            IndexManifest existing = manifestFile.read();
            boolean hasIndexFiles = Directories.hasFiles(lucenePath);
            if (existing == null && hasIndexFiles) {
                markIncompatible("index has no manifest; its embedding model is unknown");
                return this;
            }
            if (existing != null && !existing.isCompatibleWith(fingerprint, chunkerSpec)) {
                markIncompatible("index was built with " + existing.embedding().fingerprint() + " / " + existing.chunker()
                        + " but the application runs " + fingerprint.value() + " / " + chunkerSpec);
                return this;
            }
            manifest = existing != null ? existing : newManifest();
            LuceneStoreFactory.Opened opened = stores.openOrRecover(lucenePath);
            operations = opened.operations();
            recoveredFrom = opened.recoveredFrom();
            if (existing == null) {
                manifestFile.write(manifest);
            }
            refreshState();
            log.info("Lucene index opened at {}: {} chunks, {} documents, state {}", lucenePath,
                    Objects.requireNonNull(operations).info().getChunkCount(), operations.info().getDocumentCount(), state);
            return this;
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot open index at " + indexDir, e);
        } finally {
            revision.incrementAndGet();
            lock.writeLock().unlock();
        }
    }


    /**
     * Indexes a document, replacing any previous content stored under the same URI. Either every
     * chunk is written with its vector, or nothing of the document remains in the index.
     */
    @Override
    public List<String> writeDocument(NavigableDocument document) {
        lock.writeLock().lock();
        try {
            LuceneSearchOperations ops = requireWritable();
            if (ops.findContentRootByUri(document.getUri()) != null) {
                ops.deleteRootAndDescendants(document.getUri());
            }
            EmbeddingAudit.Result<List<String>> result;
            try {
                result = EmbeddingAudit.record(() -> ops.writeAndChunkDocument(document));
            } catch (EmbeddingIncompleteException e) {
                purgeQuietly(ops, document.getUri());
                int total = e.getEmbeddedCount() + e.getMissingChunkIds().size();
                String detail = e.getCause() != null ? ": " + e.getCause().getMessage() : "";
                throw new IndexWriteException("embedding", "Embedded " + e.getEmbeddedCount() + " of " + total
                        + " chunks" + detail, e);
            } catch (RuntimeException e) {
                purgeQuietly(ops, document.getUri());
                throw new IndexWriteException("indexing", "Indexing failed: " + e.getMessage(), e);
            }
            List<String> chunkIds = result.value();
            EmbeddingAudit audit = result.audit();
            // Embabel may recover a failed batch by splitting it and retrying. Historical failures are
            // non-fatal when every returned chunk received a vector; only an actual shortfall breaks INV-09.
            if (audit.vectors() < chunkIds.size()) {
                purgeQuietly(ops, document.getUri());
                Throwable cause = audit.failures().isEmpty() ? null : audit.failures().getFirst();
                throw new IndexWriteException("embedding", "Embedded " + audit.vectors() + " of " + chunkIds.size()
                        + " chunks" + (cause != null ? ": " + cause.getMessage() : ""), cause);
            }
            refreshState();
            return chunkIds;
        } finally {
            // Also after a failure: the previous version was deleted before the new one failed, and
            // the purge removed whatever of the new one had been written.
            revision.incrementAndGet();
            lock.writeLock().unlock();
        }
    }

    @Override
    public boolean deleteDocument(String uri) {
        lock.writeLock().lock();
        try {
            if (operations == null) {
                return false;
            }
            boolean removed = operations.deleteRootAndDescendants(uri) != null;
            refreshState();
            return removed;
        } finally {
            revision.incrementAndGet();
            lock.writeLock().unlock();
        }
    }

    public boolean containsDocument(String uri) {
        lock.readLock().lock();
        try {
            return operations != null && operations.findContentRootByUri(uri) != null;
        } finally {
            lock.readLock().unlock();
        }
    }

    @Override
    public Set<String> documentUris() {
        lock.readLock().lock();
        try {
            if (operations == null) {
                return Set.of();
            }
            return operations.findAll(ContentRoot.class).stream().map(ContentRoot::getUri).collect(Collectors.toSet());
        } finally {
            lock.readLock().unlock();
        }
    }

    /** Chunks in index order (by section and sequence); intended for tests and diagnostics. */
    public List<Chunk> allChunks() {
        lock.readLock().lock();
        try {
            return operations == null ? List.of() : operations.findAll();
        } finally {
            lock.readLock().unlock();
        }
    }

    /**
     * Every chunk in the index, under the same guard as {@link #search}: the section tools read the
     * whole index rather than the results of a query. {@link #allChunks()} skips the state check and
     * the search monitor, so it stays what its javadoc says it is — a test and diagnostics hook.
     */
    public List<Chunk> indexedChunks() {
        lock.readLock().lock();
        try {
            LuceneSearchOperations ops = operations;
            if (ops == null || !state.isWritable()) {
                throw new IndexUnavailableException(state, "Index is " + state
                        + (incompatibilityReason != null ? ": " + incompatibilityReason : ""));
            }
            synchronized (searchMonitor) {
                return ops.findAll();
            }
        } finally {
            lock.readLock().unlock();
        }
    }

    /**
     * Runs a read against the store. Searches are serialised because the Embabel store reopens its
     * reader on every query; writers are excluded by the read lock.
     */
    public <T> T search(Function<CoreSearchOperations, T> query) {
        lock.readLock().lock();
        try {
            LuceneSearchOperations ops = operations;
            if (ops == null || !state.isWritable()) {
                throw new IndexUnavailableException(state, "Index is " + state
                        + (incompatibilityReason != null ? ": " + incompatibilityReason : ""));
            }
            synchronized (searchMonitor) {
                return query.apply(ops);
            }
        } finally {
            lock.readLock().unlock();
        }
    }

    /** Expands a chunk to its neighbours or parent section (used by the agentic tools). */
    public List<ContentElement> expand(String id, ResultExpander.Method method, int elementsToAdd) {
        lock.readLock().lock();
        try {
            LuceneSearchOperations ops = operations;
            if (ops == null || !state.isWritable()) {
                throw new IndexUnavailableException(state, "Index is " + state);
            }
            synchronized (searchMonitor) {
                return ops.expandResult(id, method, elementsToAdd);
            }
        } finally {
            lock.readLock().unlock();
        }
    }

    /** Search capabilities for Embabel tools, guarded by this store's lock and state (Phase 9c). */
    public LockedSearchOperations searchOperations(RetrievalObservations observations) {
        return new LockedSearchOperations(this, observations);
    }

    /** Drops all content and starts a fresh index under the current fingerprint. */
    @Override
    public void rebuild() {
        lock.writeLock().lock();
        try {
            state = IndexState.REBUILDING;
            closeOperations();
            if (indexDir != null) {
                Path lucenePath = indexDir.resolve(LUCENE_DIR);
                Directories.deleteTree(lucenePath);
                Files.createDirectories(lucenePath);
                manifest = newManifest();
                manifestFile.write(manifest);
                operations = stores.open(lucenePath);
            } else {
                manifest = newManifest();
                operations = stores.inMemory();
            }
            incompatibilityReason = null;
            refreshState();
            log.info("Index rebuilt under {}", fingerprint.value());
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot rebuild index at " + indexDir, e);
        } finally {
            revision.incrementAndGet();
            lock.writeLock().unlock();
        }
    }

    @Override
    public IndexState state() {
        return state;
    }

    @Override
    public IndexInfo info() {
        lock.readLock().lock();
        try {
            int chunks = 0;
            int documents = 0;
            if (operations != null) {
                var stats = operations.info();
                chunks = stats.getChunkCount();
                documents = stats.getDocumentCount();
            }
            return new IndexInfo(state, chunks, documents,
                    indexDir != null ? indexDir.resolve(LUCENE_DIR).toString() : null, indexDir != null,
                    manifest, incompatibilityReason, recoveredFrom);
        } finally {
            lock.readLock().unlock();
        }
    }

    @Override
    public EmbeddingFingerprint fingerprint() {
        return fingerprint;
    }

    /**
     * Read without the lock, so a chat request never waits for a document write just to learn the
     * revision. Nothing is lost by that: the value moves only while a writer holds the lock, so a
     * search, which holds it for reading, sees the content of exactly the revision it reads. Two
     * readings differ whenever a mutation finished between them or was running at the first one —
     * which is what the stale-put guard of the answer cache relies on.
     *
     * <p>An operation that turned out to change nothing (deleting an absent document, a write the index
     * refused) moves it too: a spare bump costs one cache miss, a missing one would serve an answer
     * computed from content that is gone.
     */
    @Override
    public long revision() {
        return revision.get();
    }

    /**
     * Closes the store once no write or search is using it. By the time the context destroys this
     * bean the shutdown sequence has already stopped the ingestion worker and the chat threads, so
     * the lock is normally free; if it is not, the store stays open rather than closing a reader out
     * from under an operation still running (docs/concurrency-plan.md C08). Idempotent.
     */
    @Override
    public void close() {
        boolean locked;
        try {
            locked = lock.writeLock().tryLock(CLOSE_WAIT.toNanos(), TimeUnit.NANOSECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            locked = false;
        }
        if (!locked) {
            log.error("Index at {} is still in use after {}; leaving it open rather than closing it under an"
                    + " active operation", indexDir, CLOSE_WAIT);
            return;
        }
        try {
            closeOperations();
        } finally {
            lock.writeLock().unlock();
        }
    }

    private LuceneSearchOperations requireWritable() {
        if (operations == null || !state.isWritable()) {
            throw new IndexUnavailableException(state, "Index is " + state
                    + (incompatibilityReason != null ? ": " + incompatibilityReason : ""));
        }
        return operations;
    }

    private void purgeQuietly(LuceneSearchOperations ops, String uri) {
        try {
            ops.deleteRootAndDescendants(uri);
        } catch (RuntimeException e) {
            log.warn("Could not purge partially indexed document {}: {}", uri, e.toString());
        }
        refreshState();
    }

    private void markIncompatible(String reason) {
        incompatibilityReason = reason;
        state = IndexState.INCOMPATIBLE;
        manifest = manifestFile.read();
        log.error("Lucene index at {} is INCOMPATIBLE: {}. Rebuild it via POST /api/knowledge-base/reindex", indexDir, reason);
    }

    private void refreshState() {
        if (operations == null) {
            return;
        }
        state = operations.info().getChunkCount() == 0 ? IndexState.EMPTY : IndexState.READY;
    }

    private void closeOperations() {
        if (operations != null) {
            try {
                operations.close();
            } catch (RuntimeException e) {
                log.warn("Error closing Lucene store: {}", e.toString());
            }
            operations = null;
        }
    }

    private IndexManifest newManifest() {
        return IndexManifest.create(fingerprint, chunkerSpec, Version.LATEST.toString(), Instant.now());
    }

}
