package gg.playit.api;

import java.io.IOException;

public final class ApiError extends IOException {
    private final int status;
    private final String reason;

    public ApiError(String path, int status, String reason) {
        super("Playit " + path + " returned HTTP " + status + (reason.isEmpty() ? "" : " (" + reason + ")"));
        this.status = status;
        this.reason = reason;
    }

    public int status() {
        return status;
    }

    public String reason() {
        return reason;
    }
}
