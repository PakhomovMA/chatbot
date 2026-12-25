package com.personal.chatbot.support;

import com.personal.chatbot.service.embedding.TextEmbedder;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/** Fake backend whose first batch fails transiently; all retried and subsequent batches succeed. */
public final class RecoveringTextEmbedder implements TextEmbedder {

    private final FakeTextEmbedder delegate;
    private final AtomicInteger calls = new AtomicInteger();

    public RecoveringTextEmbedder(int dimensions) {
        this.delegate = new FakeTextEmbedder(dimensions);
    }

    @Override
    public List<float[]> embed(List<String> texts) {
        if (calls.incrementAndGet() == 1) {
            throw new IllegalStateException("transient batch failure");
        }
        return delegate.embed(texts);
    }

    public int calls() {
        return calls.get();
    }

    @Override
    public int dimensions() {
        return delegate.dimensions();
    }

    @Override
    public String provider() {
        return "fake";
    }

    @Override
    public String modelName() {
        return "recovering-embedder";
    }

    @Override
    public String artifactHash() {
        return "000000000000";
    }
}
