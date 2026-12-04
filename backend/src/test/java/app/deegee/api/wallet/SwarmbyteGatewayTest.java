package app.deegee.api.wallet;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import app.deegee.api.auth.PhoneNumbers;
import app.deegee.api.common.ApiException;
import app.deegee.api.wallet.SwarmbyteGateway.Lookup;
import app.deegee.api.wallet.SwarmbyteGateway.Outcome;
import app.deegee.api.wallet.SwarmbyteGateway.Scope;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

/**
 * The outbound half: what Deegee actually sends Swarmbyte, against a stand-in server that records it.
 * Swarmbyte's own docs are the specification, so each assertion here is a line from them.
 */
class SwarmbyteGatewayTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    record Seen(String method, String path, String authorization, String idempotencyKey, Map<?, ?> body) {}

    record Reply(int status, String body) {}

    private HttpServer server;
    private final List<Seen> seen = new ArrayList<>();
    private final Map<String, Function<Seen, Reply>> routes = new ConcurrentHashMap<>();
    private PaymentIntentRepository intents;
    private SwarmbyteGateway gateway;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            byte[] raw = exchange.getRequestBody().readAllBytes();
            Map<?, ?> body = raw.length == 0 ? null : JSON.readValue(raw, Map.class);
            Seen request = new Seen(exchange.getRequestMethod(), exchange.getRequestURI().getPath(),
                    exchange.getRequestHeaders().getFirst("Authorization"),
                    exchange.getRequestHeaders().getFirst("X-Idempotency-Key"), body);
            synchronized (seen) {
                seen.add(request);
            }
            Function<Seen, Reply> route = routes.get(request.method() + " " + request.path());
            Reply reply = route == null ? new Reply(404, "{\"message\":\"no route\"}") : route.apply(request);
            byte[] out = reply.body().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(reply.status(), out.length == 0 ? -1 : out.length);
            if (out.length > 0) exchange.getResponseBody().write(out);
            exchange.close();
        });
        server.start();

        // The usual happy answers; individual tests replace the ones they care about.
        routes.put("POST /v1/oauth/collections/token", r -> new Reply(200, token("collections-token")));
        routes.put("POST /v1/oauth/disbursements/token", r -> new Reply(200, token("disbursements-token")));
        routes.put("POST /v1/collect", r -> new Reply(202, accepted("COL_abc123", "PENDING")));
        routes.put("POST /v1/disburse", r -> new Reply(202, accepted("DIS_def456", "PENDING")));

        intents = mock(PaymentIntentRepository.class);
        var props = new SwarmbyteProperties("http://127.0.0.1:" + server.getAddress().getPort(),
                "the-key", "the-secret", "main", "4321", "https://api.example.test/", "hook-secret");
        gateway = new SwarmbyteGateway(props, intents, Clock.systemUTC());
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private static String token(String value) {
        return "{\"access_token\":\"" + value + "\",\"token_type\":\"bearer\",\"expires_in\":180}";
    }

    private static String accepted(String id, String status) {
        return "{\"status\":\"success\",\"message\":\"ok\",\"data\":{\"transactionId\":\"" + id + "\",\"status\":\""
                + status + "\",\"provider\":\"MTN\"}}";
    }

    private static String transaction(String status, String reference, long amount) {
        return "{\"status\":\"success\",\"data\":{\"status\":\"" + status + "\",\"reference\":\"" + reference
                + "\",\"amount\":" + amount + ",\"failureReason\":null}}";
    }

    private PaymentIntent intent(String ref, long amount) {
        return new PaymentIntent(UUID.randomUUID(), PhoneNumbers.Provider.MTN_MOMO, "+256772123456", amount, ref,
                UUID.randomUUID().toString(), Instant.now());
    }

    private List<Seen> requestsTo(String path) {
        synchronized (seen) {
            return seen.stream().filter(s -> s.path().equals(path)).toList();
        }
    }

    @Test
    @DisplayName("a collection asks for a token, then sends what Swarmbyte's docs say to send")
    void collectionRequest() {
        PaymentIntent intent = intent("REF-1", 2_000);

        gateway.requestCollection(intent);

        Seen token = requestsTo("/v1/oauth/collections/token").getFirst();
        assertThat(token.body().get("grant_type")).isEqualTo("client_credentials");
        assertThat(token.body().get("client_id")).isEqualTo("the-key");
        assertThat(token.body().get("client_secret")).isEqualTo("the-secret");

        Seen collect = requestsTo("/v1/collect").getFirst();
        assertThat(collect.authorization()).isEqualTo("Bearer collections-token");
        // The reference doubles as the idempotency key, so a retried request cannot charge twice.
        assertThat(collect.idempotencyKey()).isEqualTo("REF-1");
        assertThat(collect.body().get("reference")).isEqualTo("REF-1");
        assertThat(collect.body().get("walletAddress")).isEqualTo("main");
        assertThat(collect.body().get("amount")).isEqualTo(2_000);
        // 256772123456, not +256772123456.
        assertThat(collect.body().get("msisdn")).isEqualTo("256772123456");
        assertThat(collect.body().get("webhookUrl"))
                .isEqualTo("https://api.example.test/v1/webhooks/swarmbyte/hook-secret");

        // The id Swarmbyte gives is kept on the intent for whoever has to look it up by hand.
        assertThat(intent.getProviderToken()).isEqualTo("COL_abc123");
        verify(intents).save(intent);
    }

    @Test
    @DisplayName("tokens are reused until they are about to expire, one per scope")
    void tokensAreCached() {
        gateway.requestCollection(intent("REF-1", 2_000));
        gateway.requestCollection(intent("REF-2", 2_000));
        gateway.requestDisbursement("PAYOUT-1", "+256772123456", 10_000);
        gateway.requestDisbursement("PAYOUT-2", "+256772123456", 10_000);

        assertThat(requestsTo("/v1/oauth/collections/token")).hasSize(1);
        assertThat(requestsTo("/v1/oauth/disbursements/token")).hasSize(1);
    }

    @Test
    @DisplayName("a token Swarmbyte says has expired is replaced and the call is tried once more")
    void expiredTokenIsReplaced() {
        int[] calls = {0};
        routes.put("POST /v1/collect", r -> ++calls[0] == 1
                ? new Reply(401, "{\"message\":\"Token expired\"}")
                : new Reply(202, accepted("COL_second", "PENDING")));
        PaymentIntent intent = intent("REF-1", 2_000);

        gateway.requestCollection(intent);

        assertThat(requestsTo("/v1/oauth/collections/token")).hasSize(2);
        assertThat(intent.getProviderToken()).isEqualTo("COL_second");
    }

    @Test
    @DisplayName("a payout uses the disbursements token, carries the PIN, and never the collections token")
    void payoutRequest() {
        gateway.requestDisbursement("PAYOUT-1", "+256752123456", 50_000);

        Seen disburse = requestsTo("/v1/disburse").getFirst();
        assertThat(disburse.authorization()).isEqualTo("Bearer disbursements-token");
        assertThat(disburse.idempotencyKey()).isEqualTo("PAYOUT-1");
        assertThat(disburse.body().get("pin")).isEqualTo("4321");
        assertThat(disburse.body().get("amount")).isEqualTo(50_000);
        assertThat(disburse.body().get("msisdn")).isEqualTo("256752123456");
        assertThat(disburse.body().get("reference")).isEqualTo("PAYOUT-1");
        assertThat(requestsTo("/v1/oauth/collections/token")).isEmpty();
    }

    @Test
    @DisplayName("an empty wallet is reported as an empty wallet, so whoever approves knows what to fix")
    void emptyWallet() {
        routes.put("POST /v1/disburse", r -> new Reply(400,
                "{\"statusCode\":400,\"message\":\"Insufficient wallet balance. Available: 1000, required: 103000\"}"));

        assertThatThrownBy(() -> gateway.requestDisbursement("PAYOUT-1", "+256772123456", 100_000))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("PAYOUT_WALLET_EMPTY"));
    }

    @Test
    @DisplayName("any other payout failure says the payout was not sent")
    void payoutFailure() {
        routes.put("POST /v1/disburse", r -> new Reply(403, "{\"message\":\"Your account is not verified. Please complete KYC.\"}"));

        assertThatThrownBy(() -> gateway.requestDisbursement("PAYOUT-1", "+256772123456", 100_000))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("PAYOUT_UNAVAILABLE"));
    }

    @Test
    @DisplayName("a collection Swarmbyte refuses on the spot is reported to the waiting customer")
    void refusedCollection() {
        routes.put("POST /v1/collect", r -> new Reply(202, accepted("COL_nope", "FAILED")));
        PaymentIntent intent = intent("REF-1", 2_000);

        assertThatThrownBy(() -> gateway.requestCollection(intent))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("PAYMENT_UNAVAILABLE"));
        verify(intents, never()).save(any());
    }

    @Test
    @DisplayName("a collection that errors is reported, not left spinning")
    void erroredCollection() {
        routes.put("POST /v1/collect", r -> new Reply(403, "{\"message\":\"IP not allowlisted\"}"));

        assertThatThrownBy(() -> gateway.requestCollection(intent("REF-1", 2_000)))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("PAYMENT_UNAVAILABLE"));
    }

    @Test
    @DisplayName("a number that isn't MTN or Airtel is turned away before Swarmbyte is called")
    void unsupportedNetwork() {
        PaymentIntent intent = new PaymentIntent(UUID.randomUUID(), PhoneNumbers.Provider.MTN_MOMO, "+254712345678",
                2_000, "REF-1", UUID.randomUUID().toString(), Instant.now());

        assertThatThrownBy(() -> gateway.requestCollection(intent))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("UNSUPPORTED_NETWORK"));
        assertThat(requestsTo("/v1/collect")).isEmpty();
    }

    @Test
    @DisplayName("looking a transaction up asks the right route with the right token and reads the reference back")
    void lookupPaid() {
        routes.put("GET /v1/collect/transactions/COL_abc123", r -> new Reply(200, transaction("SUCCESS", "REF-1", 2_000)));

        Lookup lookup = gateway.lookup(Scope.COLLECTIONS, "COL_abc123");

        assertThat(lookup).isEqualTo(new Lookup(Outcome.PAID, "REF-1", 2_000));
        assertThat(requestsTo("/v1/collect/transactions/COL_abc123").getFirst().authorization())
                .isEqualTo("Bearer collections-token");
    }

    @Test
    @DisplayName("payout lookups use the disbursements route and token")
    void lookupPayout() {
        routes.put("GET /v1/disburse/transactions/DIS_def456", r -> new Reply(200, transaction("FAILED", "PAYOUT-1", 20_000)));

        assertThat(gateway.lookup(Scope.DISBURSEMENTS, "DIS_def456"))
                .isEqualTo(new Lookup(Outcome.FAILED, "PAYOUT-1", 20_000));
        assertThat(requestsTo("/v1/disburse/transactions/DIS_def456").getFirst().authorization())
                .isEqualTo("Bearer disbursements-token");
    }

    @Test
    @DisplayName("only SUCCESS is paid, only FAILED is failed, and anything else is not decided")
    void statusMapping() {
        assertThat(SwarmbyteGateway.outcomeOf("SUCCESS")).isEqualTo(Outcome.PAID);
        assertThat(SwarmbyteGateway.outcomeOf("success")).isEqualTo(Outcome.PAID);
        assertThat(SwarmbyteGateway.outcomeOf("FAILED")).isEqualTo(Outcome.FAILED);
        assertThat(SwarmbyteGateway.outcomeOf("AMBIGUOUS")).isEqualTo(Outcome.AMBIGUOUS);
        assertThat(SwarmbyteGateway.outcomeOf("PENDING")).isEqualTo(Outcome.PENDING);
        // A value nobody has documented must never pay out a song, or fail an order that may be fine.
        assertThat(SwarmbyteGateway.outcomeOf("SOMETHING_NEW")).isEqualTo(Outcome.PENDING);
        assertThat(SwarmbyteGateway.outcomeOf(null)).isEqualTo(Outcome.PENDING);
    }

    @Test
    @DisplayName("an unknown transaction is not-found, an outage is unavailable, and a bad id never leaves the building")
    void lookupFailures() {
        assertThat(gateway.lookup(Scope.COLLECTIONS, "COL_missing").outcome()).isEqualTo(Outcome.NOT_FOUND);

        routes.put("GET /v1/collect/transactions/COL_down", r -> new Reply(500, "{\"message\":\"boom\"}"));
        assertThat(gateway.lookup(Scope.COLLECTIONS, "COL_down").outcome()).isEqualTo(Outcome.UNAVAILABLE);

        int before = requestsTo("/v1/collect/transactions/../../x").size();
        assertThat(gateway.lookup(Scope.COLLECTIONS, "../../x").outcome()).isEqualTo(Outcome.NOT_FOUND);
        assertThat(gateway.lookup(Scope.COLLECTIONS, null).outcome()).isEqualTo(Outcome.NOT_FOUND);
        assertThat(requestsTo("/v1/collect/transactions/../../x")).hasSize(before);
    }
}
