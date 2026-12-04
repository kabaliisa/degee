package app.deegee.api.auth;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Africa's Talking, who send Deegee's sign-in codes by SMS.
 *
 * @param baseUrl  https://api.africastalking.com. Their sandbox answers on the same host when the
 *                 username is {@code sandbox}; the setting exists so a stand-in can be pointed at in tests.
 * @param username the application's username in their dashboard, or {@code sandbox} while testing
 * @param apiKey   generated in the dashboard under Settings. It is shown once, and it can send SMS
 *                 on the account's balance, so it stays on the server like every other secret.
 * @param senderId an approved alphanumeric sender ID, such as the app's name, or blank to send from
 *                 their shared route. A sender ID has to be registered with them first (their
 *                 support says one to three working days), and an unapproved one is refused.
 */
@ConfigurationProperties("deegee.sms.africastalking")
public record AfricasTalkingProperties(String baseUrl, String username, String apiKey, String senderId) {}
