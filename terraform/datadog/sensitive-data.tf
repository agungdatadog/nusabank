# EP3 Protect & Evolve: customer data leaking into logs, found and redacted by Sensitive Data Scanner,
# then masked by the Datadog Agent before it leaves the cluster.
# The leak is auth-service's LOG_CUSTOMER_DETAILS (OFF by default; button 0, or
# tools/scenarios/customer-detail-logging.sh): customer.*
# attributes with NIK, birth date, mother's maiden name, phone and email.
#
# Two scanning groups with the same rules, scoped to auth-service logs:
# - "deteksi" is always on and only tags matches (sensitive_data:<rule>), so the dashboard can count
#   them. It is created first so it runs before "redaksi" and still sees the raw value.
# - "redaksi" replaces matches with [..-SDS]. It starts disabled; the "Redaksi di Datadog (SDS)"
#   button enables it. Terraform ignores is_enabled afterwards (the button owns it).
# Agent-side masking is admin-service's PUT /api/admin/data-protection/agent-redaction (rules in
# k8s/services/admin-service/agent-redaction.yaml), run by the "Redaksi di Agent" button. Once the Agent
# masks the values, the "deteksi" count falls to zero: the raw data no longer reaches Datadog.
# The org's existing groups (Secrets, PII, Payment) belong to other teams and are left alone.

data "google_secret_manager_secret_version" "dd_app_key_daren" {
  secret = "indowebinar-dd-app-key-daren"
}

data "datadog_sensitive_data_scanner_standard_pattern" "email" {
  filter = "Standard Email Address Scanner"
}

locals {
  customer_data_filter = "service:nusabank-auth env:demo"

  # Patterns never match the [..-AGENT] placeholders, so the "deteksi" count proves the Agent masked them.
  customer_data_rules = {
    nik = {
      name        = "NIK (Nomor Induk Kependudukan)"
      description = "16-digit Indonesian national ID in customer.nik"
      pattern     = "\\b\\d{16}\\b"
      namespace   = "customer.nik"
      replacement = "[NIK-SDS]"
    }
    mother_maiden_name = {
      name        = "Nama ibu kandung"
      description = "Mother's maiden name (a bank security answer) in customer.mother_maiden_name"
      pattern     = "^[A-Za-z][A-Za-z .'-]*$"
      namespace   = "customer.mother_maiden_name"
      replacement = "[REDAKSI-SDS]"
    }
    birth_date = {
      name        = "Tanggal lahir"
      description = "Date of birth in customer.birth_date"
      pattern     = "^\\d{4}-\\d{2}-\\d{2}$"
      namespace   = "customer.birth_date"
      replacement = "[REDAKSI-SDS]"
    }
    phone = {
      name        = "Nomor HP Indonesia"
      description = "Indonesian mobile number (+62 / 08) in customer.phone"
      pattern     = "^(\\+62|62|0)8[1-9]\\d{6,11}$"
      namespace   = "customer.phone"
      replacement = "[NOHP-SDS]"
    }
    email = {
      name        = "Email"
      description = "Email address in customer.email (Datadog library rule)"
      standard    = true
      namespace   = "customer.email"
      replacement = "[EMAIL-SDS]"
    }
  }

  customer_data_groups = {
    detect = { group_id = datadog_sensitive_data_scanner_group.customer_data_detect.id, redact = false }
    redact = { group_id = datadog_sensitive_data_scanner_group.customer_data_redact.id, redact = true }
  }

  customer_data_rule_instances = merge([
    for g, group in local.customer_data_groups : {
      for k, r in local.customer_data_rules : "${g}.${k}" => merge(r, group, { key = k })
    }
  ]...)
}

resource "datadog_sensitive_data_scanner_group" "customer_data_detect" {
  name         = "Nusa Bank — Data Nasabah (deteksi)"
  description  = "EP3: tags customer personal data in auth-service logs (sensitive_data:<rule>) without changing it. Managed by Terraform (terraform/datadog/sensitive-data.tf)."
  product_list = ["logs"]
  is_enabled   = true
  filter {
    query = local.customer_data_filter
  }
}

resource "datadog_sensitive_data_scanner_group" "customer_data_redact" {
  name         = "Nusa Bank — Data Nasabah (redaksi)"
  description  = "EP3: redacts customer personal data in auth-service logs ([..-SDS]). Enabled from the Perlindungan Data Nasabah dashboard. Managed by Terraform (terraform/datadog/sensitive-data.tf)."
  product_list = ["logs"]
  is_enabled   = false
  filter {
    query = local.customer_data_filter
  }
  # Groups run in creation order: "deteksi" must see the raw value before this group replaces it.
  depends_on = [datadog_sensitive_data_scanner_group.customer_data_detect]
  lifecycle {
    ignore_changes = [is_enabled] # the dashboard buttons own it
  }
}

resource "datadog_sensitive_data_scanner_rule" "customer_data" {
  for_each = local.customer_data_rule_instances

  group_id = each.value.group_id
  # A library rule must keep the library's own name and description.
  name                = try(each.value.standard, false) ? data.datadog_sensitive_data_scanner_standard_pattern.email.name : each.value.name
  description         = try(each.value.standard, false) ? data.datadog_sensitive_data_scanner_standard_pattern.email.description : each.value.description
  is_enabled          = true
  namespaces          = [each.value.namespace]
  pattern             = try(each.value.standard, false) ? null : each.value.pattern
  standard_pattern_id = try(each.value.standard, false) ? data.datadog_sensitive_data_scanner_standard_pattern.email.id : null
  tags                = ["sensitive_data:${each.value.key}", "sensitive_data_category:customer_data"]

  text_replacement {
    type               = each.value.redact ? "replacement_string" : "none"
    replacement_string = each.value.redact ? each.value.replacement : null
  }
}

# Datadog API connection for the SDS buttons, with Daren's application key (the runs are his).
resource "datadog_action_connection" "datadog_api" {
  name = "Nusa Bank Datadog API (Sensitive Data Scanner)"
  tags = ["team:nusabank", "env:demo"]

  http {
    base_url = "https://api.datadoghq.com"
    token_auth {
      token {
        name  = "apiKey"
        type  = "SECRET"
        value = data.google_secret_manager_secret_version.dd_api_key.secret_data
      }
      token {
        name  = "appKey"
        type  = "SECRET"
        value = data.google_secret_manager_secret_version.dd_app_key_daren.secret_data
      }
      header {
        name  = "DD-API-KEY"
        value = "{{ apiKey }}"
      }
      header {
        name  = "DD-APPLICATION-KEY"
        value = "{{ appKey }}"
      }
    }
  }
}

locals {
  data_protection_tags = ["team:nusabank", "env:demo", "service:nusabank-auth", "managed-by:terraform"]
  data_protection_connections = {
    env = "default"
    connections = [
      { connectionId = datadog_action_connection.nusabank_ops.id, label = "INTEGRATION_NUSABANK_OPS" },
      { connectionId = datadog_action_connection.datadog_events.id, label = "INTEGRATION_DATADOG_EVENTS" },
      { connectionId = datadog_action_connection.datadog_api.id, label = "INTEGRATION_DATADOG_API" },
    ]
  }

  # layer: "sds" enables/disables the "redaksi" group; "agent" and "leak" call admin-service.
  data_protection_admin_path = {
    agent = "/api/admin/data-protection/agent-redaction"
    leak  = "/api/admin/diagnostics/customer-detail-logging"
  }
  data_protection_change = {
    sds   = { resource = "sensitive-data-scanner:nusa-bank-data-nasabah", setting = "redaction" }
    agent = { resource = "datadog-agent:log-processing-rules", setting = "redaction" }
    leak  = { resource = "auth-service:LOG_CUSTOMER_DETAILS", setting = "customer_detail_logging" }
  }
  data_protection = {
    leak_on = {
      name    = "[Nusa Bank] Aktifkan log detail nasabah (auth-service)"
      desc    = "Digital Channels: turns on detailed customer logging in auth-service (LOG_CUSTOMER_DETAILS; its pods roll, ~1 min) to troubleshoot onboarding, and records a change event. Logs then carry customer personal data."
      layer   = "leak"
      enabled = true
      title   = "Log detail nasabah diaktifkan di auth-service"
      message = "{{ Source.initiator.name }} mengaktifkan log detail nasabah di nusabank-auth (LOG_CUSTOMER_DETAILS=true) untuk menelusuri kendala onboarding. Pod auth-service diperbarui bergiliran."
    }
    leak_off = {
      name    = "[Nusa Bank] Matikan log detail nasabah (auth-service)"
      desc    = "Turns detailed customer logging in auth-service off again (its pods roll, ~1 min), and records a change event."
      layer   = "leak"
      enabled = false
      title   = "Log detail nasabah dimatikan di auth-service"
      message = "{{ Source.initiator.name }} mematikan log detail nasabah di nusabank-auth (LOG_CUSTOMER_DETAILS dihapus). Pod auth-service diperbarui bergiliran."
    }
    sds_on = {
      name    = "[Nusa Bank] Redaksi data nasabah di Datadog (SDS)"
      desc    = "Security: Sensitive Data Scanner starts redacting customer personal data (NIK, birth date, mother's maiden name, phone, email) in auth-service logs as they arrive in Datadog, and records a change event."
      layer   = "sds"
      enabled = true
      title   = "Sensitive Data Scanner meredaksi data nasabah di log auth-service"
      message = "{{ Source.initiator.name }} mengaktifkan redaksi Sensitive Data Scanner: NIK, tanggal lahir, nama ibu kandung, nomor HP dan email di log nusabank-auth kini diganti [..-SDS] saat tiba di Datadog. Data sudah meninggalkan cluster sebelum diredaksi."
    }
    sds_off = {
      name    = "[Nusa Bank] Matikan redaksi SDS (reset latihan)"
      desc    = "Rehearsal reset: Sensitive Data Scanner stops redacting customer data in auth-service logs (detection keeps running)."
      layer   = "sds"
      enabled = false
      title   = "Redaksi Sensitive Data Scanner dimatikan (reset latihan)"
      message = "{{ Source.initiator.name }} mematikan redaksi Sensitive Data Scanner untuk log nusabank-auth. Deteksi tetap berjalan."
    }
    agent_on = {
      name    = "[Nusa Bank] Redaksi data nasabah di Agent"
      desc    = "Security: the Datadog Agent masks customer personal data in logs before they leave the cluster (global mask_sequences rules, set by admin-service on the DatadogAgent resource), and records a change event. The node Agents roll over a few minutes."
      layer   = "agent"
      enabled = true
      title   = "Datadog Agent meredaksi data nasabah sebelum log keluar dari cluster"
      message = "{{ Source.initiator.name }} mengaktifkan redaksi di Datadog Agent (indowebinar-gke): NIK, tanggal lahir, nama ibu kandung, nomor HP dan email diganti [..-AGENT] sebelum log dikirim. Aturan: mask_nik, mask_mother_maiden_name, mask_birth_date, mask_phone, mask_email. Agent di setiap node diperbarui bergiliran (beberapa menit)."
    }
    agent_off = {
      name    = "[Nusa Bank] Matikan redaksi Agent (reset latihan)"
      desc    = "Rehearsal reset: removes the Agent's customer-data masking rules (the node Agents roll over a few minutes)."
      layer   = "agent"
      enabled = false
      title   = "Redaksi di Datadog Agent dimatikan (reset latihan)"
      message = "{{ Source.initiator.name }} menghapus aturan redaksi data nasabah dari Datadog Agent (indowebinar-gke). Agent di setiap node diperbarui bergiliran."
    }
  }
}

resource "datadog_workflow_automation" "data_protection" {
  for_each = local.data_protection

  name        = each.value.name
  description = each.value.desc
  published   = true
  tags        = local.data_protection_tags

  spec_json = jsonencode({
    connectionEnvs = [local.data_protection_connections]
    triggers = [
      for t in ["dashboardTrigger", "apiTrigger"] : { (t) = {}, startStepNames = ["Apply"] }
    ]
    steps = [
      each.value.layer == "sds" ? {
        name            = "Apply"
        actionId        = "com.datadoghq.http.request"
        connectionLabel = "INTEGRATION_DATADOG_API"
        parameters = [
          { name = "verb", value = "PATCH" },
          { name = "url", value = "https://api.datadoghq.com/api/v2/sensitive-data-scanner/config/groups/${datadog_sensitive_data_scanner_group.customer_data_redact.id}" },
          { name = "requestHeaders", value = [{ key = "Content-Type", value = ["application/json"] }] },
          { name = "body", value = jsonencode({ meta = {}, data = {
            id         = datadog_sensitive_data_scanner_group.customer_data_redact.id
            type       = "sensitive_data_scanner_group"
            attributes = { is_enabled = each.value.enabled }
          } }) },
          { name = "responseParsing", value = "json" },
        ]
        outboundEdges = [{ branchName = "main", nextStepName = "Record_change" }]
        } : {
        name            = "Apply"
        actionId        = "com.datadoghq.http.request"
        connectionLabel = "INTEGRATION_NUSABANK_OPS"
        parameters = [
          { name = "verb", value = "PUT" },
          { name = "url", value = "${var.base_url}${try(local.data_protection_admin_path[each.value.layer], "")}" },
          { name = "requestHeaders", value = [{ key = "Content-Type", value = ["application/json"] }] },
          { name = "body", value = jsonencode({ enabled = each.value.enabled, reason = "Dijalankan oleh {{ Source.initiator.name }} dari dashboard Perlindungan Data Nasabah" }) },
          { name = "responseParsing", value = "json" },
        ]
        outboundEdges = [{ branchName = "main", nextStepName = "Record_change" }]
      },
      {
        name            = "Record_change"
        actionId        = "com.datadoghq.http.request"
        connectionLabel = "INTEGRATION_DATADOG_EVENTS"
        parameters = [
          { name = "verb", value = "POST" },
          { name = "url", value = "https://event-management-intake.datadoghq.com/api/v2/events" },
          { name = "requestHeaders", value = [{ key = "Content-Type", value = ["application/json"] }] },
          { name = "body", value = jsonencode({ data = { type = "event", attributes = {
            category = "change"
            title    = each.value.title
            message  = each.value.message
            tags     = ["env:demo", "service:nusabank-auth", "team:nusabank", "${local.data_protection_change[each.value.layer].setting}:${each.value.enabled ? "on" : "off"}"]
            attributes = {
              changed_resource   = { name = local.data_protection_change[each.value.layer].resource, type = "configuration" }
              impacted_resources = [{ name = "nusabank-auth", type = "service" }]
              prev_value         = { (local.data_protection_change[each.value.layer].setting) = each.value.enabled ? "off" : "on" }
              new_value          = { (local.data_protection_change[each.value.layer].setting) = each.value.enabled ? "on" : "off" }
              author             = { name = "{{ Source.initiator.name }}", type = "user" }
            }
          } } }) },
          { name = "responseParsing", value = "json" },
        ]
      },
    ]
  })
}

resource "datadog_dashboard" "data_protection" {
  title       = "[Nusa Bank] Perlindungan Data Nasabah"
  description = "Owned by Nusa Bank Security. Customer personal data in auth-service logs: what Sensitive Data Scanner finds, redaction in Datadog and at the Agent. Managed by Terraform (terraform/datadog/sensitive-data.tf)."
  layout_type = "ordered"
  reflow_type = "auto"
  tags        = ["team:nusabank"]

  widget {
    group_definition {
      title            = "Redaksi data nasabah"
      layout_type      = "ordered"
      background_color = "vivid_blue"

      widget {
        note_definition {
          content          = <<-EOT
            **Dua lapis perlindungan**

            1. **Sensitive Data Scanner** (di Datadog): mendeteksi dan meredaksi data nasabah saat log tiba di Datadog. Placeholder `[..-SDS]`.
            2. **Datadog Agent** (di cluster): menyamarkan data sebelum log dikirim, sehingga data asli tidak pernah meninggalkan cluster. Placeholder `[..-AGENT]`.

            Data yang dilindungi: NIK, tanggal lahir, nama ibu kandung, nomor HP, email. Setiap perubahan tercatat di *Perubahan*.
          EOT
          background_color = "white"
          font_size        = "14"
          text_align       = "left"
          show_tick        = false
        }
      }
      widget {
        run_workflow_definition {
          title       = "0 · Aktifkan log detail nasabah (auth-service)"
          workflow_id = datadog_workflow_automation.data_protection["leak_on"].id
        }
      }
      widget {
        run_workflow_definition {
          title       = "1 · Redaksi di Datadog (SDS)"
          workflow_id = datadog_workflow_automation.data_protection["sds_on"].id
        }
      }
      widget {
        run_workflow_definition {
          title       = "2 · Redaksi di Agent"
          workflow_id = datadog_workflow_automation.data_protection["agent_on"].id
        }
      }
    }
  }

  widget {
    group_definition {
      title       = "Temuan Sensitive Data Scanner"
      layout_type = "ordered"

      widget {
        timeseries_definition {
          title       = "Log auth-service dengan data nasabah asli, per jenis data"
          show_legend = true
          live_span   = "1h"
          request {
            display_type = "bars"
            log_query {
              index        = "*"
              search_query = "service:nusabank-auth sensitive_data_category:customer_data"
              compute_query {
                aggregation = "count"
              }
              group_by {
                facet = "sensitive_data"
                limit = 10
                sort_query {
                  aggregation = "count"
                  order       = "desc"
                }
              }
            }
          }
        }
      }
      widget {
        timeseries_definition {
          title       = "Volume log auth-service (tetap mengalir)"
          show_legend = false
          live_span   = "1h"
          request {
            display_type = "line"
            log_query {
              index        = "*"
              search_query = "service:nusabank-auth"
              compute_query {
                aggregation = "count"
              }
            }
          }
        }
      }
      widget {
        list_stream_definition {
          title = "Log auth-service yang memuat data nasabah"
          request {
            response_format = "event_list"
            query {
              data_source  = "logs_stream"
              query_string = "service:nusabank-auth @customer.cif:* OR service:nusabank-auth @customer.nik:*"
            }
            columns {
              field = "timestamp"
              width = "auto"
            }
            columns {
              field = "@customer.nik"
              width = "auto"
            }
            columns {
              field = "@customer.mother_maiden_name"
              width = "auto"
            }
            columns {
              field = "@customer.phone"
              width = "auto"
            }
            columns {
              field = "@customer.email"
              width = "auto"
            }
            columns {
              field = "message"
              width = "auto"
            }
          }
        }
      }
    }
  }

  widget {
    group_definition {
      title       = "Perubahan"
      layout_type = "ordered"

      widget {
        list_stream_definition {
          title = "Perubahan auth-service dan redaksi (siapa, kapan)"
          request {
            response_format = "event_list"
            query {
              data_source  = "event_stream"
              query_string = "service:nusabank-auth source:change_tracking"
              event_size   = "l"
            }
            columns {
              field = "details"
              width = "auto"
            }
          }
        }
      }
    }
  }

  widget {
    group_definition {
      title       = "Reset latihan"
      layout_type = "ordered"

      widget {
        run_workflow_definition {
          title       = "Matikan log detail nasabah"
          workflow_id = datadog_workflow_automation.data_protection["leak_off"].id
        }
      }
      widget {
        run_workflow_definition {
          title       = "Matikan redaksi SDS"
          workflow_id = datadog_workflow_automation.data_protection["sds_off"].id
        }
      }
      widget {
        run_workflow_definition {
          title       = "Matikan redaksi Agent"
          workflow_id = datadog_workflow_automation.data_protection["agent_off"].id
        }
      }
    }
  }
}
