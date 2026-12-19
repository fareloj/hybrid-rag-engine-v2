package com.ragv2.gateway.security;

import java.util.Locale;

public enum ApiPermission {
    READ,
    INGEST,
    QUERY,
    DELETE;

    public String lowerCaseName() {
        return name().toLowerCase(Locale.ROOT);
    }
}
