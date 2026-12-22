package dev.bullvane.engineservice;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.apache.kafka.common.KafkaException;
import org.apache.kafka.common.errors.InvalidProducerEpochException;
import org.apache.kafka.common.errors.ProducerFencedException;
import org.apache.kafka.common.errors.TimeoutException;
import org.junit.jupiter.api.Test;

class FencingDetectionTest {

    @Test
    void fencingIsRecognisedDirectlyOrWrapped() {
        assertTrue(PartitionWorker.fenced(new ProducerFencedException("newer producer")));
        assertTrue(PartitionWorker.fenced(new KafkaException("in an error state", new ProducerFencedException("newer"))));
        assertTrue(PartitionWorker.fenced(new KafkaException("x", new KafkaException("y", new InvalidProducerEpochException("old")))));
        assertFalse(PartitionWorker.fenced(new TimeoutException("broker slow")));
        assertFalse(PartitionWorker.fenced(new KafkaException("other")));
    }
}
