package stirling.software.SPDF.airgapped;

import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;

/** The offline bearer-token profile must not change authentication outside the F08 API. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnClass(
        name = {
            "org.springframework.security.config.annotation.web.builders.HttpSecurity",
            "org.springframework.security.web.SecurityFilterChain",
            "org.springframework.security.oauth2.server.resource.web.authentication.BearerTokenAuthenticationFilter"
        })
@ConditionalOnProperty(name = "stirling.airgapped.keycloak.enabled", havingValue = "true")
class OfflineKeycloakSecurityConfiguration {

    @Bean
    @Order(0)
    SecurityFilterChain offlineKeycloakPolicyChain(
            HttpSecurity http, OfflineKeycloakIdentity identity) throws Exception {
        String base = AirGappedKeycloakController.API_BASE;
        return http.securityMatcher(base, base + "/**")
                .sessionManagement(
                        sessions -> sessions.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .requestCache(AbstractHttpConfigurer::disable)
                .cors(Customizer.withDefaults())
                // This chain only accepts an explicit Authorization bearer token, never a session
                // cookie.
                .csrf(AbstractHttpConfigurer::disable)
                .formLogin(AbstractHttpConfigurer::disable)
                .httpBasic(AbstractHttpConfigurer::disable)
                .logout(AbstractHttpConfigurer::disable)
                .authorizeHttpRequests(requests -> requests.anyRequest().authenticated())
                .oauth2ResourceServer(server -> server.jwt(jwt -> jwt.decoder(identity.decoder())))
                .build();
    }
}
