import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** Listens for clients. Each one gets its own (cheap, virtual) thread. */
public class Server implements Closeable {

    private final ServerSocket socket;
    private final Store store;

    public Server(int port, File file) throws IOException {
        store = new Store(file);
        // Loopback = only programs on this computer can connect. There is
        // no password, so don't open this to the network.
        socket = new ServerSocket(port, 128, InetAddress.getLoopbackAddress());
        Thread.ofPlatform().daemon(false).start(this::acceptClients);
    }

    public int port() { return socket.getLocalPort(); }

    private void acceptClients() {
        while (!socket.isClosed()) {
            try {
                Socket client = socket.accept();
                Thread.startVirtualThread(() -> serve(client));
            } catch (IOException e) {
                if (!socket.isClosed()) System.err.println("Accept failed: " + e);
            }
        }
    }

    private void serve(Socket client) {
        try (client) {
            client.setTcpNoDelay(true);
            InputStream in = new BufferedInputStream(client.getInputStream());
            OutputStream out = new BufferedOutputStream(client.getOutputStream());
            List<String> cmd;
            while (true) {
                String reply;
                try {
                    cmd = Protocol.readCommand(in);
                    if (cmd == null) return;
                    if (!cmd.isEmpty() && cmd.get(0).equalsIgnoreCase("QUIT")) {
                        send(out, "+OK\r\n");
                        out.flush();
                        return;
                    }
                    reply = Protocol.encode(store.run(cmd));
                } catch (Store.CommandError e) {
                    reply = "-" + e.getMessage() + "\r\n";
                } catch (Protocol.BadInput e) {
                    send(out, "-ERR Protocol error: " + e.getMessage() + "\r\n");
                    out.flush();
                    return;
                }
                send(out, reply);
                // If more commands are already waiting, answer them together.
                if (in.available() == 0) out.flush();
            }
        } catch (IOException e) {
            // client disconnected
        }
    }

    private static void send(OutputStream out, String s) throws IOException {
        out.write(s.getBytes(StandardCharsets.ISO_8859_1));
    }

    @Override
    public void close() throws IOException {
        socket.close();
        store.close();
    }

    public static void main(String[] args) throws IOException {
        int port = args.length > 0 ? Integer.parseInt(args[0]) : 6380;
        Server s = new Server(port, new File("data.aof"));
        System.out.println("Mini Redis on port " + s.port() + " (Ctrl+C to stop)");
    }
}
