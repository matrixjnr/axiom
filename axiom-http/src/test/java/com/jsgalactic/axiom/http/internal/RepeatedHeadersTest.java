package com.jsgalactic.axiom.http.internal;

import static org.assertj.core.api.Assertions.assertThat;

import com.jsgalactic.axiom.http.Response;
import java.util.ArrayList;
import java.util.Locale;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** Repeated header fields survive request adaptation and response serialization. */
@Tag("integration")
class RepeatedHeadersTest {
  @Test
  void writesEveryResponseValueToTheWire() throws Exception {
    try (var fixture = new Fixture()) {
      fixture.app.get(
          "/cookies",
          ctx ->
              Response.of(200, "ok")
                  .withHeader("Set-Cookie", "a=1")
                  .withAdditionalHeader("Set-Cookie", "b=2"));
      var server = fixture.listen();
      try (var wire = new Wire(server)) {
        wire.write("GET /cookies HTTP/1.1\r\nHost: a\r\n\r\n");
        assertThat(wire.line()).startsWith("HTTP/1.1 200");
        var cookies = new ArrayList<String>();
        for (String line; !(line = wire.line()).isEmpty(); ) {
          if (line.toLowerCase(Locale.ROOT).startsWith("set-cookie:")) {
            cookies.add(line.substring(line.indexOf(':') + 1).trim());
          }
        }
        assertThat(cookies).containsExactly("a=1", "b=2");
      }
    }
  }

  @Test
  void exposesEveryRequestValueToTheHandler() throws Exception {
    try (var fixture = new Fixture()) {
      fixture.app.get("/headers", ctx -> String.join("|", ctx.request().headerValues("X-Multi")));
      var server = fixture.listen();
      try (var wire = new Wire(server)) {
        wire.write("GET /headers HTTP/1.1\r\nHost: a\r\nX-Multi: one\r\nX-Multi: two\r\n\r\n");
        var reply = wire.read(false);
        assertThat(reply.text()).isEqualTo("one|two");
      }
    }
  }
}
