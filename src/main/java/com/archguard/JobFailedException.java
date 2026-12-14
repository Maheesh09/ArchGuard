package com.archguard;

import com.archguard.models.FailureCode;

/**
 * A job level failure with a {@link FailureCode}. The message is shown to API clients, so it
 * must be safe: no temporary paths, no tokens, no raw library output.
 */
public class JobFailedException extends Exception {

    private final FailureCode failureCode;

    public JobFailedException(FailureCode failureCode, String message) {
        this(failureCode, message, null);
    }

    public JobFailedException(FailureCode failureCode, String message, Throwable cause) {
        super(message, cause);
        this.failureCode = failureCode;
    }

    public FailureCode getFailureCode() {
        return failureCode;
    }
}
