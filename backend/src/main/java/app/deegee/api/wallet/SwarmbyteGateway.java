package app.deegee.api.wallet;

import app.deegee.api.auth.PhoneNumbers;
import app.deegee.api.common.ApiException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

/**
 * Mobile money through Swarmbyte, who both collect from a fan's phone and pay out to an artist's.
 *
 * <p>Like the other providers, this asks and then stops. A collection prompts the customer's phone
 * and returns; a payout is submitted and returns. Neither call says whether money moved. The answer
 * is found by {@link #lookup}, which asks Swarmbyte over an authenticated connection, and which
 * {@link SwarmbyteWebhookController} calls whenever Swarmbyte says something happened, because
 * Swarmbyte's webhooks are not signed and so cannot be believed on their own.
 *
 * <p><strong>The idempotency key is Deegee's own reference.</strong> Swarmbyte requires one on every
 * collect and disburse. Using the reference, which is unique per payment and stable across retries,
 * means a request that timed out and is sent again cannot charge a fan twice or pay an artist twice.
 *
 * <p><strong>Two tokens, because Swarmbyte scopes them.</strong> A collections token only works on
 * collect routes and a disbursements token only on disburse routes. They live for about three
 * minutes, so each is cached and replaced shortly before it runs out.
 */
@Component("swarmbyte")
class SwarmbyteGateway implements MobileMoneyGateway {

    private static final Logger log = LoggerFactory.getLogger(SwarmbyteGateway.class);
    private static final Duration TIMEOUT = Duration.ofSeconds(20);

    /** Replace a token this long before it expires, so one is never used on its last second. */
    private static final Duration REFRESH_MARGIN = Duration.ofSeconds(30);

    /** Swarmbyte's ids look like COL_d77d719fb8a02101. Anything else never reaches a URL. */
    private static final Pattern TRANSACTION_ID = Pattern.compile("[A-Za-z0-9_-]{1,64}");

    enum Scope {
        COLLECTIONS("collections", "/v1/collect/transactions/"),
        DISBURSEMENTS("disbursements", "/v1/disburse/transactions/");

        final String tokenPath;
        final String statusPath;

        Scope(String tokenPath, String statusPath) {
            this.tokenPath = tokenPath;
            this.statusPath = statusPath;
        }
    }

    /**
     * What Swarmbyte says happened. {@code PENDING} and {@code AMBIGUOUS} are deliberately not
     * outcomes: money may be on its way, or may have moved, and guessing either way means giving away
     * a song or telling an artist their payout failed when it did not.
     */
    enum Outcome { PAID, FAILED, PENDING, AMBIGUOUS, NOT_FOUND, UNAVAILABLE }

    /** A transaction as Swarmbyte reports it. {@code reference} is the one Deegee sent. */
    record Lookup(Outcome outcome, String reference, long amountUgx) {
        static Lookup of(Outcome outcome) {
            return new Lookup(outcome, null, 0);
        }
    }

    private record Token(String value, Instant expiresAt) {}

    private final SwarmbyteProperties props;
    private final PaymentIntentRepository intents;
    private final Clock clock;
    private final RestClient http;
    private final Map<Scope, Token> tokens = new EnumMap<>(Scope.class);

    SwarmbyteGateway(SwarmbyteProperties props, PaymentIntentRepository intents, Clock clock) {
        this.props = props;
        this.intents = intents;
        this.clock = clock;
        // Timeouts rather than the JDK defaults, which are "wait forever": a customer is watching a
        // spinner, and a request thread held by an unresponsive provider is how one outage becomes
        // an outage of everything.
        var factory = new org.springframework.http.client.SimpleClientHttpRequestFactory();
        factory.setConnectTimeout((int) TIMEOUT.toMillis());
        factory.setReadTimeout((int) TIMEOUT.toMillis());
        this.http = RestClient.builder()
                .requestFactory(factory)
                .baseUrl(props.baseUrl())
                .build();
    }

    @Override
    public void requestCollection(PaymentIntent intent) {
        String reference = intent.getProviderRef();
        requireKnownNetwork(intent.getMsisdn());

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("walletAddress", props.wallet());
        body.put("msisdn", digits(intent.getMsisdn()));
        body.put("amount", intent.getAmountUgx());
        body.put("reference", reference);
        body.put("webhookUrl", props.webhookUrl());

        try {
            Map<?, ?> data = data(post(Scope.COLLECTIONS, "/v1/collect", reference, body));
            String transactionId = text(data, "transactionId");
            if (transactionId == null) throw new IllegalStateException("response had no transactionId");
            if ("FAILED".equalsIgnoreCase(text(data, "status"))) {
                // Refused on the spot (their provider said no before the phone was even prompted).
                // Nobody has been charged, and the customer is waiting, so say so now.
                log.error("Swarmbyte refused collection for ref {} straight away", reference);
                throw collectionUnavailable();
            }
            // Kept for the log and for a human looking a payment up in Swarmbyte's dashboard.
            // Settlement does not depend on it: the status endpoint hands the reference back.
            intent.rememberProviderToken(transactionId);
            intents.save(intent);
            log.info("Swarmbyte collection requested: ref {}, UGX {}, transaction {}",
                    reference, intent.getAmountUgx(), transactionId);
        } catch (ApiException e) {
            throw e;
        } catch (Exception e) {
            log.error("Swarmbyte collection failed for ref {}: {}", reference, describe(e));
            throw collectionUnavailable();
        }
    }

    @Override
    public void requestDisbursement(String providerRef, String msisdn, long amountUgx) {
        requireKnownNetwork(msisdn);

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("walletAddress", props.wallet());
        body.put("msisdn", digits(msisdn));
        body.put("amount", amountUgx);
        body.put("reference", providerRef);
        body.put("webhookUrl", props.webhookUrl());
        // The PIN is in the body and the body is never logged.
        body.put("pin", props.pin());

        try {
            Map<?, ?> data = data(post(Scope.DISBURSEMENTS, "/v1/disburse", providerRef, body));
            log.info("Swarmbyte payout requested: ref {}, UGX {}, transaction {}",
                    providerRef, amountUgx, text(data, "transactionId"));
        } catch (RestClientResponseException e) {
            log.error("Swarmbyte payout failed for ref {}: {}", providerRef, describe(e));
            if (e.getStatusCode().value() == 400 && mentionsBalance(e)) {
                // Swarmbyte pays out of a wallet Deegee has to fill, and an empty wallet is the most
                // likely reason a payout fails once the integration works at all. Whoever approves
                // withdrawals is the one who can fix it, so say exactly what to do.
                throw new ApiException(HttpStatus.BAD_GATEWAY, "PAYOUT_WALLET_EMPTY",
                        "The Swarmbyte wallet doesn’t have enough to send this payout and its fee. "
                                + "Add money to the wallet, then approve the withdrawal again.");
            }
            throw payoutUnavailable();
        } catch (Exception e) {
            // Unlike a collection, nobody is watching. The withdrawal stays where it was and the
            // ledger still says the money is owed, which is the correct state to be stuck in.
            log.error("Swarmbyte payout failed for ref {}: {}", providerRef, describe(e));
            throw payoutUnavailable();
        }
    }

    /**
     * Asks Swarmbyte what happened to a transaction. This, not any webhook, is what decides whether
     * a fan gets their song or an artist is told they were paid.
     */
    Lookup lookup(Scope scope, String transactionId) {
        if (transactionId == null || !TRANSACTION_ID.matcher(transactionId).matches()) {
            return Lookup.of(Outcome.NOT_FOUND);
        }
        try {
            Map<?, ?> data = data(get(scope, scope.statusPath + transactionId));
            Outcome outcome = outcomeOf(text(data, "status"));
            if (outcome == Outcome.PENDING && !"PENDING".equalsIgnoreCase(text(data, "status"))) {
                // A status this code has never seen. Treated as still pending, the safe direction,
                // but loudly, because a new value usually means a new kind of failure.
                log.warn("Swarmbyte transaction {} has an unrecognised status '{}'",
                        transactionId, text(data, "status"));
            }
            if (outcome == Outcome.FAILED) {
                log.info("Swarmbyte transaction {} failed: {}", transactionId, text(data, "failureReason"));
            }
            return new Lookup(outcome, text(data, "reference"), number(data == null ? null : data.get("amount")));
        } catch (RestClientResponseException e) {
            if (e.getStatusCode().value() == 404) return Lookup.of(Outcome.NOT_FOUND);
            log.error("Swarmbyte status lookup for {} failed: {}", transactionId, describe(e));
            return Lookup.of(Outcome.UNAVAILABLE);
        } catch (Exception e) {
            log.error("Swarmbyte status lookup for {} failed: {}", transactionId, describe(e));
            return Lookup.of(Outcome.UNAVAILABLE);
        }
    }

    /** Only SUCCESS is paid. FAILED is failed. Everything else is "not decided yet". */
    static Outcome outcomeOf(String status) {
        if (status == null) return Outcome.PENDING;
        return switch (status.toUpperCase(Locale.ROOT)) {
            case "SUCCESS" -> Outcome.PAID;
            case "FAILED" -> Outcome.FAILED;
            case "AMBIGUOUS" -> Outcome.AMBIGUOUS;
            default -> Outcome.PENDING;
        };
    }

    // --- HTTP -------------------------------------------------------------------------------

    private Map<?, ?> post(Scope scope, String path, String idempotencyKey, Map<String, Object> body) {
        return withToken(scope, bearer -> http.post().uri(path)
                .headers(h -> {
                    h.setBearerAuth(bearer);
                    h.set("X-Idempotency-Key", idempotencyKey);
                })
                .contentType(MediaType.APPLICATION_JSON)
                .body(body)
                .retrieve().body(Map.class));
    }

    private Map<?, ?> get(Scope scope, String path) {
        return withToken(scope, bearer -> http.get().uri(path)
                .headers(h -> h.setBearerAuth(bearer))
                .retrieve().body(Map.class));
    }

    private interface Call {
        Map<?, ?> run(String bearer);
    }

    /** Runs a call with a valid token, and once more with a fresh one if Swarmbyte says it expired. */
    private Map<?, ?> withToken(Scope scope, Call call) {
        try {
            return call.run(token(scope));
        } catch (RestClientResponseException e) {
            if (e.getStatusCode().value() != 401) throw e;
            forget(scope);
            return call.run(token(scope));
        }
    }

    private synchronized String token(Scope scope) {
        Instant now = clock.instant();
        Token cached = tokens.get(scope);
        if (cached != null && now.isBefore(cached.expiresAt().minus(REFRESH_MARGIN))) return cached.value();

        Map<?, ?> response = http.post().uri("/v1/oauth/" + scope.tokenPath + "/token")
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of(
                        "grant_type", "client_credentials",
                        "client_id", props.apiKey(),
                        "client_secret", props.apiSecret()))
                .retrieve().body(Map.class);
        String value = text(response, "access_token");
        if (value == null) throw new IllegalStateException("token response had no access_token");
        long seconds = response.get("expires_in") == null ? 180 : number(response.get("expires_in"));
        tokens.put(scope, new Token(value, now.plusSeconds(seconds)));
        return value;
    }

    private synchronized void forget(Scope scope) {
        tokens.remove(scope);
    }

    // --- Small helpers ----------------------------------------------------------------------

    /** Swarmbyte wants 256772123456, where Deegee stores +256772123456. */
    private static String digits(String stored) {
        return stored.replace("+", "");
    }

    private static void requireKnownNetwork(String msisdn) {
        if (PhoneNumbers.provider(msisdn).isEmpty()) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "UNSUPPORTED_NETWORK",
                    "That number isn’t MTN or Airtel. Those are the two networks Deegee can reach.");
        }
    }

    private static Map<?, ?> data(Map<?, ?> response) {
        if (response == null || !(response.get("data") instanceof Map<?, ?> data)) {
            throw new IllegalStateException("response had no data object");
        }
        return data;
    }

    private static String text(Map<?, ?> map, String key) {
        if (map == null) return null;
        Object value = map.get(key);
        return value instanceof String s && !s.isBlank() ? s : null;
    }

    private static long number(Object value) {
        return value instanceof Number n ? n.longValue() : 0L;
    }

    private static boolean mentionsBalance(RestClientResponseException e) {
        String body = e.getResponseBodyAsString().toLowerCase(Locale.ROOT);
        return body.contains("insufficient") || body.contains("balance");
    }

    /** What to log about a failure: the status and Swarmbyte's own words, never the request. */
    private static String describe(Exception e) {
        if (e instanceof RestClientResponseException r) {
            String body = r.getResponseBodyAsString();
            return r.getStatusCode().value() + " " + (body.length() > 300 ? body.substring(0, 300) : body);
        }
        return e.toString();
    }

    private static ApiException collectionUnavailable() {
        // The customer is waiting on a screen, so this has to surface now rather than leaving them
        // watching a spinner for a PIN prompt that was never sent.
        return new ApiException(HttpStatus.BAD_GATEWAY, "PAYMENT_UNAVAILABLE",
                "Mobile money isn’t responding right now. Your money has not moved — try again in a minute.");
    }

    private static ApiException payoutUnavailable() {
        return new ApiException(HttpStatus.BAD_GATEWAY, "PAYOUT_UNAVAILABLE",
                "Couldn’t reach mobile money to send this payout. It has not been sent.");
    }
}
