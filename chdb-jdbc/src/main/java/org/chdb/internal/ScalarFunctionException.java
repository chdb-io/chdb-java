package org.chdb.internal;

/**
 * A scalar function's batch failing for a reason the driver states itself -- a result of the wrong
 * Java type, or of the wrong length -- rather than one the user's code threw.
 *
 * <p>Not public API, and never seen by a caller: it is thrown and caught inside {@link
 * ScalarFunctionCallback#invoke}, which reports its message without the class name a user's
 * exception is reported with.
 */
public final class ScalarFunctionException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public ScalarFunctionException(String message) {
        super(message);
    }
}
