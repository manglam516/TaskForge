package com.taskforge.identity;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

import com.taskforge.api.Page;
import com.taskforge.api.Problem;
import com.taskforge.config.RuntimeProperties;
import jakarta.persistence.EntityManager;
import jakarta.validation.Validator;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

@Service
class IdentityService implements SmartInitializingSingleton {
    record Credentials(@NotBlank @Email @Size(max = 254) String email,
                       @NotBlank @Size(min = 12, max = 72) String password) {}
    record Token(String accessToken, String tokenType, int expiresIn) {}

    private final RuntimeProperties runtime;
    private final Accounts accounts;
    private final JdbcClient sql;
    private final EntityManager em;
    private final PasswordEncoder passwords;
    private final JwtEncoder encoder;
    private final TransactionTemplate transactions;
    private final Validator validator;
    private final String dummyHash;

    @Value("${TASKFORGE_ADMIN_EMAIL:}")
    private String adminEmail;
    @Value("${TASKFORGE_ADMIN_PASSWORD:}")
    private String adminPassword;

    IdentityService(Accounts accounts, JdbcClient sql, EntityManager em, PasswordEncoder passwords,
                    JwtEncoder encoder, TransactionTemplate transactions, Validator validator,
                    RuntimeProperties runtime) {
        this.runtime = runtime;
        this.accounts = accounts;
        this.sql = sql;
        this.em = em;
        this.passwords = passwords;
        this.encoder = encoder;
        this.transactions = transactions;
        this.validator = validator;
        this.dummyHash = passwords.encode(UUID.randomUUID().toString());
    }

    @Override
    public void afterSingletonsInstantiated() {
        if (runtime.role() == RuntimeProperties.Role.WORKER || (adminEmail.isEmpty() && adminPassword.isEmpty())) return;
        var credentials = new Credentials(adminEmail, adminPassword);
        if (!validator.validate(credentials).isEmpty()) {
            throw new IllegalStateException("Invalid bootstrap credentials");
        }
        create(credentials, "ADMIN");
        adminPassword = null;
    }

    Account.View register(Credentials input) {
        return create(input, "USER");
    }

    private Account.View create(Credentials input, String role) {
        String email = input.email().toLowerCase(Locale.ROOT);
        checkPassword(input.password());
        String hash = passwords.encode(input.password());
        return transactions.execute(tx -> {
            // Serialize initial provisioning across instances without promoting an existing user.
            if (role.equals("ADMIN")) {
                sql.sql("LOCK TABLE users IN SHARE ROW EXCLUSIVE MODE").update();
                if (sql.sql("SELECT EXISTS (SELECT 1 FROM users WHERE role='ADMIN')").query(Boolean.class).single()) {
                    return null;
                }
            }
            var id = sql.sql("""
                    INSERT INTO users(email,password_hash,role) VALUES (?,?,?)
                    ON CONFLICT (email) DO NOTHING RETURNING id
                    """).params(email, hash, role).query(Long.class).optional();
            if (id.isEmpty()) throw new Problem(409, "EMAIL_CONFLICT", "Email unavailable.");
            sql.sql("INSERT INTO job_capacity(user_id) VALUES (?)").param(id.get()).update();
            return current(id.get());
        });
    }

    private void checkPassword(String password) {
        if (password.getBytes(StandardCharsets.UTF_8).length > 72 || password.indexOf(0) >= 0) {
            throw Problem.invalid("Password must fit in 72 UTF-8 bytes.");
        }
    }

    Token login(Credentials input) {
        checkPassword(input.password());
        var account = accounts.findByEmail(input.email().toLowerCase(Locale.ROOT)).orElse(null);
        if (!passwords.matches(input.password(), account == null ? dummyHash : account.passwordHash) || account == null) {
            throw new Problem(401, "INVALID_CREDENTIALS", "Invalid email or password.");
        }
        if (!account.active()) throw new Problem(403, "ACCOUNT_DISABLED", "Account disabled.");
        Instant now = Instant.now();
        var claims = JwtClaimsSet.builder().issuer("taskforge").audience(java.util.List.of("taskforge-api"))
                .subject(Long.toString(account.id)).issuedAt(now).expiresAt(now.plusSeconds(3600))
                .id(UUID.randomUUID().toString()).build();
        var header = JwsHeader.with(MacAlgorithm.HS256).build();
        return new Token(encoder.encode(JwtEncoderParameters.from(header, claims)).getTokenValue(), "Bearer", 3600);
    }

    Account.View current(long id) {
        return accounts.findById(id).orElseThrow(Problem::missing).view();
    }

    Account.View changeStatus(long id, String status) {
        validateStatus(status);
        return transactions.execute(tx -> {
            if (sql.sql("UPDATE users SET status=?, updated_at=clock_timestamp() WHERE id=?")
                    .params(status, id).update() != 1) throw Problem.missing();
            return current(id);
        });
    }

    private void validateStatus(String status) {
        if (status == null || !Set.of("ACTIVE", "DISABLED").contains(status)) {
            throw Problem.invalid("Expected ACTIVE or DISABLED.");
        }
    }

    Page<Account.View> list(String status, int offset, int limit) {
        Page.check(offset, limit);
        if (status != null) validateStatus(status);
        String where = " FROM Account a WHERE (:status IS NULL OR a.status = :status)";
        var rows = em.createQuery("SELECT a" + where + " ORDER BY a.createdAt DESC, a.id DESC", Account.class)
                .setParameter("status", status).setFirstResult(offset).setMaxResults(limit).getResultList();
        long total = em.createQuery("SELECT count(a)" + where, Long.class).setParameter("status", status).getSingleResult();
        return new Page<>(rows.stream().map(Account::view).toList(), offset, limit, total);
    }
}
