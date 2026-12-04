package edu.course.chat;

import java.io.BufferedInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;

/** Wire rules shared by both endpoints. */
final class Protocol {
    static final int MAX_LINE_BYTES = 4096;
    static final int MAX_MESSAGE_POINTS = 500;
    static final String DEFAULT_HOST = "127.0.0.1";
    static final int DEFAULT_PORT = 5050;
    static final String LOBBY = "lobby";

    private static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z0-9_-]{1,24}");

    private Protocol() {}

    static boolean validIdentifier(String value) {
        return IDENTIFIER.matcher(value).matches();
    }

    static boolean validMessage(String value) {
        return !value.isBlank()
                && value.codePointCount(0, value.length()) <= MAX_MESSAGE_POINTS
                && value.codePoints().noneMatch(Character::isISOControl);
    }

    static int parsePort(String value, boolean allowEphemeralPort) {
        int port = Integer.parseInt(value);
        int minimum = allowEphemeralPort ? 0 : 1;
        if (port < minimum || port > 65535) {
            throw new IllegalArgumentException("Port must be in " + minimum + "..65535");
        }
        return port;
    }

    static void writeLine(OutputStream out, String line) throws IOException {
        out.write((line + "\n").getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

    static final class LineReader {
        private final BufferedInputStream in;
        private final byte[] buffer = new byte[MAX_LINE_BYTES + 1];

        LineReader(InputStream in) {
            this.in = new BufferedInputStream(in);
        }

        String readLine() throws IOException {
            int size = 0;
            int next;
            while ((next = in.read()) != -1) {
                if (next == '\n') {
                    if (size > 0 && buffer[size - 1] == '\r') {
                        size--;
                    }
                    return decode(size);
                }
                if (size == buffer.length) {
                    throw new WireException("LINE_TOO_LONG");
                }
                buffer[size++] = (byte) next;
                if (size > MAX_LINE_BYTES && next != '\r') {
                    throw new WireException("LINE_TOO_LONG");
                }
            }
            if (size == 0) {
                return null;
            }
            throw new EOFException("Connection ended in the middle of a frame");
        }

        private String decode(int size) throws WireException {
            try {
                return StandardCharsets.UTF_8.newDecoder()
                        .decode(ByteBuffer.wrap(buffer, 0, size)).toString();
            } catch (CharacterCodingException invalidUtf8) {
                throw new WireException("INVALID_UTF8");
            }
        }
    }

    static final class WireException extends IOException {
        @java.io.Serial
        private static final long serialVersionUID = 1L;

        WireException(String code) {
            super(code);
        }
    }
}