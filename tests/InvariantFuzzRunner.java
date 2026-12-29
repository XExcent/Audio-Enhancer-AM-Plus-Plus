package com.excent.audioenhancer;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.function.Function;

/**
 * Zero-dependency deterministic property & state-machine invariant fuzz harness with automatic
 * counterexample shrinking (delta debugging), event-order permutation checking, and a runtime
 * coverage ledger proving each pure state machine/reducer/arbitrator actually executed >= 2,000
 * randomized sequences/trials.
 */
public final class InvariantFuzzRunner {
    public static final int MIN_REQUIRED_SEQUENCES = 2000;
    private static final Map<String, Integer> VERIFIED_COVERAGE = new LinkedHashMap<>();

    private InvariantFuzzRunner() {}

    /** SplitMix64 deterministic PRNG — reproducible across all JVMs and platforms. */
    public static final class DeterministicRng {
        private long state;

        public DeterministicRng(long seed) {
            this.state = seed;
        }

        public long nextLong() {
            long z = (state += 0x9E3779B97F4A7C15L);
            z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
            z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
            return z ^ (z >>> 31);
        }

        public int nextInt(int bound) {
            if (bound <= 0) throw new IllegalArgumentException("bound must be positive: " + bound);
            return (int) (Long.remainderUnsigned(nextLong(), bound));
        }

        public int nextIntRange(int minInclusive, int maxInclusive) {
            if (maxInclusive < minInclusive) throw new IllegalArgumentException("invalid range");
            return minInclusive + nextInt(maxInclusive - minInclusive + 1);
        }

        public boolean nextBoolean() {
            return (nextLong() & 1L) != 0L;
        }

        public <T> T pick(T[] items) {
            return items[nextInt(items.length)];
        }

        public <T> T pick(List<T> items) {
            return items.get(nextInt(items.size()));
        }

        public <T> List<T> shuffledCopy(List<T> items) {
            ArrayList<T> copy = new ArrayList<>(items);
            for (int i = copy.size() - 1; i > 0; i--) {
                int j = nextInt(i + 1);
                Collections.swap(copy, i, j);
            }
            return copy;
        }
    }

    /** Contract for a stateful model verified under randomized action sequences. */
    public interface ModelSpec<S, A> {
        S initialState(DeterministicRng rng);

        A randomAction(S state, DeterministicRng rng);

        S step(S state, A action);

        void checkInvariants(S state, List<A> history);

        default void checkLiveness(S finalState, List<A> history) {}
    }

    public static <S, A> int runSequences(
            String suiteName,
            long baseSeed,
            int sequences,
            int maxSteps,
            ModelSpec<S, A> spec) {
        return runSequences(suiteName, baseSeed, sequences, maxSteps, spec, new Class<?>[0]);
    }

    /**
     * Executes {@code sequences} randomized action traces of up to {@code maxSteps} each.
     * On any invariant or liveness failure, automatically shrinks the failing trace to a minimal
     * counterexample sequence before throwing {@link AssertionError}. Records verified coverage
     * for {@code coveredModels} only after every sequence passes.
     */
    public static <S, A> int runSequences(
            String suiteName,
            long baseSeed,
            int sequences,
            int maxSteps,
            ModelSpec<S, A> spec,
            Class<?>... coveredModels) {
        Objects.requireNonNull(suiteName, "suiteName");
        Objects.requireNonNull(spec, "spec");
        if (sequences <= 0 || maxSteps <= 0) {
            throw new IllegalArgumentException("sequences and maxSteps must be > 0");
        }
        int checks = 0;
        for (int seq = 0; seq < sequences; seq++) {
            long seed = baseSeed + seq * 0x9E3779B97F4A7C15L;
            DeterministicRng rng = new DeterministicRng(seed);
            int length = 1 + rng.nextInt(maxSteps);
            S state = spec.initialState(new DeterministicRng(seed ^ 0xA5A5A5A5A5A5A5A5L));
            ArrayList<A> history = new ArrayList<>(length);
            try {
                spec.checkInvariants(state, Collections.unmodifiableList(history));
                checks++;
                for (int stepIdx = 0; stepIdx < length; stepIdx++) {
                    A action = spec.randomAction(state, rng);
                    history.add(action);
                    state = spec.step(state, action);
                    spec.checkInvariants(state, Collections.unmodifiableList(history));
                    checks++;
                }
                spec.checkLiveness(state, Collections.unmodifiableList(history));
                checks++;
            } catch (AssertionError failure) {
                List<A> minimal = shrink(seed, history, spec);
                AssertionError minimalFailure = replayFailure(seed, minimal, spec);
                String detail = minimalFailure != null ? minimalFailure.getMessage() : failure.getMessage();
                throw new AssertionError(
                        "[" + suiteName + "] Invariant violated (seed=0x" + Long.toHexString(seed)
                                + ", shrunk " + history.size() + " -> " + minimal.size()
                                + " steps): " + minimal + " :: " + detail,
                        minimalFailure != null ? minimalFailure : failure);
            }
        }
        recordVerifiedCoverage(sequences, coveredModels);
        return checks;
    }

    public static <E, R> int verifyOrderIndependence(
            String suiteName,
            long baseSeed,
            int trials,
            int permutationsPerTrial,
            Function<DeterministicRng, List<E>> eventsGenerator,
            Function<List<E>, R> evaluator) {
        return verifyOrderIndependence(
                suiteName, baseSeed, trials, permutationsPerTrial, eventsGenerator, evaluator, new Class<?>[0]);
    }

    /**
     * Verifies level-triggered order independence: shuffling independent fact updates must
     * produce the exact same derived output snapshot regardless of arrival order.
     */
    public static <E, R> int verifyOrderIndependence(
            String suiteName,
            long baseSeed,
            int trials,
            int permutationsPerTrial,
            Function<DeterministicRng, List<E>> eventsGenerator,
            Function<List<E>, R> evaluator,
            Class<?>... coveredModels) {
        int checks = 0;
        for (int t = 0; t < trials; t++) {
            long seed = baseSeed + t * 1315423911L;
            DeterministicRng rng = new DeterministicRng(seed);
            List<E> canonical = eventsGenerator.apply(rng);
            R expected = evaluator.apply(canonical);
            for (int p = 0; p < permutationsPerTrial; p++) {
                List<E> permuted = rng.shuffledCopy(canonical);
                R actual = evaluator.apply(permuted);
                if (!Objects.equals(expected, actual)) {
                    throw new AssertionError(
                            "[" + suiteName + "] Order-independence violated (seed=0x"
                                    + Long.toHexString(seed) + "):\n  canonical=" + canonical
                                    + " -> " + expected + "\n  permuted =" + permuted
                                    + " -> " + actual);
                }
                checks++;
            }
        }
        recordVerifiedCoverage(trials, coveredModels);
        return checks;
    }

    public static synchronized void writeCoverageReport(Path outputFile) throws IOException {
        TreeMap<String, Integer> sorted = new TreeMap<>(VERIFIED_COVERAGE);
        StringBuilder sb = new StringBuilder();
        sb.append("{\n");
        sb.append("  \"schema_version\": 1,\n");
        sb.append("  \"min_required_sequences\": ").append(MIN_REQUIRED_SEQUENCES).append(",\n");
        sb.append("  \"executed_sequences\": {\n");
        int idx = 0;
        for (Map.Entry<String, Integer> entry : sorted.entrySet()) {
            sb.append("    \"").append(entry.getKey()).append("\": ").append(entry.getValue());
            if (++idx < sorted.size()) sb.append(',');
            sb.append('\n');
        }
        sb.append("  }\n");
        sb.append("}\n");
        if (outputFile.getParent() != null) Files.createDirectories(outputFile.getParent());
        Files.writeString(outputFile, sb.toString(), StandardCharsets.UTF_8);
    }

    private static synchronized void recordVerifiedCoverage(int executedCount, Class<?>... models) {
        if (models == null || executedCount <= 0) return;
        for (Class<?> cls : models) {
            if (cls == null) continue;
            String internal = cls.getName().replace('.', '/');
            int dollar = internal.indexOf('$');
            if (dollar > 0) internal = internal.substring(0, dollar);
            VERIFIED_COVERAGE.merge(internal, executedCount, Integer::sum);
        }
    }

    private static <S, A> List<A> shrink(long seed, List<A> failingHistory, ModelSpec<S, A> spec) {
        List<A> current = new ArrayList<>(failingHistory);
        int chunk = Math.max(1, current.size() / 2);
        while (chunk >= 1 && !current.isEmpty()) {
            boolean reduced = false;
            int idx = 0;
            while (idx < current.size()) {
                int end = Math.min(current.size(), idx + chunk);
                List<A> candidate = new ArrayList<>(current.size() - (end - idx));
                candidate.addAll(current.subList(0, idx));
                candidate.addAll(current.subList(end, current.size()));
                if (replayFailure(seed, candidate, spec) != null) {
                    current = candidate;
                    reduced = true;
                } else {
                    idx += chunk;
                }
            }
            if (!reduced) {
                if (chunk == 1) break;
                chunk = Math.max(1, chunk / 2);
            }
        }
        return current;
    }

    private static <S, A> AssertionError replayFailure(long seed, List<A> actions, ModelSpec<S, A> spec) {
        S state = spec.initialState(new DeterministicRng(seed ^ 0xA5A5A5A5A5A5A5A5L));
        ArrayList<A> history = new ArrayList<>(actions.size());
        try {
            spec.checkInvariants(state, Collections.unmodifiableList(history));
            for (A action : actions) {
                history.add(action);
                state = spec.step(state, action);
                spec.checkInvariants(state, Collections.unmodifiableList(history));
            }
            spec.checkLiveness(state, Collections.unmodifiableList(history));
            return null;
        } catch (AssertionError err) {
            return err;
        }
    }
}
