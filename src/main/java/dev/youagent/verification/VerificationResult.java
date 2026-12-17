package dev.youagent.verification;

/** Evidence produced by the caller's verifier, not an interpretation of model prose. */
public record VerificationResult(boolean passed, String detail) {
    public VerificationResult {
        detail = detail == null ? "" : detail;
    }

    public static VerificationResult pass(String detail) {
        return new VerificationResult(true, detail);
    }

    public static VerificationResult fail(String detail) {
        return new VerificationResult(false, detail);
    }
}
