package dev.youagent.recovery;

import java.io.IOException;

public final class RecoveryBlockedException extends IOException {
    private final DurableSession.Status status;

    public RecoveryBlockedException(DurableSession.Status status, String detail) {
        super(status + ": " + detail);
        this.status = status;
    }

    public DurableSession.Status status() { return status; }
}
