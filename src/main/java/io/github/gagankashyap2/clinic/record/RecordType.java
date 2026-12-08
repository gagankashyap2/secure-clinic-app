package io.github.gagankashyap2.clinic.record;

/** The kinds of clinical record. The name is part of the authenticated data, so do not rename one. */
enum RecordType {
    NOTE("notes"),
    PRESCRIPTION("prescriptions"),
    /** The reason of an emergency read, encrypted and rotated like a record. */
    BREAK_GLASS("break_glass"),
    ATTACHMENT("attachments");

    private final String table;

    RecordType(String table) {
        this.table = table;
    }

    String table() {
        return table;
    }
}
