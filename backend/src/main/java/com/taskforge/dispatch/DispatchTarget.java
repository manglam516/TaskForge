package com.taskforge.dispatch;

public interface DispatchTarget {
    enum Outcome { RESOLVED, BUSY, INVALID }
    boolean available();
    Outcome dispatch(long jobId, long version);
}
