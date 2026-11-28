package cr.portfolio.notifications;

import cr.portfolio.notifications.security.TestTokens;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.web.client.RestTemplateBuilder;
import org.springframework.http.HttpHeaders;
import org.springframework.http.client.ClientHttpRequestInterceptor;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.RabbitMQContainer;

/**
 * PostgreSQL y RabbitMQ reales (Testcontainers), compartidos por todas las pruebas de integración.
 * Se arrancan una sola vez en un bloque estático: Spring cachea el contexto entre clases de prueba y
 * un contenedor que se detiene y se recrea dejaría al contexto apuntando a un puerto que ya no existe.
 *
 * <p>Cada pedido de {@link #rest} lleva por defecto el token de un comercio con los dos roles ({@link TestTokens}), salvo que
 * traiga su propio {@code Authorization}; {@link #anonymous()} da un cliente sin token.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
public abstract class AbstractIntegrationTest {

    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");
    static final RabbitMQContainer RABBIT = new RabbitMQContainer("rabbitmq:3.13-management-alpine");

    static {
        POSTGRES.start();
        RABBIT.start();
    }

    @Autowired
    protected TestRestTemplate rest;

    private static final ClientHttpRequestInterceptor DEFAULT_TOKEN = (request, body, execution) -> {
        if (!request.getHeaders().containsKey(HttpHeaders.AUTHORIZATION)) {
            request.getHeaders().setBearerAuth(TestTokens.merchant());
        }
        return execution.execute(request, body);
    };

    @BeforeEach
    void authenticateByDefault() {
        var interceptors = rest.getRestTemplate().getInterceptors();
        if (!interceptors.contains(DEFAULT_TOKEN)) {
            interceptors.add(DEFAULT_TOKEN);
        }
    }

    protected TestRestTemplate anonymous() {
        return new TestRestTemplate(new RestTemplateBuilder().rootUri(rest.getRootUri()));
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.rabbitmq.host", RABBIT::getHost);
        registry.add("spring.rabbitmq.port", RABBIT::getAmqpPort);
        registry.add("spring.rabbitmq.username", RABBIT::getAdminUsername);
        registry.add("spring.rabbitmq.password", RABBIT::getAdminPassword);
        // Reintentos rápidos para que las pruebas de la DLQ no tarden segundos de más.
        registry.add("spring.rabbitmq.listener.simple.retry.initial-interval", () -> "100ms");
        registry.add("spring.rabbitmq.listener.simple.retry.multiplier", () -> "1.0");
        TestTokens.register(registry);
    }
}
