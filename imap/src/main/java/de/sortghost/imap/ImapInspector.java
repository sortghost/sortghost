package de.sortghost.imap;

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;
import javax.net.ssl.SSLException;
import org.eclipse.angus.mail.iap.Argument;
import org.eclipse.angus.mail.iap.Protocol;
import org.eclipse.angus.mail.iap.ProtocolException;
import org.eclipse.angus.mail.iap.Response;

/** A single-operation IMAPS connection. No selected state or generic command API. */
public final class ImapInspector {
    private static final String QUOTED = "\"(?:[\\x20-\\x21\\x23-\\x5b\\x5d-\\x7e]|\\\\[\"\\\\])*+\"";
    private static final String ASTRING_ATOM = "[\\x21\\x23-\\x24\\x26-\\x27\\x2b-\\x5b\\x5d-\\x7a\\x7c-\\x7e]+";
    private static final String NAME = "(?:" + QUOTED + "|" + ASTRING_ATOM + ")";
    private static final String FLAG = "\\\\" + ASTRING_ATOM;
    private static final Pattern LIST = Pattern.compile(
            "\\* LIST (\\((?:" + FLAG + "(?: " + FLAG + ")*+)?\\)) (" + QUOTED + "|NIL) (" + NAME + ")",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern STATUS = Pattern.compile(
            "\\* STATUS (" + NAME + ") \\((MESSAGES|UNSEEN) ([0-9]{1,10}) (MESSAGES|UNSEEN) ([0-9]{1,10})\\)",
            Pattern.CASE_INSENSITIVE);
    private static final long MAX_COUNT = 0xffff_ffffL;
    private static final Pattern UNESCAPE = Pattern.compile("\\\\([\"\\\\])");

    public record Folder(String name, String delimiter, String flags) {}
    public record Counts(long messages, long unseen) {}

    public static final class Failure extends Exception {
        private Failure(String message) {
            super(message);
        }
    }

    private enum Operation { LIST, STATUS }

    public List<Folder> folders(String host, int port, String user, char[] password) throws Failure {
        var args = new Argument();
        args.writeString("");
        args.writeString("*");
        var folders = new ArrayList<Folder>();
        for (String reply : exchange(host, port, user, password, Operation.LIST, args)) {
            folders.add(parseFolder(reply));
        }
        return List.copyOf(folders);
    }

    public Counts status(String host, int port, String user, char[] password, String mailbox) throws Failure {
        if (!printable(mailbox)) {
            throw new Failure("Mailbox must be non-empty printable ASCII (use the listed wire name).");
        }
        var args = new Argument();
        args.writeString(mailbox);
        var items = new Argument();
        items.writeAtom("MESSAGES");
        items.writeAtom("UNSEEN");
        args.writeArgument(items);
        var replies = exchange(host, port, user, password, Operation.STATUS, args);
        if (replies.size() != 1) {
            throw malformed();
        }
        return parseCounts(replies.getFirst(), mailbox);
    }

    private static List<String> exchange(String host, int port, String user, char[] password,
                                         Operation operation, Argument args) throws Failure {
        if (!printable(user) || password.length == 0 || password.length > 1024) {
            throw invalidCredentials();
        }
        for (char c : password) {
            if (c < ' ' || c > '~') {
                throw invalidCredentials();
            }
        }

        try (var connection = new ImapsConnection(host, port)) {
            Protocol protocol = connection.protocol;
            Response greeting = protocol.readResponse();
            if (!greeting.isUnTagged() || !greeting.isOK()) {
                throw malformed(); // Includes unsolicited PREAUTH; require the requested login.
            }

            var capabilities = new HashSet<String>();
            for (String reply : command(protocol, "CAPABILITY", null, "CAPABILITY")) {
                capabilities.addAll(List.of(reply.toUpperCase(Locale.ROOT).split(" +")));
            }
            if (!capabilities.contains("IMAP4REV1") || capabilities.contains("LOGINDISABLED")) {
                throw new Failure("IMAP4rev1 password login is unavailable on this server.");
            }

            var credentials = new Argument();
            credentials.writeString(user);
            credentials.writeString(new String(password)); // Angus requires an immutable String.
            command(protocol, "LOGIN", credentials, null);
            var result = command(protocol, operation.name(), args, operation.name());
            protocol.command("LOGOUT", null); // BYE and immediate EOF are both fine at teardown.
            return result;
        } catch (ProtocolException e) {
            throw malformed();
        } catch (IOException e) {
            throw safeFailure(e);
        } catch (RuntimeException e) {
            // Never surface exception text (including malformed server data).
            throw malformed();
        }
    }

    private static List<String> command(Protocol protocol, String name, Argument args, String responseKey)
            throws Failure {
        var replies = protocol.command(name, args);
        if (replies.length == 0) {
            throw malformed();
        }
        Response completion = replies[replies.length - 1];
        if (!completion.isTagged() || !completion.isOK()) {
            throw safeFailure(completion.getException());
        }
        var result = new ArrayList<String>();
        if (responseKey != null) {
            for (Response response : replies) {
                if (response.isUnTagged() && !response.isOK() && !response.isNO() && !response.isBAD()
                        && responseKey.equalsIgnoreCase(response.readAtom())) {
                    result.add(response.toString());
                }
            }
        }
        return result;
    }

    private static Failure safeFailure(Exception exception) {
        if (exception instanceof SocketTimeoutException) {
            return new Failure("IMAP connection or operation timed out.");
        }
        if (exception instanceof SSLException) {
            return new Failure("IMAP TLS handshake or certificate verification failed.");
        }
        if (exception instanceof IOException) {
            return new Failure("IMAP connection or I/O failed.");
        }
        return new Failure("IMAP authentication or command failed.");
    }

    static Folder parseFolder(String reply) throws Failure {
        var match = LIST.matcher(reply);
        if (!match.matches()) {
            throw malformed();
        }
        String name = decode(match.group(3));
        String delimiterWire = match.group(2);
        boolean nil = delimiterWire.equalsIgnoreCase("NIL");
        String delimiter = nil ? "" : decode(delimiterWire);
        if (name.isEmpty() || (!nil && delimiter.length() != 1)) {
            throw malformed();
        }
        return new Folder(name, delimiter, match.group(1));
    }

    static Counts parseCounts(String reply, String mailbox) throws Failure {
        var match = STATUS.matcher(reply);
        if (!match.matches() || match.group(2).equalsIgnoreCase(match.group(4))) {
            throw malformed();
        }
        String name = decode(match.group(1));
        if (!mailbox.equals(name) && !(mailbox.equalsIgnoreCase("INBOX") && name.equalsIgnoreCase("INBOX"))) {
            throw malformed();
        }
        long first = Long.parseLong(match.group(3));
        long second = Long.parseLong(match.group(5));
        boolean messagesFirst = match.group(2).equalsIgnoreCase("MESSAGES");
        long messages = messagesFirst ? first : second;
        long unseen = messagesFirst ? second : first;
        if (unseen > messages || messages > MAX_COUNT) {
            throw malformed();
        }
        return new Counts(messages, unseen);
    }

    private static String decode(String wire) {
        return wire.charAt(0) == '"'
                ? UNESCAPE.matcher(wire.substring(1, wire.length() - 1)).replaceAll("$1")
                : wire;
    }

    public static boolean printable(String value) {
        return !value.isEmpty() && value.length() <= 1024 && value.chars().allMatch(c -> c >= ' ' && c <= '~');
    }

    private static Failure malformed() {
        return new Failure("Unsupported or malformed IMAP response.");
    }

    private static Failure invalidCredentials() {
        return new Failure("IMAP LOGIN requires non-empty printable ASCII credentials.");
    }
}
