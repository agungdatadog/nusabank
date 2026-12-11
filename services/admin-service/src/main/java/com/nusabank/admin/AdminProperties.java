package com.nusabank.admin;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("nusabank")
public record AdminProperties(String jwtSecret, String operatorPassword, String authServiceUrl,
                              String accountServiceUrl, String paymentServiceUrl, String billerServiceUrl,
                              String chatServiceUrl, DatadogAgent datadogAgent,
                              String assistantTrafficJob) {

    /** The DatadogAgent resource whose node Agent gets the log masking rules (EP3 agent-side redaction). */
    public record DatadogAgent(String kubernetesApiUrl, String namespace, String name, String redactionRules) {}
}
