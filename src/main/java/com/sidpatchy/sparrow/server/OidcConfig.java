package com.sidpatchy.sparrow.server;

import java.net.URI;
import java.time.Duration;
import java.util.Map;

record OidcConfig(
        String issuer,
        String clientId,
        String clientSecret,
        URI redirectUri,
        String allowedGroup,
        String adminGroup,
        Duration credentialLifetime) {
    OidcConfig {
        if (endpoint(issuer).getQuery() != null)
            throw new IllegalArgumentException("Issuer cannot contain query parameters");
        endpoint(redirectUri.toString());
        if (!"/auth/oidc/callback".equals(redirectUri.getPath())
                && !redirectUri.getPath().endsWith("/auth/oidc/callback")) {
            throw new IllegalArgumentException("OIDC redirect URI must end in /auth/oidc/callback");
        }
        if (redirectUri.getQuery() != null
                || clientId.isBlank()
                || clientSecret.isBlank()
                || credentialLifetime.isNegative()
                || credentialLifetime.isZero()) {
            throw new IllegalArgumentException("Invalid OIDC configuration");
        }
    }

    @Override
    public String toString() {
        return "OidcConfig[issuer="
                + issuer
                + ", clientId="
                + clientId
                + ", redirectUri="
                + redirectUri
                + "]";
    }

    static OidcConfig configured(Map<String, String> env) {
        String issuer = env.get("SPARROW_OIDC_ISSUER");
        if (issuer == null || issuer.isBlank()) {
            if (env.containsKey("SPARROW_OIDC_CLIENT_ID")
                    || env.containsKey("SPARROW_OIDC_CLIENT_SECRET")
                    || env.containsKey("SPARROW_OIDC_REDIRECT_URI"))
                throw new IllegalArgumentException("Set SPARROW_OIDC_ISSUER");
            return null;
        }
        int days = Integer.parseInt(env.getOrDefault("SPARROW_OIDC_CREDENTIAL_TTL_DAYS", "30"));
        if (days < 1 || days > 365)
            throw new IllegalArgumentException("OIDC credential lifetime must be 1–365 days");
        return new OidcConfig(
                issuer,
                required(env, "SPARROW_OIDC_CLIENT_ID"),
                required(env, "SPARROW_OIDC_CLIENT_SECRET"),
                URI.create(required(env, "SPARROW_OIDC_REDIRECT_URI")),
                env.getOrDefault("SPARROW_OIDC_ALLOWED_GROUP", ""),
                env.getOrDefault("SPARROW_OIDC_ADMIN_GROUP", ""),
                Duration.ofDays(days));
    }

    static URI endpoint(String value) {
        URI uri = URI.create(value);
        boolean loopback =
                "http".equals(uri.getScheme())
                        && ("localhost".equals(uri.getHost())
                                || "127.0.0.1".equals(uri.getHost())
                                || "[::1]".equals(uri.getHost()));
        if ((!loopback && !"https".equals(uri.getScheme()))
                || uri.getHost() == null
                || uri.getUserInfo() != null
                || uri.getFragment() != null) {
            throw new IllegalArgumentException(
                    "OIDC endpoints must use HTTPS (HTTP loopback permitted)");
        }
        return uri;
    }

    private static String required(Map<String, String> env, String name) {
        String value = env.get(name);
        if (value == null || value.isBlank()) throw new IllegalArgumentException("Set " + name);
        return value;
    }
}
