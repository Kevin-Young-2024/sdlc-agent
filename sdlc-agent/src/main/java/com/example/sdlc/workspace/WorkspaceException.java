package com.example.sdlc.workspace;

/** 沙箱/交付流程中的业务异常，统一由 GlobalExceptionHandler 转 4xx/5xx */
public class WorkspaceException extends RuntimeException {

    private final boolean clientError;

    public WorkspaceException(String message) {
        this(message, false);
    }

    public WorkspaceException(String message, boolean clientError) {
        super(message);
        this.clientError = clientError;
    }

    public boolean isClientError() {
        return clientError;
    }

    public static WorkspaceException rejected(String message) {
        return new WorkspaceException(message, true);
    }
}
