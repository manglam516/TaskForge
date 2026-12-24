package com.taskforge.api;

public final class Problem extends RuntimeException {
    final int status;
    final String code;

    public Problem(int status, String code, String detail) {
        super(detail);
        this.status = status;
        this.code = code;
    }

    public static Problem invalid(String detail) {
        return new Problem(400, "INVALID_REQUEST", detail);
    }

    public static Problem missing() {
        return new Problem(404, "NOT_FOUND", "Resource not found.");
    }
}
