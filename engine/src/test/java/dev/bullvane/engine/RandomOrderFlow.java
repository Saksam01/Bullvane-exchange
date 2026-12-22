package dev.bullvane.engine;

import java.util.SplittableRandom;

/**
 * Generates a realistic, reproducible stream of commands from a seed.
 *
 * <p>The mix covers every path in the engine: resting limits, crossing limits, sweeps across
 * levels, MARKET, IOC and FOK orders, cancels (valid, of dead orders, by the wrong account),
 * invalid orders, duplicate ids and self-trades (only a few accounts, so they collide often).
 * Prices follow a mean-reverting random walk so the book stays a realistic size.
 */
final class RandomOrderFlow {

    private static final long MID = 2_000;          // Rs 100.00 in 0.05 ticks
    private final SplittableRandom rnd;
    private final int accounts;
    private final long[] recentIds = new long[4096];
    private final long[] recentOwners = new long[4096];
    private int recentCount;
    private long nextId = 1;
    private double mid = MID;

    RandomOrderFlow(long seed, int accounts) {
        this.rnd = new SplittableRandom(seed);
        this.accounts = accounts;
    }

    Command next() {
        mid += rnd.nextGaussian() * 0.8 + (MID - mid) * 0.01;
        int roll = rnd.nextInt(1000);

        if (roll < 250 && recentCount > 0) {
            return cancel();
        }
        long id = nextId++;
        if (roll < 255 && recentCount > 0) {
            id = recentIds[rnd.nextInt(Math.min(recentCount, recentIds.length))];   // maybe a live duplicate
        }
        long account = 1 + rnd.nextInt(accounts);
        Side side = rnd.nextBoolean() ? Side.BUY : Side.SELL;
        long qty = rnd.nextInt(100) < 90 ? 1 + rnd.nextInt(100) : 100 + rnd.nextInt(2_000);
        if (roll >= 995) {
            qty = rnd.nextInt(3) - 1;                                                // 0 or negative
        }

        Command.NewOrder order;
        int kind = rnd.nextInt(100);
        if (kind < 10) {
            TimeInForce tif = rnd.nextInt(10) < 7 ? TimeInForce.IOC : TimeInForce.FOK;
            if (roll >= 990 && roll < 995) {
                tif = TimeInForce.GTC;                                               // invalid for MARKET
            }
            order = new Command.NewOrder(id, account, side, OrderType.MARKET, tif, 0, qty);
        } else {
            // Buyers mostly bid below mid and sellers ask above it; about a third of orders cross.
            long offset = Math.round(Math.abs(rnd.nextGaussian()) * 6) + 1;
            boolean aggressive = rnd.nextInt(100) < 30;
            long price = Math.round(mid) + (side == Side.BUY == aggressive ? offset : -offset);
            if (roll >= 985 && roll < 990) {
                price = 0;                                                           // invalid
            }
            int t = rnd.nextInt(100);
            TimeInForce tif = t < 75 ? TimeInForce.GTC : t < 90 ? TimeInForce.IOC : TimeInForce.FOK;
            order = new Command.NewOrder(id, account, side, OrderType.LIMIT, tif, price, qty);
        }
        remember(id, account);
        return order;
    }

    private Command cancel() {
        int i = rnd.nextInt(Math.min(recentCount, recentIds.length));
        long owner = rnd.nextInt(100) < 5 ? 1 + rnd.nextInt(accounts) : recentOwners[i];   // sometimes the wrong account
        long id = rnd.nextInt(100) < 3 ? nextId + 1_000_000 : recentIds[i];                // sometimes an id that never existed
        return new Command.CancelOrder(id, owner);
    }

    private void remember(long id, long account) {
        int slot = recentCount % recentIds.length;
        recentIds[slot] = id;
        recentOwners[slot] = account;
        recentCount++;
    }
}
