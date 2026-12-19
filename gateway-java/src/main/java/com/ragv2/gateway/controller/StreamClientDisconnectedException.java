package com.ragv2.gateway.controller;

public class StreamClientDisconnectedException extends RuntimeException {
    public StreamClientDisconnectedException(String message) {
        super(message);
    }

    public StreamClientDisconnectedException(String message, Throwable cause) {
        super(message, cause);
    }

    public StreamClientDisconnectedException(Throwable cause) {
        super(cause);
    }
}
