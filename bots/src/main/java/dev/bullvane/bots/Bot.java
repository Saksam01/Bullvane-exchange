package dev.bullvane.bots;

import java.util.SplittableRandom;

/** One trading strategy. {@link #step} is called repeatedly, {@link #pauseMs} apart at CALM (less at higher levels). */
public interface Bot {

    String name();

    String kind();

    long pauseMs();

    void step(Exchange exchange, Market market, SplittableRandom rnd);
}
