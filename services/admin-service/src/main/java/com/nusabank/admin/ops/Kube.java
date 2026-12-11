package com.nusabank.admin.ops;

import com.nusabank.admin.AdminProperties;
import com.nusabank.admin.web.ApiException;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.CertificateFactory;
import java.time.Duration;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/**
 * Minimal in-cluster Kubernetes API client (service account token + CA), for the EP3 demo switches:
 * the Datadog Agent's log masking rules, auth-service's customer-detail logging and the extra
 * assistant conversations Job. RBAC in k8s/services/admin-service/{agent-redaction,assistant-traffic}.yaml
 * limits it to those objects.
 */
@Component
public class Kube {
    private static final Path SA = Path.of("/var/run/secrets/kubernetes.io/serviceaccount");
    private final String apiUrl;
    private HttpClient client;

    public Kube(AdminProperties props) {
        this.apiUrl = props.datadogAgent().kubernetesApiUrl();
    }

    /** GET/DELETE (no body) or PATCH/POST (body + contentType); IO failures become 502 naming the partner. */
    public HttpResponse<String> send(String method, String path, String body, String contentType, String partner) {
        try {
            HttpRequest.Builder req = HttpRequest.newBuilder(URI.create(apiUrl + path))
                    .timeout(Duration.ofSeconds(5))
                    .header("Authorization", "Bearer " + Files.readString(SA.resolve("token")).trim())
                    .header("Accept", "application/json");
            req = body == null ? ("DELETE".equals(method) ? req.DELETE() : req.GET())
                    : req.header("Content-Type", contentType).method(method, HttpRequest.BodyPublishers.ofString(body));
            return client().send(req.build(), HttpResponse.BodyHandlers.ofString());
        } catch (IOException e) {
            throw down(partner, e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw down(partner, "interrupted");
        }
    }

    static ApiException down(String partner, String detail) {
        return new ApiException(HttpStatus.BAD_GATEWAY, "PARTNER_UNAVAILABLE", partner + " sedang tidak tersedia (" + detail + ")", partner);
    }

    private synchronized HttpClient client() throws IOException {
        if (client != null) return client;
        try (InputStream ca = new FileInputStream(SA.resolve("ca.crt").toFile())) {
            KeyStore ks = KeyStore.getInstance(KeyStore.getDefaultType());
            ks.load(null, null);
            ks.setCertificateEntry("kubernetes", CertificateFactory.getInstance("X.509").generateCertificate(ca));
            TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            tmf.init(ks);
            SSLContext ssl = SSLContext.getInstance("TLS");
            ssl.init(null, tmf.getTrustManagers(), null);
            client = HttpClient.newBuilder().sslContext(ssl).connectTimeout(Duration.ofSeconds(2)).build();
            return client;
        } catch (GeneralSecurityException e) {
            throw new IOException("kubernetes CA: " + e.getMessage(), e);
        }
    }
}
