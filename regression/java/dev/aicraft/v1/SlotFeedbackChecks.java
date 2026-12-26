package dev.aicraft.v1;

import java.util.Map;
import java.util.Objects;

public final class SlotFeedbackChecks {
    private static final String ITEM = "minecraft:coal";

    public static void main(String[] args) {
        noMatchingSlot();
        insufficientQuantity();
        scatteredAcrossStacks();
    }

    private static void noMatchingSlot() {
        var feedback = failure(64, 0, 0);
        expect(0, feedback.get("availableCount"), "availableCount");
        expect(64, feedback.get("missingCount"), "missingCount");
        expect(0, feedback.get("matchingStacks"), "matchingStacks");
        expect(0, feedback.get("largestStackCount"), "largestStackCount");
        expect(false, feedback.get("singleStackSufficient"), "singleStackSufficient");
        expect(false, feedback.get("distributedAcrossStacks"), "distributedAcrossStacks");
        expectScope(feedback);
    }

    private static void insufficientQuantity() {
        var feedback = failure(64, 24, 0);
        expect(24, feedback.get("availableCount"), "availableCount");
        expect(40, feedback.get("missingCount"), "missingCount");
        expect(1, feedback.get("matchingStacks"), "matchingStacks");
        expect(24, feedback.get("largestStackCount"), "largestStackCount");
        expect(false, feedback.get("singleStackSufficient"), "singleStackSufficient");
        expect(false, feedback.get("distributedAcrossStacks"), "distributedAcrossStacks");
        expectScope(feedback);
    }

    private static void scatteredAcrossStacks() {
        var feedback = failure(64, 32, 32);
        expect(64, feedback.get("availableCount"), "availableCount");
        expect(0, feedback.get("missingCount"), "missingCount");
        expect(2, feedback.get("matchingStacks"), "matchingStacks");
        expect(32, feedback.get("largestStackCount"), "largestStackCount");
        expect(false, feedback.get("singleStackSufficient"), "singleStackSufficient");
        expect(true, feedback.get("distributedAcrossStacks"), "distributedAcrossStacks");
        expectScope(feedback);
    }

    private static Map<String, Object> failure(int requested, int... counts) {
        var feedback = ContainerWork.automaticBackpackFailure(ITEM, requested, counts);
        expect(ITEM, feedback.get("item"), "item");
        expect(requested, feedback.get("requested"), "requested");
        return feedback;
    }

    private static void expectScope(Map<String, Object> feedback) {
        expect("backpack[0..35], matching, unreserved; excludes target container, offhand, and portable storage",
                feedback.get("availableScope"), "availableScope");
    }

    private static void expect(Object expected, Object actual, String field) {
        if (!Objects.equals(expected, actual))
            throw new AssertionError(field + ": expected " + expected + " but was " + actual);
    }
}
