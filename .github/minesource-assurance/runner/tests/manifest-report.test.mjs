import test from "node:test";
import assert from "node:assert/strict";
import { inspectManifest } from "../core/manifest-validator.mjs";
import { createReport, addCheck, finalizeReport, recordFileEvidence, toAssuranceReport } from "../core/report.mjs";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";

test("manifest inspection rejects oversized scenario collections before validation",()=>{
  const result=inspectManifest({
    runnerContract:3,schemaVersion:1,
    plugin:{id:"x",repository:"Mine-Source/x"},
    scenarios:Array.from({length:501},(_,i)=>({id:"scenario-"+i}))
  });
  assert.equal(result.valid,false);
  assert.ok(result.errors.some(error=>error.includes("scenarios has 501 entries; maximum is 500")));
});
test("manifest inspection rejects actor counts beyond the runtime resource budget",()=>{
  const result=inspectManifest({
    runnerContract:3,schemaVersion:1,
    plugin:{id:"x",repository:"Mine-Source/x"},
    execution:{actors:Array.from({length:66},(_,i)=>({id:"actor-"+i,role:"player"}))}
  });
  assert.equal(result.valid,false);
  assert.ok(result.errors.some(error=>error.includes("execution.actors has 66 entries; maximum is 65")));
});
test("manifest inspection blocks an empty required platform matrix",()=>{
  const result=inspectManifest({runnerContract:3,schemaVersion:1,plugin:{id:"x",repository:"Mine-Source/x"},
    platforms:[]});
  assert.equal(result.valid,false); assert.ok(result.errors.length>0,"an empty platform matrix must produce validation errors");
});
test("empty report cannot be marked as passed",()=>{
  assert.equal(finalizeReport(createReport({commit:"abc"},{version:"test"})).status,"BLOCKED");
});
test("report cannot pass when a required test is skipped",()=>{
  const report=createReport({commit:"abc"},{version:"test"});
  report.evidence.push({id:"paper-log",name:"serverLogs",sha256:"a".repeat(64)});
  addCheck(report,{id:"runtime.paper",status:"passed",evidence:"paper-log"});
  addCheck(report,{id:"runtime.spigot",status:"skipped"});
  assert.equal(finalizeReport(report,["serverLogs"]).status,"BLOCKED");
});
test("passed status requires an evidence id",()=>{
  const report=createReport({commit:"abc"},{version:"test"});
  assert.throws(()=>addCheck(report,{id:"gui.private-message",status:"passed"}),/requires an evidence id/);
});
test("passed check with no matching hashed evidence is blocked",()=>{
  const report=createReport({commit:"abc"},{version:"test"});
  addCheck(report,{id:"gui.private-message",status:"passed",evidence:"missing-log"});
  assert.equal(finalizeReport(report).status,"BLOCKED");
  assert.deepEqual(report.orphanedPassedChecks,["gui.private-message"]);
});
test("duplicate check ids are rejected",()=>{
  const report=createReport({commit:"abc"},{version:"test"});
  addCheck(report,{id:"one",status:"failed"});
  assert.throws(()=>addCheck(report,{id:"one",status:"failed"}),/Duplicate check id/);
});
test("runner passes only with hashed evidence and every required check green",()=>{
  const report=createReport({commit:"abc"},{version:"test"});
  report.evidence.push({id:"paper-log",name:"serverLogs",sha256:"a".repeat(64)});
  report.evidence.push({id:"spigot-log",name:"serverLogs",sha256:"b".repeat(64)});
  addCheck(report,{id:"paper",status:"passed",evidence:"paper-log"});
  addCheck(report,{id:"spigot",status:"passed",evidence:"spigot-log"});
  assert.equal(finalizeReport(report,["serverLogs"]).status,"PASSED");
});
test("normalized report conforms to the published assurance report schema",()=>{
  const dir=fs.mkdtempSync(path.join(os.tmpdir(),"msqa-normalized-report-"));
  try {
    const evidenceFile=path.join(dir,"server.log");
    fs.writeFileSync(evidenceFile,"synthetic evidence");
    const report=createReport({
      repository:"Mine-Source/Source-Test",
      commit:"a".repeat(40),
      artifactSha256:"b".repeat(64)
    },{version:"0.1.0"});
    recordFileEvidence(report,"paper-log","serverLogs",evidenceFile);
    addCheck(report,{id:"runtime.paper",status:"passed",evidence:"paper-log"});
    finalizeReport(report,["serverLogs"]);
    const normalized=toAssuranceReport(report,{
      platform:"Paper + Spigot",serverVersion:"Paper 1.21.11; Spigot 1.21.11",javaVersion:"Java 21"
    });
    assert.equal(normalized.run.status,"passed");
    assert.equal(normalized.subject.commit,"a".repeat(40));
    assert.equal(normalized.evidence[0].id,"paper-log");
    assert.equal(normalized.gates[0].assertions[0].evidenceRef,"paper-log");
  } finally {
    fs.rmSync(dir,{recursive:true,force:true});
  }
});
test("normalized report refuses non-commit placeholders",()=>{
  const report=createReport({repository:"Mine-Source/x",commit:"local",artifactSha256:"a".repeat(64)},{version:"test"});
  finalizeReport(report);
  assert.throws(()=>toAssuranceReport(report,{}),/real 40-character Git commit SHA/);
});


test("assurance serializer refuses a forged PASSED status when a required check was skipped",()=>{
  const report=createReport({
    repository:"Mine-Source/Source-Test",
    commit:"c".repeat(40),
    artifactSha256:"d".repeat(64)
  },{version:"0.1.0"});
  report.evidence.push({id:"paper-log",name:"serverLogs",sha256:"a".repeat(64)});
  addCheck(report,{id:"runtime.paper",status:"passed",evidence:"paper-log"});
  addCheck(report,{id:"runtime.spigot",status:"skipped"});
  finalizeReport(report);
  assert.equal(report.status,"BLOCKED");
  report.status="PASSED"; // Simulate a corrupted or caller-forged in-memory report.
  const normalized=toAssuranceReport(report,{});
  assert.equal(normalized.run.status,"blocked");
  assert.equal(normalized.summary.skipped,1);
});

test("assurance serializer refuses a forged PASSED status with invalid evidence hash",()=>{
  const report=createReport({
    repository:"Mine-Source/Source-Test",
    commit:"e".repeat(40),
    artifactSha256:"f".repeat(64)
  },{version:"0.1.0"});
  report.evidence.push({id:"paper-log",name:"serverLogs",sha256:"not-a-hash"});
  addCheck(report,{id:"runtime.paper",status:"passed",evidence:"paper-log"});
  finalizeReport(report);
  report.status="PASSED";
  const normalized=toAssuranceReport(report,{});
  assert.equal(normalized.run.status,"blocked");
  assert.equal(normalized.summary.passed,1);
  assert.deepEqual(normalized.evidence,[]);
  assert.ok(normalized.gates.some(g=>g.id==="evidence.integrity"));
});


test("duplicate evidence identities block assurance publication",()=>{
  const report=createReport({
    repository:"Mine-Source/Source-Test",
    commit:"1".repeat(40),
    artifactSha256:"2".repeat(64)
  },{version:"0.1.0"});
  report.evidence.push(
    {id:"same-log",name:"serverLogs",sha256:"a".repeat(64)},
    {id:"same-log",name:"serverLogs",sha256:"b".repeat(64)}
  );
  addCheck(report,{id:"runtime.paper",status:"passed",evidence:"same-log"});
  finalizeReport(report,["serverLogs"]);
  assert.equal(report.status,"BLOCKED");
  assert.deepEqual(report.invalidEvidence,["same-log"]);
  const normalized=toAssuranceReport(report,{});
  assert.equal(normalized.run.status,"blocked");
  assert.ok(normalized.gates.some(g=>g.id==="evidence.integrity"));
});
