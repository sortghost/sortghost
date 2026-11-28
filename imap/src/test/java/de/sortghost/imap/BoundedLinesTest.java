package de.sortghost.imap;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import org.junit.jupiter.api.Test;

class BoundedLinesTest {
    @Test
    void readsCompleteLinesThenEof() throws IOException {
        try (var stream = lines("* OK\r\n* LIST () NIL Inbox}\r\n")) {
            assertEquals("* OK\r\n* LIST () NIL Inbox}\r\n", new String(stream.readAllBytes(), US_ASCII));
        }
    }

    @Test
    void rejectsUnterminatedOversizedAndLiteralLinesBeforeTheyReachAngus() {
        for (String invalid : new String[]{"* OK\n", "* OK", "* LIST () NIL {2147483640}\r\n",
                "x".repeat(ImapsConnection.BoundedLines.MAX_LINE) + "\r\n"}) {
            try (var stream = lines(invalid)) {
                assertThrows(IOException.class, stream::read);
            } catch (IOException e) {
                fail(e);
            }
        }
    }

    @Test
    void limitsTotalResponsesAcrossLines() throws IOException {
        String line = "x".repeat(1022) + "\r\n";
        String boundary = line.repeat(ImapsConnection.BoundedLines.MAX_SESSION / line.length());
        try (var stream = lines(boundary + line)) {
            assertEquals(boundary.length(), stream.readNBytes(boundary.length()).length);
            assertThrows(IOException.class, stream::read);
        }
    }

    private static ImapsConnection.BoundedLines lines(String source) {
        return new ImapsConnection.BoundedLines(new ByteArrayInputStream(source.getBytes(US_ASCII)));
    }
}
