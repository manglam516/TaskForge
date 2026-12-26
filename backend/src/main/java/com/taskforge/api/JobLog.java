package com.taskforge.api;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class JobLog {
    private static final Logger LOG = LoggerFactory.getLogger(JobLog.class);

    private JobLog() {}

    public static void event(long id, String stage) {
        LOG.atInfo().addKeyValue("correlationId", "job-" + id).log(stage);
    }
}
