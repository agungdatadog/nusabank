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
import java.security.KeyStore;
import java.security.cert.CertificateFactory;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Agent-side masking of customer data: adds or removes the global log processing rules
 * (DD_LOGS_CONFIG_PROCESSING_RULES, mask_sequences) on the node Agent of the DatadogAgent resource.
 * The Datadog Operator rolls the node Agents after the change. RBAC allows get/patch on that one
 * object only (k8s/services/admin-service). Fleet Automation can't do this: it doesn't manage
 * Operator-installed Agents.
 */
@Component
public class AgentRedaction {
    static final String ENV = "DD_LOGS_CONFIG_PROCESSING_RULES";
    static final String PARTNER = "Datadog Operator";
    private static final Path SA = Path.of("/var/run/secrets/kubernetes.io/serviceaccount");

    public record State(boolean enabled, List<String> rules) {}

    private final ObjectMapper mapper;
    private final AdminProperties.DatadogAgent target;
    private final String rulesJson;

    public AgentRedaction(ObjectMapper mapper, AdminProperties props) {
        this.mapper = mapper;
        this.target = props.datadogAgent();
        this.rulesJson = target.redactionRules() == null || target.redactionRules().isBlank()
                ? null : validRules(mapper, target.redactionRules());
    }

    /** The rules must be Agent mask_sequences rules; a typo would otherwise only show up in the Agent's own log. */
    static String validRules(ObjectMapper mapper, String json) {
        JsonNode rules = mapper.readTree(json);
        if (!rules.isArray() || rules.isEmpty()) throw new IllegalArgumentException("agent redaction rules must be a non-empty JSON array");
        for (JsonNode r : rules) {
            for (String f : List.of("name", "pattern", "replace_placeholder")) {
                if (!r.path(f).isString() || r.path(f).asString().isBlank()) throw new IllegalArgumentException("agent redaction rule needs " + f + ": " + r);
            }
            if (!"mask_sequences".equals(r.path("type").asString())) throw new IllegalArgumentException("agent redaction rules must be mask_sequences: " + r);
        }
        return mapper.writeValueAsString(rules);
    }

    /** Rule names currently set on the node Agent's env, or an empty list. */
    static List<String> rulesIn(ObjectMapper mapper, JsonNode env) {
        List<String> names = new ArrayList<>();
        for (JsonNode e : env) {
            if (ENV.equals(e.path("name").asString())) {
                for (JsonNode r : mapper.readTree(e.path("value").asString("[]"))) names.add(r.path("name").asString());
            }
        }
        return names;
    }

    /** The env list with our variable removed, then appended again when rules is not null. Other entries keep their order. */
    static ArrayNode withRules(ObjectMapper mapper, JsonNode env, String rules) {
        ArrayNode out = mapper.createArrayNode();
        for (JsonNode e : env) if (!ENV.equals(e.path("name").asString())) out.add(e);
        if (rules != null) out.addObject().put("name", ENV).put("value", rules);
        return out;
    }

    public State current() {
        JsonNode env = agentEnv(get());
        List<String> rules = rulesIn(mapper, env);
        return new State(!rules.isEmpty(), rules);
    }

    public State set(boolean enabled) {
        if (enabled && rulesJson == null) {
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "NOT_CONFIGURED", "Aturan redaksi Agent belum dikonfigurasi", PARTNER);
        }
        for (int attempt = 0; ; attempt++) {
            JsonNode agent = get();
            JsonNode env = agentEnv(agent);
            ArrayNode next = withRules(mapper, env, enabled ? rulesJson : null);
            if (next.equals(env)) return new State(enabled, rulesIn(mapper, next)); // already in that state: no Agent rollout
            ObjectNode patch = mapper.createObjectNode();
            // resourceVersion makes the merge patch conditional: a concurrent edit gets 409, not lost.
            patch.putObject("metadata").put("resourceVersion", agent.path("metadata").path("resourceVersion").asString());
            patch.putObject("spec").putObject("override").putObject("nodeAgent").putObject("containers").putObject("agent").set("env", next);
            int status = send("PATCH", mapper.writeValueAsString(patch)).statusCode();
            if (status == 409 && attempt == 0) continue;
            if (status / 100 != 2) throw down("HTTP " + status);
            return new State(enabled, rulesIn(mapper, next));
        }
    }

    private static JsonNode agentEnv(JsonNode agent) {
        JsonNode env = agent.path("spec").path("override").path("nodeAgent").path("containers").path("agent").path("env");
        return env.isArray() ? env : new ObjectMapper().createArrayNode();
    }

    private JsonNode get() {
        HttpResponse<String> res = send("GET", null);
        if (res.statusCode() != 200) throw down("HTTP " + res.statusCode());
        return mapper.readTree(res.body());
    }

    private HttpResponse<String> send(String method, String body) {
        try {
            HttpRequest.Builder req = HttpRequest.newBuilder(URI.create(target.kubernetesApiUrl()
                            + "/apis/datadoghq.com/v2alpha1/namespaces/" + target.namespace() + "/datadogagents/" + target.name()))
                    .timeout(Duration.ofSeconds(5))
                    .header("Authorization", "Bearer " + Files.readString(SA.resolve("token")).trim())
                    .header("Accept", "application/json");
            req = body == null ? req.GET()
                    : req.header("Content-Type", "application/merge-patch+json").method(method, HttpRequest.BodyPublishers.ofString(body));
            return client().send(req.build(), HttpResponse.BodyHandlers.ofString());
        } catch (IOException e) {
            throw down(e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw down("interrupted");
        }
    }

    private HttpClient client;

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
        } catch (java.security.GeneralSecurityException e) {
            throw new IOException("kubernetes CA: " + e.getMessage(), e);
        }
    }

    private static ApiException down(String detail) {
        return new ApiException(HttpStatus.BAD_GATEWAY, "PARTNER_UNAVAILABLE", PARTNER + " sedang tidak tersedia (" + detail + ")", PARTNER);
    }
}
