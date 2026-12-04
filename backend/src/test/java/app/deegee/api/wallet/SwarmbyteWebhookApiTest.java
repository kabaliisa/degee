package app.deegee.api.wallet;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import app.deegee.api.wallet.MobileMoneyGateway.DisbursementResult;
import app.deegee.api.wallet.SwarmbyteGateway.Lookup;
import app.deegee.api.wallet.SwarmbyteGateway.Outcome;
import app.deegee.api.wallet.SwarmbyteGateway.Scope;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.event.ApplicationEvents;
import org.springframework.test.context.event.RecordApplicationEvents;
import org.springframework.test.web.servlet.ResultActions;

/**
 * Swarmbyte's webhooks are unsigned, so the only question that matters here is whether a stranger
 * who POSTs to the endpoint can get a song for nothing. The answer has to be no, and the reason is
 * that the webhook is never believed: it names a transaction, and Deegee asks Swarmbyte what
 * happened to it.
 *
 * <p>{@link SwarmbyteGateway} is mocked because it is the thing that would talk to Swarmbyte, and
 * nothing here can. What is under test is everything around it: that the question gets asked, that
 * the answer rather than the caller decides, and that no answer means no song.
 */
@TestPropertySource(properties = {
        "deegee.payments.provider=swarmbyte",
        "deegee.payments.swarmbyte.base-url=http://localhost:1",
        "deegee.payments.swarmbyte.api-key=test-key",
        "deegee.payments.swarmbyte.api-secret=test-secret",
        "deegee.payments.swarmbyte.public-url=https://api.example.test",
        "deegee.payments.swarmbyte.webhook-secret=" + SwarmbyteWebhookApiTest.SECRET,
})
@RecordApplicationEvents
class SwarmbyteWebhookApiTest extends StudioTestSupport {

    static final String SECRET = "hook-secret-for-tests";

    @MockitoBean
    SwarmbyteGateway swarmbyte;

    @Autowired
    PaymentIntentRepository intents;

    @Autowired
    ApplicationEvents events;

    private ResultActions hook(String secret, String body) throws Exception {
        return mvc.perform(post("/v1/webhooks/swarmbyte/" + secret).contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private ResultActions hook(String transactionId) throws Exception {
        return hook(SECRET, "{\"event\":\"collection.success\",\"transactionId\":\"" + transactionId + "\",\"status\":\"SUCCESS\"}");
    }

    @Test
    @DisplayName("a webhook to the wrong address is refused, and Swarmbyte is never asked about it")
    void wrongSecretIsRefused() throws Exception {
        hook("not-the-secret", "{\"transactionId\":\"COL_forged\"}").andExpect(status().isNotFound());
        verify(swarmbyte, never()).lookup(any(), any());
    }

    @Test
    @DisplayName("a forged success gets nothing: Swarmbyte is asked, and Swarmbyte says it failed")
    void forgedSuccessIsWorthless() throws Exception {
        String fan = signIn(newPhone());
        String ref = startTopUp(fan, newPhone(), 25_000);
        when(swarmbyte.lookup(Scope.COLLECTIONS, "COL_forged")).thenReturn(new Lookup(Outcome.FAILED, ref, 25_000));

        // The body claims SUCCESS. The answer that counts is the one Swarmbyte gives when asked.
        hook("COL_forged").andExpect(status().isNoContent());

        assertThat(walletBalance(fan)).as("a caller claiming success must not be able to move money").isZero();
    }

    @Test
    @DisplayName("a real payment credits the wallet, on Swarmbyte's word rather than the caller's")
    void verifiedPaymentCredits() throws Exception {
        String fan = signIn(newPhone());
        String ref = startTopUp(fan, newPhone(), 30_000);
        when(swarmbyte.lookup(Scope.COLLECTIONS, "COL_good")).thenReturn(new Lookup(Outcome.PAID, ref, 30_000));

        hook("COL_good").andExpect(status().isNoContent());
        assertThat(walletBalance(fan)).isEqualTo(30_000);

        // Swarmbyte may deliver the same webhook twice. The second one must change nothing.
        hook("COL_good").andExpect(status().isNoContent());
        assertThat(walletBalance(fan)).isEqualTo(30_000);
    }

    @Test
    @DisplayName("a payment for a different amount than was asked for is not awarded")
    void amountMismatchStaysPending() throws Exception {
        String fan = signIn(newPhone());
        String ref = startTopUp(fan, newPhone(), 30_000);
        when(swarmbyte.lookup(Scope.COLLECTIONS, "COL_short")).thenReturn(new Lookup(Outcome.PAID, ref, 500));

        hook("COL_short").andExpect(status().isNoContent());

        assertThat(walletBalance(fan)).isZero();
        assertThat(intents.findByProviderRef(ref).orElseThrow().getStatus()).isEqualTo(PaymentIntent.Status.PENDING);
    }

    @Test
    @DisplayName("PENDING and AMBIGUOUS decide nothing: not credited, and not failed either")
    void undecidedStaysPending() throws Exception {
        String fan = signIn(newPhone());
        String ref = startTopUp(fan, newPhone(), 12_000);

        for (Outcome undecided : new Outcome[] {Outcome.PENDING, Outcome.AMBIGUOUS}) {
            when(swarmbyte.lookup(Scope.COLLECTIONS, "COL_wait")).thenReturn(new Lookup(undecided, ref, 12_000));
            hook("COL_wait").andExpect(status().isNoContent());
        }

        // Money may be on its way or may already have moved. Failing the order would tell a fan
        // their payment didn't happen when it did; crediting it would be guessing.
        assertThat(walletBalance(fan)).isZero();
        assertThat(intents.findByProviderRef(ref).orElseThrow().getStatus()).isEqualTo(PaymentIntent.Status.PENDING);
    }

    @Test
    @DisplayName("a failure Swarmbyte confirms marks the payment failed")
    void confirmedFailureFails() throws Exception {
        String fan = signIn(newPhone());
        String ref = startTopUp(fan, newPhone(), 9_000);
        when(swarmbyte.lookup(Scope.COLLECTIONS, "COL_no")).thenReturn(new Lookup(Outcome.FAILED, ref, 9_000));

        hook("COL_no").andExpect(status().isNoContent());

        assertThat(walletBalance(fan)).isZero();
        assertThat(intents.findByProviderRef(ref).orElseThrow().getStatus()).isEqualTo(PaymentIntent.Status.FAILED);
    }

    @Test
    @DisplayName("if Swarmbyte can't be asked the webhook is refused, so Swarmbyte sends it again")
    void noAnswerAsksForARetry() throws Exception {
        String fan = signIn(newPhone());
        String ref = startTopUp(fan, newPhone(), 12_000);
        when(swarmbyte.lookup(Scope.COLLECTIONS, "COL_later")).thenReturn(Lookup.of(Outcome.UNAVAILABLE));

        hook("COL_later").andExpect(status().isServiceUnavailable());

        assertThat(walletBalance(fan)).isZero();
        assertThat(intents.findByProviderRef(ref).orElseThrow().getStatus()).isEqualTo(PaymentIntent.Status.PENDING);
    }

    @Test
    @DisplayName("a transaction Swarmbyte has never heard of is acknowledged and ignored")
    void unknownTransactionIsIgnored() throws Exception {
        when(swarmbyte.lookup(Scope.COLLECTIONS, "COL_nobody")).thenReturn(Lookup.of(Outcome.NOT_FOUND));
        hook("COL_nobody").andExpect(status().isNoContent());

        // A reference Swarmbyte vouches for but Deegee never issued: also ignored.
        when(swarmbyte.lookup(Scope.COLLECTIONS, "COL_stranger")).thenReturn(new Lookup(Outcome.PAID, "NOT-OURS", 5_000));
        hook("COL_stranger").andExpect(status().isNoContent());
    }

    @Test
    @DisplayName("ids with no known prefix, or no id at all, never reach Swarmbyte")
    void junkIsIgnored() throws Exception {
        hook("../../etc/passwd").andExpect(status().isNoContent());
        hook("SOMETHING_ELSE").andExpect(status().isNoContent());
        hook(SECRET, "{}").andExpect(status().isNoContent());
        hook(SECRET, "{\"transactionId\":42}").andExpect(status().isNoContent());
        mvc.perform(post("/v1/webhooks/swarmbyte/" + SECRET)).andExpect(status().isNoContent());

        verify(swarmbyte, never()).lookup(any(), any());
    }

    @Test
    @DisplayName("a confirmed payout tells the payout service, and a confirmed failure says so too")
    void payoutsAreReported() throws Exception {
        when(swarmbyte.lookup(Scope.DISBURSEMENTS, "DIS_ok")).thenReturn(new Lookup(Outcome.PAID, "PAYOUT-REF-1", 20_000));
        when(swarmbyte.lookup(Scope.DISBURSEMENTS, "DIS_bad")).thenReturn(new Lookup(Outcome.FAILED, "PAYOUT-REF-2", 20_000));

        hook("DIS_ok").andExpect(status().isNoContent());
        hook("DIS_bad").andExpect(status().isNoContent());

        assertThat(events.stream(DisbursementResult.class))
                .containsExactly(new DisbursementResult("PAYOUT-REF-1", true), new DisbursementResult("PAYOUT-REF-2", false));
    }
}
