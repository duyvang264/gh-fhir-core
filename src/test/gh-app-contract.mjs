// Run against --serve and the development proxy. Use the actual frontend response schemas.
import { readFileSync } from "node:fs";
import assert from "node:assert/strict";
import { detail, list, issue } from "../../../gh-app/src/patient.ts";

const base = "http://127.0.0.1:5173";
const path = "/api/v1/patients";
const token = readFileSync("target/kcdev/alpha-admin.jwt", "utf8");
const headers = { Authorization: "Bearer " + token, "Content-Type": "application/json" };
const request = async (route, status, options = {}) => {
  const response = await fetch(base + route, { ...options, headers: { ...headers, ...options.headers } });
  assert.equal(response.status, status);
  return status === 204 ? null : response.json();
};
const created = detail.parse(await request(path, 201, {
  method: "POST", body: JSON.stringify({ names: [{ family: "SyntheticFE" }], birthDate: "1990-01" }),
}));
const target = path + "/" + created.id;
try {
  const page = list.parse(await request(path + "?family=SyntheticFE&page=0&size=20", 200));
  assert(page.content.some(row => row.id === created.id));
  const record = detail.parse(await request(target, 200));
  assert.equal(record.id, created.id);
  const fhir = await request("/fhir/Patient/" + created.id, 200);
  assert.equal(fhir.id, created.id);
  const stale = await request(target, 409, {
    method: "PUT", headers: { "If-Match": 'W/"99"' }, body: JSON.stringify({ names: [{ family: "Stale" }] }),
  });
  assert.equal(issue.parse(stale.errors[0]).code, "GH-PAT-004");
  console.log("gh-app detail, list, FHIR ID and conflict schemas passed");
} finally {
  await request(target, 204, { method: "DELETE", headers: { "If-Match": 'W/"' + created.version + '"' } });
}
