package io.github.gagankashyap2.clinic.record;

import java.util.Arrays;
import java.util.Optional;

/** The accepted kinds of file, recognised by their leading bytes alone: no header or name is trusted. */
enum FileType {
    PDF("application/pdf", "pdf", '%', 'P', 'D', 'F', '-'),
    PNG("image/png", "png", 0x89, 'P', 'N', 'G', '\r', '\n', 0x1a, '\n'),
    JPEG("image/jpeg", "jpg", 0xff, 0xd8, 0xff);

    private final String mediaType;
    private final String extension;
    private final byte[] signature;

    FileType(String mediaType, String extension, int... signature) {
        this.mediaType = mediaType;
        this.extension = extension;
        this.signature = new byte[signature.length];
        for (int i = 0; i < signature.length; i++) {
            this.signature[i] = (byte) signature[i];
        }
    }

    String mediaType() {
        return mediaType;
    }

    String extension() {
        return extension;
    }

    static Optional<FileType> of(byte[] content) {
        return Arrays.stream(values())
                .filter(type -> content.length >= type.signature.length && Arrays.equals(content, 0,
                        type.signature.length, type.signature, 0, type.signature.length))
                .findFirst();
    }
}
