package io.github.gagankashyap2.clinic.storage;

/** The object store could not be reached or refused. Carries nothing about the request. */
public class ObjectStoreException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    ObjectStoreException() {
        super("Object store unavailable");
    }
}
