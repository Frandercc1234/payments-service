package cr.portfolio.payments.config;

import io.swagger.v3.oas.models.Components;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.security.SecurityRequirement;
import io.swagger.v3.oas.models.security.SecurityScheme;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class OpenApiConfig {

    private static final String BEARER = "bearer-jwt";

    @Bean
    OpenAPI paymentsOpenApi() {
        return new OpenAPI()
                .info(new Info()
                        .title("payments-service")
                        .version("0.1.0")
                        .description("""
                                Servicio de pagos de portafolio: cuentas, pagos idempotentes con ledger de doble entrada \
                                y webhook de un proveedor simulado. Los montos son enteros en centavos (CRC o USD). \
                                No mueve dinero real. Cada pedido lleva un JWT de Keycloak (client credentials): \
                                pagos:crear para crear cuentas y pagos, pagos:consultar para leerlos. El webhook se \
                                autentica con su firma HMAC, no con JWT."""))
                .components(new Components().addSecuritySchemes(BEARER, new SecurityScheme()
                        .type(SecurityScheme.Type.HTTP).scheme("bearer").bearerFormat("JWT")))
                .addSecurityItem(new SecurityRequirement().addList(BEARER));
    }
}
