package dev.bullvane.bots;

/** How hard the bots trade. Each bot's pause between actions is divided by {@link #speed}. */
public enum Level {
    OFF(0), CALM(1), BUSY(4), STRESS(16);

    final int speed;

    Level(int speed) {
        this.speed = speed;
    }
}
