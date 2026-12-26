package com.taskforge.identity;

import java.time.Duration;
import java.util.Base64;
import java.util.List;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;

import com.taskforge.config.RuntimeProperties;
import com.taskforge.api.Problem;
import com.taskforge.api.Problems;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpMethod;
import org.springframework.security.core.AuthenticationException;
import org.springframework.transaction.TransactionException;
import org.springframework.security.authentication.DisabledException;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.core.*;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.security.oauth2.server.resource.InvalidBearerTokenException;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.SecurityFilterChain;

@Configuration
class SecurityConfig {
    // AuthenticationServiceException is rethrown by the bearer filter instead of reaching our entry point.
    private static final class AccountLookupFailure extends AuthenticationException {
        AccountLookupFailure() {
            super("Account lookup unavailable");
        }
    }

    @Bean
    PasswordEncoder passwords() {
        return new BCryptPasswordEncoder(12);
    }

    @Bean
    SecretKey signingKey(Environment environment) {
        byte[] bytes = Base64.getDecoder().decode(environment.getRequiredProperty("TASKFORGE_JWT_SECRET"));
        if (bytes.length < 32) throw new IllegalStateException("JWT key requires at least 32 random bytes");
        return new SecretKeySpec(bytes, "HmacSHA256");
    }

    @Bean
    JwtEncoder encoder(SecretKey key) {
        return NimbusJwtEncoder.withSecretKey(key).algorithm(MacAlgorithm.HS256).build();
    }

    @Bean
    JwtDecoder decoder(SecretKey key) {
        var decoder = NimbusJwtDecoder.withSecretKey(key).macAlgorithm(MacAlgorithm.HS256).build();
        decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(
                new JwtTimestampValidator(Duration.ZERO), new JwtIssuerValidator("taskforge"),
                token -> token.getExpiresAt() != null && token.getSubject() != null
                        && token.getAudience() != null && token.getAudience().contains("taskforge-api")
                        ? OAuth2TokenValidatorResult.success()
                        : OAuth2TokenValidatorResult.failure(new OAuth2Error("invalid_token"))));
        return decoder;
    }

    @Bean
    @org.springframework.core.annotation.Order(1)
    SecurityFilterChain monitoring(HttpSecurity http, Environment environment) throws Exception {
        int port = environment.getProperty("management.server.port", Integer.class, -1);
        if (environment.matchesProfiles("monitoring") && (port < 1 || port > 65535
                || port == environment.getProperty("server.port", Integer.class, 8080))) {
            throw new IllegalStateException("Monitoring requires a distinct private port");
        }
        return http.securityMatcher("/actuator/prometheus")
                .authorizeHttpRequests(auth -> auth.anyRequest().access((authentication, context) ->
                        new org.springframework.security.authorization.AuthorizationDecision(
                                environment.matchesProfiles("monitoring") && context.getRequest().getLocalPort() == port)))
                .build();
    }

    @Bean
    SecurityFilterChain security(HttpSecurity http, Problems problems, Accounts accounts,
                                 RuntimeProperties runtime) throws Exception {
        if (!runtime.servesApi()) {
            return http.authorizeHttpRequests(auth -> auth.requestMatchers("/actuator/health").permitAll()
                    .anyRequest().denyAll()).build();
        }
        AuthenticationEntryPoint unauthorized = (request, response, error) -> {
            if (error instanceof DisabledException) {
                problems.write(request, response, new Problem(403, "ACCOUNT_DISABLED", "Account disabled."));
            } else if (error instanceof AccountLookupFailure) {
                problems.write(request, response, Problems.unavailable());
            } else {
                response.setHeader("WWW-Authenticate", "Bearer");
                problems.write(request, response, new Problem(401, "UNAUTHORIZED", "Valid bearer token required."));
            }
        };
        return http.csrf(csrf -> csrf.disable())
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .requestCache(cache -> cache.disable())
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers(HttpMethod.POST, "/api/v1/auth/register", "/api/v1/auth/login").permitAll()
                        .requestMatchers("/actuator", "/actuator/**").permitAll()
                        .requestMatchers("/api/v1/admin/**").hasRole("ADMIN")
                        .anyRequest().authenticated())
                .exceptionHandling(errors -> errors.authenticationEntryPoint(unauthorized)
                        .accessDeniedHandler((req, res, e) -> problems.write(req, res,
                                new Problem(403, "FORBIDDEN", "Insufficient privileges."))))
                .oauth2ResourceServer(oauth -> oauth.authenticationEntryPoint(unauthorized)
                        .jwt(jwt -> jwt.jwtAuthenticationConverter(token -> {
                            try {
                                var account = accounts.findById(Long.parseLong(token.getSubject()))
                                        .orElseThrow(() -> new InvalidBearerTokenException("Unknown subject"));
                                if (!account.active()) throw new DisabledException("Account disabled");
                                return new JwtAuthenticationToken(token,
                                        List.of(new SimpleGrantedAuthority("ROLE_" + account.role)));
                            } catch (NumberFormatException invalid) {
                                throw new InvalidBearerTokenException("Invalid subject");
                            } catch (DataAccessException | TransactionException unavailable) {
                                throw new AccountLookupFailure();
                            }
                        }))).build();
    }
}
