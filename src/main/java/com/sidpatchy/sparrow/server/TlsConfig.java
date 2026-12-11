package com.sidpatchy.sparrow.server;

import io.javalin.config.JettyConfig;
import org.eclipse.jetty.server.HttpConnectionFactory;
import org.eclipse.jetty.server.OptionalSslConnectionFactory;
import org.eclipse.jetty.server.ServerConnector;
import org.eclipse.jetty.server.SslConnectionFactory;
import org.eclipse.jetty.util.ssl.SslContextFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

final class TlsConfig {
    private final Path keyStore;
    private final String password;
    private final boolean allowHttp;

    private TlsConfig(Path keyStore, String password, boolean allowHttp) {
        this.keyStore = keyStore;
        this.password = password;
        this.allowHttp = allowHttp;
    }

    static TlsConfig configured(Map<String, String> environment) {
        String store = environment.getOrDefault("SPARROW_TLS_KEYSTORE", "");
        String passwordFile = environment.getOrDefault("SPARROW_TLS_KEYSTORE_PASSWORD_FILE", "");
        boolean allowHttp = Boolean.parseBoolean(environment.get("SPARROW_TLS_ALLOW_HTTP"));
        if (store.isBlank()) {
            if (!passwordFile.isBlank() || allowHttp)
                throw new IllegalArgumentException("SPARROW_TLS_KEYSTORE is required");
            return null;
        }
        if (passwordFile.isBlank())
            throw new IllegalArgumentException("SPARROW_TLS_KEYSTORE_PASSWORD_FILE is required");
        Path keyStore = Path.of(store).toAbsolutePath();
        if (!Files.isRegularFile(keyStore) || !Files.isReadable(keyStore))
            throw new IllegalArgumentException("Cannot read TLS keystore");
        try {
            String password = Files.readString(Path.of(passwordFile)).strip();
            if (password.isEmpty())
                throw new IllegalArgumentException("TLS keystore password file is empty");
            return new TlsConfig(keyStore, password, allowHttp);
        } catch (IOException e) {
            throw new IllegalArgumentException("Cannot read TLS keystore password file", e);
        }
    }

    void configure(JettyConfig jetty, String host, int port) {
        jetty.addConnector((server, httpConfiguration) -> {
            var context = new SslContextFactory.Server();
            context.setKeyStorePath(keyStore.toString());
            context.setKeyStoreType("PKCS12");
            context.setKeyStorePassword(password);
            context.setKeyManagerPassword(password);
            context.setIncludeProtocols("TLSv1.3", "TLSv1.2");

            var http = new HttpConnectionFactory(httpConfiguration);
            var ssl = new SslConnectionFactory(context, http.getProtocol());
            var connector = allowHttp
                    ? new ServerConnector(server, new OptionalSslConnectionFactory(ssl, http.getProtocol()), ssl, http)
                    : new ServerConnector(server, ssl, http);
            connector.setHost(host);
            connector.setPort(port);
            return connector;
        });
    }
}
