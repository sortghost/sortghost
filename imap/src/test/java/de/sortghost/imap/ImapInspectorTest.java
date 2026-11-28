package de.sortghost.imap;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ImapInspectorTest {
    @Test
    void parsesQuotedNamesHierarchyAndModifiedUtf7() throws Exception {
        assertEquals(new ImapInspector.Folder("Work \"2026\"\\Mail", "\\", "(\\HasNoChildren)"),
                ImapInspector.parseFolder("* LIST (\\HasNoChildren) \"\\\\\" \"Work \\\"2026\\\"\\\\Mail\""));
        assertEquals(new ImapInspector.Folder("Archive", "", "()"),
                ImapInspector.parseFolder("* list () NIL Archive"));
        assertEquals(new ImapInspector.Folder("&AMk-l&AOk-ments", "/", "()"),
                ImapInspector.parseFolder("* LIST () \"/\" \"&AMk-l&AOk-ments\""));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "() \"/\" {9}", "() \"/\" {5}\r\nINBOX", "() NILx Inbox", "() \"/\" \"a\u001bb\"",
            "() \"/\" \"é\"", "() \"/\" \"\"", "() \"ab\" Archive", "() \"/\" \"bad\\q\"",
            "() \"/\" \"a\" trailing"
    })
    void rejectsMalformedOrUnsupportedList(String body) {
        assertThrows(ImapInspector.Failure.class, () -> ImapInspector.parseFolder("* LIST " + body));
    }

    @Test
    void parsesCountsInEitherOrderAndChecksInboxCaseInsensitively() throws Exception {
        assertEquals(new ImapInspector.Counts(8, 3),
                ImapInspector.parseCounts("* STATUS \"Work \\\"2026\\\"\\\\ A\" (unseen 3 messages 8)",
                        "Work \"2026\"\\ A"));
        assertEquals(new ImapInspector.Counts(4294967295L, 0),
                ImapInspector.parseCounts("* STATUS inbox (MESSAGES 4294967295 UNSEEN 0)", "INBOX"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "INBOX (MESSAGES 8)", "INBOX (MESSAGES 8 UNSEEN 9)", "INBOX (MESSAGES 1 MESSAGES 1)",
            "INBOX (MESSAGES 8 UNSEEN 1 UNSEEN 2)", "\"INBOX UNSEEN 3\" (MESSAGES 8)",
            "Other (MESSAGES 8 UNSEEN 3)", "INBOX (MESSAGES -1 UNSEEN 0)",
            "INBOX (MESSAGES 4294967296 UNSEEN 0)", "INBOX (MESSAGES 0 UNSEEN 0) extra"
    })
    void rejectsMalformedOrMismatchedStatus(String body) {
        assertThrows(ImapInspector.Failure.class, () -> ImapInspector.parseCounts("* STATUS " + body, "INBOX"));
    }
}
