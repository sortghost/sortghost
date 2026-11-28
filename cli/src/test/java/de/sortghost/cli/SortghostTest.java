package de.sortghost.cli;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class SortghostTest {
    @Test
    void operationRunsOnVirtualThread() throws Exception {
        assertTrue(Sortghost.onVirtualThread(() -> Thread.currentThread().isVirtual()));
    }

    @Test
    void parsesDefaults() {
        var options = Sortghost.Options.parse(new String[]{"status", "--host", "mail.test", "--username", "alice"});
        assertEquals(993, options.port());
        assertEquals("INBOX", options.mailbox());
        assertNull(options.passwordFile());
    }

    @ParameterizedTest
    @ValueSource(strings = {"--password", "--unknown", "--username"})
    void rejectsUnknownSecretAndDuplicateOptions(String invalid) {
        assertThrows(IllegalArgumentException.class, () -> Sortghost.Options.parse(
                new String[]{"folders", "--host", "mail.test", "--username", "alice", invalid, "ignored"}));
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "65536", "-1", "1e3", "A"})
    void rejectsInvalidPorts(String invalid) {
        assertThrows(IllegalArgumentException.class, () -> Sortghost.Options.parse(
                new String[]{"status", "--host", "mail.test", "--username", "alice", "--port", invalid}));
    }

    @ParameterizedTest
    @ValueSource(strings = {"a\rb", "a\u001bb", "Éléments", ""})
    void rejectsUnsafeMailboxArguments(String invalid) {
        assertThrows(IllegalArgumentException.class, () -> Sortghost.Options.parse(
                new String[]{"status", "--host", "mail.test", "--username", "alice", "--mailbox", invalid}));
    }

    @Test
    void passwordFileRequiresOwnerOnlyRegularFile(@TempDir Path temp) throws IOException {
        Path file = Files.createFile(temp.resolve("secret"),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        Files.writeString(file, " synthetic pw \r\n");
        assertArrayEquals(" synthetic pw ".toCharArray(), Password.read(file));
        assertThrows(IOException.class, () -> Password.read(Files.createSymbolicLink(temp.resolve("link"), file)));
        assertThrows(IOException.class, () -> Password.read(temp));
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-r-----"));
        assertThrows(IOException.class, () -> Password.read(file));
    }

    @Test
    void recognizesOnlyOneBoundedPrintableAsciiLine(@TempDir Path temp) throws IOException {
        Path file = Files.createFile(temp.resolve("secret"),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        Files.writeString(file, "a".repeat(1024) + "\r\n");
        assertEquals(1024, Password.read(file).length);
        for (String contents : new String[]{"a".repeat(1025), "abc\nextra\n", "é\n", "\n", ""}) {
            Files.writeString(file, contents);
            assertThrows(IOException.class, () -> Password.read(file));
        }
    }
}
