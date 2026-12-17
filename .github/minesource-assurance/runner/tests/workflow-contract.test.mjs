import test from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";
import YAML from "yaml";

const repoRoot=path.resolve(path.dirname(fileURLToPath(import.meta.url)),"../..");
const workflowsDir=path.join(repoRoot,".github","workflows");

test("all GitHub Actions workflow files parse as valid unique-key YAML",()=>{
  const files=fs.readdirSync(workflowsDir).filter(name=>name.endsWith(".yml")||name.endsWith(".yaml"));
  assert.ok(files.length>0);
  for(const name of files) {
    const source=fs.readFileSync(path.join(workflowsDir,name),"utf8");
    const document=YAML.parseDocument(source,{uniqueKeys:true,prettyErrors:true});
    assert.deepEqual(document.errors,[],name+" has invalid YAML");
    assert.ok(document.toJS()&&typeof document.toJS()==="object",name+" must contain a YAML mapping");
  }
});

test("reusable v3 workflow requires a manifest, plugin JAR and pinned BuildTools hash",()=>{
  const file=path.join(workflowsDir,"reusable-minecraft-production-assurance.yml");
  const workflow=YAML.parse(fs.readFileSync(file,"utf8"));
  const inputs=workflow.on.workflow_call.inputs;
  assert.equal(inputs.universe_ref,undefined,"copied runner must not depend on a central checkout");
  for(const key of ["manifest_path","plugin_jar_path","minecraft_version"])
    assert.equal(inputs[key].required,true,key+" must be required");
  assert.equal(inputs.spigot_buildtools_sha256.required,false,"Paper-only plugins must not need Spigot BuildTools");
  assert.equal(inputs.spigot_buildtools_sha256.default,"");
  assert.ok(workflow.jobs.assurance.steps.some(step=>step["working-directory"]===".github/minesource-assurance"));
  assert.ok(!workflow.jobs.assurance.steps.some(step=>step.with?.repository==="Mine-Source/MineSource-Universe"),
    "workflow must execute the vendored runner rather than fetching a central repository");
  assert.ok(workflow.jobs.assurance.steps.some(step=>String(step.name).includes("Provision pinned stable Paper and Spigot")));
  const provision=workflow.jobs.assurance.steps.find(step=>String(step.name).includes("Provision pinned stable Paper and Spigot"));
  assert.match(provision.run,/--proto '=https'/);
  assert.match(provision.run,/--proto-redir '=https'/);
  assert.match(provision.run,/--max-redirs 3/);
  assert.match(provision.run,/--max-filesize "\$BUILDTOOLS_MAX_BYTES"/);
  assert.match(provision.run,/BUILDTOOLS_SIZE > BUILDTOOLS_MAX_BYTES/);
  assert.match(provision.run,/sha256sum --check --status/);
  assert.match(provision.run,/mktemp/);
  const manifestStep=workflow.jobs.assurance.steps.find(step=>String(step.name).includes("Prepare an ephemeral runtime manifest"));
  assert.ok(manifestStep,"ephemeral manifest preparation step is required");
  assert.match(manifestStep.env.PLUGIN_JAR,/steps\.plugin\.outputs\.path/);
  assert.match(manifestStep.run,/sha256sum "\$PLUGIN_JAR"/);
  assert.match(manifestStep.run,/\.artifact\.sha256=\$pluginSha/);
  const buildGuard=workflow.jobs.assurance.steps.find(step=>String(step.name).includes("Require exactly one supported plugin build system"));
  assert.ok(buildGuard,"build-system guard is required");
  assert.ok(buildGuard.run.includes("pom.xml")&&buildGuard.run.includes("gradlew"));
  const mavenBuild=workflow.jobs.assurance.steps.find(step=>String(step.name).includes("Build and test Maven plugin artifact"));
  const gradleBuild=workflow.jobs.assurance.steps.find(step=>String(step.name).includes("Build and test Gradle plugin artifact"));
  assert.ok(mavenBuild&&gradleBuild,"both Maven and Gradle build paths are required");
  assert.ok(String(mavenBuild.if).includes("pom.xml"));
  assert.ok(String(gradleBuild.if).includes("gradlew"));
  assert.match(gradleBuild.run,/gradlew --no-daemon clean build/);
  const paperOnly=workflow.jobs.assurance.steps.find(step=>String(step.name).includes("Provision Paper-only matrix"));
  assert.ok(paperOnly,"Paper-only plugins must skip the Spigot build");
  assert.match(paperOnly.run,/SPIGOT_REQUIRED/);
  assert.ok(workflow.jobs.assurance.steps.some(step=>String(step.name).includes("Run universal runtime assurance")));
  assert.ok(workflow.jobs.assurance.steps.some(step=>step.uses==="actions/upload-artifact@v7"));
});

test("security workflow scans both runner languages",()=>{
  const workflow=YAML.parse(fs.readFileSync(path.join(workflowsDir,"runner-security.yml"),"utf8"));
  const jobs=Object.values(workflow.jobs);
  assert.ok(jobs.some(job=>job.steps.some(step=>step.with?.languages==="javascript")));
  assert.ok(jobs.some(job=>job.steps.some(step=>step.with?.languages==="java")));
  const javaJob=jobs.find(job=>job.steps.some(step=>step.with?.languages==="java"));
  const bridgeBuild=javaJob.steps.find(step=>String(step.name).includes("Build the test-only Bukkit bridge"));
  assert.ok(bridgeBuild,"CodeQL Java must compile the vendored test bridge");
  assert.match(bridgeBuild.run,/\.github\/minesource-assurance\/runner\/adapters\/minecraft\/permission-bridge\/pom\.xml/);
});
