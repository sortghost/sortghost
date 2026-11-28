package de.sortghost.cli;

import static org.junit.jupiter.api.Assertions.*;

import jakarta.mail.Flags;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.InetSocketAddress;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.KeyStore;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/** Exercises the packaged entry point, not classes running inside Maven. */
class ArtifactIT {
    static final String LOGIN = "fixture-user";
    static final String PASSWORD = "synthetic \"pw\"\\";
    static final String MAILBOX = "Review \"Folder\"\\ &AMk-l&AOk-ments";
    static final String QUOTED_MAILBOX = "\"Review \\\"Folder\\\"\\\\ &AMk-l&AOk-ments\"";
    static final String PRIVATE_REPLY = "private-server-marker";
    static final List<String> CAPABILITY_LOGIN =
            List.of("CAPABILITY", "LOGIN fixture-user \"synthetic \\\"pw\\\"\\\\\"");
    @TempDir static Path generated;
    @TempDir Path tmp;
    static Path trustStore;
    static KeyStore keys;
    static SSLContext serverContext;
    static final char[] STORE_PASSWORD = "changeit".toCharArray();

    enum Runtime {
        JVM, NATIVE;

        List<String> command(Path trust) {
            Path target = Path.of(System.getProperty("artifact.dir"));
            var command = new ArrayList<String>();
            command.add(this == JVM ? Path.of(System.getProperty("java.home"), "bin", "java").toString()
                    : target.resolve("sortghost").toString());
            if (trust != null) {
                command.add("-Djavax.net.ssl.trustStore=" + trust);
                command.add("-Djavax.net.ssl.trustStorePassword=changeit"); // disposable fixture only
            }
            if (this == JVM) {
                command.add("-jar");
                command.add(target.resolve("sortghost.jar").toString());
            }
            return command;
        }
    }

    static Stream<Runtime> runtimes() {
        return Boolean.getBoolean("test.native") ? Stream.of(Runtime.JVM, Runtime.NATIVE) : Stream.of(Runtime.JVM);
    }

    @BeforeAll
    static void createLocalCertificate() throws Exception {
        Path serverStore = generated.resolve("server.p12");
        var keytool = Path.of(System.getProperty("java.home"), "bin", "keytool").toString();
        Result result = execute(List.of(keytool, "-genkeypair", "-alias", "loopback", "-keyalg", "RSA",
                "-dname", "CN=localhost", "-ext", "SAN=dns:localhost", "-validity", "1",
                "-storetype", "PKCS12", "-storepass", "changeit", "-keystore", serverStore.toString()), generated);
        assertEquals(0, result.exit(), () -> result.err());

        keys = KeyStore.getInstance(serverStore.toFile(), STORE_PASSWORD);
        var keyManager = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keyManager.init(keys, STORE_PASSWORD);
        serverContext = SSLContext.getInstance("TLS");
        serverContext.init(keyManager.getKeyManagers(), null, null);

        var trust = KeyStore.getInstance("PKCS12");
        trust.load(null, null);
        trust.setCertificateEntry("loopback", keys.getCertificate("loopback"));
        trustStore = generated.resolve("trust.p12");
        try (var out = Files.newOutputStream(trustStore)) {
            trust.store(out, STORE_PASSWORD);
        }
    }

    @ParameterizedTest
    @MethodSource("runtimes")
    void listsAndChecksStatusWithoutSelectingOrChangingFlags(Runtime runtime) throws Exception {
        var flags = Map.of(1, Set.of("\\Seen"), 2, Set.<String>of());
        var password = passwordFile(tmp);
        try (var mailbox = new MailboxServer(flags, null)) {
            Result list = inspect(runtime, "localhost", mailbox.port(), trustStore, password, tmp, "folders");
            assertEquals(new Result(0, MAILBOX + "\t/\t(\\HasNoChildren)\n", ""), list);
            assertEquals(expected("LIST \"\" \"*\"", "LOGOUT"), mailbox.session());

            Result status = inspect(runtime, "localhost", mailbox.port(), trustStore, password, tmp,
                    "status", "--mailbox", MAILBOX);
            assertEquals(new Result(0, MAILBOX + ": 2 messages, 1 unseen\n", ""), status);
            assertEquals(expected("STATUS " + QUOTED_MAILBOX + " (MESSAGES UNSEEN)", "LOGOUT"), mailbox.session());
            assertEquals(Map.of(1, Set.of("\\Seen"), 2, Set.of()), mailbox.flags);
        }
    }

    @ParameterizedTest
    @MethodSource("runtimes")
    void rejectsUntrustedAndMismatchedCertificatesBeforeLogin(Runtime runtime) throws Exception {
        var password = passwordFile(tmp);
        try (var mailbox = new MailboxServer(Map.of(), null)) {
            for (boolean trusted : List.of(false, true)) {
                var result = inspect(runtime, trusted ? "127.0.0.1" : "localhost", mailbox.port(),
                        trusted ? trustStore : null, password, tmp, "folders");
                assertEquals(1, result.exit());
                assertEquals("", result.out());
                assertTrue(result.err().contains("TLS handshake or certificate verification failed"), result::err);
                assertEquals(List.of(), mailbox.session());
            }
        }
    }

    @ParameterizedTest
    @MethodSource("runtimes")
    void rejectsMalformedStatusAndSanitizesServerErrors(Runtime runtime) throws Exception {
        var password = passwordFile(tmp);
        for (String reply : List.of("* STATUS INBOX (MESSAGES 0 UNSEEN 1)", "NO " + PRIVATE_REPLY)) {
            try (var mailbox = new MailboxServer(Map.of(), reply)) {
                Result result = inspect(runtime, "localhost", mailbox.port(), trustStore, password, tmp, "status");
                assertEquals(1, result.exit());
                assertEquals("", result.out());
                assertTrue(result.err().startsWith("sortghost:"));
                assertFalse(result.err().contains(PRIVATE_REPLY));
                assertFalse(result.err().contains("synthetic"));
                assertEquals(reply.startsWith("NO")
                        ? expected("STATUS INBOX (MESSAGES UNSEEN)")
                        : expected("STATUS INBOX (MESSAGES UNSEEN)", "LOGOUT"), mailbox.session());
            }
        }
    }

    @ParameterizedTest
    @MethodSource("runtimes")
    void doesNotInspectAfterRejectedOrInvalidLogin(Runtime runtime) throws Exception {
        var password = passwordFile(tmp);
        for (String completion : List.of("NO " + PRIVATE_REPLY, "UNRECOGNIZED " + PRIVATE_REPLY)) {
            try (var mailbox = new MailboxServer(Map.of(), null, completion)) {
                var result = inspect(runtime, "localhost", mailbox.port(), trustStore, password, tmp, "folders");
                assertEquals(new Result(1, "", "sortghost: IMAP authentication or command failed.\n"), result);
                assertEquals(CAPABILITY_LOGIN, mailbox.session()); // server also observed EOF
            }
        }
    }

    @ParameterizedTest
    @MethodSource("runtimes")
    void refusesUnexpectedAuthenticationStatesBeforeSendingCredentials(Runtime runtime) throws Exception {
        var password = passwordFile(tmp);
        try (var mailbox = new MailboxServer(Map.of(), null, null, Greeting.PREAUTH)) {
            var result = inspect(runtime, "localhost", mailbox.port(), trustStore, password, tmp, "folders");
            assertEquals(new Result(1, "", "sortghost: Unsupported or malformed IMAP response.\n"), result);
            assertEquals(List.of(), mailbox.session());
        }
        try (var mailbox = new MailboxServer(Map.of(), null, null, Greeting.LOGIN_DISABLED)) {
            var result = inspect(runtime, "localhost", mailbox.port(), trustStore, password, tmp, "folders");
            assertEquals(new Result(1, "", "sortghost: IMAP4rev1 password login is unavailable on this server.\n"),
                    result);
            assertEquals(List.of("CAPABILITY"), mailbox.session());
        }
    }

    @ParameterizedTest
    @MethodSource("runtimes")
    void acceptsAnEmptyFolderList(Runtime runtime) throws Exception {
        var password = passwordFile(tmp);
        try (var mailbox = new MailboxServer(Map.of(), null)) {
            assertEquals(new Result(0, "", ""),
                    inspect(runtime, "localhost", mailbox.port(), trustStore, password, tmp, "folders"));
            assertEquals(expected("LIST \"\" \"*\"", "LOGOUT"), mailbox.session());
        }
    }

    @ParameterizedTest
    @MethodSource("runtimes")
    void helpAndHeadlessInputNeverEchoPassword(Runtime runtime) throws Exception {
        var command = runtime.command(null);
        command.add("--help");
        var help = execute(command, tmp);
        assertEquals(0, help.exit());
        assertTrue(help.out().startsWith("Usage: sortghost"));
        var missingTerminal = inspect(runtime, "localhost", 993, null, null, tmp, "folders");
        assertEquals(1, missingTerminal.exit());
        assertTrue(missingTerminal.err().contains("Cannot read a hidden password"), missingTerminal::err);
        assertEquals("", missingTerminal.out());

        command = runtime.command(null);
        command.addAll(List.of("folders", "--host", "localhost", "--username", LOGIN, "--password", PASSWORD));
        var result = execute(command, tmp);
        assertEquals(new Result(2, "", "sortghost: Invalid arguments. See --help.\n"), result);
    }

    @ParameterizedTest
    @MethodSource("runtimes")
    @EnabledIfEnvironmentVariable(named = "SORTGHOST_TEST_DOVECOT", matches = "1")
    void leavesDisposableDovecotMailboxUnchanged(Runtime runtime) throws Exception {
        var password = passwordFile(tmp);
        try (var mailbox = new DovecotMailbox(tmp, keys, trustStore)) {
            mailbox.seed();
            var before = mailbox.flags();
            assertEquals(List.of(new Flags(Flags.Flag.SEEN), new Flags(Flags.Flag.FLAGGED)), before);
            var list = inspect(runtime, "localhost", mailbox.port, trustStore, password, tmp, "folders");
            assertEquals(0, list.exit(), list::err);
            assertTrue(list.out().contains("Review Folder\t.\t"), list::out);
            var status = inspect(runtime, "localhost", mailbox.port, trustStore, password, tmp,
                    "status", "--mailbox", "Review Folder");
            assertEquals(new Result(0, "Review Folder: 2 messages, 1 unseen\n", ""), status);
            assertEquals(before, mailbox.flags());
        }
    }

    private static List<String> expected(String... tail) {
        var commands = new ArrayList<>(CAPABILITY_LOGIN);
        commands.addAll(List.of(tail));
        return commands;
    }

    static Path passwordFile(Path dir) throws IOException {
        Path file = Files.createFile(dir.resolve("password"),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        Files.writeString(file, PASSWORD + "\n");
        return file;
    }

    static Result inspect(Runtime runtime, String host, int port, Path trust, Path password, Path dir,
                          String... operation) throws Exception {
        var command = runtime.command(trust);
        command.add(operation[0]);
        command.addAll(List.of("--host", host, "--port", Integer.toString(port), "--username", LOGIN));
        if (password != null) {
            command.addAll(List.of("--password-file", password.toString()));
        }
        command.addAll(List.of(operation).subList(1, operation.length));
        return execute(command, dir);
    }

    record Result(int exit, String out, String err) {}

    static Result execute(List<String> command, Path dir) throws Exception {
        Path stdout = Files.createTempFile(dir, "stdout-", ".log");
        Path stderr = Files.createTempFile(dir, "stderr-", ".log");
        try {
            var process = new ProcessBuilder(command).directory(dir.toFile())
                    .redirectOutput(stdout.toFile()).redirectError(stderr.toFile()).start();
            try {
                process.getOutputStream().close();
                assertTrue(process.waitFor(45, TimeUnit.SECONDS), "fixture subprocess timed out");
                return new Result(process.exitValue(), Files.readString(stdout), Files.readString(stderr));
            } finally {
                if (process.isAlive()) {
                    process.destroyForcibly();
                    process.waitFor(5, TimeUnit.SECONDS);
                }
            }
        } finally {
            Files.deleteIfExists(stdout);
            Files.deleteIfExists(stderr);
        }
    }

    private enum Greeting { OK, PREAUTH, LOGIN_DISABLED }

    /** Test server allows only the four setup/teardown/inspection commands in the exact traces above. */
    private static final class MailboxServer implements AutoCloseable {
        final Map<Integer, Set<String>> flags;
        private final String statusOverride;
        private final String loginOverride;
        private final Greeting greeting;
        private final SSLServerSocket listener;
        private FutureTask<List<String>> next;

        MailboxServer(Map<Integer, Set<String>> flags, String statusOverride) throws IOException {
            this(flags, statusOverride, null);
        }

        MailboxServer(Map<Integer, Set<String>> flags, String statusOverride, String loginOverride) throws IOException {
            this(flags, statusOverride, loginOverride, Greeting.OK);
        }

        MailboxServer(Map<Integer, Set<String>> flags, String statusOverride, String loginOverride,
                      Greeting greeting) throws IOException {
            this.flags = flags;
            this.statusOverride = statusOverride;
            this.loginOverride = loginOverride;
            this.greeting = greeting;
            listener = (SSLServerSocket) serverContext.getServerSocketFactory().createServerSocket();
            listener.bind(new InetSocketAddress("127.0.0.1", 0));
            listener.setSoTimeout(25_000);
            accept();
        }

        int port() {
            return listener.getLocalPort();
        }

        List<String> session() throws Exception {
            var commands = next.get(25, TimeUnit.SECONDS);
            accept();
            return commands;
        }

        private void accept() {
            next = new FutureTask<>(this::serve);
            Thread.startVirtualThread(next);
        }

        private List<String> serve() throws IOException {
            try (var socket = (SSLSocket) listener.accept()) {
                socket.setSoTimeout(15_000);
                try {
                    socket.startHandshake();
                } catch (SSLException | SocketException e) {
                    return List.of(); // certificate rejection before any IMAP exchange
                }
                var in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
                var out = new BufferedWriter(new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.US_ASCII));
                var trace = new ArrayList<String>();
                send(out, (greeting == Greeting.PREAUTH ? "* PREAUTH" : "* OK") + " disposable test server");
                for (String line; (line = in.readLine()) != null;) {
                    int split = line.indexOf(' ');
                    String tag = line.substring(0, split);
                    String command = line.substring(split + 1);
                    trace.add(command);
                    switch (command) {
                        case "CAPABILITY" -> send(out, "* CAPABILITY IMAP4rev1"
                                + (greeting == Greeting.LOGIN_DISABLED ? " LOGINDISABLED" : ""));
                        case "LIST \"\" \"*\"" -> {
                            if (!flags.isEmpty()) {
                                send(out, "* LIST (\\HasNoChildren) \"/\" " + QUOTED_MAILBOX);
                            }
                        }
                        case "LOGIN fixture-user \"synthetic \\\"pw\\\"\\\\\"" -> {
                            if (loginOverride != null) {
                                send(out, tag + " " + loginOverride);
                                continue;
                            }
                        }
                        case "LOGOUT" -> {
                            send(out, "* BYE");
                            send(out, tag + " OK logout");
                            return trace;
                        }
                        default -> {
                            if (command.equals("STATUS " + QUOTED_MAILBOX + " (MESSAGES UNSEEN)")
                                    || command.equals("STATUS INBOX (MESSAGES UNSEEN)")) {
                                if (statusOverride != null && statusOverride.startsWith("NO ")) {
                                    send(out, tag + " " + statusOverride);
                                    continue;
                                }
                                long unseen = flags.values().stream().filter(x -> !x.contains("\\Seen")).count();
                                send(out, statusOverride != null ? statusOverride
                                        : "* STATUS " + QUOTED_MAILBOX + " (UNSEEN " + unseen
                                                + " MESSAGES " + flags.size() + ")");
                            } else {
                                send(out, tag + " BAD " + PRIVATE_REPLY);
                                continue;
                            }
                        }
                    }
                    send(out, tag + " OK completed");
                }
                return trace;
            }
        }

        private static void send(BufferedWriter writer, String line) throws IOException {
            writer.write(line + "\r\n");
            writer.flush();
        }

        @Override
        public void close() throws IOException {
            listener.close();
            next.cancel(true);
        }
    }
}
