const ROLES = new Set(["console","admin","moderator","player","guest","issuer","target","bystander","same-world","other-world","permission-holder","online-player"]);

/**
 * Checks observed delivery events against a declared routing/privacy contract.
 * contentPattern is a literal substring, never a regex (prevents catastrophic backtracking).
 * Event: { recipientId, recipientRole, channel, text, redacted? }.
 */
export function evaluateMessageDelivery(policy, events) {
  const failures=[];
  const allowed=new Set(policy.allowedRecipients||[]);
  const required=new Set(policy.requiredRecipients||[]);
  const forbidden=new Set(policy.forbiddenRecipients||[]);
  const needle=String(policy.contentPattern||"").toLocaleLowerCase();
  const observed=new Set();
  const recipients=new Map();
  if(!needle||needle.length>200) failures.push("Message selector must be a non-empty literal of at most 200 characters.");
  for(const role of [...allowed,...required,...forbidden]) if(!ROLES.has(role)) failures.push("Unknown recipient role: "+role);
  for(const event of events||[]) {
    const role=String(event.recipientRole||"");
    if(!ROLES.has(role)) { failures.push("Observed event has unknown recipient role: "+role); continue; }
    const haystack=String(event.text||"").toLocaleLowerCase();
    if(!needle||!haystack.includes(needle)) continue;
    observed.add(role);
    if(policy.channels?.length&&!policy.channels.includes(event.channel))
      failures.push("Matching message was emitted through undeclared channel: "+String(event.channel||"unknown"));
    if(!recipients.has(role)) recipients.set(role,new Set());
    recipients.get(role).add(String(event.recipientId||event.actor||role));
    if(forbidden.has(role)) failures.push("Message leaked to forbidden recipient role: "+role);
    if(!allowed.has(role)) failures.push("Message reached undeclared recipient role: "+role);
    if(policy.sensitive===true&&role==="console"&&!(policy.consoleMayReceiveRedactedAudit===true&&event.redacted===true))
      failures.push("Sensitive message appeared in console without explicitly redacted audit.");
  }
  for(const role of required) {
    if(!observed.has(role)) failures.push("Expected message not observed by required recipient role: "+role);
  }
  const minimums=[
    ["online-player","minimumRecipients"],
    ["same-world","minimumSameWorldRecipients"],
    ["other-world","minimumOtherWorldRecipients"],
    ["permission-holder","minimumPermissionHolders"],
    ["bystander","minimumBystanders"]
  ];
  for(const [role,key] of minimums) {
    const minimum=Number(policy[key]||0);
    if(minimum>0&&(recipients.get(role)?.size||0)<minimum)
      failures.push(policy.visibility+" reached "+(recipients.get(role)?.size||0)+" "+role+" actor(s); minimum required is "+minimum+".");
  }
  if(policy.visibility==="console-only"&&[...observed].some(role=>role!=="console")) failures.push("console-only message reached a player.");
  if(["private-player","private-target","actionbar-private","title-private","bossbar-private"].includes(policy.visibility)&&
    [...observed].some(role=>["bystander","same-world","other-world","permission-holder","online-player"].includes(role)))
    failures.push("Private message was exposed to an unrelated player.");
  if(policy.visibility==="silent"&&observed.size>0) failures.push("Silent operation emitted a matching message.");
  return {passed:failures.length===0,policyId:policy.id,observedRecipients:[...observed].sort(),
    recipientCounts:Object.fromEntries([...recipients].map(([key,value])=>[key,value.size])),failures};
}