package app.deegee.api.wallet;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Credentials and endpoint for Swarmbyte, the Kampala mobile money provider that both collects and
 * pays out.
 *
 * @param baseUrl       https://core.swarmbyte.com
 * @param apiKey        the merchant API key, sent as {@code client_id} when asking for a token
 * @param apiSecret     the merchant API secret, sent as {@code client_secret}; never leaves the server
 * @param wallet        which Swarmbyte wallet collections land in and payouts are drawn from. Their
 *                      examples call it {@code main}.
 * @param pin           the disbursement PIN set in their dashboard. Without it no payout can leave,
 *                      which makes it the second thing to guard after the secret.
 * @param publicUrl     where Swarmbyte can reach this API from the internet, no trailing slash. Their
 *                      webhooks must be HTTPS to a host that really serves the route.
 * @param webhookSecret a long random string that becomes part of the webhook's address. Swarmbyte
 *                      does not sign its webhooks, so an unguessable path is the only thing that
 *                      keeps strangers from poking the endpoint (the endpoint also believes nothing
 *                      it is told; see {@link SwarmbyteWebhookController}).
 */
@ConfigurationProperties("deegee.payments.swarmbyte")
public record SwarmbyteProperties(String baseUrl, String apiKey, String apiSecret, String wallet, String pin,
                                  String publicUrl, String webhookSecret) {

    /** The address Swarmbyte is told to call back, or blank when it cannot be built yet. */
    public String webhookUrl() {
        if (publicUrl == null || publicUrl.isBlank() || webhookSecret == null || webhookSecret.isBlank()) return "";
        String base = publicUrl.endsWith("/") ? publicUrl.substring(0, publicUrl.length() - 1) : publicUrl;
        return base + "/v1/webhooks/swarmbyte/" + webhookSecret;
    }
}
