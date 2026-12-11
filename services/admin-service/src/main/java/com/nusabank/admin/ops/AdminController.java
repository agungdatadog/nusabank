package com.nusabank.admin.ops;

import com.nusabank.admin.security.AuthInterceptor;
import com.nusabank.admin.security.JwtIssuer;
import com.nusabank.admin.security.JwtVerifier;
import com.nusabank.admin.tracing.Spans;
import com.nusabank.admin.web.ApiException;
import com.timgroup.statsd.StatsDClient;
import jakarta.servlet.http.HttpServletRequest;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;

/** Back-office console API (catalog/openapi.yaml, tag admin-service). Every action is audited. */
@RestController
@RequestMapping("/api/admin")
public class AdminController {
    private static final Logger log = LoggerFactory.getLogger(AdminController.class);
    private static final Pattern UUID_RE = Pattern.compile("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$");
    private static final Pattern ACCOUNT_RE = Pattern.compile("^\\d{16}$");
    private static final List<String> STATUSES = List.of("PROCESSING", "SUCCESS", "FAILED");
    private static final List<String> RAILS = List.of("INTRABANK", "BIFAST", "SKN");
    private static final Pattern BILLER_RE = Pattern.compile("^[a-z0-9-]{2,32}$");
    private static final List<String> ASSISTANT_SCOPES = List.of("nusabank", "umum");

    private final OperatorService operators;
    private final JwtIssuer issuer;
    private final AuditLog audit;
    private final Downstreams downstreams;
    private final StatsDClient statsd;
    private final AgentRedaction agentRedaction;
    private final CustomerDetailLogging customerDetailLogging;
    private final AssistantTraffic assistantTraffic;

    public AdminController(OperatorService operators, JwtIssuer issuer, AuditLog audit, Downstreams downstreams, StatsDClient statsd,
                           AgentRedaction agentRedaction, CustomerDetailLogging customerDetailLogging, AssistantTraffic assistantTraffic) {
        this.operators = operators;
        this.issuer = issuer;
        this.audit = audit;
        this.downstreams = downstreams;
        this.statsd = statsd;
        this.agentRedaction = agentRedaction;
        this.customerDetailLogging = customerDetailLogging;
        this.assistantTraffic = assistantTraffic;
    }

    public record LoginRequest(String username, String password) {}

    @PostMapping("/login")
    Map<String, Object> login(@RequestBody LoginRequest req) {
        if (req == null || req.username() == null || req.password() == null) throw ApiException.badRequest("username and password are required");
        OperatorService.Operator op;
        try {
            op = operators.authenticate(req.username(), req.password());
        } catch (ApiException e) {
            statsd.incrementCounter("nusabank.admin.login.count", "result:failed");
            throw e;
        }
        Spans.setOperator(op.username());
        audit.record(op.username(), "LOGIN", op.username());
        statsd.incrementCounter("nusabank.admin.login.count", "result:success");
        return Map.of("access_token", issuer.issue(op.username(), op.fullName()), "expires_in", JwtIssuer.TTL_SECONDS,
                "operator", Map.of("username", op.username(), "full_name", op.fullName()));
    }

    private static String operator(HttpServletRequest req) {
        return ((JwtVerifier.Claims) req.getAttribute(AuthInterceptor.CLAIMS)).sub();
    }

    /** Name, email or CIF go to auth-service; a 16-digit account number is resolved to its owner first. */
    @GetMapping("/customers")
    JsonNode customers(@RequestParam String q, HttpServletRequest req) {
        String query = q.trim();
        if (query.length() < 3) throw ApiException.badRequest("q must be at least 3 characters");
        audit.record(operator(req), "CUSTOMER_SEARCH", query);
        if (ACCOUNT_RE.matcher(query).matches()) {
            String cif = downstreams.accountOwner(query);
            if (cif == null) return new ArrayNode(tools.jackson.databind.node.JsonNodeFactory.instance);
            query = cif;
        }
        return downstreams.searchCustomers(query);
    }

    @GetMapping("/transfers")
    JsonNode transfers(@RequestParam(required = false) String status, @RequestParam(required = false) String rail,
                       @RequestParam(required = false) OffsetDateTime since, HttpServletRequest req) {
        if (status != null && !STATUSES.contains(status)) throw ApiException.badRequest("status must be one of " + STATUSES);
        if (rail != null && !RAILS.contains(rail)) throw ApiException.badRequest("rail must be one of " + RAILS);
        audit.record(operator(req), "TRANSFER_LIST", "status=" + (status == null ? "*" : status) + " rail=" + (rail == null ? "*" : rail));
        return downstreams.transfers(status, rail, since == null ? null : since.toString());
    }

    @PostMapping("/transfers/{transferId}/retry")
    ResponseEntity<JsonNode> retry(@PathVariable String transferId, HttpServletRequest req) {
        if (!UUID_RE.matcher(transferId).matches()) throw ApiException.notFound("Transfer tidak ditemukan");
        String op = operator(req);
        Spans.tagRoot("transfer.id", transferId);
        // Audited before the attempt: an attempt that fails downstream was still an action.
        audit.record(op, "TRANSFER_RETRY", transferId);
        try {
            JsonNode t = downstreams.retry(transferId);
            String outcome = t.path("status").asString("UNKNOWN").toLowerCase();
            statsd.incrementCounter("nusabank.admin.transfer_retry.count", "outcome:" + outcome, "rail:" + t.path("rail").asString("").toLowerCase());
            log.info("transfer retried operator={} transfer_id={} outcome={}", op, transferId, outcome);
            return ResponseEntity.status(HttpStatus.ACCEPTED).body(t);
        } catch (ApiException e) {
            statsd.incrementCounter("nusabank.admin.transfer_retry.count", "outcome:" + e.code().toLowerCase(), "rail:unknown");
            throw e;
        }
    }

    /**
     * Reconciliation: posts a credit the rail confirmed but that never reached payment-service
     * (catalog/openapi.yaml, postInboundCredit). The body is an InboundTransferRequest and passes
     * through unchanged, payer remark included; payment-service validates it and ignores replays.
     */
    @PostMapping("/rails/inbound-credits")
    ResponseEntity<JsonNode> postInboundCredit(@RequestBody Map<String, Object> request, HttpServletRequest req) {
        if (request == null) throw ApiException.badRequest("body is required");
        Map<String, Object> body = new java.util.LinkedHashMap<>(request);
        // A run from the dashboard has no rail id of its own: one is assigned, so each run posts once.
        body.putIfAbsent("rail_reference", "RECON" + System.currentTimeMillis());
        String account = String.valueOf(body.get("destination_account_number"));
        String reference = String.valueOf(body.get("rail_reference"));
        Object remark = body.get("description");
        if (!ACCOUNT_RE.matcher(account).matches()) throw ApiException.badRequest("destination_account_number must be 16 digits");
        if (reference.isBlank() || reference.length() > 64) throw ApiException.badRequest("rail_reference must be 1-64 characters");
        if (remark != null && String.valueOf(remark).length() > 500) throw ApiException.badRequest("description must be at most 500 characters");
        String op = operator(req);
        Spans.tagRoot("account.number", account);
        audit.record(op, "INBOUND_CREDIT_POST", reference + " -> " + account);
        JsonNode result = downstreams.postInboundCredit(body);
        statsd.incrementCounter("nusabank.admin.inbound_credit_post.count", "rail:" + String.valueOf(body.get("rail")).toLowerCase(), "operator:" + op);
        log.info("inbound credit posted operator={} rail_reference={} account={}", op, reference, account);
        return ResponseEntity.status(HttpStatus.CREATED).body(result);
    }

    @GetMapping("/rails")
    JsonNode rails() {
        return downstreams.rails();
    }

    public record RailAvailabilityRequest(Boolean available, String reason, Integer autoEnableAfterMinutes) {}

    /**
     * Takes BI FAST or SKN out of service, or puts it back. EP2's Workflow Automation calls this
     * as ops.otomasi when the rail's error monitor alerts; re-enabling is left to a person.
     */
    @PutMapping("/rails/{rail}/availability")
    JsonNode setRailAvailability(@PathVariable String rail, @RequestBody RailAvailabilityRequest body, HttpServletRequest req) {
        if (!"BIFAST".equals(rail) && !"SKN".equals(rail)) throw ApiException.notFound("Rail tidak dapat dinonaktifkan");
        if (body == null || body.available() == null) throw ApiException.badRequest("available is required");
        String reason = body.reason() == null ? "" : body.reason().trim();
        if (reason.length() > 200) throw ApiException.badRequest("reason must be at most 200 characters");
        String op = operator(req);
        Spans.tagRoot("rail.code", rail);
        Spans.tagRoot("rail.available", body.available().toString());
        audit.record(op, body.available() ? "RAIL_ENABLE" : "RAIL_DISABLE", reason.isEmpty() ? rail : rail + ": " + reason);
        Map<String, Object> change = new java.util.LinkedHashMap<>();
        change.put("available", body.available());
        change.put("changed_by", op);
        if (!reason.isEmpty()) change.put("reason", reason);
        if (body.autoEnableAfterMinutes() != null) change.put("auto_enable_after_minutes", body.autoEnableAfterMinutes());
        JsonNode result = downstreams.setRailAvailability(rail, change);
        statsd.incrementCounter("nusabank.admin.rail_change.count", "rail:" + rail.toLowerCase(), "available:" + body.available(), "operator:" + op);
        log.info("rail availability changed operator={} rail={} available={} reason={}", op, rail, body.available(), reason);
        return result;
    }

    @GetMapping("/billers")
    JsonNode billers() {
        return downstreams.billers();
    }

    /**
     * Takes a biller (e.g. GoPay) out of Top Up & Tagihan, or puts it back. Digital Channels runs
     * this through Datadog Workflow Automation during a partner outage; it acts as ops.otomasi.
     */
    @PutMapping("/billers/{billerCode}/availability")
    JsonNode setBillerAvailability(@PathVariable String billerCode, @RequestBody RailAvailabilityRequest body, HttpServletRequest req) {
        if (!BILLER_RE.matcher(billerCode).matches()) throw ApiException.notFound("Biller tidak ditemukan");
        if (body == null || body.available() == null) throw ApiException.badRequest("available is required");
        String reason = body.reason() == null ? "" : body.reason().trim();
        if (reason.length() > 200) throw ApiException.badRequest("reason must be at most 200 characters");
        String op = operator(req);
        Spans.tagRoot("biller.code", billerCode);
        Spans.tagRoot("biller.available", body.available().toString());
        audit.record(op, body.available() ? "BILLER_ENABLE" : "BILLER_DISABLE", reason.isEmpty() ? billerCode : billerCode + ": " + reason);
        Map<String, Object> change = new java.util.LinkedHashMap<>();
        change.put("available", body.available());
        change.put("changed_by", op);
        if (!reason.isEmpty()) change.put("reason", reason);
        if (body.autoEnableAfterMinutes() != null) change.put("auto_enable_after_minutes", body.autoEnableAfterMinutes());
        JsonNode result = downstreams.setBillerAvailability(billerCode, change);
        statsd.incrementCounter("nusabank.admin.biller_change.count", "biller:" + billerCode, "available:" + body.available(), "operator:" + op);
        log.info("biller availability changed operator={} biller={} available={} reason={}", op, billerCode, body.available(), reason);
        return result;
    }

    @GetMapping("/assistant/scope")
    JsonNode assistantScope() {
        return downstreams.assistantScope();
    }

    public record AssistantScopeRequest(String scope, String reason, Integer autoRevertAfterMinutes) {}

    /**
     * Widens the virtual assistant to general banking, tax and economy questions ("umum"), or
     * restores it to Nusa Bank services ("nusabank"). Run from the Asisten Virtual dashboard through
     * Datadog Workflow Automation, as ops.otomasi. A widened scope reverts by itself (default 2 hours).
     */
    @PutMapping("/assistant/scope")
    JsonNode setAssistantScope(@RequestBody AssistantScopeRequest body, HttpServletRequest req) {
        if (body == null || body.scope() == null || !ASSISTANT_SCOPES.contains(body.scope())) {
            throw ApiException.badRequest("scope must be one of " + ASSISTANT_SCOPES);
        }
        String reason = body.reason() == null ? "" : body.reason().trim();
        if (reason.length() > 200) throw ApiException.badRequest("reason must be at most 200 characters");
        String op = operator(req);
        Spans.tagRoot("assistant.scope", body.scope());
        audit.record(op, "ASSISTANT_SCOPE_CHANGE", reason.isEmpty() ? body.scope() : body.scope() + ": " + reason);
        Map<String, Object> change = new java.util.LinkedHashMap<>();
        change.put("scope", body.scope());
        change.put("changed_by", op);
        if (!reason.isEmpty()) change.put("reason", reason);
        if (body.autoRevertAfterMinutes() != null) change.put("auto_revert_after_minutes", body.autoRevertAfterMinutes());
        JsonNode result = downstreams.setAssistantScope(change);
        statsd.incrementCounter("nusabank.admin.assistant_scope_change.count", "scope:" + body.scope(), "operator:" + op);
        log.info("assistant scope changed operator={} scope={} reason={}", op, body.scope(), reason);
        return result;
    }

    @GetMapping("/assistant/traffic")
    AssistantTraffic.State assistantTraffic() {
        return assistantTraffic.current();
    }

    public record AssistantTrafficRequest(Boolean enabled, Integer durationMinutes, Double generalShare, String reason) {}

    /**
     * Starts (or restarts) or stops extra virtual-assistant conversations: seeded customers chatting
     * with the assistant for duration_minutes (default 60), general_share of the questions being
     * general banking/tax/economy ones (default 0.5). Run from the Asisten Virtual dashboard through
     * Datadog Workflow Automation, as ops.otomasi.
     */
    @PutMapping("/assistant/traffic")
    AssistantTraffic.State setAssistantTraffic(@RequestBody AssistantTrafficRequest body, HttpServletRequest req) {
        if (body == null || body.enabled() == null) throw ApiException.badRequest("enabled is required");
        int minutes = body.durationMinutes() == null ? 60 : body.durationMinutes();
        double share = body.generalShare() == null ? 0.5 : body.generalShare();
        if (minutes < 5 || minutes > 180) throw ApiException.badRequest("duration_minutes must be 5-180");
        if (share < 0 || share > 1) throw ApiException.badRequest("general_share must be 0-1");
        String reason = body.reason() == null ? "" : body.reason().trim();
        if (reason.length() > 200) throw ApiException.badRequest("reason must be at most 200 characters");
        String op = operator(req);
        String state = body.enabled() ? "on" : "off";
        Spans.tagRoot("assistant_traffic.enabled", state);
        AssistantTraffic.State result = body.enabled() ? assistantTraffic.start(minutes, share) : assistantTraffic.stop();
        String detail = body.enabled() ? state + " " + minutes + "m general_share=" + share : state;
        audit.record(op, "ASSISTANT_TRAFFIC_CHANGE", reason.isEmpty() ? detail : detail + ": " + reason);
        statsd.incrementCounter("nusabank.admin.assistant_traffic_change.count", "state:" + state, "operator:" + op);
        log.info("assistant traffic changed operator={} state={} minutes={} general_share={} reason={}", op, state, minutes, share, reason);
        return result;
    }

    public record AgentRedactionRequest(Boolean enabled, String reason) {}

    @GetMapping("/data-protection/agent-redaction")
    AgentRedaction.State agentRedaction() {
        return agentRedaction.current();
    }

    /**
     * Turns agent-side masking of customer data in logs on or off: the node Agents redact NIK, phone,
     * email, birth date and mother's maiden name before logs leave the cluster. Run from the
     * Perlindungan Data Nasabah dashboard through Datadog Workflow Automation, as ops.otomasi.
     */
    @PutMapping("/data-protection/agent-redaction")
    Map<String, Object> setAgentRedaction(@RequestBody AgentRedactionRequest body, HttpServletRequest req) {
        if (body == null || body.enabled() == null) throw ApiException.badRequest("enabled is required");
        String reason = body.reason() == null ? "" : body.reason().trim();
        if (reason.length() > 200) throw ApiException.badRequest("reason must be at most 200 characters");
        String op = operator(req);
        String state = body.enabled() ? "on" : "off";
        Spans.tagRoot("agent_redaction.enabled", state);
        AgentRedaction.State result = agentRedaction.set(body.enabled());
        audit.record(op, "AGENT_REDACTION_CHANGE", reason.isEmpty() ? state : state + ": " + reason);
        statsd.incrementCounter("nusabank.admin.agent_redaction_change.count", "state:" + state, "operator:" + op);
        log.info("agent redaction changed operator={} enabled={} rules={} reason={}", op, result.enabled(), result.rules(), reason);
        Map<String, Object> out = new java.util.LinkedHashMap<>();
        out.put("enabled", result.enabled());
        out.put("rules", result.rules());
        out.put("changed_by", op);
        return out;
    }

    public record CustomerDetailLoggingRequest(Boolean enabled, String reason) {}

    @GetMapping("/diagnostics/customer-detail-logging")
    Map<String, Object> customerDetailLogging() {
        return Map.of("enabled", customerDetailLogging.current());
    }

    /**
     * Turns auth-service's detailed customer logging on or off (LOG_CUSTOMER_DETAILS on its Deployment;
     * the pods roll). Run from the Perlindungan Data Nasabah dashboard, as ops.otomasi.
     */
    @PutMapping("/diagnostics/customer-detail-logging")
    Map<String, Object> setCustomerDetailLogging(@RequestBody CustomerDetailLoggingRequest body, HttpServletRequest req) {
        if (body == null || body.enabled() == null) throw ApiException.badRequest("enabled is required");
        String reason = body.reason() == null ? "" : body.reason().trim();
        if (reason.length() > 200) throw ApiException.badRequest("reason must be at most 200 characters");
        String op = operator(req);
        String state = body.enabled() ? "on" : "off";
        Spans.tagRoot("customer_detail_logging.enabled", state);
        boolean now = customerDetailLogging.set(body.enabled());
        audit.record(op, "CUSTOMER_DETAIL_LOGGING_CHANGE", reason.isEmpty() ? state : state + ": " + reason);
        statsd.incrementCounter("nusabank.admin.customer_detail_logging_change.count", "state:" + state, "operator:" + op);
        log.info("customer detail logging changed operator={} enabled={} reason={}", op, now, reason);
        Map<String, Object> out = new java.util.LinkedHashMap<>();
        out.put("enabled", now);
        out.put("changed_by", op);
        return out;
    }

    @GetMapping("/audit-log")
    List<AuditLog.Entry> auditLog(@RequestParam(defaultValue = "1") int page, @RequestParam(name = "page_size", defaultValue = "50") int pageSize) {
        return audit.page(Math.max(page, 1), Math.min(Math.max(pageSize, 1), 200));
    }
}
