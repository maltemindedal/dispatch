package dev.dispatch.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import dev.dispatch.api.web.dto.JobResponse;
import dev.dispatch.api.web.dto.StatsResponse;
import dev.dispatch.core.job.JobState;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.client.EntityExchangeResult;
import org.springframework.test.web.servlet.client.RestTestClient;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * The whole stack over real HTTP against real PostgreSQL: submit a job through the API, let the
 * virtual-thread workers run it, and read the result back through the API.
 *
 * <p>{@link JobApiTest} covers status codes and payload shapes against the in-memory store; this
 * one exists to prove the pieces are connected. It covers schema creation, JDBC claiming,
 * execution, and the stats endpoint reading from shared storage.
 */
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "dispatch.store=jdbc",
        "dispatch.demo-handlers=false",
        "dispatch.concurrency=4",
        "dispatch.poll-interval=25ms",
        "dispatch.maintenance-interval=50ms",
        "dispatch.retry.base-delay=10ms",
        "dispatch.retry.max-delay=10ms",
        "dispatch.retry.jitter-factor=0"
})
// Activating the real profile means application-postgres.yml is loaded and bound, not only the
// container's connection details. That is deliberate: a property this file gets wrong (a Hikari
// setting written as a Duration, say) should fail here rather than at the first real startup.
@ActiveProfiles("postgres")
@DirtiesContext // Close the queue and pool before this class's PostgreSQL container stops.
@AutoConfigureRestTestClient
@Import(TestHandlers.class)
@DisplayName("End to end on PostgreSQL")
class PostgresEndToEndTest {

    @Container
    @SuppressWarnings("resource")
    static final PostgreSQLContainer POSTGRES =
            new PostgreSQLContainer(DockerImageName.parse("postgres:17-alpine"))
                    .withDatabaseName("dispatch")
                    .withUsername("dispatch")
                    .withPassword("dispatch");

    @DynamicPropertySource
    static void datasourceProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
    }

    @Autowired
    private RestTestClient rest;

    private <T> EntityExchangeResult<T> post(String uri, Object body, Class<T> type) {
        return rest.post().uri(uri).body(body).exchange().returnResult(type);
    }

    private <T> T get(String uri, Class<T> type) {
        return rest.get().uri(uri).exchange().returnResult(type).getResponseBody();
    }

    @Test
    @DisplayName("a submitted job is picked up, executed and reported as COMPLETED")
    void submittedJobRunsToCompletion() {
        Map<String, Object> request = Map.of(
                "type", TestHandlers.OK,
                "payload", Map.of("to", "someone@example.com"),
                "priority", 5);

        EntityExchangeResult<JobResponse> created = post("/jobs", request, JobResponse.class);

        assertThat(created.getStatus()).isEqualTo(HttpStatus.CREATED);
        JobResponse job = created.getResponseBody();
        assertThat(job).isNotNull();
        assertThat(job.state()).isEqualTo(JobState.PENDING);
        assertThat(job.payload().get("to").asString()).isEqualTo("someone@example.com");

        await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> {
            JobResponse current = get("/jobs/" + job.id(), JobResponse.class);
            assertThat(current.state()).isEqualTo(JobState.COMPLETED);
            assertThat(current.attempt()).isEqualTo(1);
            // The payload survived the round trip through a TEXT column unchanged.
            assertThat(current.payload().get("to").asString()).isEqualTo("someone@example.com");
        });
    }

    @Test
    @DisplayName("a failing job retries, dies, and can be manually retried through the API")
    void failingJobDiesAndIsManuallyRetried() {
        Map<String, Object> request = Map.of(
                "type", TestHandlers.FAIL,
                "payload", Map.of(),
                "maxRetries", 2);

        JobResponse job = post("/jobs", request, JobResponse.class).getResponseBody();

        await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> {
            JobResponse current = get("/jobs/" + job.id(), JobResponse.class);
            assertThat(current.state()).isEqualTo(JobState.DEAD);
            // One attempt plus two retries, and the reason is on the record.
            assertThat(current.attempt()).isEqualTo(3);
            assertThat(current.lastError()).contains("deliberate test failure");
        });

        EntityExchangeResult<JobResponse> retried = rest.post().uri("/jobs/" + job.id() + "/retry")
                .exchange().returnResult(JobResponse.class);
        assertThat(retried.getStatus()).isEqualTo(HttpStatus.OK);
        assertThat(retried.getResponseBody().attempt()).isZero();

        // It fails again because the handler never recovers. The point is that the operator
        // action took effect against the shared database.
        await().atMost(Duration.ofSeconds(30)).untilAsserted(() ->
                assertThat(get("/jobs/" + job.id(), JobResponse.class).attempt())
                        .isPositive());
    }

    @Test
    @DisplayName("a delayed job stays SCHEDULED until its time, and can be cancelled meanwhile")
    void delayedJobCanBeCancelled() {
        Map<String, Object> request = Map.of(
                "type", TestHandlers.OK,
                "payload", Map.of(),
                "scheduledAt", Instant.now().plus(Duration.ofHours(1)).toString());

        JobResponse job = post("/jobs", request, JobResponse.class).getResponseBody();
        assertThat(job.state()).isEqualTo(JobState.SCHEDULED);

        EntityExchangeResult<Void> cancelled =
                rest.delete().uri("/jobs/" + job.id()).exchange().returnResult(Void.class);
        assertThat(cancelled.getStatus()).isEqualTo(HttpStatus.NO_CONTENT);

        EntityExchangeResult<String> afterCancel =
                rest.get().uri("/jobs/" + job.id()).exchange().returnResult(String.class);
        assertThat(afterCancel.getStatus()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    @DisplayName("a scheduledAt PostgreSQL cannot store is refused, and the queue keeps working")
    void unstorableScheduleIsRefusedAndDoesNotJamTheQueue() {
        // Before the range check this row was stored as '-infinity', sorted first in every claim,
        // and made every later claim throw, so nothing else ever ran. Highest priority makes it
        // the first row the claim would reach.
        Map<String, Object> poison = Map.of(
                "type", TestHandlers.OK,
                "payload", Map.of(),
                "priority", Integer.MAX_VALUE,
                "scheduledAt", "-100000-01-01T00:00:00Z");
        EntityExchangeResult<String> refused = post("/jobs", poison, String.class);
        assertThat(refused.getStatus()).isEqualTo(HttpStatus.BAD_REQUEST);

        Map<String, Object> tooLate = Map.of(
                "type", TestHandlers.OK,
                "payload", Map.of(),
                "scheduledAt", "+300000-01-01T00:00:00Z");
        assertThat(post("/jobs", tooLate, String.class).getStatus())
                .isEqualTo(HttpStatus.BAD_REQUEST);

        JobResponse healthy = post("/jobs", Map.of(
                "type", TestHandlers.OK, "payload", Map.of()), JobResponse.class).getResponseBody();
        await().atMost(Duration.ofSeconds(15)).untilAsserted(() ->
                assertThat(get("/jobs/" + healthy.id(), JobResponse.class).state())
                        .isEqualTo(JobState.COMPLETED));
    }

    @Test
    @DisplayName("a payload holding a lone UTF-16 surrogate reads back as it was submitted")
    void loneSurrogatePayloadSurvivesTheTextColumn() {
        String body = "{\"type\":\"" + TestHandlers.OK + "\","
                + "\"payload\":{\"text\":\"a\\uD800b\"},"
                + "\"scheduledAt\":\"" + Instant.now().plus(Duration.ofHours(1)) + "\"}";

        EntityExchangeResult<JobResponse> created = rest.post().uri("/jobs")
                .contentType(MediaType.APPLICATION_JSON).body(body)
                .exchange().returnResult(JobResponse.class);
        assertThat(created.getStatus()).isEqualTo(HttpStatus.CREATED);

        JobResponse stored = get("/jobs/" + created.getResponseBody().id(), JobResponse.class);
        assertThat(stored.payload().get("text").asString()).isEqualTo("a\uD800b");
    }

    @Test
    @DisplayName("GET /stats reads queue depth from the database")
    void statsReflectTheDatabase() {
        post("/jobs", Map.of(
                "type", TestHandlers.OK,
                "payload", Map.of(),
                "scheduledAt", Instant.now().plus(Duration.ofHours(2)).toString()),
                JobResponse.class);

        await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> {
            StatsResponse stats = get("/stats", StatsResponse.class);
            assertThat(stats.workerId()).isNotBlank();
            assertThat(stats.queueDepth()).containsKeys("PENDING", "SCHEDULED", "RUNNING",
                    "COMPLETED", "FAILED", "DEAD");
            assertThat(stats.queueDepth().get("SCHEDULED")).isPositive();
            assertThat(stats.totalJobs()).isPositive();
            assertThat(stats.thisInstance().submitted()).isPositive();
        });
    }
}
