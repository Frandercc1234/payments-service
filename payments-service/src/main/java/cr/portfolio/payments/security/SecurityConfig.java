package cr.portfolio.payments.security;

import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;

/**
 * La API como servidor de recursos OAuth2: cada pedido trae un JWT de Keycloak (client credentials del backend del
 * comercio). La firma, el vencimiento, el emisor y la audiencia los valida Spring Security con lo configurado en
 * {@code spring.security.oauth2.resourceserver.jwt} (application.yml); los roles salen del claim {@code roles}.
 *
 * <p>Sin sesión ni CSRF: no hay navegador ni cookies, cada pedido se autentica solo con su token.
 * Solo para el proceso web: el relay (perfil {@code relay}) no tiene servidor HTTP.
 */
@Configuration
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
public class SecurityConfig {

    public static final String CREATE = "pagos:crear";
    public static final String QUERY = "pagos:consultar";

    @Bean
    SecurityFilterChain api(HttpSecurity http, ProblemSecurityHandlers problems) throws Exception {
        return http
                .csrf(AbstractHttpConfigurer::disable)
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> auth
                        // Abiertos: el healthcheck de Docker/Kubernetes, Prometheus (solo dentro de la red) y la
                        // documentación de la API. El webhook tiene su propia autenticación: la firma HMAC del proveedor.
                        .requestMatchers("/actuator/health", "/actuator/health/**", "/actuator/info", "/actuator/prometheus")
                        .permitAll()
                        .requestMatchers("/v3/api-docs", "/v3/api-docs/**", "/swagger-ui.html", "/swagger-ui/**").permitAll()
                        .requestMatchers(HttpMethod.POST, "/webhooks/provider").permitAll()
                        .requestMatchers("/error").permitAll()
                        .requestMatchers(HttpMethod.POST, "/payments", "/accounts").hasAuthority(CREATE)
                        .requestMatchers(HttpMethod.GET, "/payments/**", "/accounts/**").hasAuthority(QUERY)
                        .anyRequest().authenticated())
                .oauth2ResourceServer(o -> o
                        .jwt(Customizer.withDefaults())
                        .authenticationEntryPoint(problems)
                        .accessDeniedHandler(problems))
                .exceptionHandling(e -> e.authenticationEntryPoint(problems).accessDeniedHandler(problems))
                .build();
    }
}
