package dev.dispatch.postgres;

import dev.dispatch.core.engine.JobQueue;
import dev.dispatch.core.engine.QueueConfig;
import dev.dispatch.core.handler.InMemoryJobHandlerRegistry;
import dev.dispatch.core.store.JobStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import org.postgresql.ds.PGSimpleDataSource;

/** A separate JVM that signals from inside a handler and waits for the test to stop it. */
final class CrashWorker {

    public static void main(String[] args) throws Exception {
        PGSimpleDataSource database = new PGSimpleDataSource();
        database.setUrl(args[0]);
        database.setUser(args[1]);
        database.setPassword(System.getenv("TEST_DATABASE_PASSWORD"));
        InMemoryJobHandlerRegistry registry = new InMemoryJobHandlerRegistry();
        registry.register("shared-work", context -> {
            Files.createFile(Path.of(args[2]));
            // EOF if the parent exits unexpectedly.
            System.in.read();
        });
        try (JobQueue queue = JobQueue.builder()
                .registry(registry)
                .store(JobStore.over(new JdbcJobRows(database)))
                .clock(Clock.fixed(Instant.EPOCH, ZoneOffset.UTC))
                .config(QueueConfig.builder().workerId("restarted").build())
                .build()) {
            queue.dispatchOnce().awaitCompletion(Duration.ofSeconds(45));
        }
    }
}
