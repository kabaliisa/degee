package app.deegee.api.auth;

import app.deegee.api.common.ApiException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Primary;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.client.RestClient;

/**
 * Sends the sign-in code as an SMS through Africa's Talking.
 *
 * <p>Switched on with {@code DEEGEE_SMS_PROVIDER=africastalking}; without it the development sender
 * only writes the code to the log, which means nobody but a person reading the server log can sign in.
 *
 * <p>If the SMS cannot be sent, this throws. {@link OtpService#requestCode} runs in a transaction, so
 * the throw also undoes the code it had just stored: the person is told the code did not go, and the
 * failed attempt does not count against their five requests an hour.
 *
 * <p><strong>The code is never logged.</strong> It is a credential for the next five minutes, and the
 * server log is read by more people and tools than the person it was meant for. Logs carry the last
 * digits of the number and what Africa's Talking answered.
 */
@Component
@Primary
@ConditionalOnProperty(name = "deegee.sms.provider", havingValue = "africastalking")
class AfricasTalkingOtpSender implements OtpSender {

    private static final Logger log = LoggerFactory.getLogger(AfricasTalkingOtpSender.class);
    private static final Duration TIMEOUT = Duration.ofSeconds(15);

    /** 100 processed, 101 sent, 102 queued. Everything else is a refusal. */
    private static final List<Integer> ACCEPTED = List.of(100, 101, 102);

    private final AfricasTalkingProperties props;
    private final OtpProperties otp;
    private final RestClient http;

    AfricasTalkingOtpSender(AfricasTalkingProperties props, OtpProperties otp) {
        this.props = props;
        this.otp = otp;
        // A person is staring at a "sending code" screen. Fifteen seconds, not the JDK's forever.
        var factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout((int) TIMEOUT.toMillis());
        factory.setReadTimeout((int) TIMEOUT.toMillis());
        this.http = RestClient.builder().requestFactory(factory).baseUrl(props.baseUrl()).build();
    }

    @Override
    public void send(String phone, String code) {
        MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
        form.add("username", props.username());
        form.add("to", phone);
        form.add("message", "Your Deegee code is " + code + ". It expires in " + otp.ttl().toMinutes() + " minutes.");
        if (props.senderId() != null && !props.senderId().isBlank()) form.add("from", props.senderId());

        try {
            Map<?, ?> response = http.post().uri("/version1/messaging")
                    .header("apiKey", props.apiKey())
                    .accept(MediaType.APPLICATION_JSON)
                    .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                    .body(form)
                    .retrieve().body(Map.class);

            Map<?, ?> recipient = firstRecipient(response);
            int statusCode = recipient.get("statusCode") instanceof Number n ? n.intValue() : -1;
            if (!ACCEPTED.contains(statusCode)) {
                // 403 is a number Africa's Talking will not deliver to, 402 is a sender ID that has not been
                // approved, 406 is a recipient who has blocked promotional messages. Each wants a different
                // fix, so the log carries their own words and the person gets a retry.
                log.error("Africa's Talking refused the SMS to {}: {} {}", masked(phone), statusCode, recipient.get("status"));
                throw unavailable();
            }
            log.info("Sign-in code sent to {} ({})", masked(phone), recipient.get("status"));
        } catch (ApiException e) {
            throw e;
        } catch (Exception e) {
            log.error("Could not send a sign-in code to {}: {}", masked(phone), e.toString());
            throw unavailable();
        }
    }

    private static Map<?, ?> firstRecipient(Map<?, ?> response) {
        if (response != null && response.get("SMSMessageData") instanceof Map<?, ?> data
                && data.get("Recipients") instanceof List<?> recipients
                && !recipients.isEmpty() && recipients.getFirst() instanceof Map<?, ?> first) {
            return first;
        }
        // An empty Recipients list is how Africa's Talking says "I did not send it" without an HTTP error.
        throw new IllegalStateException("no recipient in the response");
    }

    /** +256772123456 becomes +256•••••456: enough to find a user's request, not enough to dial them. */
    static String masked(String phone) {
        if (phone == null || phone.length() < 7) return "?";
        return phone.substring(0, 4) + "•".repeat(phone.length() - 7) + phone.substring(phone.length() - 3);
    }

    private static ApiException unavailable() {
        return new ApiException(HttpStatus.BAD_GATEWAY, "SMS_UNAVAILABLE",
                "We couldn’t send your code. Check the number and try again in a minute.");
    }
}
