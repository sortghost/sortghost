package de.sortghost.cli;

import jakarta.mail.Flags;
import jakarta.mail.Folder;
import jakarta.mail.Message;
import jakarta.mail.Session;
import jakarta.mail.Store;
import jakarta.mail.internet.MimeMessage;
import java.io.IOException;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.KeyStore;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Properties;
import java.util.UUID;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;

/** Only this opt-in test fixture writes to an isolated, synthetic Dovecot mailbox. */
final class DovecotMailbox implements AutoCloseable {
    private static final String IMAGE =
            "dovecot/dovecot@sha256:547d28f9a893c93a1d2f6dc164880cd7bfa74009106dfa46b36a6a2ee636d921";
    private static final String FOLDER = "Review Folder";
    private static final String CONFIG = """
            protocols = imap
            listen = *
            ssl = required
            ssl_cert = </review-cert.pem
            ssl_key = </review-key.pem
            mail_location = maildir:~/Maildir
            passdb {
              driver = passwd-file
              args = /review-passwd
            }
            userdb {
              driver = static
              args = uid=1000 gid=1000 home=/srv/mail/%u
            }
            service imap-login {
              inet_listener imap {
                port = 0
              }
              inet_listener imaps {
                port = 993
                ssl = yes
              }
            }
            """;
    private final Path dir;
    private final String container = "sortghost-it-" + UUID.randomUUID();
    private final Session session;
    final int port;

    DovecotMailbox(Path dir, KeyStore keys, Path trust) throws Exception {
        this.dir = dir;
        var cert = Files.writeString(dir.resolve("cert.pem"),
                pem("CERTIFICATE", keys.getCertificate("loopback").getEncoded()));
        var key = Files.createFile(dir.resolve("key.pem"),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        Files.writeString(key, pem("PRIVATE KEY", keys.getKey("loopback", ArtifactIT.STORE_PASSWORD).getEncoded()));
        var passwd = Files.writeString(dir.resolve("passwd"),
                ArtifactIT.LOGIN + ":{PLAIN}" + ArtifactIT.PASSWORD + "\n");
        var config = Files.writeString(dir.resolve("dovecot.conf"), CONFIG);

        var ctx = SSLContext.getInstance("TLS");
        var trustManager = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        trustManager.init(KeyStore.getInstance(trust.toFile(), ArtifactIT.STORE_PASSWORD));
        ctx.init(null, trustManager.getTrustManagers(), null);
        var properties = new Properties();
        properties.put("mail.imaps.ssl.socketFactory", ctx.getSocketFactory());
        properties.setProperty("mail.imaps.socketFactory.fallback", "false");
        properties.setProperty("mail.imaps.ssl.checkserveridentity", "true");
        properties.setProperty("mail.imaps.connectiontimeout", "5000");
        properties.setProperty("mail.imaps.timeout", "5000");
        session = Session.getInstance(properties);

        try {
            docker("run", "--rm", "--detach", "--name", container, "--publish", "127.0.0.1::993",
                    "--mount", mount(config, "/review.conf"), "--mount", mount(cert, "/review-cert.pem"),
                    "--mount", mount(key, "/review-key.pem"), "--mount", mount(passwd, "/review-passwd"),
                    IMAGE, "/usr/sbin/dovecot", "-F", "-c", "/review.conf");
            String binding = docker("port", container, "993/tcp").strip();
            port = Integer.parseInt(binding.substring(binding.lastIndexOf(':') + 1));
            awaitListener();
        } catch (Exception e) {
            try {
                close();
            } catch (Exception cleanup) {
                e.addSuppressed(cleanup);
            }
            throw e;
        }
    }

    void seed() throws Exception {
        try (var store = connect()) {
            var folder = store.getFolder(FOLDER);
            if (!folder.create(Folder.HOLDS_MESSAGES)) {
                throw new IOException("Fixture could not create test mailbox");
            }
            folder.appendMessages(new Message[]{message(true), message(false)});
        }
    }

    List<Flags> flags() throws Exception {
        try (var store = connect()) {
            var folder = store.getFolder(FOLDER);
            folder.open(Folder.READ_ONLY);
            try {
                List<Flags> flags = new ArrayList<>();
                for (var message : folder.getMessages()) {
                    var snapshot = message.getFlags();
                    snapshot.remove(Flags.Flag.RECENT); // Session-local, not a persisted flag.
                    flags.add(snapshot);
                }
                return flags;
            } finally {
                folder.close(false);
            }
        }
    }

    private MimeMessage message(boolean seen) throws Exception {
        var message = new MimeMessage(session);
        message.setSubject(seen ? "Seen" : "Unseen");
        message.setText("Synthetic message");
        message.setFlag(seen ? Flags.Flag.SEEN : Flags.Flag.FLAGGED, true);
        message.saveChanges();
        return message;
    }

    private Store connect() throws Exception {
        var store = session.getStore("imaps");
        store.connect("localhost", port, ArtifactIT.LOGIN, ArtifactIT.PASSWORD);
        return store;
    }

    private void awaitListener() throws Exception {
        for (int attempt = 0; attempt < 50; attempt++) {
            try (var ignored = new Socket("127.0.0.1", port)) {
                return;
            } catch (IOException e) {
                Thread.sleep(100);
            }
        }
        throw new IOException("Fixture Dovecot did not listen");
    }

    private static String mount(Path file, String target) {
        return "type=bind,src=" + file + ",dst=" + target + ",readonly";
    }

    private static String pem(String type, byte[] data) {
        return "-----BEGIN " + type + "-----\n"
                + Base64.getMimeEncoder(64, new byte[]{'\n'}).encodeToString(data)
                + "\n-----END " + type + "-----\n";
    }

    private String docker(String... args) throws Exception {
        var command = new ArrayList<>(List.of("docker"));
        command.addAll(List.of(args));
        var result = ArtifactIT.execute(command, dir);
        if (result.exit() != 0) {
            throw new IOException("Synthetic Docker fixture failed: " + result.err());
        }
        return result.out();
    }

    @Override
    public void close() throws Exception {
        docker("rm", "-f", "-v", container);
    }
}
