package edu.course.chat;

import java.io.BufferedReader;
import java.io.Console;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

public final class ClientMain {
    private ClientMain() {}

    public static void main(String[] args) {
        if (args.length > 2) {
            System.err.println("Usage: ClientMain [host] [port]");
            System.exit(2);
        }
        String host = args.length >= 1 ? args[0] : Protocol.DEFAULT_HOST;
        try {
            int port = args.length == 2 ? Protocol.parsePort(args[1], false) : Protocol.DEFAULT_PORT;
            run(host, port);
        } catch (IllegalArgumentException e) {
            System.err.println("Invalid client arguments: " + e.getMessage());
            System.exit(2);
        } catch (IOException e) {
            System.err.println("Connection error: " + e.getMessage());
            System.exit(1);
        }
    }

    private static void run(String host, int port) throws IOException {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(host, port), 5000);
            socket.setTcpNoDelay(true);
            Protocol.LineReader reader = new Protocol.LineReader(socket.getInputStream());
            String greeting = reader.readLine();
            if (!"READY".equals(greeting)) {
                System.out.println(greeting == null ? "Server closed the connection." : greeting);
                return;
            }

            System.out.println("Connected. Start with /login <name>.");
            printHelp();
            Thread.ofVirtual().name("chat-console").start(() -> sendConsoleInput(socket));

            String response;
            while ((response = reader.readLine()) != null) {
                display(response);
                if (response.equals("BYE")) {
                    return;
                }
            }
            System.out.println("Connection closed.");
        }
    }

    private static void sendConsoleInput(Socket socket) {
        Console console = System.console();
        BufferedReader redirectedInput = new BufferedReader(
                new InputStreamReader(System.in, StandardCharsets.UTF_8));
        try {
            var output = socket.getOutputStream();
            while (!socket.isClosed()) {
                String line = console == null ? redirectedInput.readLine() : console.readLine();
                String frame = line == null ? "QUIT" : toFrame(line);
                if (frame == null) {
                    continue;
                }
                Protocol.writeLine(output, frame);
                if (frame.equals("QUIT")) {
                    return;
                }
            }
        } catch (IOException e) {
            if (!socket.isClosed()) {
                System.err.println("Input or send error: " + e.getMessage());
            }
            try {
                socket.close();
            } catch (IOException ignored) {
                // The connection is already being torn down.
            }
        }
    }

    private static String toFrame(String line) {
        if (line.startsWith("//")) {
            return messageFrame(line.substring(1));
        }
        if (!line.startsWith("/")) {
            return messageFrame(line);
        }
        if (line.startsWith("/login ")) {
            return identifierFrame("LOGIN", line.substring(7).trim());
        }
        if (line.startsWith("/join ")) {
            return identifierFrame("JOIN", line.substring(6).trim());
        }
        return switch (line) {
            case "/rooms" -> "LIST";
            case "/quit" -> "QUIT";
            case "/help" -> {
                printHelp();
                yield null;
            }
            default -> {
                System.out.println("Unknown or incomplete command. Use /help.");
                yield null;
            }
        };
    }

    private static String messageFrame(String line) {
        if (!Protocol.validMessage(line)) {
            System.out.println("Enter 1–500 Unicode code points with nonblank text and no control characters.");
            return null;
        }
        return "SAY\t" + line;
    }

    private static String identifierFrame(String command, String value) {
        if (!Protocol.validIdentifier(value)) {
            System.out.println("Use 1–24 ASCII letters, digits, underscores or hyphens.");
            return null;
        }
        return command + "\t" + value;
    }

    private static void display(String line) {
        String[] fields = line.split("\t", -1);
        if (fields.length == 4 && fields[0].equals("MSG")) {
            System.out.printf("[%s] %s: %s%n", fields[1], fields[2], fields[3]);
        } else if (fields.length == 2 && fields[0].equals("ROOMS")) {
            System.out.println("Rooms: " + fields[1]);
        } else if (line.equals("BYE")) {
            System.out.println("Goodbye.");
        } else {
            System.out.println(line);
        }
    }

    private static void printHelp() {
        System.out.println("/login <name>   /join <room>   /rooms   /quit   /help");
        System.out.println("Type a message to send. Use // to send a leading slash.");
    }
}