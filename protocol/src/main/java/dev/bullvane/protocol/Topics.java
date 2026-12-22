package dev.bullvane.protocol;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.common.config.TopicConfig;

/**
 * Topic layout. One partition per symbol, so each symbol's commands are totally ordered and each
 * partition is owned by exactly one engine thread.
 *
 * <ul>
 *   <li>{@value #COMMANDS}: sequenced commands from the order service. Kept forever: it is the log
 *       the engine rebuilds its books from.</li>
 *   <li>{@value #EVENTS}: one record per command, carrying everything the engine did with it.</li>
 *   <li>{@value #SNAPSHOTS}: each partition's books every so often, compacted so only the latest few are
 *       kept. A restarting engine starts from the latest and replays only the commands after it.</li>
 * </ul>
 */
public final class Topics {

    public static final String COMMANDS = "bullvane.commands";
    public static final String EVENTS = "bullvane.events";
    public static final String SNAPSHOTS = "bullvane.snapshots";
    public static final int PARTITIONS = 10;

    private Topics() {
    }

    /** Creates the topics if they don't exist yet. Safe to call from every service on start. */
    public static void ensure(String bootstrap) {
        try (Admin admin = Admin.create(Map.of(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrap))) {
            Set<String> existing = admin.listTopics().names().get();
            Map<String, String> forever = Map.of(TopicConfig.RETENTION_MS_CONFIG, "-1", TopicConfig.RETENTION_BYTES_CONFIG, "-1");
            List<NewTopic> missing = List.of(
                            new NewTopic(COMMANDS, PARTITIONS, (short) 1).configs(forever),
                            new NewTopic(EVENTS, PARTITIONS, (short) 1).configs(forever),
                            new NewTopic(SNAPSHOTS, PARTITIONS, (short) 1).configs(Map.of(
                                    TopicConfig.CLEANUP_POLICY_CONFIG, TopicConfig.CLEANUP_POLICY_COMPACT,
                                    TopicConfig.MAX_MESSAGE_BYTES_CONFIG, "16777216")))
                    .stream().filter(t -> !existing.contains(t.name())).toList();
            if (!missing.isEmpty()) {
                admin.createTopics(missing).all().get();
            }
        } catch (ExecutionException e) {
            if (!(e.getCause() instanceof org.apache.kafka.common.errors.TopicExistsException)) {
                throw new IllegalStateException("could not create topics", e);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}
