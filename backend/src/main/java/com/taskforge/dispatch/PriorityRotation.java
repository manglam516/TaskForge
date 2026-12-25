package com.taskforge.dispatch;

import java.util.LinkedHashSet;
import java.util.List;

public class PriorityRotation {
    private static final String[] LANES = {"HIGH","HIGH","NORMAL","HIGH","HIGH","NORMAL","LOW"};
    private int cursor;

    public Outbox.Claim next(Outbox outbox) {
        var order = new LinkedHashSet<>(List.of(LANES[cursor], "HIGH", "NORMAL", "LOW"));
        cursor = (cursor + 1) % LANES.length;
        for (var lane : order) {
            var claim = outbox.claim(lane);
            if (claim != null) return claim;
        }
        return null;
    }
}
