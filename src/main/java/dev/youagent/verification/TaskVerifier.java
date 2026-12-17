package dev.youagent.verification;

import dev.youagent.plan.PlanTask;

/**
 * A trusted caller checks current artifacts or runs frozen assertions independently.
 * Implementations must not accept a task by interpreting the worker's completion prose.
 * Checks must remain true in the final workspace and tolerate repeated invocation, including
 * concurrent checks when the caller enables parallel workers.
 */
@FunctionalInterface
public interface TaskVerifier {
    VerificationResult verify(PlanTask task) throws Exception;
}
