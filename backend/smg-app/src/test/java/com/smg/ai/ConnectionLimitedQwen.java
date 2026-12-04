package com.smg.ai;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Raw HTTP/1.1 Qwen like the real one (T51): it counts open TCP connections, keeps them alive between requests and
 * drops any connection beyond {@code limit}. A connection that would be over the limit waits up to {@code grace} for
 * one to close first, so a client close the server has not read yet is not miscounted.
 */
final class ConnectionLimitedQwen implements AutoCloseable {
  /** OK replies after {@code delayMs}; DROP closes without a reply; HANG never replies; BUSY answers 503. */
  enum Action { OK, DROP, HANG, BUSY }

  final Deque<Action> actions = new ConcurrentLinkedDeque<>();
  final AtomicInteger requests = new AtomicInteger();
  final AtomicInteger refused = new AtomicInteger();
  private final ServerSocket server;
  private final int limit;
  private final long graceMs;
  private final long delayMs;
  private int open;
  private int maxOpen;

  ConnectionLimitedQwen(int limit, Duration grace, long delayMs, Action... actions) throws IOException {
    this.server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
    this.limit = limit;
    this.graceMs = grace.toMillis();
    this.delayMs = delayMs;
    this.actions.addAll(List.of(actions));
    Thread.ofVirtual().start(this::accept);
  }

  String url() {
    return "http://127.0.0.1:" + server.getLocalPort();
  }

  synchronized int maxOpen() {
    return maxOpen;
  }

  synchronized int open() {
    return open;
  }

  private void accept() {
    while (!server.isClosed()) {
      try {
        Socket s = server.accept();
        Thread.ofVirtual().start(() -> serve(s));
      } catch (IOException e) {
        return; // closed
      }
    }
  }

  private synchronized boolean admit() throws InterruptedException {
    long end = System.currentTimeMillis() + graceMs;
    for (long left = graceMs; open >= limit && left > 0; left = end - System.currentTimeMillis()) {
      wait(left);
    }
    if (open >= limit) {
      refused.incrementAndGet();
      return false;
    }
    maxOpen = Math.max(maxOpen, ++open);
    return true;
  }

  private synchronized void closed() {
    open--;
    notifyAll();
  }

  private void serve(Socket s) {
    try (s) {
      if (!admit()) {
        return;
      }
      try {
        InputStream in = s.getInputStream();
        OutputStream out = s.getOutputStream();
        for (int length = head(in); length >= 0; length = head(in)) {
          in.readNBytes(length);
          requests.incrementAndGet();
          Action a = actions.size() > 1 ? actions.poll() : actions.peek();
          if (a == Action.DROP) {
            return;
          }
          if (a == Action.HANG) {
            Thread.sleep(Long.MAX_VALUE);
          }
          Thread.sleep(delayMs);
          String body = a == Action.OK ? QwenStub.ok().body() : "{}";
          byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
          out.write(("HTTP/1.1 " + (a == Action.OK ? "200 OK" : "503 Busy") + "\r\nContent-Type: application/json"
              + "\r\nContent-Length: " + bytes.length + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
          out.write(bytes);
          out.flush();
        }
      } finally {
        closed();
      }
    } catch (IOException | InterruptedException e) {
      // client went away or server stopped
    }
  }

  /** Reads one request head; returns its Content-Length, or -1 at end of stream. */
  private static int head(InputStream in) throws IOException {
    ByteArrayOutputStream head = new ByteArrayOutputStream();
    while (!head.toString(StandardCharsets.US_ASCII).endsWith("\r\n\r\n")) {
      int b = in.read();
      if (b < 0) {
        return -1;
      }
      head.write(b);
    }
    for (String line : head.toString(StandardCharsets.US_ASCII).split("\r\n")) {
      if (line.toLowerCase(Locale.ROOT).startsWith("content-length:")) {
        return Integer.parseInt(line.substring(15).trim());
      }
    }
    return 0;
  }

  @Override
  public void close() throws IOException {
    server.close();
  }
}
