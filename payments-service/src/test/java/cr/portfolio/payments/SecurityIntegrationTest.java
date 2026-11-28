package cr.portfolio.payments;

import static cr.portfolio.payments.security.TestTokens.CREATE;
import static cr.portfolio.payments.security.TestTokens.QUERY;
import static org.assertj.core.api.Assertions.assertThat;

import cr.portfolio.payments.domain.Account;
import cr.portfolio.payments.domain.Currency;
import cr.portfolio.payments.repository.AccountRepository;
import cr.portfolio.payments.security.TestTokens;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

/**
 * OAuth2 con JWT: la API acepta solo tokens firmados por el emisor configurado, vigentes y para la audiencia
 * {@code payments-api}; y cada operación pide su rol: {@code pagos:crear} para crear, {@code pagos:consultar} para leer.
 * Los errores salen como {@code application/problem+json}, igual que el resto de la API.
 */
class SecurityIntegrationTest extends AbstractIntegrationTest {

    @Autowired AccountRepository accounts;

    // ---- 401: sin token o con un token que no vale ----

    @Test
    void withoutTokenPaymentsAndAccountsAnswer401() {
        var anonymous = anonymous();

        assertUnauthorized(anonymous.exchange("/payments", HttpMethod.POST, json(validPayment(), null), Map.class));
        assertUnauthorized(anonymous.getForEntity("/payments/" + UUID.randomUUID(), Map.class));
        assertUnauthorized(anonymous.getForEntity("/accounts/" + UUID.randomUUID(), Map.class));
        assertUnauthorized(anonymous.exchange("/accounts", HttpMethod.POST,
                json(Map.of("ownerName", "Ana", "currency", "CRC", "initialBalance", 0), null), Map.class));
    }

    @Test
    void tokenSignedWithAnotherKeyIs401() {
        assertUnauthorized(getPayment(TestTokens.builder("merchant-backend", CREATE, QUERY).signedWithAnotherKey().sign()));
    }

    @Test
    void expiredTokenIs401() {
        // Más de un minuto: Spring Security tolera 60 s de diferencia de reloj por defecto.
        assertUnauthorized(getPayment(TestTokens.builder("merchant-backend", CREATE, QUERY).expiredAgo(Duration.ofMinutes(5)).sign()));
    }

    @Test
    void tokenFromAnotherIssuerIs401() {
        assertUnauthorized(getPayment(TestTokens.builder("merchant-backend", CREATE, QUERY)
                .issuer("http://otro-emisor.test/realms/payments").sign()));
    }

    @Test
    void tokenForAnotherAudienceIs401() {
        assertUnauthorized(getPayment(TestTokens.builder("merchant-backend", CREATE, QUERY).audience("otra-api").sign()));
    }

    @Test
    void garbageTokenIs401() {
        assertUnauthorized(getPayment("esto-no-es-un-jwt"));
    }

    // ---- 403: token válido, rol que no alcanza ----

    @Test
    void queryOnlyClientCannotCreatePaymentsOrAccounts() {
        var token = TestTokens.token("merchant-solo-consulta", QUERY);

        assertForbidden(rest.exchange("/payments", HttpMethod.POST, json(validPayment(), token), Map.class));
        assertForbidden(rest.exchange("/accounts", HttpMethod.POST,
                json(Map.of("ownerName", "Ana", "currency", "CRC", "initialBalance", 0), token), Map.class));
    }

    @Test
    void createOnlyClientCannotReadPaymentsOrAccounts() {
        var token = TestTokens.token("merchant-solo-crear", CREATE);
        var account = accounts.save(Account.open("Ana", Currency.CRC, 100));

        assertForbidden(getPayment(token));
        assertForbidden(rest.exchange("/accounts/" + account.getId(), HttpMethod.GET, json(null, token), Map.class));
    }

    @Test
    void tokenWithoutRolesIsForbiddenEverywhere() {
        var token = TestTokens.token("merchant-sin-roles");

        assertForbidden(getPayment(token));
        assertForbidden(rest.exchange("/payments", HttpMethod.POST, json(validPayment(), token), Map.class));
    }

    // ---- lo que sí pasa ----

    @Test
    void queryOnlyClientReadsAndCreateOnlyClientCreates() {
        var from = accounts.save(Account.open("Origen", Currency.CRC, 10_000));
        var to = accounts.save(Account.open("Destino", Currency.CRC, 0));

        var created = rest.exchange("/payments", HttpMethod.POST,
                json(paymentBody(from, to, 100, "CRC"), TestTokens.token("merchant-solo-crear", CREATE), "seg-" + from.getId()),
                Map.class);
        assertThat(created.getStatusCode()).isEqualTo(HttpStatus.CREATED);

        var read = rest.exchange("/payments/" + created.getBody().get("id"), HttpMethod.GET,
                json(null, TestTokens.token("merchant-solo-consulta", QUERY)), Map.class);
        assertThat(read.getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    void healthPrometheusAndApiDocsAreOpenWithoutToken() {
        var anonymous = anonymous();

        assertThat(anonymous.getForEntity("/actuator/health", String.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        // En las pruebas el registro de Prometheus no se arma salvo con @AutoConfigureObservability (ver
        // MetricsIntegrationTest): aquí puede responder 404, lo que importa es que no pida token.
        assertThat(anonymous.getForEntity("/actuator/prometheus", String.class).getStatusCode())
                .isNotIn(HttpStatus.UNAUTHORIZED, HttpStatus.FORBIDDEN);
        assertThat(anonymous.getForEntity("/v3/api-docs", String.class).getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    void webhookIsNotBehindJwtButBehindItsSignature() {
        // Sin token: no es el 401 de OAuth2 sino el de la firma HMAC del proveedor.
        var response = anonymous().exchange("/webhooks/provider", HttpMethod.POST,
                json("{\"eventId\":\"e\",\"type\":\"payment.confirmed\",\"paymentId\":\"" + UUID.randomUUID() + "\"}", null),
                Map.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(response.getBody()).containsEntry("type", "urn:payments:problem:invalid-signature");
    }

    // ---- ayudas ----

    private ResponseEntity<Map> getPayment(String token) {
        return rest.exchange("/payments/" + UUID.randomUUID(), HttpMethod.GET, json(null, token), Map.class);
    }

    private Map<String, Object> validPayment() {
        return Map.of("sourceAccountId", UUID.randomUUID(), "destinationAccountId", UUID.randomUUID(),
                "amount", 100, "currency", "CRC");
    }

    private static HttpEntity<Object> json(Object body, String token) {
        return json(body, token, "seg-" + UUID.randomUUID());
    }

    private static HttpEntity<Object> json(Object body, String token, String idempotencyKey) {
        var headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("Idempotency-Key", idempotencyKey);
        if (token != null) {
            headers.setBearerAuth(token);
        }
        return new HttpEntity<>(body, headers);
    }

    private static void assertUnauthorized(ResponseEntity<Map> response) {
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(response.getHeaders().getFirst(HttpHeaders.WWW_AUTHENTICATE)).startsWith("Bearer");
        assertThat(response.getHeaders().getContentType()).isNotNull();
        assertThat(response.getHeaders().getContentType().toString()).startsWith("application/problem+json");
        assertThat(response.getBody()).containsEntry("type", "urn:payments:problem:unauthorized");
    }

    private static void assertForbidden(ResponseEntity<Map> response) {
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(response.getHeaders().getContentType()).isNotNull();
        assertThat(response.getHeaders().getContentType().toString()).startsWith("application/problem+json");
        assertThat(response.getBody()).containsEntry("type", "urn:payments:problem:forbidden");
    }
}
