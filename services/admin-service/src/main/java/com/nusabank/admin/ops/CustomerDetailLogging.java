package com.nusabank.admin.ops;

import java.net.http.HttpResponse;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * auth-service's LOG_CUSTOMER_DETAILS flag (EP3 leak): set or removed on the auth-service Deployment,
 * which rolls its pods like any configuration release (Change Tracking records it). Same switch as
 * tools/scenarios/customer-detail-logging.sh. RBAC allows get/patch on that one Deployment.
 */
@Component
public class CustomerDetailLogging {
    static final String ENV = "LOG_CUSTOMER_DETAILS";
    static final String CONTAINER = "auth-service";
    static final String PARTNER = "Kubernetes API";
    private static final String PATH = "/apis/apps/v1/namespaces/nusabank/deployments/auth-service";

    private final ObjectMapper mapper;
    private final Kube kube;

    public CustomerDetailLogging(ObjectMapper mapper, Kube kube) {
        this.mapper = mapper;
        this.kube = kube;
    }

    /** True when the auth-service container has LOG_CUSTOMER_DETAILS=true in the Deployment. */
    static boolean enabledIn(JsonNode deployment) {
        for (JsonNode c : deployment.path("spec").path("template").path("spec").path("containers")) {
            if (!CONTAINER.equals(c.path("name").asString())) continue;
            for (JsonNode e : c.path("env")) {
                if (ENV.equals(e.path("name").asString())) return "true".equals(e.path("value").asString());
            }
        }
        return false;
    }

    /** Strategic merge patch: env entries merge by name, so other variables are untouched. */
    static String patch(ObjectMapper mapper, boolean enabled) {
        ObjectNode env = mapper.createObjectNode().put("name", ENV);
        if (enabled) env.put("value", "true");
        else env.put("$patch", "delete");
        ObjectNode container = mapper.createObjectNode().put("name", CONTAINER);
        container.putArray("env").add(env);
        ObjectNode root = mapper.createObjectNode();
        root.putObject("spec").putObject("template").putObject("spec").putArray("containers").add(container);
        return mapper.writeValueAsString(root);
    }

    public boolean current() {
        return enabledIn(get());
    }

    /** Returns the new state; no rollout when it is already in that state. */
    public boolean set(boolean enabled) {
        if (enabledIn(get()) == enabled) return enabled;
        int status = kube.send("PATCH", PATH, patch(mapper, enabled), "application/strategic-merge-patch+json", PARTNER).statusCode();
        if (status / 100 != 2) throw Kube.down(PARTNER, "HTTP " + status);
        return enabled;
    }

    private JsonNode get() {
        HttpResponse<String> res = kube.send("GET", PATH, null, null, PARTNER);
        if (res.statusCode() != 200) throw Kube.down(PARTNER, "HTTP " + res.statusCode());
        return mapper.readTree(res.body());
    }
}
