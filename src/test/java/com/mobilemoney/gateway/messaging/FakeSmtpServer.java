package com.mobilemoney.gateway.messaging;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Just enough SMTP for tests (no TLS, AUTH accepted as given): every message received is kept whole, headers and
 * body, in {@link #messages}. {@link #refuseLogins} answers AUTH with 535.
 */
final class FakeSmtpServer implements AutoCloseable {

    final List<String> messages = new CopyOnWriteArrayList<>();
    volatile boolean refuseLogins;
    private final ServerSocket server;
    private final Thread thread;

    FakeSmtpServer() throws IOException {
        server = new ServerSocket(0);
        thread = new Thread(this::serve, "fake-smtp");
        thread.setDaemon(true);
        thread.start();
    }

    int port() {
        return server.getLocalPort();
    }

    private void serve() {
        while (!server.isClosed()) {
            try (Socket s = server.accept()) {
                session(s);
            } catch (IOException e) {
                // closed, or the client went away
            }
        }
    }

    private void session(Socket s) throws IOException {
        BufferedReader in = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
        OutputStream out = s.getOutputStream();
        say(out, "220 fake ESMTP");
        String line;
        while ((line = in.readLine()) != null) {
            String cmd = line.toUpperCase();
            if (cmd.startsWith("EHLO")) {
                say(out, "250-fake\r\n250 AUTH PLAIN LOGIN");
            } else if (cmd.startsWith("HELO") || cmd.startsWith("MAIL") || cmd.startsWith("RCPT")
                    || cmd.startsWith("RSET") || cmd.startsWith("NOOP")) {
                say(out, "250 OK");
            } else if (cmd.startsWith("AUTH")) {
                say(out, refuseLogins ? "535 Authentication failed" : "235 OK");
            } else if (cmd.startsWith("DATA")) {
                say(out, "354 go on");
                StringBuilder m = new StringBuilder();
                String d;
                while ((d = in.readLine()) != null && !d.equals(".")) {
                    m.append(d).append('\n');
                }
                messages.add(m.toString());
                say(out, "250 queued as fake-1");
            } else if (cmd.startsWith("QUIT")) {
                say(out, "221 bye");
                return;
            } else {
                say(out, "250 OK");
            }
        }
    }

    private static void say(OutputStream out, String reply) throws IOException {
        out.write((reply + "\r\n").getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

    @Override
    public void close() throws IOException {
        server.close();
    }
}
