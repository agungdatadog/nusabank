import { Hono } from "hono";
import { badRequest } from "../errors";
import { logger } from "../logger";
import { parseScopeChange, scopeView } from "../scope";
import { findScope, saveScope } from "../store";
import { tag } from "../tracer";
import { jsonBody } from "../validate";

// Cluster-only (the ingress routes /api/chat, not /internal): admin-service's operations view.
export const internal = new Hono();

internal.get("/assistant/scope", async (c) => c.json(scopeView(await findScope())));

internal.put("/assistant/scope", async (c) => {
  const change = parseScopeChange(await jsonBody(c));
  if (typeof change === "string") throw badRequest(change);
  const doc = await saveScope(change);
  tag({ "assistant.scope": change.scope });
  logger.info({ assistant_scope: change.scope, changed_by: change.changed_by, reason: change.reason }, "assistant scope changed");
  return c.json(scopeView(doc));
});
