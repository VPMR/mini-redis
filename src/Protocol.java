import java.io.*;
import java.util.*;

/**
 * RESP, the language Redis clients speak. SET name Asha travels as:
 *   *3\r\n  $3\r\nSET\r\n  $4\r\nname\r\n  $4\r\nAsha\r\n
 * (*3 = three parts coming; $4 = a part of four bytes)
 */
final class Protocol {

    private static final int MAX_PARTS = 100_000, MAX_BYTES = 16 * 1024 * 1024;

    static class BadInput extends IOException {
        BadInput(String message) { super(message); }
    }

    static class CountingInput extends FilterInputStream {
        long count;
        CountingInput(InputStream in) { super(in); }
        @Override public int read() throws IOException {
            int b = super.read();
            if (b >= 0) count++;
            return b;
        }
        @Override public int read(byte[] b, int off, int len) throws IOException {
            int n = super.read(b, off, len);
            if (n > 0) count += n;
            return n;
        }
    }

    /** Returns null when the input ends cleanly between commands. */
    static List<String> readCommand(InputStream in) throws IOException {
        String line = readLine(in, true);
        if (line == null) return null;
        if (!line.startsWith("*")) {   // plain text, e.g. typed into telnet
            String t = line.trim();
            return t.isEmpty() ? List.of("PING") : List.of(t.split("\\s+"));
        }
        int n = size(line, MAX_PARTS);
        List<String> parts = new ArrayList<>();
        long total = 0;
        for (int i = 0; i < n; i++) {
            String head = readLine(in, false);
            if (!head.startsWith("$")) throw new BadInput("expected '$'");
            int len = size(head, MAX_BYTES);
            if ((total += len) > MAX_BYTES) throw new BadInput("command too big");
            byte[] b = in.readNBytes(len);
            if (b.length < len) throw new EOFException();
            parts.add(new String(b, java.nio.charset.StandardCharsets.ISO_8859_1));
            if (!readLine(in, false).isEmpty()) throw new BadInput("expected end of line");
        }
        return parts;
    }

    private static int size(String line, int max) throws BadInput {
        try {
            int n = Integer.parseInt(line.substring(1));
            if (n >= 0 && n <= max) return n;
        } catch (NumberFormatException e) { /* fall through */ }
        throw new BadInput("invalid length");
    }

    private static String readLine(InputStream in, boolean mayEnd) throws IOException {
        StringBuilder sb = new StringBuilder();
        int c;
        while ((c = in.read()) != '\n') {
            if (c < 0) {
                if (mayEnd && sb.isEmpty()) return null;
                throw new EOFException();
            }
            if (sb.length() > 65536) throw new BadInput("line too long");
            sb.append((char) c);
        }
        if (!sb.isEmpty() && sb.charAt(sb.length() - 1) == '\r') sb.setLength(sb.length() - 1);
        return sb.toString();
    }

    static String encodeCommand(String... parts) {
        return encode(Arrays.asList(parts));
    }

    static String encode(Object reply) {
        if (reply == null) return "$-1\r\n";
        if (reply instanceof Store.Simple s) return "+" + s.text() + "\r\n";
        if (reply instanceof Long n) return ":" + n + "\r\n";
        if (reply instanceof List<?> l) {
            StringBuilder sb = new StringBuilder("*" + l.size() + "\r\n");
            for (Object o : l) sb.append(encode(o));
            return sb.toString();
        }
        String s = (String) reply;
        return "$" + s.length() + "\r\n" + s + "\r\n";
    }
}
