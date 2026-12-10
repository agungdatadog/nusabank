// Assistant scope: which questions ai-agent answers. "nusabank" (default) keeps it to Nusa Bank
// services; "umum" also lets it answer general banking, tax and economy questions. Operations
// switch it from the Asisten Virtual dashboard (via admin-service). A widened scope whose
// auto_revert_at has passed reads as "nusabank": the safety net needs no background job.
// No imports on purpose, so the rules are unit-testable without MongoDB.

export const SCOPES = ["nusabank", "umum"] as const;
export type ScopeName = (typeof SCOPES)[number];

export interface ScopeDoc {
  _id: "assistant_scope";
  scope: ScopeName;
  changed_by: string;
  reason: string;
  changed_at: Date;
  auto_revert_at: Date | null;
}

export interface ScopeChange {
  scope: ScopeName;
  changed_by: string;
  reason: string;
  auto_revert_after_minutes: number;
}

/** The scope in effect at `now`; no document means nobody ever changed it. */
export function effectiveScope(doc: ScopeDoc | null, now = new Date()): ScopeName {
  if (!doc || doc.scope === "nusabank") return "nusabank";
  return doc.auto_revert_at && doc.auto_revert_at <= now ? "nusabank" : doc.scope;
}

/** Validates a PUT body; returns the change or an error message. */
export function parseScopeChange(body: Record<string, unknown>): ScopeChange | string {
  const { scope, changed_by: changedBy } = body;
  const reason = body.reason ?? "";
  const minutes = body.auto_revert_after_minutes ?? 120;
  if (typeof scope !== "string" || !(SCOPES as readonly string[]).includes(scope) || typeof changedBy !== "string" || !changedBy
    || typeof reason !== "string" || reason.length > 200 || !Number.isInteger(minutes) || (minutes as number) < 5 || (minutes as number) > 480) {
    return "scope (nusabank|umum) and changed_by are required; reason at most 200 characters; auto_revert_after_minutes 5-480";
  }
  return { scope: scope as ScopeName, changed_by: changedBy, reason, auto_revert_after_minutes: minutes as number };
}

/** Matches catalog/openapi.yaml#/components/schemas/AssistantScope. */
export interface ScopeView {
  scope: ScopeName;
  reason?: string;
  changed_by?: string;
  changed_at?: string;
  auto_revert_at?: string;
}

export function scopeView(doc: ScopeDoc | null, now = new Date()): ScopeView {
  const scope = effectiveScope(doc, now);
  if (!doc) return { scope };
  return {
    scope,
    ...(doc.reason ? { reason: doc.reason } : {}),
    changed_by: doc.changed_by,
    changed_at: doc.changed_at.toISOString(),
    ...(scope !== "nusabank" && doc.auto_revert_at ? { auto_revert_at: doc.auto_revert_at.toISOString() } : {}),
  };
}
