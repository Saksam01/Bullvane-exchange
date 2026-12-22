package dev.bullvane.engine;

import java.util.Arrays;
import java.util.Locale;

/**
 * Throughput and latency of the engine on its own: one symbol, one thread, the realistic
 * random command mix from {@link RandomOrderFlow} (about 25% cancels, a third of orders crossing).
 * No Kafka, no network, no serialisation — those are measured end to end in later phases.
 *
 * <p>Run (see the engine README):
 * <pre>java -cp engine/target/classes:engine/target/test-classes dev.bullvane.engine.EngineBenchmark</pre>
 *
 * <p>Latency is measured per command with {@link System#nanoTime()}, which itself costs tens of
 * nanoseconds, so very small percentiles are upper bounds. For publishable numbers, port this to JMH.
 */
public final class EngineBenchmark {

    private static final int COMMANDS = Integer.getInteger("commands", 3_000_000);
    private static final int ROUNDS = Integer.getInteger("rounds", 5);

    public static void main(String[] args) {
        Command[] log = new Command[COMMANDS];
        RandomOrderFlow flow = new RandomOrderFlow(1, 50);
        for (int i = 0; i < COMMANDS; i++) {
            log[i] = flow.next();
        }
        System.out.printf(Locale.ROOT, "%,d commands per round, %d rounds (first %d are JIT warm-up)%n%n",
                COMMANDS, ROUNDS, 2);

        long[] latencies = new long[COMMANDS];
        for (int round = 1; round <= ROUNDS; round++) {
            Counter counter = new Counter();
            MatchingEngine engine = new MatchingEngine("BENCH", counter);

            long start = System.nanoTime();
            for (int i = 0; i < COMMANDS; i++) {
                engine.process(i + 1, log[i]);
            }
            long elapsed = System.nanoTime() - start;

            // Second pass on a fresh engine, timing each command individually.
            MatchingEngine timed = new MatchingEngine("BENCH", EventSink.NOOP);
            for (int i = 0; i < COMMANDS; i++) {
                long t0 = System.nanoTime();
                timed.process(i + 1, log[i]);
                latencies[i] = System.nanoTime() - t0;
            }
            Arrays.sort(latencies);

            System.out.printf(Locale.ROOT,
                    "round %d%s  %,9.0f commands/s  %,9.0f trades/s  | p50 %,5d ns  p99 %,6d ns  p99.9 %,7d ns  max %,9d ns  | book %,d orders%n",
                    round, round <= 2 ? " (warm-up)" : "          ",
                    COMMANDS / (elapsed / 1e9), counter.trades / (elapsed / 1e9),
                    pct(latencies, 50), pct(latencies, 99), pct(latencies, 99.9), latencies[COMMANDS - 1],
                    engine.book().orderCount());
            if (engine.stateHash() != timed.stateHash()) {
                throw new AssertionError("the two passes disagree");
            }
        }
    }

    private static long pct(long[] sorted, double p) {
        return sorted[(int) Math.min(sorted.length - 1, Math.ceil(p / 100 * sorted.length) - 1)];
    }

    private static final class Counter implements EventSink {
        long trades;

        @Override
        public void accepted(long seq, long orderId, long accountId, Side side, OrderType type, TimeInForce tif,
                             long price, long qty) {
        }

        @Override
        public void rejected(long seq, long orderId, RejectReason reason) {
        }

        @Override
        public void trade(long seq, long tradeId, long price, long qty, long makerOrderId, long makerAccountId,
                          long takerOrderId, long takerAccountId, Side takerSide, long makerRemaining,
                          long takerRemaining) {
            trades++;
        }

        @Override
        public void cancelled(long seq, long orderId, long remainingQty, CancelReason reason) {
        }

        @Override
        public void cancelRejected(long seq, long orderId, RejectReason reason) {
        }

        @Override
        public void halted(long seq, HaltReason reason, long referencePrice, long triggerPrice) {
        }

        @Override
        public void resumed(long seq, long referencePrice) {
        }
    }
}
