package app.deegee.api.wallet;

import app.deegee.api.common.ApiException;
import app.deegee.api.wallet.MobileMoneyGateway.CollectionResult;
import app.deegee.api.wallet.MobileMoneyGateway.DisbursementResult;
import app.deegee.api.wallet.SwarmbyteGateway.Lookup;
import app.deegee.api.wallet.SwarmbyteGateway.Outcome;
import app.deegee.api.wallet.SwarmbyteGateway.Scope;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * Where Swarmbyte says a collection or payout changed state.
 *
 * <p><strong>Nothing this endpoint is told is believed.</strong> Swarmbyte's webhooks carry no
 * signature, no HMAC and no shared secret, so anyone who finds the address can send one claiming any
 * transaction succeeded. The webhook is therefore treated as a nudge and nothing more: it names a
 * transaction, and Deegee then asks Swarmbyte directly, with its own token, what happened to it. That
 * answer is what moves money, and it also hands back the reference Deegee sent, which is how the
 * right order or withdrawal is found. The webhook body carries no reference of its own.
 *
 * <p>That makes a forged webhook worthless. The worst it can do is make Deegee ask Swarmbyte about
 * a transaction, and Swarmbyte's answer is the truth. The unguessable path segment is only there so
 * strangers are not invited to try; it is not what the safety rests on.
 *
 * <p>Status codes matter here because Swarmbyte may retry on anything that is not a 2xx. A question
 * Swarmbyte answered, even with "no such transaction" or "still pending", is acknowledged. A question
 * that could not be asked (Swarmbyte down, IP not allowlisted) is not, so the nudge is sent again.
 */
@RestController
@RequestMapping("/v1/webhooks")
@ConditionalOnExpression("'${deegee.payments.provider:mock}' == 'swarmbyte' "
        + "or '${deegee.payments.payout-provider:${deegee.payments.provider:mock}}' == 'swarmbyte'")
class SwarmbyteWebhookController {

    private static final Logger log = LoggerFactory.getLogger(SwarmbyteWebhookController.class);

    private final SwarmbyteGateway swarmbyte;
    private final SwarmbyteProperties props;
    private final TopUpService topUps;
    private final PaymentIntentRepository intents;
    private final ApplicationEventPublisher events;

    SwarmbyteWebhookController(SwarmbyteGateway swarmbyte, SwarmbyteProperties props, TopUpService topUps,
                               PaymentIntentRepository intents, ApplicationEventPublisher events) {
        this.swarmbyte = swarmbyte;
        this.props = props;
        this.topUps = topUps;
        this.intents = intents;
        this.events = events;
    }

    @PostMapping("/swarmbyte/{secret}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void notification(@PathVariable String secret, @RequestBody(required = false) Map<String, Object> body) {
        if (!secretMatches(secret)) {
            // Not found rather than forbidden: a wrong guess learns nothing about whether the
            // endpoint exists.
            throw ApiException.notFound("Webhook");
        }
        Object claimed = body == null ? null : body.get("transactionId");
        if (!(claimed instanceof String transactionId)) {
            log.warn("Swarmbyte webhook with no transactionId");
            return;
        }

        // The id's own prefix picks the route, not the body's "type" field: the body is what
        // we are declining to believe.
        Scope scope = transactionId.startsWith("COL_") ? Scope.COLLECTIONS
                : transactionId.startsWith("DIS_") ? Scope.DISBURSEMENTS : null;
        if (scope == null) {
            log.warn("Swarmbyte webhook for an id with an unknown prefix: {}", transactionId);
            return;
        }

        // The decision. Not what the caller said -- what Swarmbyte says when asked.
        Lookup lookup = swarmbyte.lookup(scope, transactionId);
        switch (lookup.outcome()) {
            case UNAVAILABLE -> throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "LOOKUP_UNAVAILABLE",
                    "Could not check that transaction; try again.");
            case NOT_FOUND -> log.warn("Swarmbyte webhook for a transaction Swarmbyte does not know: {}", transactionId);
            case PENDING -> log.info("Swarmbyte {} is still pending", transactionId);
            case AMBIGUOUS -> log.error("Swarmbyte {} is AMBIGUOUS: money may or may not have moved. "
                    + "Left unsettled; check it in the Swarmbyte dashboard.", transactionId);
            case PAID, FAILED -> settle(scope, transactionId, lookup);
        }
    }

    private void settle(Scope scope, String transactionId, Lookup lookup) {
        if (lookup.reference() == null) {
            log.error("Swarmbyte {} has no reference, so it cannot be matched to anything", transactionId);
            return;
        }
        boolean paid = lookup.outcome() == Outcome.PAID;
        log.info("Swarmbyte verified {} (ref {}): {}", transactionId, lookup.reference(), paid ? "paid" : "not paid");

        if (scope == Scope.DISBURSEMENTS) {
            events.publishEvent(new DisbursementResult(lookup.reference(), paid));
            return;
        }

        PaymentIntent intent = intents.findByProviderRef(lookup.reference()).orElse(null);
        if (intent == null) {
            log.warn("Swarmbyte {} names reference {}, which is not a payment Deegee started", transactionId, lookup.reference());
            return;
        }
        if (paid && lookup.amountUgx() != intent.getAmountUgx()) {
            // Never award a song for a different amount than the one asked for. Leaving the intent
            // pending is the safe failure: the money is with Swarmbyte and a person can sort it out.
            log.error("Swarmbyte {} collected UGX {} but ref {} asked for UGX {}; leaving it pending",
                    transactionId, lookup.amountUgx(), lookup.reference(), intent.getAmountUgx());
            return;
        }
        topUps.onCollectionResult(new CollectionResult(lookup.reference(), paid));
    }

    /** Constant-time, and closed when no secret is configured so a blank setting cannot match. */
    private boolean secretMatches(String given) {
        String expected = props.webhookSecret();
        if (expected == null || expected.isBlank() || given == null) return false;
        return MessageDigest.isEqual(given.getBytes(StandardCharsets.UTF_8), expected.getBytes(StandardCharsets.UTF_8));
    }
}
