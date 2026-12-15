package com.infralab.security;

import com.infralab.entity.User;
import java.io.Serializable;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Collection;
import java.util.HexFormat;
import java.util.UUID;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.AuthenticatedPrincipal;
import org.springframework.security.core.authority.SimpleGrantedAuthority;

public record SessionPrincipal(UUID userId, String passwordVersion) implements AuthenticatedPrincipal, Serializable {
    public static SessionPrincipal from(User user) {
        return new SessionPrincipal(user.getId(), fingerprint(user.getPasswordHash()));
    }

    public boolean matches(User user) {
        return passwordVersion.equals(fingerprint(user.getPasswordHash()));
    }

    @Override
    public String getName() {
        return userId.toString();
    }

    public Authentication authentication(Collection<String> roles) {
        var authorities = roles.stream().map(role -> new SimpleGrantedAuthority("ROLE_" + role)).toList();
        return UsernamePasswordAuthenticationToken.authenticated(this, null, authorities);
    }

    private static String fingerprint(String passwordHash) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(passwordHash.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is unavailable", exception);
        }
    }
}
