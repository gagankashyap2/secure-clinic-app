package io.github.gagankashyap2.clinic.audit;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.HexFormat;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The newest anchored entry, kept in a file outside the database. It is replaced atomically, under a
 * file lock, and never moves backwards. The log may be ahead of it (a stop between a commit and the
 * write), but must always contain the entry it names.
 */
final class AuditHead {

    /** The position of one entry. Sequence 0 with a zero hash stands before the first. */
    record Link(long sequence, byte[] hash) {

        static final Link START = new Link(0, new byte[32]);
    }

    private static final Pattern CONTENT = Pattern.compile("v1 (\\d{1,18}) ([0-9a-f]{64})\n");
    // One per process: file locks do not exclude threads of the same JVM.
    private static final Object PROCESS_LOCK = new Object();

    private final Path file;

    AuditHead(Path file) {
        this.file = file.toAbsolutePath();
    }

    Optional<Link> read() {
        synchronized (PROCESS_LOCK) {
            try {
                Matcher content = CONTENT.matcher(Files.readString(file, StandardCharsets.US_ASCII));
                if (!content.matches()) {
                    throw new IllegalStateException("Audit head file is not readable");
                }
                return Optional.of(new Link(Long.parseLong(content.group(1)),
                        HexFormat.of().parseHex(content.group(2))));
            } catch (NoSuchFileException missing) {
                return Optional.empty();
            } catch (IOException failure) {
                throw new UncheckedIOException("Audit head file is not readable", failure);
            }
        }
    }

    /** Writes the link unless the head is already at it or beyond. */
    void advance(Link link) {
        synchronized (PROCESS_LOCK) {
            try {
                Files.createDirectories(file.getParent());
                try (FileChannel lockFile = FileChannel.open(sibling(".lock"), StandardOpenOption.CREATE,
                        StandardOpenOption.WRITE); var lock = lockFile.lock()) {
                    Optional<Link> current = read();
                    if (current.isEmpty() || current.get().sequence() < link.sequence()) {
                        replace(link);
                    }
                }
            } catch (IOException failure) {
                throw new UncheckedIOException("Audit head file could not be written", failure);
            }
        }
    }

    private void replace(Link link) throws IOException {
        Path next = sibling(".tmp");
        String content = "v1 " + link.sequence() + " " + HexFormat.of().formatHex(link.hash()) + "\n";
        try (FileChannel out = FileChannel.open(next, StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                StandardOpenOption.TRUNCATE_EXISTING)) {
            ByteBuffer bytes = ByteBuffer.wrap(content.getBytes(StandardCharsets.US_ASCII));
            while (bytes.hasRemaining()) {
                out.write(bytes);
            }
            out.force(true);
        }
        Files.move(next, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    }

    private Path sibling(String suffix) {
        return file.resolveSibling(file.getFileName() + suffix);
    }
}
