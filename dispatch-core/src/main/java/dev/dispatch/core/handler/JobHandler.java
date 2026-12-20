package dev.dispatch.core.handler;

/**
 * The unit of user code the queue runs. One handler per job type.
 *
 * <p>Contract:
 * <ul>
 *   <li>Return normally to mark the attempt successful.</li>
 *   <li>Throw anything to mark it failed; the retry policy decides what happens next.</li>
 *   <li>Throw {@link PermanentJobFailureException} to skip retries entirely and dead-letter now.</li>
 *   <li>A claim spends an attempt before this method starts. A crash on the last claim can
 *       leave a job with no handler call. A crash after an external action can cause that
 *       action to happen again on retry. Make handlers idempotent.</li>
 *   <li>Handlers run on virtual threads. Most blocking I/O frees the carrier thread to run
 *       other work. CPU-intensive code keeps the carrier busy while it runs.</li>
 * </ul>
 */
@FunctionalInterface
public interface JobHandler {

    /**
     * @param context the job being executed, plus cooperative cancellation signals
     * @throws Exception to fail the attempt
     */
    void handle(JobContext context) throws Exception;
}
