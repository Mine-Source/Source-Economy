const COMMON_DIMENSIONS = [
  "invalid-input","missing-input","boundaries","permission-denial","duplicate","replay",
  "concurrency","stale-state","disconnect","persistence-failure","rollback","privacy-leak"
];

const PROFILES = {
  chat: {
    "private-messaging": { inventory:["messageSources"], scenarios:["private-message-routing"], dimensions:["privacy-leak"] },
    "public-channels": { inventory:["messageSources","permissions"], scenarios:["public-channel-routing"], dimensions:["privacy-leak"] },
    "moderation": { inventory:["commands","permissions","events"], scenarios:["mute-and-bypass","offline-target"], dimensions:["permission-denial","stale-state"] },
    "filters": { inventory:["configuration","events"], scenarios:["filter-abuse","rate-limit-budget"], dimensions:["invalid-input","rate-limit"] }
  },
  economy: {
    "transactions": { inventory:["commands","permissions","events","configuration"], scenarios:["atomic-debit-credit","double-spend-race","negative-overflow-nan","crash-consistency"], dimensions:["boundaries","concurrency","persistence-failure","rollback","duplicate","replay"] },
    "providers": { inventory:["integrations"], scenarios:["provider-unavailable"], dimensions:["integration-absent","integration-incompatible"] },
    "gui-shop": { inventory:["gui"], scenarios:["shop-gui-purchase-and-rollback"], dimensions:["stale-state","duplicate","rollback"] }
  },
  warp: {
    "teleport": { inventory:["commands","permissions","features","configuration"], scenarios:["safe-location","world-border-and-claim","async-chunk-loading","logout-during-teleport","no-safe-location"], dimensions:["cross-world","disconnect","resource-exhaustion","reload-disable"] },
    "paid-warps": { inventory:["integrations","events"], scenarios:["cooldown-and-refund"], dimensions:["integration-absent","rollback","duplicate"] },
    "warp-gui": { inventory:["gui"], scenarios:["warp-gui-navigation-and-action"], dimensions:["stale-state","permission-denial","duplicate"] }
  },
  games: {
    "game-lifecycle": { inventory:["features","events"], scenarios:["lobby-to-round-lifecycle","disconnect-and-rejoin","arena-cleanup"], dimensions:["disconnect","rollback","reload-disable"] },
    "teams-and-spectators": { inventory:["permissions","gui"], scenarios:["team-and-spectator-isolation"], dimensions:["permission-denial","privacy-leak","stale-state"] },
    "rewards": { inventory:["integrations","events"], scenarios:["exactly-once-reward"], dimensions:["concurrency","duplicate","replay","rollback"] }
  },
  cosmetics: {
    "ownership": { inventory:["features","configuration"], scenarios:["ownership-validation"], dimensions:["permission-denial","invalid-input","persistence-failure"] },
    "purchases": { inventory:["integrations","events"], scenarios:["purchase-rollback","equip-and-unequip"], dimensions:["duplicate","replay","rollback","persistence-failure"] },
    "visual-effects": { inventory:["events"], scenarios:["quit-cleanup","particle-budget"], dimensions:["disconnect","resource-exhaustion"] },
    "cosmetics-gui": { inventory:["gui"], scenarios:["cosmetics-gui-navigation"], dimensions:["stale-state","permission-denial"] }
  },
  admin: {
    "admin-commands": { inventory:["commands","permissions"], scenarios:["console-vs-player-sender","role-escalation"], dimensions:["wrong-sender","permission-denial"] },
    "admin-messages": { inventory:["messageSources"], scenarios:["private-admin-response"], dimensions:["privacy-leak"] },
    "destructive-actions": { inventory:["commands","gui"], scenarios:["destructive-confirmation"], dimensions:["stale-state","duplicate"] },
    "providers": { inventory:["integrations"], scenarios:["provider-fallback"], dimensions:["integration-absent","integration-incompatible"] }
  },
  core: {
    "lifecycle": { inventory:["events"], scenarios:["enable-disable-reload","task-and-listener-cleanup"], dimensions:["reload-disable","resource-exhaustion"] },
    "items": { inventory:["features","configuration"], scenarios:["item-boundaries"], dimensions:["boundaries","invalid-input","duplicate"] },
    "world-management": { inventory:["events"], scenarios:["world-unload"], dimensions:["cross-world","disconnect"] },
    "public-api": { inventory:["publicApis"], scenarios:["api-contract"], dimensions:["invalid-input","boundaries"] }
  },
  anticheat: {
    "movement-analysis": { inventory:["features","events"], scenarios:["legitimate-movement-corpus","adversarial-packet-corpus","latency-jitter"], dimensions:["replay","concurrency","resource-exhaustion"] },
    "alerts": { inventory:["messageSources","permissions"], scenarios:["safe-alert-routing"], dimensions:["privacy-leak","permission-denial"] },
    "calibration": { inventory:["configuration"], scenarios:["false-positive-budget"], dimensions:["boundaries","invalid-input"] }
  },
  generic: {
    "lifecycle": { inventory:["events"], scenarios:["startup-and-shutdown"], dimensions:["reload-disable","resource-exhaustion"] },
    "commands": { inventory:["commands","permissions"], scenarios:["permission-boundaries"], dimensions:["permission-denial","wrong-sender","invalid-input"] },
    "configuration": { inventory:["configuration"], scenarios:["configuration-recovery"], dimensions:["missing-input","invalid-input","persistence-failure"] }
  }
};

export const DOMAIN_PROFILES = Object.freeze(PROFILES);

export function domainProfile(domain) {
  const capabilities=PROFILES[domain];
  if(!capabilities) throw new Error("Unknown plugin domain: "+domain);
  return {domain,commonDimensions:[...COMMON_DIMENSIONS],capabilities};
}

/**
 * Capability-driven coverage avoids requiring a GUI, economy provider or other feature
 * that a particular plugin does not actually ship. Every declared capability, however,
 * activates its full set of inventory and scenario requirements.
 */
export function inspectDomainCoverage(manifest) {
  const profile=domainProfile(manifest.plugin?.domain||"");
  const errors=[];
  const inventory=manifest.inventory||{};
  const scenarios=manifest.scenarios||[];
  const capabilities=manifest.plugin?.capabilities||[];
  if(!Array.isArray(capabilities)||capabilities.length===0)
    errors.push("Plugin must declare at least one domain capability.");
  const seen=new Set();
  const requiredScenarios=scenarios.filter(s=>s.required!==false);
  const scenarioIds=new Set(requiredScenarios.map(s=>s.id));
  const covered=new Set(requiredScenarios.flatMap(s=>s.covers||[]));

  for(const capability of capabilities) {
    if(seen.has(capability)) {
      errors.push("Duplicate plugin capability: "+capability);
      continue;
    }
    seen.add(capability);
    const requirement=profile.capabilities[capability];
    if(!requirement) {
      errors.push("Unknown capability for domain "+profile.domain+": "+capability);
      continue;
    }
    for(const kind of requirement.inventory) {
      if(!Array.isArray(inventory[kind])||inventory[kind].length===0)
        errors.push("Capability "+capability+" requires non-empty inventory."+kind);
    }
    for(const scenario of requirement.scenarios) {
      if(!scenarioIds.has(scenario))
        errors.push("Capability "+capability+" is missing specialized scenario: "+scenario);
    }
    for(const dimension of requirement.dimensions) {
      if(!covered.has(dimension))
        errors.push("Capability "+capability+" lacks Poka-Yoke coverage for "+dimension);
    }
  }

  for(const dimension of COMMON_DIMENSIONS) {
    if(!covered.has(dimension))
      errors.push("Common Poka-Yoke dimension has no linked scenario coverage: "+dimension);
  }

  return {
    valid:errors.length===0,
    profile:{domain:profile.domain,capabilities:[...seen],commonDimensions:[...COMMON_DIMENSIONS]},
    errors
  };
}
