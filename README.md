# Sortghost

Sortghost 0.0.1 is an unreleased Java proof of concept for inspecting IMAP mailboxes. It lists folders and reports total and unseen message counts. It never selects a mailbox, fetches messages, changes flags, or modifies mail. It does not provide sorting, AI, MCP, a web UI, or a database.

## Build and verify

Use a JDK 25 and the checked-in Maven Wrapper (on Linux, install `unzip` and `curl` or `wget`). The `imap` module contains read-only IMAP inspection; `cli` is the non-web Spring Boot 4 entry point. The CLI runs each inspection on a virtual thread.

```sh
./mvnw clean verify
java -jar cli/target/sortghost.jar --help
```

For Native Image, set `JAVA_HOME` and `PATH` to GraalVM Community Edition for Java 25, with `native-image` and the host C toolchain installed (on glibc Linux: GCC, libc and zlib development headers).

```sh
./mvnw -Pnative clean verify
cli/target/sortghost --help
```

`verify` runs unit tests and drives the packaged JAR against a loopback TLS fixture with generated certificates and synthetic mail. With `-Pnative`, the same integration cases also run against the native binary. They check the exact read-only command sequence, empty folder lists, and refusal of untrusted or mismatched TLS certificates and unsupported authentication states before credentials are sent.

On Linux AMD64, run `SORTGHOST_TEST_DOVECOT=1 ./mvnw -Pnative clean verify` to add a disposable Docker/Dovecot regression. It compares counts and persisted message flags before and after inspection, ignoring the session-local `\Recent` flag. It binds a random loopback port and removes the synthetic container and its anonymous volumes. Use a local Docker daemon. Never point tests at a real mailbox.

## Usage

```sh
java -jar cli/target/sortghost.jar folders --host imap.example.com --username you
java -jar cli/target/sortghost.jar status --host imap.example.com --username you
cli/target/sortghost status --host imap.example.com --username you --mailbox 'Work Archive'
```

Enter your password at the hidden terminal prompt. There is no password argument, environment variable, or fallback to echoed input. For unattended local runs, add `--password-file PATH`. Create the file with mode `0600` (or `0400`) in a trusted private directory whose path components cannot be replaced by other users. It must be a regular POSIX file, not a symlink, containing one non-empty line of at most 1,024 printable ASCII characters. A final LF or CRLF is optional. Do not commit or log the file. The CLI clears its own password array, but Angus requires a short-lived immutable password string; complete memory erasure is not guaranteed.

- Implicit TLS only, port 993 by default (`--port` overrides it). Certificate chain and hostname or IP are verified through JSSE. Use the default trusted roots or configure a trusted JSSE trust store; there is no verification bypass, plaintext, or STARTTLS mode.
- Requires IMAP4rev1 and password `LOGIN`. Usernames and mailbox names must be printable ASCII, up to 1,024 characters. OAuth, SASL, and IMAP4rev2-only servers are outside this milestone.
- Copy the mailbox name exactly as shown by `folders`, quoting it for your shell. Modified UTF-7 mailbox names are preserved in wire form, not translated to Unicode. Raw UTF-8 and IMAP literals are unsupported. `status` defaults to `INBOX` and returns only total and unseen counts. Treat CLI output as private mailbox metadata.
- TCP connect and idle reads are limited to 10 seconds. The socket session, including TLS and writes, is capped at 25 seconds after DNS resolution. Server data is limited to 16 KiB per line and 1 MiB per session. There are no retries. DNS resolution uses the host OS/JDK settings.

## Dependencies and release checks

- Spring Boot 4.0.10 and Spring Framework 7.0.11 (Apache-2.0) supply the non-web application context and AOT build. Runtime support libraries include Commons Logging, JSpecify, and Micrometer (Apache-2.0). No web starter or logging backend is bundled.
- Eclipse Angus Mail 2.0.5 is the IMAP/MIME provider; the inspection path uses its low-level command codec behind bounded JSSE I/O rather than opening a Jakarta Mail `Folder`. Review the upstream notices for Angus Mail and Jakarta Mail API (EPL-2.0 / GPL-2.0 with Classpath Exception, with BSD-3-Clause notices) and Angus Activation and Jakarta Activation API (BSD-3-Clause). JUnit Jupiter is test-only (EPL-2.0).
- `cli/target/sortghost.json` is the resolved runtime CycloneDX SBOM. CI scans it for high and critical advisories and scans source for secrets. An independent review remains a required PR gate. Before a release, run the manually dispatched CI matrix for native Linux AMD64 and ARM64 and verify the release candidates. The native job prints the tested artifact checksums; it does not upload or publish them. Native builds use the host's glibc; they are not static or cross-compiled. Local native verification to date is on Linux AMD64.

No application license is declared in this checkout; confirm the application license and third-party notices before distributing artifacts. No release or publication has been approved.
