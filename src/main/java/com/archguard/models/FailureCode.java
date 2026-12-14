package com.archguard.models;

/**
 * FailureCode represents the different types of failures that can occur during the processing of a repository.
 * Each failure code indicates whether the failure is transient (temporary) or permanent.
 */
public enum FailureCode {
    REPOSITORY_NOT_FOUND(false), // missing, private or invalid repository
    CLONE_TIMEOUT(true),
    CLONE_FAILED(true), // network or GitHub side error
    LIMIT_EXCEEDED(false), // repository too large, see #10
    SIDECAR_UNAVAILABLE(false), // no Python, no script: operator problem
    SIDECAR_FAILED(true),
    CONFIG_INVALID(false), // used from Phase 2
    RULE_ERROR(false), // used from Phase 2
    INTERNAL_ERROR(true);

    private final boolean transientFailure;

    FailureCode(boolean transientFailure) {
        this.transientFailure = transientFailure;
    }

    public boolean isTransient() {
        return transientFailure;
    }
}
