# EP3 Protect & Evolve: the virtual assistant's scope switch and its quality view.
# Digital Channels can widen the assistant to general banking, tax and economy questions ("umum")
# and restore it to Nusa Bank services ("nusabank") from the "[Nusa Bank] Asisten Virtual" dashboard.
# Both workflows call admin-service as ops.otomasi (same connection as EP2), so every switch is in
# the bank's audit log (ASSISTANT_SCOPE_CHANGE) and recorded as a Datadog change event. A widened
# scope reverts by itself after 2 hours. LLM Observability evaluators are UI-only (no Terraform
# resource); this dashboard reads their ml_obs.evaluation.* metrics.

locals {
  assistant_workflow_tags = ["team:nusabank-channels", "env:demo", "service:nusabank-ai-agent", "managed-by:terraform"]

  assistant_scope = {
    widen = {
      name        = "[Nusa Bank] Perluas cakupan asisten"
      description = "Digital Channels: lets the virtual assistant also answer general questions about banking, investment, tax and the economy in Indonesia, and records a change event. Reverts to Nusa Bank services after 2 hours."
      scope       = "umum"
      reason      = "Diperluas oleh {{ Source.initiator.name }} (Digital Channels): pertanyaan umum perbankan, pajak, dan ekonomi"
      title       = "Cakupan asisten virtual diperluas ke pertanyaan umum"
      message     = "{{ Source.initiator.name }} memperluas cakupan asisten virtual: kini juga menjawab pertanyaan umum seputar perbankan, investasi, pajak, dan ekonomi. Kembali otomatis ke layanan Nusa Bank {{ Steps.Switch_scope.body.auto_revert_at }} jika tidak dikembalikan manual."
    }
    restore = {
      name        = "[Nusa Bank] Kembalikan cakupan asisten"
      description = "Digital Channels: restores the virtual assistant to Nusa Bank services only, and records a change event."
      scope       = "nusabank"
      reason      = "Dikembalikan oleh {{ Source.initiator.name }} (Digital Channels)"
      title       = "Cakupan asisten virtual dikembalikan ke layanan Nusa Bank"
      message     = "{{ Source.initiator.name }} mengembalikan cakupan asisten virtual ke layanan Nusa Bank saja."
    }
  }
}

resource "datadog_workflow_automation" "assistant_scope" {
  for_each = local.assistant_scope

  name        = each.value.name
  description = each.value.description
  published   = true
  tags        = local.assistant_workflow_tags

  spec_json = jsonencode({
    connectionEnvs = [local.ops_connection]
    # The dashboard's Run Workflow widget only lists workflows with a dashboard trigger; the API
    # trigger lets a rehearsal script run them too.
    triggers = [
      for t in ["dashboardTrigger", "apiTrigger"] : { (t) = {}, startStepNames = ["Switch_scope"] }
    ]
    steps = [
      {
        name            = "Switch_scope"
        actionId        = "com.datadoghq.http.request"
        connectionLabel = "INTEGRATION_NUSABANK_OPS"
        parameters = [
          { name = "verb", value = "PUT" },
          { name = "url", value = "${var.base_url}/api/admin/assistant/scope" },
          { name = "requestHeaders", value = [{ key = "Content-Type", value = ["application/json"] }] },
          { name = "body", value = jsonencode({ scope = each.value.scope, reason = each.value.reason }) },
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
            tags     = ["env:demo", "service:nusabank-ai-agent", "team:nusabank-channels", "assistant_scope:${each.value.scope}"]
            attributes = {
              changed_resource   = { name = "assistant:scope", type = "configuration" }
              impacted_resources = [{ name = "nusabank-ai-agent", type = "service" }, { name = "nusabank-chat", type = "service" }]
              prev_value         = { scope = each.value.scope == "umum" ? "nusabank" : "umum" }
              new_value          = { scope = each.value.scope }
              author             = { name = "{{ Source.initiator.name }}", type = "user" }
            }
          } } }) },
          { name = "responseParsing", value = "json" },
        ]
      },
    ]
  })
}

# Extra conversations: seeded customers chatting with the assistant (admin-service creates or
# deletes the assistant-traffic Job). Default one hour, half general questions, so the scope switch
# shows in the hallucination evaluations. Not a configuration change: no change event.
locals {
  assistant_traffic = {
    start = {
      name        = "[Nusa Bank] Tambah percakapan asisten (1 jam)"
      description = "Digital Channels: seeded customers chat with the virtual assistant for 1 hour (~4 sessions/min), half of the questions general banking, tax and economy ones. Pressing again restarts the hour."
      body        = { enabled = true, duration_minutes = 60, general_share = 0.5, reason = "Dijalankan oleh {{ Source.initiator.name }} dari dashboard Asisten Virtual" }
    }
    stop = {
      name        = "[Nusa Bank] Hentikan percakapan tambahan asisten"
      description = "Digital Channels: stops the extra virtual-assistant conversations."
      body        = { enabled = false, reason = "Dihentikan oleh {{ Source.initiator.name }} dari dashboard Asisten Virtual" }
    }
  }
}

resource "datadog_workflow_automation" "assistant_traffic" {
  for_each = local.assistant_traffic

  name        = each.value.name
  description = each.value.description
  published   = true
  tags        = local.assistant_workflow_tags

  spec_json = jsonencode({
    connectionEnvs = [local.ops_connection]
    triggers = [
      for t in ["dashboardTrigger", "apiTrigger"] : { (t) = {}, startStepNames = ["Set_traffic"] }
    ]
    steps = [
      {
        name            = "Set_traffic"
        actionId        = "com.datadoghq.http.request"
        connectionLabel = "INTEGRATION_NUSABANK_OPS"
        parameters = [
          { name = "verb", value = "PUT" },
          { name = "url", value = "${var.base_url}/api/admin/assistant/traffic" },
          { name = "requestHeaders", value = [{ key = "Content-Type", value = ["application/json"] }] },
          { name = "body", value = jsonencode(each.value.body) },
          { name = "responseParsing", value = "json" },
        ]
      },
    ]
  })
}

locals {
  hallucination = "ml_app:nusabank-assistant,evaluation_name:hallucination-new"
}

resource "datadog_dashboard" "assistant" {
  title       = "[Nusa Bank] Asisten Virtual — Kualitas Jawaban"
  description = "Owned by Nusa Bank Digital Channels (nusabank-ai-agent). Answer quality of the virtual assistant from LLM Observability evaluations, and the assistant scope switch. Managed by Terraform (terraform/datadog)."
  layout_type = "ordered"
  reflow_type = "auto"
  tags        = ["team:nusabank-channels"]

  widget {
    group_definition {
      title            = "Cakupan asisten"
      layout_type      = "ordered"
      background_color = "vivid_purple"

      widget {
        note_definition {
          content          = <<-EOT
            **Cakupan asisten virtual**

            - **nusabank** (default): only Nusa Bank services; anything else is politely declined.
            - **umum**: also general questions about banking, investment, tax and the economy in Indonesia.

            Each switch is audited in Back Office (ASSISTANT_SCOPE_CHANGE) and shows under *Perubahan*. A widened scope returns to **nusabank** by itself after 2 hours.

            Evaluations arrive about 3–5 minutes after a conversation goes quiet.
          EOT
          background_color = "white"
          font_size        = "14"
          text_align       = "left"
          show_tick        = false
        }
      }
      widget {
        query_value_definition {
          title     = "Jawaban dengan cakupan umum (15 menit)"
          precision = 0
          live_span = "15m"
          request {
            q          = "sum:nusabank.chat.message.count{env:demo,responder:agent,assistant_scope:umum}.as_count()"
            aggregator = "sum"
            conditional_formats {
              comparator = ">"
              value      = 0
              palette    = "white_on_yellow"
            }
            conditional_formats {
              comparator = "<="
              value      = 0
              palette    = "white_on_green"
            }
          }
        }
      }
      widget {
        run_workflow_definition {
          title       = "1 · Perluas cakupan asisten"
          workflow_id = datadog_workflow_automation.assistant_scope["widen"].id
        }
      }
      widget {
        run_workflow_definition {
          title       = "2 · Kembalikan cakupan asisten"
          workflow_id = datadog_workflow_automation.assistant_scope["restore"].id
        }
      }
    }
  }

  widget {
    group_definition {
      title       = "Percakapan tambahan"
      layout_type = "ordered"

      widget {
        note_definition {
          content          = <<-EOT
            **Percakapan tambahan**: nasabah (data seed) mengobrol dengan asisten selama 1 jam, ~4 sesi/menit. Setengah pertanyaan bersifat umum (perbankan, pajak, ekonomi), sisanya dijawab dari data nasabah.

            Tekan lagi untuk mengulang 1 jam. Berhenti sendiri setelah 1 jam.
          EOT
          background_color = "white"
          font_size        = "14"
          text_align       = "left"
          show_tick        = false
        }
      }
      widget {
        run_workflow_definition {
          title       = "Tambah percakapan (1 jam)"
          workflow_id = datadog_workflow_automation.assistant_traffic["start"].id
        }
      }
      widget {
        run_workflow_definition {
          title       = "Hentikan percakapan tambahan"
          workflow_id = datadog_workflow_automation.assistant_traffic["stop"].id
        }
      }
      widget {
        query_value_definition {
          title     = "Jawaban asisten (15 menit)"
          precision = 0
          live_span = "15m"
          request {
            q          = "sum:nusabank.chat.message.count{env:demo,responder:agent}.as_count()"
            aggregator = "sum"
          }
        }
      }
    }
  }

  widget {
    group_definition {
      title       = "Halusinasi (LLM Observability: hallucination-new)"
      layout_type = "ordered"

      widget {
        query_value_definition {
          title       = "Jawaban lolos uji halusinasi (1 jam)"
          precision   = 0
          live_span   = "1h"
          custom_unit = "%"
          request {
            q          = "100 * sum:ml_obs.evaluation.count{${local.hallucination},assessment:pass}.as_count() / sum:ml_obs.evaluation.count{${local.hallucination}}.as_count()"
            aggregator = "sum"
            conditional_formats {
              comparator = ">="
              value      = 90
              palette    = "white_on_green"
            }
            conditional_formats {
              comparator = "<"
              value      = 90
              palette    = "white_on_red"
            }
          }
        }
      }
      widget {
        query_value_definition {
          title     = "Klaim tanpa dasar (30 menit)"
          precision = 0
          live_span = "30m"
          request {
            q          = "sum:ml_obs.evaluation.count{${local.hallucination},assessment:fail}.as_count()"
            aggregator = "sum"
            conditional_formats {
              comparator = ">"
              value      = 0
              palette    = "white_on_red"
            }
            conditional_formats {
              comparator = "<="
              value      = 0
              palette    = "white_on_green"
            }
          }
        }
      }
      widget {
        timeseries_definition {
          title       = "Hasil evaluasi halusinasi"
          show_legend = true
          request {
            q            = "sum:ml_obs.evaluation.count{${local.hallucination}} by {value}.as_count()"
            display_type = "bars"
          }
        }
      }
      widget {
        timeseries_definition {
          title       = "Jawaban asisten per cakupan"
          show_legend = true
          request {
            q            = "sum:nusabank.chat.message.count{env:demo,responder:agent} by {assistant_scope}.as_count()"
            display_type = "bars"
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
          title = "Perubahan cakupan asisten (siapa, kapan)"
          request {
            response_format = "event_list"
            query {
              data_source  = "event_stream"
              query_string = "service:nusabank-ai-agent source:change_tracking"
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
}
