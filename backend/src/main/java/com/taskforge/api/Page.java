package com.taskforge.api;

import java.util.List;

public record Page<T>(List<T> items, int offset, int limit, long total) {
    public static void check(int offset, int limit) {
        if (offset < 0 || limit < 1 || limit > 100) {
            throw Problem.invalid("Use a nonnegative offset and a limit from 1 to 100.");
        }
    }
}
