package dev.oreslang.compiler;

/**
 * Pure placement recommendation, not a device capability or launch receipt.
 * The trusted provider must independently validate live allocation generations,
 * memory reservations, effect dependencies and fences before physical dispatch.
 */
public final class HeterogeneousPlacementPolicy {
    private HeterogeneousPlacementPolicy() { }
    public enum Hint { AUTO, CPU, GPU }
    public enum Choice { CPU, GPU_CANDIDATE, REJECT }

    public static Choice choose(Hint hint, boolean cpuEligible, boolean gpuEligible,
                                boolean gpuAvailable, long workItems, long workingSetBytes,
                                long budgetBytes, long crossover, long nonCoherentRoots) {
        java.util.Objects.requireNonNull(hint, "hint");
        if (workItems < 0 || workingSetBytes < -1 || budgetBytes < 0
                || crossover < 0 || nonCoherentRoots < 0) {
            throw new IllegalArgumentException("invalid placement snapshot");
        }
        // Unknown size (-1) is not a capacity proof. Empty work is not a GPU launch.
        boolean gpu = gpuEligible && gpuAvailable && workItems > 0
                && workingSetBytes >= 0 && workingSetBytes <= budgetBytes;
        if (hint == Hint.CPU) return cpuEligible ? Choice.CPU : Choice.REJECT;
        if (hint == Hint.GPU) return gpu ? Choice.GPU_CANDIDATE : Choice.REJECT;
        // Compare work >= crossover * (nonCoherentRoots + 1) without overflow.
        // For crossover > 0, equivalently floor(work / crossover) > roots.
        boolean worthwhile = crossover == 0 || workItems / crossover > nonCoherentRoots;
        if (gpu && (!cpuEligible || worthwhile)) return Choice.GPU_CANDIDATE;
        return cpuEligible ? Choice.CPU : Choice.REJECT;
    }
}
