import { test } from "node:test";
import assert from "node:assert/strict";
import { customerFields } from "./customerDetails";

test("customer details stay out of logs unless enabled", () => {
  assert.deepEqual(customerFields(false, { nik: "3174012345678901" }), {});
});

test("enabled, they go under customer so log attributes are customer.nik, customer.phone, ...", () => {
  assert.deepEqual(customerFields(true, { nik: "3174012345678901", phone: "+6281234567890" }),
    { customer: { nik: "3174012345678901", phone: "+6281234567890" } });
});
