package dev.aicraft.v1;

import java.util.Map;
import java.util.List;

interface Work {
    /** Returns null while the work is still running. */
    Receipt tick();
    default void cancel() {}
    default boolean allowsTransit(String dimension) { return false; }
    default boolean yieldForDefense() { return false; }
    /** A reversible water operation is already owned by this work or its active child. */
    default boolean needsShore() { return false; }
    default Object progress() { return Map.of(); }
    default List<String> recoveryEntities() { return List.of(); }
    default List<List<Integer>> recoveryTargets() { return List.of(); }

    record Receipt(String state, String code, Object evidence) {
        static Receipt verified(Object evidence) { return new Receipt("verified", "OK", evidence); }
        static Receipt blocked(String code, Object evidence) { return new Receipt("blocked", code, evidence); }
        static Receipt blocked(String code) { return blocked(code, Map.of()); }
        static Receipt partial(String code, Object evidence) { return new Receipt("partial", code, evidence); }
    }

    static Work immediate(java.util.function.Supplier<Receipt> result) { return result::get; }
}
