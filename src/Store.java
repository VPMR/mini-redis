import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * The data, the commands, and the save file.
 *
 * Every command runs inside one lock, so commands never interleave. (Real
 * Redis gets the same guarantee by running commands on a single thread.)
 *
 * Saving: each change is appended to a log file (an "append-only file").
 * On startup we replay the log to rebuild the data.
 *
 * Text is ISO_8859_1 everywhere: it maps every byte to one char and back,
 * so keys and values can hold any bytes, including UTF-8 and images.
 */
public class Store implements Closeable {

    /** A problem to report to the client, e.g. wrong number of arguments. */
    static class CommandError extends RuntimeException {
        CommandError(String message) { super(message); }
    }
    /** A reply sent as +OK rather than as data. */
    record Simple(String text) { }

    private static final Simple OK = new Simple("OK");
    private static final CommandError SYNTAX = new CommandError("ERR syntax error");
    private static final CommandError NOT_INT =
        new CommandError("ERR value is not an integer or out of range");

    private final Map<String, Object> data = new HashMap<>();   // String or Deque
    private final Map<String, Long> expiry = new HashMap<>();   // key -> time in ms
    private OutputStream log;
    private boolean loading;

    public Store(File file) throws IOException {
        if (file == null) return;
        if (file.exists()) load(file);
        log = new FileOutputStream(file, true);
    }

    /** Runs one command. Returns Simple, String, Long, List, or null. */
    public synchronized Object run(List<String> cmd) throws IOException {
        if (cmd.isEmpty()) throw new CommandError("ERR empty command");
        String name = cmd.get(0).toUpperCase(Locale.ROOT);
        String key = cmd.size() > 1 ? cmd.get(1) : null;
        if (key != null) removeIfExpired(key);

        switch (name) {
            case "PING": return cmd.size() > 1 ? key : new Simple("PONG");
            case "ECHO": need(cmd, 2); return key;
            case "COMMAND", "CONFIG": return List.of();   // redis-cli asks on connect
            case "DBSIZE": sweep(); return (long) data.size();
            case "KEYS": need(cmd, 2); return keys(key);
            case "FLUSHALL":
                data.clear(); expiry.clear(); save("FLUSHALL"); return OK;
            case "SET": return set(cmd);
            case "GET": need(cmd, 2); return string(key);
            case "DEL": case "EXISTS": return delOrExists(name, cmd);
            case "TYPE":
                need(cmd, 2);
                return new Simple(!data.containsKey(key) ? "none"
                    : data.get(key) instanceof String ? "string" : "list");
            case "INCR": need(cmd, 2); return add(key, 1);
            case "DECR": need(cmd, 2); return add(key, -1);
            case "INCRBY": need(cmd, 3); return add(key, number(cmd.get(2)));
            case "EXPIRE": need(cmd, 3);
                return expireAt(key, after(cmd.get(2), 1000));
            case "PEXPIRE": need(cmd, 3);
                return expireAt(key, after(cmd.get(2), 1));
            case "PEXPIREAT": need(cmd, 3);
                return expireAt(key, number(cmd.get(2)));
            case "PERSIST":
                need(cmd, 2);
                if (expiry.remove(key) == null) return 0L;
                save("PERSIST", key);
                return 1L;
            case "TTL": case "PTTL":
                need(cmd, 2);
                if (!data.containsKey(key)) return -2L;
                if (!expiry.containsKey(key)) return -1L;
                long ms = expiry.get(key) - System.currentTimeMillis();
                return name.equals("TTL") ? (ms + 500) / 1000 : ms;
            case "LPUSH": case "RPUSH": return push(name, cmd);
            case "LPOP": case "RPOP": need(cmd, 2); return pop(name, key);
            case "LLEN": need(cmd, 2); return (long) list(key).size();
            case "LRANGE": need(cmd, 4);
                return range(key, number(cmd.get(2)), number(cmd.get(3)));
            default:
                String safe = cmd.get(0).replaceAll("[\\r\\n]", " ");
                throw new CommandError("ERR unknown command '" + safe + "'");
        }
    }

    // ---- commands ----

    private Object set(List<String> cmd) throws IOException {
        if (cmd.size() < 3) need(cmd, 3);
        String key = cmd.get(1);
        Long until = null;
        boolean nx = false, xx = false;
        for (int i = 3; i < cmd.size(); i++) {
            switch (cmd.get(i).toUpperCase(Locale.ROOT)) {
                case "NX" -> nx = true;
                case "XX" -> xx = true;
                case "EX", "PX" -> {
                    if (until != null || i + 1 >= cmd.size()) throw SYNTAX;
                    int unit = cmd.get(i).equalsIgnoreCase("EX") ? 1000 : 1;
                    if (number(cmd.get(++i)) <= 0) {
                        throw new CommandError("ERR invalid expire time in 'set' command");
                    }
                    until = after(cmd.get(i), unit);
                }
                default -> throw SYNTAX;
            }
        }
        if (nx && xx) throw SYNTAX;
        if (nx && data.containsKey(key) || xx && !data.containsKey(key)) return null;
        data.put(key, cmd.get(2));
        expiry.remove(key);
        save("SET", key, cmd.get(2));
        if (until != null) expireAt(key, until);
        return OK;
    }

    private Long add(String key, long by) throws IOException {
        String old = string(key);
        long value;
        try {
            value = Math.addExact(old == null ? 0 : number(old), by);
        } catch (ArithmeticException e) {
            throw new CommandError("ERR increment or decrement would overflow");
        }
        data.put(key, Long.toString(value));
        save("INCRBY", key, Long.toString(by));
        return value;
    }

    private Long delOrExists(String name, List<String> cmd) throws IOException {
        if (cmd.size() < 2) need(cmd, 2);
        long n = 0;
        for (String k : cmd.subList(1, cmd.size())) {
            removeIfExpired(k);
            if (!data.containsKey(k)) continue;
            n++;
            if (name.equals("DEL")) remove(k);
        }
        return n;
    }

    /** Saved as an exact time, so a restart doesn't restart the countdown. */
    private Long expireAt(String key, long time) throws IOException {
        if (!data.containsKey(key)) return 0L;
        expiry.put(key, time);
        save("PEXPIREAT", key, Long.toString(time));
        return 1L;
    }

    private Long push(String name, List<String> cmd) throws IOException {
        if (cmd.size() < 3) need(cmd, 3);
        String key = cmd.get(1);
        list(key);   // checks the type
        @SuppressWarnings("unchecked")
        Deque<String> q = (Deque<String>)
            data.computeIfAbsent(key, k -> new ArrayDeque<String>());
        for (String v : cmd.subList(2, cmd.size())) {
            if (name.equals("LPUSH")) q.addFirst(v); else q.addLast(v);
        }
        save(cmd.toArray(new String[0]));
        return (long) q.size();
    }

    private String pop(String name, String key) throws IOException {
        Deque<String> q = list(key);
        if (q.isEmpty()) return null;
        String v = name.equals("LPOP") ? q.pollFirst() : q.pollLast();
        if (q.isEmpty()) { data.remove(key); expiry.remove(key); }
        save(name, key);
        return v;
    }

    /** Negative positions count from the end: -1 is the last item. */
    private List<String> range(String key, long from, long to) {
        List<String> all = new ArrayList<>(list(key));
        int n = all.size();
        if (from < 0) from = Math.max(0, n + from);
        if (to < 0) to = n + to;
        to = Math.min(to, n - 1);
        return from > to ? List.of() : all.subList((int) from, (int) to + 1);
    }

    private List<String> keys(String pattern) throws IOException {
        sweep();
        List<String> out = new ArrayList<>();
        for (String k : data.keySet()) if (matches(pattern, k)) out.add(k);
        return out;
    }

    /** Glob match supporting * and ?, without slow backtracking. */
    private static boolean matches(String p, String s) {
        int i = 0, j = 0, star = -1, mark = 0;
        while (i < s.length()) {
            if (j < p.length() && p.charAt(j) == '*') {
                star = j++; mark = i;
            } else if (j < p.length()
                    && (p.charAt(j) == '?' || p.charAt(j) == s.charAt(i))) {
                i++; j++;
            } else if (star >= 0) {
                j = star + 1; i = ++mark;
            } else {
                return false;
            }
        }
        while (j < p.length() && p.charAt(j) == '*') j++;
        return j == p.length();
    }

    // ---- helpers ----

    private static CommandError wrongType() {
        return new CommandError("WRONGTYPE Operation against a key holding "
            + "the wrong kind of value");
    }

    private String string(String key) {
        Object v = data.get(key);
        if (v != null && !(v instanceof String)) throw wrongType();
        return (String) v;
    }

    @SuppressWarnings("unchecked")
    private Deque<String> list(String key) {
        Object v = data.get(key);
        if (v instanceof String) throw wrongType();
        return v == null ? new ArrayDeque<>() : (Deque<String>) v;
    }

    private static void need(List<String> cmd, int size) {
        if (cmd.size() != size) {
            throw new CommandError("ERR wrong number of arguments for '"
                + cmd.get(0).toLowerCase(Locale.ROOT) + "' command");
        }
    }

    private static long number(String s) {
        try {
            return Long.parseLong(s);
        } catch (NumberFormatException e) {
            throw NOT_INT;
        }
    }

    private static long after(String amount, int unit) {
        try {
            return Math.addExact(System.currentTimeMillis(),
                Math.multiplyExact(number(amount), (long) unit));
        } catch (ArithmeticException e) {
            throw NOT_INT;
        }
    }

    private void remove(String key) throws IOException {
        data.remove(key);
        expiry.remove(key);
        save("DEL", key);
    }

    /** Expired keys are removed when someone next asks for them. */
    private void removeIfExpired(String key) throws IOException {
        // Not while replaying the log: a key that expired since then was
        // still alive when the next logged commands used it.
        Long t = expiry.get(key);
        if (!loading && t != null && t <= System.currentTimeMillis()) remove(key);
    }

    private void sweep() throws IOException {
        for (String k : List.copyOf(expiry.keySet())) removeIfExpired(k);
    }

    // ---- the save file ----

    private void save(String... cmd) throws IOException {
        if (loading || log == null) return;
        log.write(Protocol.encodeCommand(cmd).getBytes(StandardCharsets.ISO_8859_1));
    }

    private void load(File file) throws IOException {
        loading = true;
        long good = 0;
        try (var in = new Protocol.CountingInput(
                new BufferedInputStream(new FileInputStream(file)))) {
            List<String> cmd;
            while ((cmd = Protocol.readCommand(in)) != null) {
                run(cmd);
                good = in.count;
            }
        } catch (EOFException e) {
            // The program died halfway through writing the last command.
            System.err.println("Ignoring an unfinished command at the end of " + file);
        }
        try (var raf = new RandomAccessFile(file, "rw")) {
            raf.setLength(good);
        }
        loading = false;
    }

    @Override
    public synchronized void close() throws IOException {
        if (log != null) log.close();
        log = null;
    }
}
