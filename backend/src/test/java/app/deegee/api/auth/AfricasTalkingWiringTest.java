package app.deegee.api.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/**
 * With {@code DEEGEE_SMS_PROVIDER=africastalking} the real sender, not the development one that logs
 * the code, is what the sign-in endpoint uses. Deliberately does not extend the shared test base:
 * that base swaps in a sender that captures codes, which would hide exactly what is checked here.
 *
 * <p>Nothing is listening at the configured address, so every send fails. That is the interesting case.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@TestPropertySource(properties = {
        "deegee.sms.provider=africastalking",
        "deegee.sms.africastalking.base-url=http://127.0.0.1:1",
        "deegee.sms.africastalking.api-key=test-key",
})
class AfricasTalkingWiringTest {

    @Autowired
    MockMvc mvc;

    @Autowired
    OtpSender sender;

    @Test
    @DisplayName("the sender in use is Africa's Talking, not the one that writes the code to the log")
    void realSenderIsWired() {
        assertThat(sender).isInstanceOf(AfricasTalkingOtpSender.class);
    }

    @Test
    @DisplayName("a code that could not be sent says so, and does not use up one of the five requests an hour")
    void failureIsReportedAndNotCounted() throws Exception {
        String phone = "+25677" + String.format("%07d", (int) (Math.random() * 10_000_000));

        // Six attempts is one more than the hourly limit. If a failed send still counted, the sixth
        // would be told "too many codes" for a code that never left the server.
        for (int i = 0; i < 6; i++) {
            mvc.perform(post("/v1/auth/otp").contentType(MediaType.APPLICATION_JSON).content("{\"phone\":\"" + phone + "\"}"))
                    .andExpect(status().isBadGateway())
                    .andExpect(jsonPath("$.code").value("SMS_UNAVAILABLE"));
        }
    }
}
