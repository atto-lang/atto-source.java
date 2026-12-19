package dev.oreslang.runtime;

/** Overflow-free admission for two existing nonnegative charges. */
final class ActorBudgetMath {
    private ActorBudgetMath() { }

    static boolean canReserve(long first, long second, long requested, long limit) {
        return first >= 0 && second >= 0 && requested >= 0 && limit >= 0
                && first <= limit && second <= limit - first
                && requested <= limit - first - second;
    }
}
