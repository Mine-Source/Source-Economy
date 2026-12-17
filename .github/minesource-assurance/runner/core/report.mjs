import crypto from "node:crypto";
import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";
import Ajv2020 from "ajv/dist/2020.js";
import addFormats from "ajv-formats";

export function createReport(subject, runner) {
  return {schemaVersion:1,subject,runner,startedAt:new Date().toISOString(),checks:[],evidence:[],
    summary:{planned:0,executed:0,passed:0,failed:0,skipped:0,blocked:0},status:"IN_PROGRESS"};
}

export function addCheck(report, check) {
  if (!check?.id || !["passed","failed","skipped","blocked"].includes(check.status))
    throw new Error("A check requires a stable id and a valid status.");
  if (report.checks.some(item => item.id === check.id)) throw new Error("Duplicate check id: " + check.id);
  if (check.status === "passed" && !check.evidence) throw new Error("A passed check requires an evidence id: " + check.id);
  report.checks.push({id:check.id,status:check.status,required:check.required !== false,
    evidence:check.evidence || null,details:check.details || ""});
}

export function finalizeReport(report, requiredEvidence = []) {
  report.summary.planned=report.checks.length;
  report.summary.executed=report.checks.filter(c=>c.status==="passed"||c.status==="failed").length;
  report.summary.passed=report.checks.filter(c=>c.status==="passed").length;
  report.summary.failed=report.checks.filter(c=>c.status==="failed").length;
  report.summary.skipped=report.checks.filter(c=>c.status==="skipped").length;
  report.summary.blocked=report.checks.filter(c=>c.status==="blocked").length;
  const evidenceIds=new Set();
  const invalidEvidence=[];
  const validHashes=[];
  for(const item of report.evidence) {
    if(!item||typeof item.id!=="string"||!item.id.trim()||typeof item.name!=="string"||!item.name.trim()||
       !/^[a-f0-9]{64}$/i.test(String(item.sha256||""))) {
      invalidEvidence.push(String(item?.id||"unknown"));
      continue;
    }
    if(evidenceIds.has(item.id)) {
      invalidEvidence.push(item.id);
      continue;
    }
    evidenceIds.add(item.id);
    validHashes.push(item);
  }
  const missingEvidence=requiredEvidence.filter(name=>!validHashes.some(e=>e.name===name));
  const orphanedPassedChecks=report.checks.filter(c=>c.status==="passed"&&!evidenceIds.has(c.evidence)).map(c=>c.id);
  const requiredFailures=report.checks.filter(c=>c.required&&c.status!=="passed");
  const hasRequiredChecks=report.checks.some(c=>c.required);
  report.missingEvidence=missingEvidence;
  report.invalidEvidence=[...new Set(invalidEvidence)];
  report.orphanedPassedChecks=orphanedPassedChecks;
  report.status=hasRequiredChecks&&requiredFailures.length===0&&missingEvidence.length===0&&
    report.invalidEvidence.length===0&&orphanedPassedChecks.length===0?"PASSED":"BLOCKED";
  report.finishedAt=new Date().toISOString();
  return report;
}

export function recordFileEvidence(report, id, name, filePath) {
  if (!fs.existsSync(filePath)) throw new Error("Evidence file missing: " + filePath);
  if (report.evidence.some(e=>e.id===id)) throw new Error("Duplicate evidence id: " + id);
  const evidence={id,name,sha256:crypto.createHash("sha256").update(fs.readFileSync(filePath)).digest("hex"),
    bytes:fs.statSync(filePath).size};
  report.evidence.push(evidence);
  return evidence;
}
function mapEvidenceType(name) {
  if(name==="junit") return "junit";
  if(name==="metrics") return "metrics";
  if(name==="artifact") return "jar";
  if(name==="serverLogs"||name==="clientLogs") return "log";
  if(name==="jfr") return "trace";
  if(name==="discovery"||name==="integrations") return "json";
  return "other";
}

function mapGateStatus(status) {
  if(status==="passed") return "passed";
  if(status==="failed") return "failed";
  if(status==="blocked") return "blocked";
  return "not-applicable";
}

export function toAssuranceReport(report,environment={}) {
  // Recompute the gate from actual checks and hash-verified evidence instead
  // of trusting a mutable status field supplied by a caller.
  const verified={...report,summary:{...report.summary},checks:[...(report.checks||[])],evidence:[...(report.evidence||[])]};
  const originallyClaimedPassed=report.status==="PASSED";
  finalizeReport(verified,report.missingEvidence||[]);
  if(!originallyClaimedPassed||verified.status!=="PASSED") verified.status="BLOCKED";
  report=verified;
  const commit=String(report.subject?.commit||"");
  if(!/^[a-f0-9]{40}$/i.test(commit))
    throw new Error("A real 40-character Git commit SHA is required to publish an assurance report.");
  const artifactSha256=String(report.subject?.artifactSha256||"");
  if(!/^[a-f0-9]{64}$/i.test(artifactSha256))
    throw new Error("A valid plugin artifact SHA-256 is required to publish an assurance report.");

  // Invalid or duplicate evidence must block the run, but must never be
  // copied into the published artifact (which itself must remain schema-valid).
  const seenEvidenceIds=new Set();
  const evidence=report.evidence.filter(item=>{
    if(!item||typeof item.id!=="string"||!item.id.trim()||
       typeof item.name!=="string"||!item.name.trim()||
       !/^[a-f0-9]{64}$/i.test(String(item.sha256||""))||
       seenEvidenceIds.has(item.id)) return false;
    seenEvidenceIds.add(item.id);
    return true;
  }).map(item=>({
    id:item.id,
    type:mapEvidenceType(item.name),
    name:item.name,
    sha256:item.sha256
  }));
  const evidenceIds=new Set(evidence.map(item=>item.id));
  const gates=report.checks.map(check=>({
    id:check.id,
    status:mapGateStatus(check.status),
    assertions:[{
      id:check.id,
      status:check.status,
      message:String(check.details||check.status),
      ...(evidenceIds.has(check.evidence)?{evidenceRef:check.evidence}:{})
    }]
  }));
  const missingEvidence=report.missingEvidence||[];
  if(missingEvidence.length>0) {
    gates.push({
      id:"evidence.required-artifacts",
      status:"blocked",
      assertions:missingEvidence.map(name=>({
        id:"missing:"+name,status:"blocked",message:"Required evidence missing: "+name
      }))
    });
  }
  if((report.orphanedPassedChecks||[]).length>0) {
    gates.push({
      id:"evidence.passed-check-links",
      status:"blocked",
      assertions:report.orphanedPassedChecks.map(id=>({
        id:"orphaned:"+id,status:"blocked",message:"Passed check has no hash-verified evidence reference: "+id
      }))
    });
  }
  if((report.invalidEvidence||[]).length>0) {
    gates.push({
      id:"evidence.integrity",
      status:"blocked",
      assertions:report.invalidEvidence.map(id=>({
        id:"invalid:"+id,status:"blocked",message:"Evidence entry has a missing, duplicate or invalid identity/hash: "+id
      }))
    });
  }

  const status=report.status==="PASSED"?"passed":
    report.summary.failed>0?"failed":"blocked";
  const result={
    schemaVersion:1,
    run:{
      id:report.runId||crypto.randomUUID(),
      startedAt:report.startedAt,
      finishedAt:report.finishedAt||new Date().toISOString(),
      status
    },
    subject:{
      repository:String(report.subject.repository||""),
      commit,
      artifactSha256
    },
    environment:{
      runnerVersion:String(report.runner?.version||"unknown"),
      platform:String(environment.platform||"Paper + Spigot"),
      serverVersion:String(environment.serverVersion||"unknown"),
      javaVersion:String(environment.javaVersion||"unknown")
    },
    summary:report.summary,
    gates,
    evidence
  };

  const currentFile=fileURLToPath(import.meta.url);
  const repoRoot=path.resolve(path.dirname(currentFile),"../..");
  const schemaPath=path.join(repoRoot,"schemas","assurance-report.schema.json");
  const schema=JSON.parse(fs.readFileSync(schemaPath,"utf8"));
  const ajv=new Ajv2020({allErrors:true,strict:false});
  addFormats(ajv);
  const validate=ajv.compile(schema);
  if(!validate(result)) {
    const details=(validate.errors||[]).map(error=>error.instancePath+" "+error.message).join("; ");
    throw new Error("Generated assurance report failed schema validation: "+details);
  }
  return result;
}
