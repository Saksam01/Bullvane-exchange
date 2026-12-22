package dev.bullvane.oms.common;

import java.util.function.Supplier;
import org.springframework.dao.TransientDataAccessException;

/** Retries a whole transaction when PostgreSQL aborts it with a deadlock or serialization failure. */
public final class Retry {

    private Retry() {
    }

    public static <T> T transient_(Supplier<T> work) {
        for (int attempt = 1; ; attempt++) {
            try {
                return work.get();
            } catch (TransientDataAccessException e) {      // includes deadlocks and serialization failures
                if (attempt == 5) {
                    throw e;
                }
                try {
                    Thread.sleep(attempt * 5L);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw e;
                }
            }
        }
    }
}
