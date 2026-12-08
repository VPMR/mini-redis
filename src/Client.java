import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** A tiny command line, so you don't need redis-cli. */
public class Client implements Closeable {
    private final Socket s;
    private final InputStream in;

    public Client(int port) throws IOException {
        s = new Socket(InetAddress.getLoopbackAddress(), port);
        in = new BufferedInputStream(s.getInputStream());
    }

    public Object send(String... cmd) throws IOException {
        s.getOutputStream().write(
            Protocol.encodeCommand(cmd).getBytes(StandardCharsets.ISO_8859_1));
        return read();
    }

    private Object read() throws IOException {
        StringBuilder sb = new StringBuilder();
        int c;
        while ((c = in.read()) != '\n') {
            if (c < 0) throw new EOFException("server closed the connection");
            if (c != '\r') sb.append((char) c);
        }
        String rest = sb.substring(1);
        switch (sb.charAt(0)) {
            case ':': return Long.parseLong(rest);
            case '-': return "(error) " + rest;
            case '$': {
                int n = Integer.parseInt(rest);
                if (n < 0) return null;
                byte[] b = in.readNBytes(n);
                in.skipNBytes(2);
                return new String(b, StandardCharsets.ISO_8859_1);
            }
            case '*': {
                List<Object> l = new ArrayList<>();
                for (int n = Integer.parseInt(rest); n > 0; n--) l.add(read());
                return l;
            }
            default: return rest;
        }
    }

    @Override public void close() throws IOException { s.close(); }

    public static void main(String[] args) throws IOException {
        int port = args.length > 0 ? Integer.parseInt(args[0]) : 6380;
        try (Client c = new Client(port); Scanner keyboard = new Scanner(System.in)) {
            System.out.print("> ");
            while (keyboard.hasNextLine()) {
                String line = keyboard.nextLine().trim();
                if (line.equalsIgnoreCase("exit")) return;
                if (!line.isEmpty()) System.out.println(c.send(line.split("\\s+")));
                System.out.print("> ");
            }
        }
    }
}
