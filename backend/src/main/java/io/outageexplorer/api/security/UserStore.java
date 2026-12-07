package io.outageexplorer.api.security;

import io.outageexplorer.api.AppProperties;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;

/**
 * The seeded accounts, one per persona. Passwords are hashed with BCrypt at startup and only
 * the hash is kept in memory. A real deployment would replace this class with an identity
 * provider; nothing outside it knows where users come from.
 */
@Component
public class UserStore {

    private record Account(AppUser user, String passwordHash) {}

    private final PasswordEncoder encoder = new BCryptPasswordEncoder();
    private final Map<String, Account> accounts = new HashMap<>();
    /** Compared against when the username is unknown, so both failures cost one BCrypt check. */
    private final String dummyHash = encoder.encode("no-such-user");

    public UserStore(AppProperties properties) {
        for (AppProperties.SeedUser seed : properties.auth().users()) {
            if (seed.password() == null || seed.password().isBlank()) {
                throw new IllegalStateException("Seeded user " + seed.username() + " has no password configured");
            }
            AppUser user = new AppUser(seed.username(), Role.valueOf(seed.role().toUpperCase(Locale.ROOT)));
            accounts.put(seed.username(), new Account(user, encoder.encode(seed.password())));
        }
    }

    public Optional<AppUser> authenticate(String username, String password) {
        Account account = username == null ? null : accounts.get(username);
        boolean matches = encoder.matches(password == null ? "" : password,
                account == null ? dummyHash : account.passwordHash());
        return account != null && matches ? Optional.of(account.user()) : Optional.empty();
    }
}
