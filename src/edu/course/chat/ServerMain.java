package edu.course.chat;

import java.io.IOException;

public final class ServerMain {
    private ServerMain() {}

    public static void main(String[] args) {
        if (args.length > 2) {
            System.err.println("Usage: ServerMain [bind-address] [port]");
            System.exit(2);
        }
        String host = args.length >= 1 ? args[0] : Protocol.DEFAULT_HOST;
        try {
            int port = args.length == 2 ? Protocol.parsePort(args[1], true) : Protocol.DEFAULT_PORT;
            run(host, port);
        } catch (IllegalArgumentException e) {
            System.err.println("Invalid server arguments: " + e.getMessage());
            System.exit(2);
        } catch (IOException e) {
            System.err.println("Server error: " + e.getMessage());
            System.exit(1);
        }
    }

    private static void closeOnShutdown(ChatServer server) {
        try {
            server.close();
        } catch (IOException ignored) {
            // The process is already shutting down.
        }
    }

    private static void run(String host, int port) throws IOException {
        try (ChatServer server = new ChatServer(host, port)) {
            Thread shutdown = new Thread(() -> closeOnShutdown(server), "chat-shutdown");
            Runtime.getRuntime().addShutdownHook(shutdown);
            try {
                var address = server.address();
                System.out.printf("LISTENING\t%s\t%d%n",
                        address.getAddress().getHostAddress(), address.getPort());
                server.serve();
            } finally {
                try {
                    Runtime.getRuntime().removeShutdownHook(shutdown);
                } catch (IllegalStateException ignored) {
                    // Ctrl+C triggered shutdown before the accept loop returned.
                }
            }
        }
    }
}