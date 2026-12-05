package io.github.ohyusu.longo.durable.evidence;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Test fixture only; production requires persistent receipts.
 */
public final class TestEvidenceStore implements DurableEvidenceStore {
    public final Map<String, byte[]> content = new ConcurrentHashMap<>();
    public final Map<String, Receipt> receipts = new ConcurrentHashMap<>();

    @Override
    public void put(String digest, byte[] bytes) {
        EvidenceDigests.verify(digest, bytes);
        content.putIfAbsent(digest, bytes.clone());
    }

    @Override
    public byte[] get(String digest) {
        byte[] bytes = content.get(digest);
        if (bytes == null) {
            throw new IllegalStateException("Missing evidence");
        }
        return bytes.clone();
    }

    @Override
    public Optional<String> receipt(String run, String effect, String operation, String request) {
        Receipt receipt = receipts.get(run + "/" + effect + "/" + operation);
        if (receipt != null && !receipt.request().equals(request)) {
            throw new IllegalStateException("Conflicting request");
        }
        return Optional.ofNullable(receipt).map(Receipt::result);
    }

    @Override
    public void confirm(String run, String effect, String operation, String request, String result) {
        Receipt next = new Receipt(request, result);
        Receipt previous = receipts.putIfAbsent(run + "/" + effect + "/" + operation, next);
        if (previous != null && !previous.equals(next)) {
            throw new IllegalStateException("Conflicting receipt");
        }
    }

    public record Receipt(String request, String result) {}
}
