package edu.course.chat;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.atomic.AtomicBoolean;

final class ChatServer implements AutoCloseable {
    static final int MAX_CLIENTS = 64;
    static final int OUTBOX_CAPACITY = 128;

    private final ServerSocket listener;
    private final Object stateLock = new Object();
    private final Set<Session> connections = new HashSet<>();
    private final Map<String, Session> users = new HashMap<>();
    private final Map<String, Set<Session>> rooms = new TreeMap<>();
    private boolean closing;

    ChatServer(String host, int port) throws IOException {
        listener = new ServerSocket();
        try {
            listener.bind(new InetSocketAddress(host, port));
        } catch (IOException | RuntimeException e) {
            listener.close();
            throw e;
        }
        rooms.put(Protocol.LOBBY, new HashSet<>());
    }

    InetSocketAddress address() {
        return (InetSocketAddress) listener.getLocalSocketAddress();
    }

    void serve() throws IOException {
        while (!listener.isClosed()) {
            Socket socket;
            try {
                socket = listener.accept();
            } catch (SocketException e) {
                if (listener.isClosed()) {
                    return;
                }
                throw e;
            }
            try {
                socket.setTcpNoDelay(true);
                admit(socket);
            } catch (IOException e) {
                closeSocket(socket);
            }
        }
    }

    private void admit(Socket socket) throws IOException {
        Session session = null;
        synchronized (stateLock) {
            if (!closing && connections.size() < MAX_CLIENTS) {
                session = new Session(socket);
                session.outbox.add(new Frame("READY", false));
                connections.add(session);
            }
        }
        if (session == null) {
            try (socket) {
                Protocol.writeLine(socket.getOutputStream(), "ERR\tSERVER_FULL");
            }
            return;
        }
        session.writer.start();
        Thread.ofVirtual().name("chat-reader").start(session::readLoop);
    }

    private boolean handle(Session source, String line) {
        List<Session> overflowed = new ArrayList<>();
        boolean readMore;
        synchronized (stateLock) {
            if (!source.acceptingCommands || source.closed.get()) {
                return false;
            }
            int separator = line.indexOf('\t');
            String command = separator < 0 ? line : line.substring(0, separator);
            String argument = separator < 0 ? null : line.substring(separator + 1);
            String response = switch (command) {
                case "LOGIN" -> argument == null ? badCommand() : login(source, argument);
                case "JOIN" -> argument == null ? badCommand() : join(source, argument);
                case "SAY" -> argument == null ? badCommand() : say(source, argument, overflowed);
                case "LIST" -> argument == null ? listRooms(source) : badCommand();
                case "QUIT" -> argument == null ? "BYE" : badCommand();
                default -> badCommand();
            };
            if ("BYE".equals(response)) {
                deactivate(source);
                offer(source, new Frame(response, true), overflowed);
            } else if (response != null) {
                offer(source, new Frame(response, false), overflowed);
            }
            readMore = source.acceptingCommands;
        }
        overflowed.forEach(Session::abort);
        return readMore;
    }

    private static String badCommand() {
        return "ERR\tBAD_COMMAND";
    }

    private String login(Session source, String username) {
        if (source.username != null) {
            return "ERR\tALREADY_LOGGED_IN";
        }
        if (!Protocol.validIdentifier(username)) {
            return "ERR\tINVALID_NAME";
        }
        if (users.containsKey(username)) {
            return "ERR\tNAME_TAKEN";
        }
        users.put(username, source);
        source.username = username;
        source.room = Protocol.LOBBY;
        rooms.get(Protocol.LOBBY).add(source);
        return "OK\tLOGIN\t" + username;
    }

    private String join(Session source, String room) {
        if (source.username == null) {
            return "ERR\tLOGIN_REQUIRED";
        }
        if (!Protocol.validIdentifier(room)) {
            return "ERR\tINVALID_ROOM";
        }
        if (!room.equals(source.room)) {
            leaveRoom(source);
            source.room = room;
            rooms.computeIfAbsent(room, ignored -> new HashSet<>()).add(source);
        }
        return "OK\tJOIN\t" + room;
    }

    private String say(Session source, String message, List<Session> overflowed) {
        if (source.username == null) {
            return "ERR\tLOGIN_REQUIRED";
        }
        if (!Protocol.validMessage(message)) {
            return "ERR\tINVALID_MESSAGE";
        }
        Frame frame = new Frame("MSG\t" + source.room + "\t" + source.username + "\t" + message, false);
        for (Session recipient : List.copyOf(rooms.get(source.room))) {
            offer(recipient, frame, overflowed);
        }
        return null;
    }

    private String listRooms(Session source) {
        return source.username == null
                ? "ERR\tLOGIN_REQUIRED"
                : "ROOMS\t" + String.join(",", rooms.keySet());
    }

    private void offer(Session session, Frame frame, List<Session> overflowed) {
        if (!session.outbox.offer(frame)) {
            deactivate(session);
            overflowed.add(session);
        }
    }

    private void endInput(Session session, String finalLine) {
        List<Session> overflowed = new ArrayList<>(1);
        synchronized (stateLock) {
            if (session.acceptingCommands && !session.closed.get()) {
                deactivate(session);
                offer(session, new Frame(finalLine, true), overflowed);
            }
        }
        overflowed.forEach(Session::abort);
    }

    private void deactivate(Session session) {
        session.acceptingCommands = false;
        if (session.username != null) {
            users.remove(session.username);
            session.username = null;
            leaveRoom(session);
        }
    }

    private void leaveRoom(Session session) {
        Set<Session> members = rooms.get(session.room);
        members.remove(session);
        if (members.isEmpty() && !Protocol.LOBBY.equals(session.room)) {
            rooms.remove(session.room);
        }
        session.room = null;
    }

    private static void closeSocket(Socket socket) {
        try {
            socket.close();
        } catch (IOException ignored) {
            // A failed close cannot keep the session registered.
        }
    }

    @Override
    public void close() throws IOException {
        List<Session> sessions;
        synchronized (stateLock) {
            if (closing) {
                return;
            }
            closing = true;
            sessions = List.copyOf(connections);
        }
        try {
            listener.close();
        } finally {
            sessions.forEach(Session::abort);
        }
    }

    private record Frame(String text, boolean terminal) {}

    private final class Session {
        private final Socket socket;
        private final ArrayBlockingQueue<Frame> outbox = new ArrayBlockingQueue<>(OUTBOX_CAPACITY);
        private final AtomicBoolean closed = new AtomicBoolean();
        private final Thread writer;
        // The following fields are only accessed while the server state lock is held.
        private boolean acceptingCommands = true;
        private String username;
        private String room;

        Session(Socket socket) {
            this.socket = socket;
            this.writer = Thread.ofVirtual().name("chat-writer").unstarted(this::writeLoop);
        }

        void readLoop() {
            try {
                Protocol.LineReader reader = new Protocol.LineReader(socket.getInputStream());
                String line;
                while ((line = reader.readLine()) != null) {
                    if (!handle(this, line)) {
                        return;
                    }
                }
                endInput(this, null);
            } catch (Protocol.WireException invalidFrame) {
                endInput(this, "ERR\t" + invalidFrame.getMessage());
            } catch (IOException e) {
                abort();
            }
        }

        void writeLoop() {
            try {
                var output = socket.getOutputStream();
                while (!closed.get()) {
                    Frame frame = outbox.take();
                    if (frame.text() != null) {
                        Protocol.writeLine(output, frame.text());
                    }
                    if (frame.terminal()) {
                        return;
                    }
                }
            } catch (IOException ignored) {
                // Connection reset or closed by the reader or server.
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                abort();
            }
        }

        void abort() {
            if (closed.compareAndSet(false, true)) {
                closeSocket(socket);
                writer.interrupt();
                synchronized (stateLock) {
                    deactivate(this);
                    connections.remove(this);
                }
            }
        }
    }
}