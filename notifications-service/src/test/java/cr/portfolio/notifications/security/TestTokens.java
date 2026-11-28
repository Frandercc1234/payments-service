package cr.portfolio.notifications.security;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import org.springframework.test.context.DynamicPropertyRegistry;

/**
 * Tokens JWT firmados de verdad para las pruebas, sin Keycloak.
 *
 * <p>Se genera un par de claves RSA al cargar la clase y la clave pública se sirve como JWKS desde un servidor HTTP
 * del propio JDK. El servicio la descarga por {@code jwk-set-uri}, igual que la descarga de Keycloak en el stack: el camino
 * de validación (firma, expiración, emisor, audiencia y roles) es el mismo que en producción.
 *
 * <p>Los tokens imitan los de Keycloak con los mappers del realm {@code payments}: el emisor del realm, la audiencia
 * {@code notifications-api}, el cliente en {@code azp} y los roles en un claim {@code roles} de primer nivel.
 */
public final class TestTokens {

    public static final String ISSUER = "http://issuer.test/realms/payments";
    public static final String AUDIENCE = "notifications-api";
    public static final String CREATE = "pagos:crear";
    public static final String QUERY = "pagos:consultar";

    private static final RSAKey KEY = generate("clave-de-prueba");
    private static final RSAKey OTHER_KEY = generate("clave-ajena");
    private static final String JWKS_URI = startJwksServer();

    private TestTokens() {
    }

    /** Las propiedades de Spring Security que apuntan la API al JWKS y al emisor de prueba. */
    public static void register(DynamicPropertyRegistry registry) {
        registry.add("spring.security.oauth2.resourceserver.jwt.jwk-set-uri", () -> JWKS_URI);
        registry.add("spring.security.oauth2.resourceserver.jwt.issuer-uri", () -> ISSUER);
    }

    /** El backend de un comercio con los dos roles: lo que usan por defecto las pruebas de integración. */
    public static String merchant() {
        return token("merchant-backend", CREATE, QUERY);
    }

    public static String token(String clientId, String... roles) {
        return builder(clientId, roles).sign();
    }

    public static Builder builder(String clientId, String... roles) {
        return new Builder(clientId, List.of(roles));
    }

    public static final class Builder {
        private final String clientId;
        private final List<String> roles;
        private String issuer = ISSUER;
        private String audience = AUDIENCE;
        private Instant expiresAt = Instant.now().plus(Duration.ofMinutes(5));
        private RSAKey key = KEY;

        private Builder(String clientId, List<String> roles) {
            this.clientId = clientId;
            this.roles = roles;
        }

        public Builder issuer(String issuer) { this.issuer = issuer; return this; }
        public Builder audience(String audience) { this.audience = audience; return this; }
        public Builder expiredAgo(Duration ago) { this.expiresAt = Instant.now().minus(ago); return this; }
        public Builder signedWithAnotherKey() { this.key = OTHER_KEY; return this; }

        public String sign() {
            var now = Instant.now();
            var claims = new JWTClaimsSet.Builder()
                    .issuer(issuer)
                    .audience(audience)
                    .subject("service-account-" + clientId)
                    .claim("azp", clientId)
                    .claim("roles", roles)
                    .issueTime(Date.from(now.minus(Duration.ofMinutes(10))))
                    .expirationTime(Date.from(expiresAt))
                    .build();
            var jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(key.getKeyID()).build(), claims);
            try {
                jwt.sign(new RSASSASigner(key));
            } catch (JOSEException e) {
                throw new IllegalStateException(e);
            }
            return jwt.serialize();
        }
    }

    private static RSAKey generate(String keyId) {
        try {
            return new RSAKeyGenerator(2048).keyID(keyId).generate();
        } catch (JOSEException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Solo la clave pública de KEY: un token firmado con OTHER_KEY no tiene con qué validarse. */
    private static String startJwksServer() {
        try {
            var body = new JWKSet(KEY.toPublicJWK()).toString().getBytes(StandardCharsets.UTF_8);
            var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/certs", exchange -> {
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                try (var out = exchange.getResponseBody()) {
                    out.write(body);
                }
            });
            server.start();
            return "http://127.0.0.1:" + server.getAddress().getPort() + "/certs";
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
