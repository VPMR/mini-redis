import java.io.*;
import java.net.*;
import java.nio.file.*;
import java.util.*;

public class ServerTest {
    static int passed;
    static File file;
    static Server server;
    static Client c;

    interface Body { void run() throws Exception; }

    public static void main(String[] args) throws Exception {
        test("get, set, delete", () -> {
            eq("OK", c.send("SET", "a", "1"));
            eq("1", c.send("get", "a"));
            eq(1L, c.send("DEL", "a", "b"));
            eq(null, c.send("GET", "a"));
        });
        test("SET with NX, XX and bad options", () -> {
            eq(null, c.send("SET", "a", "1", "XX"));
            eq("OK", c.send("SET", "a", "1", "NX"));
            eq(null, c.send("SET", "a", "2", "NX"));
            eq("(error) ERR syntax error", c.send("SET", "a", "2", "EX"));
        });
        test("keys expire", () -> {
            c.send("SET", "a", "1", "PX", "60");
            eq("1", c.send("GET", "a"));
            Thread.sleep(90);
            eq(null, c.send("GET", "a"));
            eq(-2L, c.send("TTL", "a"));
            c.send("SET", "b", "1");
            eq(-1L, c.send("TTL", "b"));
            c.send("EXPIRE", "b", "100");
            eq(100L, c.send("TTL", "b"));
        });
        test("lists", () -> {
            eq(3L, c.send("RPUSH", "l", "a", "b", "c"));
            c.send("LPUSH", "l", "z");
            eq(List.of("z", "a", "b", "c"), c.send("LRANGE", "l", "0", "-1"));
            eq(List.of("b", "c"), c.send("LRANGE", "l", "-2", "99"));
            eq("z", c.send("LPOP", "l"));
            eq("c", c.send("RPOP", "l"));
            eq(true, c.send("GET", "l").toString().contains("WRONGTYPE"));
        });
        test("key patterns", () -> {
            c.send("SET", "user:1", "x"); c.send("SET", "user:2", "x"); c.send("SET", "z", "x");
            eq(2, ((List<?>) c.send("KEYS", "user:*")).size());
            eq(1, ((List<?>) c.send("KEYS", "?")).size());
        });
        test("errors don't break the connection", () -> {
            eq(true, c.send("NOPE").toString().startsWith("(error)"));
            eq(true, c.send("GET").toString().startsWith("(error)"));
            c.send("SET", "a", "hello");
            eq(true, c.send("INCR", "a").toString().contains("not an integer"));
            c.send("SET", "a", "" + Long.MAX_VALUE);
            eq(true, c.send("INCR", "a").toString().contains("overflow"));
            eq("PONG", c.send("PING"));
        });
        test("any bytes are safe", () -> {
            StringBuilder all = new StringBuilder();
            for (int i = 0; i < 256; i++) all.append((char) i);
            c.send("SET", "bin", all.toString());
            eq(all.toString(), c.send("GET", "bin"));
            restart();
            eq(all.toString(), c.send("GET", "bin"));
        });
        test("50 clients adding 200 each = exactly 10000", () -> {
            List<Thread> ts = new ArrayList<>();
            for (int i = 0; i < 50; i++) ts.add(Thread.startVirtualThread(() -> {
                try (Client x = new Client(server.port())) {
                    for (int k = 0; k < 200; k++) x.send("INCR", "n");
                } catch (IOException e) { throw new UncheckedIOException(e); }
            }));
            for (Thread t : ts) t.join();
            eq("10000", c.send("GET", "n"));
        });
        test("data survives a restart", () -> {
            c.send("SET", "a", "1"); c.send("INCRBY", "a", "5");
            c.send("RPUSH", "l", "x", "y"); c.send("LPOP", "l");
            c.send("EXPIRE", "a", "100"); c.send("SET", "gone", "1"); c.send("DEL", "gone");
            restart();
            eq("6", c.send("GET", "a"));
            eq(List.of("y"), c.send("LRANGE", "l", "0", "-1"));
            eq(100L, c.send("TTL", "a"));
            eq(null, c.send("GET", "gone"));
        });
        test("a key that expires while we're off stays gone", () -> {
            c.send("SET", "a", "1", "PX", "80"); c.send("INCR", "a");
            server.close(); Thread.sleep(120);
            restart();
            eq(null, c.send("GET", "a"));
        });
        test("a half-written command at the end is ignored", () -> {
            c.send("SET", "a", "1");
            server.close();
            Files.writeString(file.toPath(), "*3\r\n$3\r\nSET\r\n$1\r\na\r\n$50\r\nbro", StandardOpenOption.APPEND);
            restart();
            eq("1", c.send("GET", "a"));
            c.send("SET", "b", "2");
            restart();
            eq("2", c.send("GET", "b"));
        });
        test("bad input is refused and others keep working", () -> {
            for (String bad : List.of("*1\r\n$999999999\r\n", "*-5\r\n", "*1\r\nhello\r\n")) {
                try (Socket s = new Socket(InetAddress.getLoopbackAddress(), server.port())) {
                    s.getOutputStream().write(bad.getBytes());
                    eq((int) '-', s.getInputStream().read());
                }
            }
            eq("PONG", c.send("PING"));
        });
        System.out.println(passed + " tests passed");
        System.exit(0);
    }

    static void restart() throws Exception {
        server.close();
        server = new Server(0, file);
        c = new Client(server.port());
    }

    static void test(String name, Body body) throws Exception {
        file = File.createTempFile("mini", ".aof");
        server = new Server(0, file);
        c = new Client(server.port());
        try {
            body.run();
        } catch (Throwable e) {
            System.out.println("FAIL  " + name);
            e.printStackTrace();
            System.exit(1);
        }
        server.close();
        file.delete();
        passed++;
        System.out.println("PASS  " + name);
    }

    static void eq(Object want, Object got) {
        if (!Objects.equals(want, got)) throw new AssertionError("wanted " + want + " but got " + got);
    }
}
