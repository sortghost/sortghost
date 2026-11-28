package de.sortghost.imap;

import java.io.BufferedInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Objects;
import java.util.Properties;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Pattern;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import org.eclipse.angus.mail.iap.Protocol;

/** Owns verified TLS and bounds input before the Angus response parser can buffer it. */
final class ImapsConnection implements AutoCloseable {
    private static final int SOCKET_TIMEOUT_MS = 10_000;
    private static final Duration SESSION_TIMEOUT = Duration.ofSeconds(25);
    private static final Logger ANGUS_LOG = Logger.getLogger(Protocol.class.getPackageName());
    private static final Logger ANGUS_TRACE = Logger.getLogger(ANGUS_LOG.getName() + ".protocol");
    private final Socket transport;
    private final SSLSocket tls;
    private final Thread timeout;
    final Protocol protocol;

    ImapsConnection(String host, int port) throws IOException {
        // DNS resolution is governed by the host OS/JDK, not Socket.connect's timeout.
        var address = new InetSocketAddress(host, port);
        transport = new Socket(Proxy.NO_PROXY);
        timeout = Thread.startVirtualThread(() -> {
            try {
                Thread.sleep(SESSION_TIMEOUT);
                transport.close(); // Also interrupts blocked TLS reads/writes.
            } catch (IOException | InterruptedException ignored) {
                // The connection owner closes it when it finishes.
            }
        });

        SSLSocket socket = null;
        try {
            transport.connect(address, SOCKET_TIMEOUT_MS);
            var factory = (SSLSocketFactory) SSLSocketFactory.getDefault();
            socket = (SSLSocket) factory.createSocket(transport, host, port, true);
            socket.setSoTimeout(SOCKET_TIMEOUT_MS);
            var parameters = socket.getSSLParameters();
            parameters.setEndpointIdentificationAlgorithm("HTTPS"); // JSSE DNS/IP identity check.
            socket.setSSLParameters(parameters);
            socket.startHandshake();

            ANGUS_LOG.setLevel(Level.OFF);
            ANGUS_TRACE.setLevel(Level.OFF);
            protocol = new Protocol(new BoundedLines(socket.getInputStream()),
                    new PrintStream(socket.getOutputStream(), false, StandardCharsets.US_ASCII),
                    new Properties(), false);
            tls = socket;
        } catch (IOException | RuntimeException e) {
            closeQuietly(socket);
            closeQuietly(transport);
            timeout.interrupt();
            throw e;
        }
    }

    @Override
    public void close() {
        closeQuietly(tls);
        closeQuietly(transport);
        timeout.interrupt();
    }

    private static void closeQuietly(Socket socket) {
        if (socket != null) {
            try {
                socket.close();
            } catch (IOException ignored) {
                // Teardown must not hide the inspection's result or error.
            }
        }
    }

    static final class BoundedLines extends InputStream {
        static final int MAX_LINE = 16 * 1024;
        static final int MAX_SESSION = 1024 * 1024;
        private static final Pattern LITERAL = Pattern.compile("\\{[-+]?[0-9]+\\+?\\}\\z");
        private final BufferedInputStream in;
        private final byte[] line = new byte[MAX_LINE];
        private int next, length, received;

        BoundedLines(InputStream in) {
            this.in = new BufferedInputStream(in);
        }

        @Override
        public int read() throws IOException {
            return availableLine() ? line[next++] & 0xff : -1;
        }

        @Override
        public int read(byte[] bytes, int offset, int count) throws IOException {
            Objects.checkFromIndexSize(offset, count, bytes.length);
            if (count == 0) {
                return 0;
            }
            if (!availableLine()) {
                return -1;
            }
            int copied = Math.min(count, length - next);
            System.arraycopy(line, next, bytes, offset, copied);
            next += copied;
            return copied;
        }

        private boolean availableLine() throws IOException {
            if (next < length) {
                return true;
            }
            next = length = 0;
            try {
                return fillLine();
            } catch (IOException e) {
                length = 0;
                throw e;
            }
        }

        private boolean fillLine() throws IOException {
            for (int b; (b = in.read()) != -1;) {
                if (++received > MAX_SESSION || length == MAX_LINE) {
                    throw new IOException("IMAP response exceeds inspection limits.");
                }
                line[length++] = (byte) b;
                if (b == '\n') {
                    if (length < 2 || line[length - 2] != '\r') {
                        throw new IOException("IMAP lines require CRLF.");
                    }
                    // Reject before exposing CRLF to Angus: it allocates based on literal sizes.
                    if (length >= 5 && line[length - 3] == '}'
                            && LITERAL.matcher(new String(line, 0, length - 2, StandardCharsets.ISO_8859_1)).find()) {
                        throw new IOException("IMAP literal replies are unsupported.");
                    }
                    return true;
                }
            }
            if (length != 0) {
                throw new EOFException();
            }
            return false;
        }
    }
}
