package de.sortghost.cli;

import de.sortghost.imap.ImapInspector;
import java.io.IOError;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import org.springframework.boot.Banner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
public class Sortghost {
    private static final String USAGE = """
            Usage: sortghost (folders|status) --host HOST --username USER [--port PORT]
                             [--password-file PATH] [--mailbox NAME (status only)]
            Defaults: IMAPS port 993, status mailbox INBOX. Without a file, use a terminal.
            """;

    public static void main(String[] args) {
        var application = new SpringApplication(Sortghost.class);
        application.setWebApplicationType(WebApplicationType.NONE);
        application.setBannerMode(Banner.Mode.OFF);
        application.setLogStartupInfo(false);
        application.setAddCommandLineProperties(false);
        int code;
        try (var context = application.run()) {
            code = run(args, context.getBean(ImapInspector.class));
        }
        if (code != 0) {
            System.exit(code);
        }
    }

    @Bean
    ImapInspector inspector() {
        return new ImapInspector();
    }

    private static int run(String[] args, ImapInspector inspector) {
        if (args.length == 1 && ("--help".equals(args[0]) || "-h".equals(args[0]))) {
            System.out.print(USAGE);
            return 0;
        }

        Options options;
        try {
            options = Options.parse(args);
        } catch (IllegalArgumentException e) {
            return fail("Invalid arguments. See --help.", 2);
        }

        char[] password;
        try {
            password = Password.read(options.passwordFile());
        } catch (IOException | IOError | SecurityException | UnsupportedOperationException e) {
            return fail("Cannot read a hidden password. Use a terminal or a protected password file.", 1);
        }
        try {
            return onVirtualThread(() -> {
                if (options.folders()) {
                    for (var folder : inspector.folders(options.host(), options.port(), options.user(), password)) {
                        System.out.printf("%s\t%s\t%s%n", folder.name(), folder.delimiter(), folder.flags());
                    }
                } else {
                    var counts = inspector.status(options.host(), options.port(), options.user(), password,
                            options.mailbox());
                    System.out.printf("%s: %d messages, %d unseen%n",
                            options.mailbox(), counts.messages(), counts.unseen());
                }
                return 0;
            });
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return fail("Cancelled.", 130);
        } catch (ExecutionException e) {
            return fail(e.getCause() instanceof ImapInspector.Failure failure
                    ? failure.getMessage() : "IMAP inspection failed.", 1);
        } finally {
            Arrays.fill(password, '\0');
        }
    }

    static <T> T onVirtualThread(Callable<T> work) throws InterruptedException, ExecutionException {
        var task = new FutureTask<>(work);
        Thread.startVirtualThread(task);
        try {
            return task.get();
        } catch (InterruptedException e) {
            task.cancel(true);
            throw e;
        }
    }

    private static int fail(String message, int code) {
        System.err.println("sortghost: " + message);
        return code;
    }

    record Options(boolean folders, String host, int port, String user, String mailbox, Path passwordFile) {
        private static final Set<String> FLAGS =
                Set.of("--host", "--port", "--username", "--mailbox", "--password-file");

        static Options parse(String[] args) {
            if (args.length == 0 || args.length % 2 != 1
                    || !(args[0].equals("folders") || args[0].equals("status"))) {
                throw new IllegalArgumentException();
            }
            boolean folders = args[0].equals("folders");
            var values = new HashMap<String, String>();
            for (int i = 1; i < args.length; i += 2) {
                if (!FLAGS.contains(args[i]) || values.putIfAbsent(args[i], args[i + 1]) != null) {
                    throw new IllegalArgumentException();
                }
            }
            String host = values.getOrDefault("--host", "");
            String user = values.getOrDefault("--username", "");
            String mailbox = values.getOrDefault("--mailbox", "INBOX");
            String portText = values.getOrDefault("--port", "993");
            int port = portText.matches("[0-9]{1,5}") ? Integer.parseInt(portText) : 0;
            if (!host.matches("[a-zA-Z0-9.:-]{1,253}") || port < 1 || port > 65535
                    || !ImapInspector.printable(user) || !ImapInspector.printable(mailbox)
                    || (folders && values.containsKey("--mailbox"))) {
                throw new IllegalArgumentException();
            }
            String file = values.get("--password-file");
            return new Options(folders, host, port, user, mailbox, file == null ? null : Path.of(file));
        }
    }
}
