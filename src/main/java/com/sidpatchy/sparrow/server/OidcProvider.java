package com.sidpatchy.sparrow.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jwt.JWTParser;
import com.nimbusds.oauth2.sdk.id.ClientID;
import com.nimbusds.oauth2.sdk.id.Issuer;
import com.nimbusds.openid.connect.sdk.Nonce;
import com.nimbusds.openid.connect.sdk.validators.IDTokenValidator;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;

/** Authentik's provider discovery, authorization-code exchange and access-token introspection. */
final class OidcProvider {
    record Identity(String subject, String preferredUsername, String email, Set<String> groups) {}

    record DeviceChallenge(
            String providerCode,
            String userCode,
            String verificationUri,
            String verificationUriComplete,
            int expiresIn,
            int interval) {}

    static final class OAuthError extends IOException {
        final String code;

        OAuthError(String code) {
            super("OIDC provider rejected request");
            this.code = code;
        }
    }

    private record Metadata(
            URI authorize,
            URI token,
            URI userinfo,
            URI introspect,
            URI jwks,
            URI device,
            long expires) {}

    private final OidcConfig config;
    private final HttpClient http =
            HttpClient.newBuilder()
                    .connectTimeout(Duration.ofSeconds(5))
                    .followRedirects(HttpClient.Redirect.NEVER)
                    .build();
    private volatile Metadata cached;

    OidcProvider(OidcConfig config) {
        this.config = config;
    }

    void validate() throws Exception {
        metadata();
    }

    private synchronized Metadata metadata() throws Exception {
        if (cached != null && cached.expires() > System.currentTimeMillis()) return cached;
        String url = config.issuer().replaceFirst("/$", "") + "/.well-known/openid-configuration";
        JsonNode document = request(HttpRequest.newBuilder(OidcConfig.endpoint(url)));
        if (!config.issuer().equals(document.path("issuer").asText()))
            throw new IOException("OIDC issuer mismatch");
        cached =
                new Metadata(
                        endpoint(document, "authorization_endpoint"),
                        endpoint(document, "token_endpoint"),
                        endpoint(document, "userinfo_endpoint"),
                        endpoint(document, "introspection_endpoint"),
                        endpoint(document, "jwks_uri"),
                        document.hasNonNull("device_authorization_endpoint")
                                ? endpoint(document, "device_authorization_endpoint")
                                : null,
                        System.currentTimeMillis() + Duration.ofHours(1).toMillis());
        return cached;
    }

    private URI endpoint(JsonNode document, String name) {
        URI uri = OidcConfig.endpoint(document.required(name).asText());
        URI issuer = URI.create(config.issuer());
        // Authentik advertises application-specific paths on its own public origin.
        if (!uri.getScheme().equals(issuer.getScheme())
                || !uri.getAuthority().equals(issuer.getAuthority()))
            throw new IllegalArgumentException("OIDC discovery advertised a different origin");
        return uri;
    }

    String authorizationUrl(String state, String nonce, String challenge) throws Exception {
        URI authorize = metadata().authorize();
        String query =
                form(
                        Map.of(
                                "client_id",
                                config.clientId(),
                                "redirect_uri",
                                config.redirectUri().toString(),
                                "response_type",
                                "code",
                                "scope",
                                "openid profile email",
                                "state",
                                state,
                                "nonce",
                                nonce,
                                "code_challenge",
                                challenge,
                                "code_challenge_method",
                                "S256"));
        return authorize + (authorize.getQuery() == null ? "?" : "&") + query;
    }

    Identity exchange(String code, String verifier, String nonce) throws Exception {
        Metadata metadata = metadata();
        JsonNode tokens =
                post(
                        metadata.token(),
                        Map.of(
                                "grant_type",
                                "authorization_code",
                                "code",
                                code,
                                "redirect_uri",
                                config.redirectUri().toString(),
                                "code_verifier",
                                verifier));
        return validateTokens(metadata, tokens, nonce);
    }

    DeviceChallenge deviceStart() throws Exception {
        Metadata metadata = metadata();
        if (metadata.device() == null)
            throw new Server.ApiError(0, "Authentik did not advertise device authorization");
        JsonNode result = post(metadata.device(), Map.of("scope", "openid profile email"));
        String code = result.required("device_code").asText();
        String userCode = result.required("user_code").asText();
        String verification =
                OidcConfig.endpoint(result.required("verification_uri").asText()).toString();
        String complete =
                result.hasNonNull("verification_uri_complete")
                        ? OidcConfig.endpoint(result.path("verification_uri_complete").asText())
                                .toString()
                        : verification;
        int expiry = Math.min(result.required("expires_in").asInt(), 1800),
                interval = Math.max(1, result.path("interval").asInt(5));
        if (code.isBlank() || userCode.isBlank() || expiry < 1 || interval > expiry)
            throw new IOException("Invalid device authorization response");
        return new DeviceChallenge(code, userCode, verification, complete, expiry, interval);
    }

    Identity devicePoll(String code) throws Exception {
        Metadata metadata = metadata();
        JsonNode tokens =
                post(
                        metadata.token(),
                        Map.of(
                                "grant_type",
                                "urn:ietf:params:oauth:grant-type:device_code",
                                "device_code",
                                code));
        return validateTokens(metadata, tokens, null);
    }

    private Identity validateTokens(Metadata metadata, JsonNode tokens, String nonce)
            throws Exception {
        String idToken = tokens.required("id_token").asText();
        String access = tokens.required("access_token").asText();
        // Use the provider's current asymmetric keys; no unsigned or shared-secret ID tokens.
        JsonNode jwks = request(HttpRequest.newBuilder(metadata.jwks()));
        var validator =
                new IDTokenValidator(
                        new Issuer(config.issuer()),
                        new ClientID(config.clientId()),
                        JWSAlgorithm.RS256,
                        JWKSet.parse(jwks.toString()));
        validator.setMaxClockSkew(30);
        var claims =
                validator.validate(
                        JWTParser.parse(idToken), nonce == null ? null : new Nonce(nonce));
        String subject = claims.getSubject().getValue();
        return userInfo(metadata, access, subject);
    }

    Identity bearer(String access) throws Exception {
        if (access.isBlank() || access.length() > 32768)
            throw new IOException("Invalid access token");
        Metadata metadata = metadata();
        JsonNode token =
                post(
                        metadata.introspect(),
                        Map.of("token", access, "token_type_hint", "access_token"));
        if (!token.path("active").asBoolean(false)
                || !config.clientId().equals(token.path("client_id").asText())
                || !config.issuer().equals(token.path("iss").asText())
                || !Arrays.asList(token.path("scope").asText().split("\\s+")).contains("openid")
                || token.has("exp")
                        && token.path("exp").asLong() <= System.currentTimeMillis() / 1000) {
            throw new IOException("Inactive or unrelated OIDC access token");
        }
        // Authentik introspects refresh tokens too. UserInfo requires an actual access token.
        return userInfo(metadata, access, token.required("sub").asText());
    }

    private Identity userInfo(Metadata metadata, String access, String subject) throws Exception {
        JsonNode info =
                request(
                        HttpRequest.newBuilder(metadata.userinfo())
                                .header("Authorization", "Bearer " + access));
        if (subject.isBlank() || !subject.equals(info.path("sub").asText()))
            throw new IOException("OIDC subject mismatch");
        var groups = new HashSet<String>();
        for (JsonNode group : info.path("groups"))
            if (group.isTextual()) groups.add(group.asText());
        return new Identity(
                subject,
                info.path("preferred_username").asText(""),
                info.path("email").asText(""),
                Set.copyOf(groups));
    }

    private JsonNode post(URI endpoint, Map<String, String> values) throws Exception {
        String credentials = encode(config.clientId()) + ":" + encode(config.clientSecret());
        return request(
                HttpRequest.newBuilder(endpoint)
                        .header(
                                "Authorization",
                                "Basic "
                                        + Base64.getEncoder()
                                                .encodeToString(
                                                        credentials.getBytes(
                                                                StandardCharsets.UTF_8)))
                        .header("Content-Type", "application/x-www-form-urlencoded")
                        .POST(HttpRequest.BodyPublishers.ofString(form(values))));
    }

    private JsonNode request(HttpRequest.Builder builder) throws Exception {
        var response =
                http.send(
                        builder.timeout(Duration.ofSeconds(12))
                                .header("Accept", "application/json")
                                .build(),
                        HttpResponse.BodyHandlers.ofByteArray());
        if (response.body().length > 2 * 1024 * 1024)
            throw new IOException("OIDC provider response too large");
        var json = Responses.JSON.readTree(response.body());
        if (response.statusCode() != 200) {
            if (json != null && json.path("error").isTextual())
                throw new OAuthError(json.path("error").asText());
            throw new IOException("OIDC provider request failed");
        }
        if (json == null || !json.isObject()) throw new IOException("Invalid OIDC response");
        return json;
    }

    private static String encode(String input) {
        return URLEncoder.encode(input, StandardCharsets.UTF_8);
    }

    private static String form(Map<String, String> values) {
        return String.join(
                "&",
                values.entrySet().stream()
                        .map(e -> encode(e.getKey()) + "=" + encode(e.getValue()))
                        .toList());
    }
}
