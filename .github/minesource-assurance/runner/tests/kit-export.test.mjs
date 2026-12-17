import test from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { fileURLToPath } from "node:url";
import { exportAssuranceKit } from "../../scripts/export-assurance-kit.mjs";

test("portable assurance kit contains runtime, schemas, templates and local workflows",()=>{
  const root=path.resolve(path.dirname(fileURLToPath(import.meta.url)),"../..");
  const dist=path.join(root,"dist");
  fs.mkdirSync(dist,{recursive:true});
  const temp=fs.mkdtempSync(path.join(dist,"kit-export-test-"));
  const destination=path.join(temp,"kit");
  try {
    const result=exportAssuranceKit(destination);
    assert.equal(result,destination);
    for(const relative of [
      "runner/cli.mjs",
      "runner/adapters/minecraft/runtime.mjs",
      "runner/tests/workflow-contract.test.mjs",
      "schemas/runner-v3-manifest.schema.json",
      "schemas/assurance-report.schema.json",
      "templates/production-assurance-v3.json",
      "templates/production-assurance-caller.yml",
      "docs/runner-implementation-status.md",
      "scripts/export-assurance-kit.mjs",
      ".github/workflows/reusable-minecraft-production-assurance.yml",
      ".github/workflows/runner-security.yml",
      "README.md"
    ]) assert.ok(fs.existsSync(path.join(result,relative)),relative+" must be exported");
    const workflow=fs.readFileSync(path.join(result,".github/workflows/reusable-minecraft-production-assurance.yml"),"utf8");
    assert.ok(workflow.includes("working-directory: .github/minesource-assurance"));
    assert.ok(!workflow.includes("Mine-Source/MineSource-Universe"));
  } finally {
    fs.rmSync(temp,{recursive:true,force:true});
  }
});

test("portable kit exporter refuses destinations outside its dedicated dist folder",()=>{
  const root=path.resolve(path.dirname(fileURLToPath(import.meta.url)),"../..");
  assert.throws(()=>exportAssuranceKit(root),/inside the repository dist folder/);
});
