package com.ragv2.gateway.model;

import java.util.Locale;

public enum IngestJobStatus {
    QUEUED,
    RUNNING,
    SUCCEEDED,
    FAILED;

    public String apiValue() {
        return name().toLowerCase(Locale.ROOT);
    }
}
