package dev.bullvane.protocol;

import dev.bullvane.engine.Side;

/** A change to one visible price level: the new total quantity at {@code price}, 0 if the level is gone. */
public record Level(Side side, long price, long qty) {
}
