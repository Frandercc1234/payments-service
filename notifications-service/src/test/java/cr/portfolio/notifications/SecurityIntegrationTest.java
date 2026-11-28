package cr.portfolio.notifications;

import static cr.portfolio.notifications.security.TestTokens.CREATE;
import static cr.portfolio.notifications.security.TestTokens.QUERY;
import static org.assertj.core.api.Assertions.assertThat;

import cr.portfolio.notifications.security.TestTokens;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

/**
 * OAuth2 con JWT en el servicio de notificaciones: {@code GET /notifications} pide un token del emisor configurado,
 * vigente, para la audiencia {@code notifications-api} y con el rol {@code pagos:consultar}.
 */
class SecurityIntegrationTest extends AbstractIntegrationTest {

    private final String path = "/notifications?paymentId=" + UUID.randomUUID();

    @Test
    void withoutTokenIs401() {
        assertUnauthorized(anonymous().getForEntity(path, Map.class));
    }

    @Test
    void invalidTokensAre401() {
        assertUnauthorized(get(TestTokens.builder("merchant-backend", QUERY).signedWithAnotherKey().sign()));
        assertUnauthorized(get(TestTokens.builder("merchant-backend", QUERY).expiredAgo(Duration.ofMinutes(5)).sign()));
        assertUnauthorized(get(TestTokens.builder("merchant-backend", QUERY).issuer("http://otro-emisor.test/realms/payments").sign()));
        assertUnauthorized(get(TestTokens.builder("merchant-backend", QUERY).audience("payments-api").sign()));
    }

    @Test
    void createOnlyClientIs403() {
        var response = get(TestTokens.token("merchant-solo-crear", CREATE));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(response.getHeaders().getContentType().toString()).startsWith("application/problem+json");
        assertThat(response.getBody()).containsEntry("type", "urn:notifications:problem:forbidden");
    }

    @Test
    void queryOnlyClientReads() {
        var response = rest.exchange(path, HttpMethod.GET, entity(TestTokens.token("merchant-solo-consulta", QUERY)), List.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    void healthIsOpenWithoutToken() {
        assertThat(anonymous().getForEntity("/actuator/health", String.class).getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    private ResponseEntity<Map> get(String token) {
        return rest.exchange(path, HttpMethod.GET, entity(token), Map.class);
    }

    private static HttpEntity<Void> entity(String token) {
        var headers = new HttpHeaders();
        headers.setBearerAuth(token);
        return new HttpEntity<>(headers);
    }

    private static void assertUnauthorized(ResponseEntity<Map> response) {
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(response.getHeaders().getFirst(HttpHeaders.WWW_AUTHENTICATE)).startsWith("Bearer");
        assertThat(response.getHeaders().getContentType().toString()).startsWith("application/problem+json");
        assertThat(response.getBody()).containsEntry("type", "urn:notifications:problem:unauthorized");
    }
}
