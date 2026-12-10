// LOG_CUSTOMER_DETAILS=true adds the customer's personal data (name, phone, email, address, NIK, birth
// date, mother's maiden name) to auth-service logs, under "customer". Off by default: it is the leak
// that Sensitive Data Scanner finds and the Datadog Agent masks in EP3 (tools/scenarios/customer-detail-logging.sh).
export const logCustomerDetails = process.env.LOG_CUSTOMER_DETAILS === "true";

/** Log fields to spread into a log line: { customer } when enabled, nothing otherwise. */
export function customerFields<T extends Record<string, unknown>>(enabled: boolean, customer: T): { customer?: T } {
  return enabled ? { customer } : {};
}
