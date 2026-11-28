package com.jsgalactic.axiom.benchmark.server;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Gate transport over a real loopback listener, using HTTP/1.1 for both checks and measurement. */
final class HttpGateClient implements CorrectnessGates.GateClient {
  private static final Duration TIMEOUT = Duration.ofSeconds(5);

  private final URI base;
  private final String host;
  private final int port;
  private final HttpClient client;

  /**
   * Creates a gate client for the given base URL.
   *
   * @param base base URL of the server under test
   */
  HttpGateClient(URI base) {
    this.base = base;
    this.host = base.getHost();
    this.port = base.getPort() > 0 ? base.getPort() : 80;
    this.client =
        HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(TIMEOUT)
            .build();
  }

  @Override
  public CorrectnessGates.GateResponse exchange(
      String method, String target, Map<String, String> headers) throws Exception {
    var builder = HttpRequest.newBuilder(base.resolve(target)).timeout(TIMEOUT);
    headers.forEach(builder::header);
    var request = builder.method(method, HttpRequest.BodyPublishers.noBody()).build();
    var response = client.send(request, HttpResponse.BodyHandlers.ofByteArray());
    return new CorrectnessGates.GateResponse(
        response.statusCode(), response.body(), firstValues(response.headers().map()));
  }

  @Override
  public boolean keepAliveReuse(String target) throws Exception {
    try (var socket = new Socket()) {
      socket.connect(new InetSocketAddress(host, port), (int) TIMEOUT.toMillis());
      socket.setSoTimeout((int) TIMEOUT.toMillis());
      var out = new BufferedOutputStream(socket.getOutputStream());
      var in = new BufferedInputStream(socket.getInputStream());
      String authority = host + ":" + port;
      writeRequest(out, target, authority);
      WireResponse first = readResponse(in);
      writeRequest(out, target, authority);
      WireResponse second = readResponse(in);
      return first.status() == 200 && second.status() == 200;
    }
  }

  private static void writeRequest(BufferedOutputStream out, String target, String authority)
      throws IOException {
    String request =
        "GET " + target + " HTTP/1.1\r\nHost: " + authority + "\r\nConnection: keep-alive\r\n\r\n";
    out.write(request.getBytes(StandardCharsets.US_ASCII));
    out.flush();
  }

  private static WireResponse readResponse(InputStream in) throws IOException {
    String statusLine = readLine(in);
    String[] parts = statusLine.split(" ", 3);
    if (parts.length < 2) {
      throw new IOException("Malformed status line: " + statusLine);
    }
    int status = Integer.parseInt(parts[1]);
    int length = 0;
    String line;
    while (!(line = readLine(in)).isEmpty()) {
      int colon = line.indexOf(':');
      if (colon > 0 && line.substring(0, colon).equalsIgnoreCase("Content-Length")) {
        length = Integer.parseInt(line.substring(colon + 1).trim());
      }
    }
    in.readNBytes(length);
    return new WireResponse(status, length);
  }

  private static String readLine(InputStream in) throws IOException {
    var line = new StringBuilder();
    int value;
    while ((value = in.read()) != -1) {
      if (value == '\n') {
        return line.toString();
      }
      if (value != '\r') {
        line.append((char) value);
      }
    }
    if (line.isEmpty()) {
      throw new EOFException("Connection closed before a complete response");
    }
    return line.toString();
  }

  private static Map<String, String> firstValues(Map<String, List<String>> headers) {
    Map<String, String> result = new LinkedHashMap<>();
    headers.forEach((name, values) -> result.put(name, values.getFirst()));
    return result;
  }

  /** Parsed status and declared body length of one wire response. */
  record WireResponse(int status, int length) {}
}
