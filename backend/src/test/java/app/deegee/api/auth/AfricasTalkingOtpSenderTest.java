package app.deegee.api.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import app.deegee.api.common.ApiException;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** What Deegee actually sends Africa's Talking, recorded by a stand-in server. */
class AfricasTalkingOtpSenderTest {

    record Seen(String path, String apiKey, String accept, String contentType, Map<String, String> form) {}

    record Reply(int status, String body) {}

    private HttpServer server;
    private final List<Seen> seen = new ArrayList<>();
    private Supplier<Reply> reply;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String raw = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            Map<String, String> form = new HashMap<>();
            for (String pair : raw.split("&")) {
                if (pair.isEmpty()) continue;
                String[] kv = pair.split("=", 2);
                form.put(URLDecoder.decode(kv[0], StandardCharsets.UTF_8),
                        kv.length > 1 ? URLDecoder.decode(kv[1], StandardCharsets.UTF_8) : "");
            }
            synchronized (seen) {
                seen.add(new Seen(exchange.getRequestURI().getPath(), exchange.getRequestHeaders().getFirst("apiKey"),
                        exchange.getRequestHeaders().getFirst("Accept"), exchange.getRequestHeaders().getFirst("Content-Type"), form));
            }
            Reply r = reply.get();
            byte[] out = r.body().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(r.status(), out.length);
            exchange.getResponseBody().write(out);
            exchange.close();
        });
        server.start();
        reply = () -> new Reply(201, delivered(101, "Success"));
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private static String delivered(int statusCode, String status) {
        return "{\"SMSMessageData\":{\"Message\":\"Sent to 1/1 Total Cost: UGX 35.0000\",\"Recipients\":[{\"number\":\"+256772123456\","
                + "\"statusCode\":" + statusCode + ",\"status\":\"" + status + "\",\"cost\":\"UGX 35.0000\",\"messageId\":\"ATXid_1\"}]}}";
    }

    private AfricasTalkingOtpSender sender(String senderId) {
        var props = new AfricasTalkingProperties("http://127.0.0.1:" + server.getAddress().getPort(), "deegee", "the-key", senderId);
        return new AfricasTalkingOtpSender(props, new OtpProperties(Duration.ofMinutes(5), 5, 5));
    }

    @Test
    @DisplayName("sends the code to the number, with the key in the header and the account in the body")
    void sendsTheCode() {
        sender("DEEGEE").send("+256772123456", "482913");

        Seen request = seen.getFirst();
        assertThat(request.path()).isEqualTo("/version1/messaging");
        assertThat(request.apiKey()).isEqualTo("the-key");
        assertThat(request.accept()).isEqualTo("application/json");
        assertThat(request.contentType()).startsWith("application/x-www-form-urlencoded");
        assertThat(request.form()).containsEntry("username", "deegee").containsEntry("to", "+256772123456").containsEntry("from", "DEEGEE");
        assertThat(request.form().get("message")).isEqualTo("Your Deegee code is 482913. It expires in 5 minutes.");
        // The key travels in the header only: a query string or body is logged by far more things.
        assertThat(request.form()).doesNotContainKey("apiKey");
    }

    @Test
    @DisplayName("with no sender ID configured the field is left out rather than sent empty")
    void noSenderId() {
        sender("").send("+256772123456", "111111");
        sender(null).send("+256772123456", "111111");

        assertThat(seen).hasSize(2).allSatisfy(s -> assertThat(s.form()).doesNotContainKey("from"));
    }

    @Test
    @DisplayName("sent, processed and queued all count as sent")
    void acceptedStatuses() {
        for (int code : new int[] {100, 101, 102}) {
            reply = () -> new Reply(201, delivered(code, "ok"));
            sender("").send("+256772123456", "111111");
        }
        assertThat(seen).hasSize(3);
    }

    @Test
    @DisplayName("a refusal Africa's Talking reports in a 2xx body is not mistaken for success")
    void refusedInTheBody() {
        // They answer 201 and put the verdict on the recipient.
        for (int code : new int[] {401, 402, 403, 406, 407, 500, 501, 502}) {
            reply = () -> new Reply(201, delivered(code, "Refused"));
            assertThatThrownBy(() -> sender("").send("+256772123456", "111111"))
                    .as("status code %d", code)
                    .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("SMS_UNAVAILABLE"));
        }
    }

    @Test
    @DisplayName("an empty recipient list, a bad key and an outage all say the code did not go")
    void otherFailures() {
        reply = () -> new Reply(201, "{\"SMSMessageData\":{\"Message\":\"Sent to 0/1\",\"Recipients\":[]}}");
        assertThatThrownBy(() -> sender("").send("+256772123456", "111111")).isInstanceOf(ApiException.class);

        reply = () -> new Reply(401, "The supplied authentication is invalid");
        assertThatThrownBy(() -> sender("").send("+256772123456", "111111"))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("SMS_UNAVAILABLE"));

        reply = () -> new Reply(503, "down");
        assertThatThrownBy(() -> sender("").send("+256772123456", "111111")).isInstanceOf(ApiException.class);

        reply = () -> new Reply(201, "not json at all");
        assertThatThrownBy(() -> sender("").send("+256772123456", "111111")).isInstanceOf(ApiException.class);
    }

    @Test
    @DisplayName("numbers are masked for the log")
    void masking() {
        assertThat(AfricasTalkingOtpSender.masked("+256772123456")).isEqualTo("+256••••••456");
        assertThat(AfricasTalkingOtpSender.masked("123")).isEqualTo("?");
        assertThat(AfricasTalkingOtpSender.masked(null)).isEqualTo("?");
    }
}
