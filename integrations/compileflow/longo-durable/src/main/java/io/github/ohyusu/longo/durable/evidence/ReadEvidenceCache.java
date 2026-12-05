package io.github.ohyusu.longo.durable.evidence;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Bounded immutable evidence retained by one internal, authorized read owner.
 * Never contains permissions, missing values or mutable source state; never survives its owner.
 * @hidden
 */
public final class ReadEvidenceCache {
    static final long MAX_WEIGHT = 8L * 1024 * 1024;
    static final int MAX_ENTRIES = 4096;
    private final LinkedHashMap<Object, Entry> entries = new LinkedHashMap<>(16, 0.75f, true);
    private long weight;

    public Object get(Object key) {
        Entry entry = entries.get(Objects.requireNonNull(key));
        return entry == null ? null : entry.value();
    }

    /**
     * Over-budget values remain valid but are not retained. Weight includes key and value ownership.
     *
     * @param key exact immutable identity within the owner's cache namespace
     * @param value owned evidence value; the caller must prevent mutable aliases
     * @param chargedWeight positive retained charge covering both key and value
     * @throws IllegalArgumentException if the charge is not positive
     */
    public void remember(Object key, Object value, long chargedWeight) {
        retain(key, value, chargedWeight, false);
    }

    /**
     * Pins a common closure or publication; callers must not retain it if this returns false.
     *
     * @param key exact immutable identity of the common evidence
     * @param value owned evidence shared by proofs within this read owner
     * @param chargedWeight positive retained charge covering both key and value
     * @return true if the value fits and is retained without ordinary LRU eviction
     * @throws IllegalArgumentException if the charge is not positive
     */
    public boolean pin(Object key, Object value, long chargedWeight) {
        return retain(key, value, chargedWeight, true);
    }

    private boolean retain(Object key, Object value, long chargedWeight, boolean pinned) {
        Objects.requireNonNull(key);
        Objects.requireNonNull(value);
        if (chargedWeight <= 0) throw new IllegalArgumentException("Positive evidence weight required");
        if (chargedWeight > MAX_WEIGHT) return false;
        Entry previous = entries.remove(key);
        if (previous != null) weight -= previous.weight();
        while (!entries.isEmpty() && (entries.size() >= MAX_ENTRIES || weight + chargedWeight > MAX_WEIGHT)) {
            var candidates = entries.entrySet().iterator();
            Map.Entry<Object, Entry> oldest = null;
            while (candidates.hasNext()) {
                var candidate = candidates.next();
                if (!candidate.getValue().pinned()) { oldest = candidate; break; }
            }
            if (oldest == null) return false;
            weight -= oldest.getValue().weight();
            candidates.remove();
        }
        entries.put(key, new Entry(value, chargedWeight, pinned));
        weight += chargedWeight;
        return true;
    }

    long retainedWeight() { return weight; }
    int retainedEntries() { return entries.size(); }
    private record Entry(Object value, long weight, boolean pinned) {}
}
