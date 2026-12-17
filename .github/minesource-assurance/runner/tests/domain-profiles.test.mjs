import test from "node:test";
import assert from "node:assert/strict";
import { DOMAIN_PROFILES, domainProfile, inspectDomainCoverage } from "../core/domain-profiles.mjs";

test("all supported MineSource domains expose capability-driven profiles",()=>{
  for(const domain of ["chat","economy","warp","games","cosmetics","admin","core","anticheat","generic"]) {
    const profile=domainProfile(domain);
    assert.ok(Object.keys(profile.capabilities).length>0);
    assert.ok(profile.commonDimensions.includes("privacy-leak"));
  }
});
test("generic lifecycle-only plugin is not forced to implement a GUI or economy",()=>{
  const profile=domainProfile("generic");
  const result=inspectDomainCoverage({
    plugin:{domain:"generic",capabilities:["lifecycle"]},
    inventory:{events:[{id:"lifecycle"}]},
    scenarios:[{id:"startup-and-shutdown",covers:[...profile.commonDimensions,...profile.capabilities.lifecycle.dimensions]}]
  });
  assert.equal(result.valid,true);
  assert.deepEqual(result.errors,[]);
});
test("warp teleport capability activates safe-location and async chunk tests",()=>{
  const result=inspectDomainCoverage({
    plugin:{domain:"warp",capabilities:["teleport"]},
    inventory:{
      commands:[{id:"warp"}],permissions:[{id:"warp.use"}],features:[{id:"teleport"}],
      configuration:[{id:"worlds"}]
    },
    scenarios:[
      ...["safe-location","world-border-and-claim","async-chunk-loading","logout-during-teleport","no-safe-location"]
        .map(id=>({id,covers:[...domainProfile("warp").commonDimensions,...domainProfile("warp").capabilities.teleport.dimensions]}))
    ]
  });
  assert.equal(result.valid,true);
});
test("missing domain-specific tests block only capabilities actually declared",()=>{
  const result=inspectDomainCoverage({
    plugin:{domain:"economy",capabilities:["transactions"]},
    inventory:{commands:[{id:"pay"}],permissions:[{id:"pay.use"}],events:[{id:"transfer"}],configuration:[{id:"limits"}]},
    scenarios:[{id:"atomic-debit-credit",covers:[]}]
  });
  assert.equal(result.valid,false);
  assert.ok(result.errors.some(x=>x.includes("double-spend-race")));
});
test("unknown plugin capability is rejected rather than silently ignored",()=>{
  const result=inspectDomainCoverage({plugin:{domain:"warp",capabilities:["custom-feature"]},inventory:{},scenarios:[]});
  assert.equal(result.valid,false);
  assert.ok(result.errors.some(x=>x.includes("Unknown capability")));
});

test("optional scenarios do not count toward mandatory domain capability coverage",()=>{
  const profile=domainProfile("generic");
  const result=inspectDomainCoverage({
    plugin:{domain:"generic",capabilities:["lifecycle"]},
    inventory:{events:[{id:"lifecycle"}]},
    scenarios:[{id:"startup-and-shutdown",required:false,covers:profile.commonDimensions}]
  });
  assert.equal(result.valid,false);
  assert.ok(result.errors.some(error=>error.includes("startup-and-shutdown")));
  assert.ok(result.errors.some(error=>error.includes("Common Poka-Yoke")));
});
