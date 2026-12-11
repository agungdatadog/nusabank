package com.nusabank.admin.ops;

import com.nusabank.admin.AdminProperties;
import com.nusabank.admin.web.ApiException;
import java.net.http.HttpResponse;
import java.time.OffsetDateTime;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Extra virtual-assistant conversations (EP3 rehearsals and the hallucination demo): the
 * assistant-traffic Job from the ConfigMap of the same name (k8s/services/admin-service/assistant-traffic.yaml).
 * Starting replaces any previous run; the Job ends by itself after its duration. RBAC allows create,
 * and get/delete on that one Job name.
 */
@Component
public class AssistantTraffic {
    static final String NAME = "assistant-traffic";
    static final String PARTNER = "Kubernetes API";
    private static final String JOBS = "/apis/batch/v1/namespaces/nusabank/jobs";

    public record State(boolean running, Integer durationMinutes, Double generalShare, String startedAt, String endsAt) {}

    private final ObjectMapper mapper;
    private final Kube kube;
    private final String template;

    public AssistantTraffic(ObjectMapper mapper, Kube kube, AdminProperties props) {
        this.mapper = mapper;
        this.kube = kube;
        this.template = props.assistantTrafficJob();
    }

    /** The Job template with DURATION / GENERAL_SHARE set and a hard stop 5 minutes after the duration. */
    static ObjectNode jobFor(ObjectMapper mapper, String template, int minutes, double generalShare) {
        if (template == null || template.isBlank()) throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "NOT_CONFIGURED", "Job percakapan tambahan belum dikonfigurasi");
        ObjectNode job = (ObjectNode) mapper.readTree(template);
        ((ObjectNode) job.path("spec")).put("activeDeadlineSeconds", minutes * 60 + 300);
        for (JsonNode c : job.path("spec").path("template").path("spec").path("containers")) {
            for (JsonNode e : c.path("env")) {
                String name = e.path("name").asString();
                if ("DURATION".equals(name)) ((ObjectNode) e).put("value", minutes + "m");
                if ("GENERAL_SHARE".equals(name)) ((ObjectNode) e).put("value", String.valueOf(generalShare));
            }
        }
        return job;
    }

    static String env(JsonNode job, String name) {
        for (JsonNode c : job.path("spec").path("template").path("spec").path("containers")) {
            for (JsonNode e : c.path("env")) {
                if (name.equals(e.path("name").asString())) return e.path("value").asString();
            }
        }
        return null;
    }

    /** Running = the Job has active pods and hasn't finished; times come from the Job status. */
    static State stateOf(JsonNode job) {
        if (job == null) return new State(false, null, null, null, null);
        JsonNode status = job.path("status");
        boolean finished = status.hasNonNull("completionTime") || status.path("failed").asInt(0) > 0
                || status.path("succeeded").asInt(0) > 0;
        boolean running = !finished && (status.path("active").asInt(0) > 0 || !status.hasNonNull("startTime"));
        String duration = env(job, "DURATION");
        Integer minutes = duration != null && duration.endsWith("m") ? Integer.valueOf(duration.substring(0, duration.length() - 1)) : null;
        String share = env(job, "GENERAL_SHARE");
        String started = status.hasNonNull("startTime") ? status.path("startTime").asString() : null;
        String ends = started != null && minutes != null ? OffsetDateTime.parse(started).plusMinutes(minutes).toString() : null;
        return new State(running, minutes, share == null ? null : Double.valueOf(share), started, ends);
    }

    public State current() {
        return stateOf(get());
    }

    /** Replaces any previous run with a new one. */
    public State start(int minutes, double generalShare) {
        delete();
        String body = mapper.writeValueAsString(jobFor(mapper, template, minutes, generalShare));
        // A just-deleted Job can take a moment to go away: retry the name for a few seconds.
        for (int attempt = 0; ; attempt++) {
            HttpResponse<String> res = kube.send("POST", JOBS, body, "application/json", PARTNER);
            if (res.statusCode() / 100 == 2) return stateOf(mapper.readTree(res.body()));
            if (res.statusCode() != 409 || attempt >= 10) throw Kube.down(PARTNER, "HTTP " + res.statusCode());
            sleep();
        }
    }

    public State stop() {
        delete();
        return stateOf(null);
    }

    private void delete() {
        // Background: the Job goes now, its pod right after (the k6 run stops with it).
        int status = kube.send("DELETE", JOBS + "/" + NAME + "?propagationPolicy=Background", null, null, PARTNER).statusCode();
        if (status / 100 != 2 && status != 404) throw Kube.down(PARTNER, "HTTP " + status);
    }

    private JsonNode get() {
        HttpResponse<String> res = kube.send("GET", JOBS + "/" + NAME, null, null, PARTNER);
        if (res.statusCode() == 404) return null;
        if (res.statusCode() != 200) throw Kube.down(PARTNER, "HTTP " + res.statusCode());
        return mapper.readTree(res.body());
    }

    private static void sleep() {
        try {
            Thread.sleep(1000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw Kube.down(PARTNER, "interrupted");
        }
    }
}
