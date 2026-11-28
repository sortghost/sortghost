package de.sortghost.cli;

import java.io.IOException;
import java.nio.channels.Channels;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.util.Arrays;
import java.util.Set;

final class Password {
    private static final Set<PosixFilePermission> OWNER_ONLY =
            Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE);

    private Password() {}

    static char[] read(Path path) throws IOException {
        if (path == null) {
            var console = System.console();
            if (console == null || !console.isTerminal()) {
                throw new IOException();
            }
            char[] password = console.readPassword("IMAP password: ");
            if (password == null) {
                throw new IOException();
            }
            return password;
        }

        // The user must control the containing directory and its path components.
        var attributes = Files.readAttributes(path, PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!attributes.isRegularFile() || !OWNER_ONLY.containsAll(attributes.permissions())
                || !attributes.permissions().contains(PosixFilePermission.OWNER_READ)) {
            throw new IOException();
        }

        // Single ASCII line, optionally ending in LF or CRLF. Never follow a final symlink.
        try (var channel = Files.newByteChannel(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS);
             var input = Channels.newInputStream(channel)) {
            byte[] bytes = input.readNBytes(1027); // 1024 characters + CRLF + overflow sentinel.
            try {
                int length = bytes.length;
                if (length > 0 && bytes[length - 1] == '\n') {
                    length--;
                    if (length > 0 && bytes[length - 1] == '\r') {
                        length--;
                    }
                }
                if (length == 0 || length > 1024) {
                    throw new IOException();
                }
                for (int i = 0; i < length; i++) {
                    if (bytes[i] < ' ' || bytes[i] > '~') {
                        throw new IOException();
                    }
                }
                char[] password = new char[length];
                for (int i = 0; i < length; i++) {
                    password[i] = (char) bytes[i];
                }
                return password;
            } finally {
                Arrays.fill(bytes, (byte) 0);
            }
        }
    }
}
