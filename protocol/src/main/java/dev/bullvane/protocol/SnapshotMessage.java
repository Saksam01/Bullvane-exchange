package dev.bullvane.protocol;

import dev.bullvane.engine.EngineSnapshot;
import java.util.List;

/**
 * Every book on one command partition, as of {@code offset}: the next command offset to process. Written
 * to {@value Topics#SNAPSHOTS} in the same Kafka transaction that commits the engine's consumer position
 * at that offset, so a snapshot is never ahead of or behind the commands it reflects.
 */
public record SnapshotMessage(int partition, long offset, List<EngineSnapshot> engines) {

    public SnapshotMessage {
        engines = engines == null ? List.of() : List.copyOf(engines);
    }

    public static String key(int partition) {
        return "p" + partition;
    }
}
