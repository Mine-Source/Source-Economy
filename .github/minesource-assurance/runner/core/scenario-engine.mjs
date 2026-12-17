function withTimeout(promise,seconds,label,onTimeout) {
  const requested=Number(seconds??30);
  const timeout=Number.isFinite(requested)?Math.max(1,requested):30;
  const controller=new AbortController();
  let timer;
  const timeoutPromise=new Promise((_,reject)=>{
    timer=setTimeout(()=>{
      const error=new Error(label+" timed out after "+timeout+"s");
      try { onTimeout?.(error); } catch {}
      reject(error);
    },timeout*1000);
  });
  return Promise.race([Promise.resolve(promise),timeoutPromise])
    .finally(()=>{clearTimeout(timer);controller.abort();});
}

/**
 * Adapter contract: prepare(scenario, context), execute(step, context),
 * assert(assertion, scenario, context), cleanup(action, scenario, context).
 * The context includes an AbortSignal for adapters able to cancel active IO.
 */
export async function executeScenario(scenario,adapter,context={},policy={}) {
  const result={id:scenario.id,domain:scenario.domain,status:"passed",steps:[],assertions:[],cleanup:[],errors:[]};
  const fail=error=>{result.status="failed";result.errors.push(String(error?.stack||error));};
  if(!Array.isArray(scenario.assertions)||scenario.assertions.length===0)
    return {...result,status:"failed",errors:["Scenario has no meaningful assertions."]};
  if(scenario.stateChanges===true&&(!Array.isArray(scenario.cleanup)||scenario.cleanup.length===0))
    return {...result,status:"failed",errors:["State-changing scenario has no cleanup plan."]};

  const scenarioTimeout=Math.max(1,Number(policy.scenarioTimeoutSeconds||180));
  const deadline=Date.now()+scenarioTimeout*1000;
  const scenarioController=new AbortController();
  const remaining=()=>Math.max(1,Math.ceil((deadline-Date.now())/1000));
  let activeOperation=null;
  let activeOperationSettled=true;
  const bounded=(promise,requested,label)=>{
    const operation=Promise.resolve(promise);
    activeOperation=operation;
    activeOperationSettled=false;
    operation.then(
      ()=>{if(activeOperation===operation) activeOperationSettled=true;},
      ()=>{if(activeOperation===operation) activeOperationSettled=true;}
    );
    return withTimeout(
      operation,Math.min(Number(requested||policy.stepTimeoutSeconds||30),remaining()),label,
      error=>scenarioController.abort(error)
    ).finally(()=>{
      if(activeOperation===operation&&activeOperationSettled) activeOperation=null;
    });
  };

  try {
    const scopedContext={...context,signal:scenarioController.signal,deadline};
    if(typeof adapter.prepare==="function")
      await bounded(adapter.prepare(scenario,scopedContext),policy.stepTimeoutSeconds||30,"prepare "+scenario.id);

    for(const step of scenario.steps||[]) {
      try {
        const value=await bounded(adapter.execute(step,scopedContext),step.timeoutSeconds||policy.stepTimeoutSeconds||30,"step "+step.id);
        const stepPassed=value!==false&&value?.passed!==false;
        result.steps.push({id:step.id,status:stepPassed?"passed":"failed",observation:value??null});
        if(!stepPassed) {
          const error=new Error("Step reported an explicit failure: "+step.id);
          scenarioController.abort(error);
          fail(error);
          break;
        }
      } catch(error) {
        result.steps.push({id:step.id,status:"failed",error:String(error?.message||error)});
        scenarioController.abort(error);
        fail(error);
        break;
      }
    }

    if(result.status==="passed") {
      for(const assertion of scenario.assertions) {
        try {
          const outcome=await bounded(adapter.assert(assertion,scenario,scopedContext),policy.stepTimeoutSeconds||30,"assertion "+assertion);
          const passed=outcome===true||outcome?.passed===true;
          result.assertions.push({id:assertion,status:passed?"passed":"failed",observation:typeof outcome==="object"?outcome:undefined});
          if(!passed) fail("Assertion failed: "+assertion);
        } catch(error) {
          result.assertions.push({id:assertion,status:"failed",error:String(error?.message||error)});
          scenarioController.abort(error);
          fail(error);
          break;
        }
      }
    }
  } catch(error) {
    scenarioController.abort(error);
    fail(error);
  } finally {
    scenarioController.abort();
    // Never run cleanup concurrently with an adapter operation that ignored cancellation.
    if(activeOperation&&!activeOperationSettled) {
      const graceSeconds=Math.min(10,Math.max(0,Number(policy.cancellationGraceSeconds??2)));
      if(graceSeconds>0) {
        await Promise.race([
          activeOperation.then(()=>{},()=>{}),
          new Promise(resolve=>setTimeout(resolve,graceSeconds*1000))
        ]);
      }
      if(!activeOperationSettled) {
        const error=new Error("Active adapter operation did not stop after cancellation; cleanup was blocked to prevent concurrent world mutation.");
        fail(error);
        for(const action of scenario.cleanup||[])
          result.cleanup.push({action,status:"blocked",error:error.message});
        activeOperation=null;
        result.halted=true;
      }
    }
    // Cleanup has its own budget and is attempted only after active work has settled.
    const cleanupController=new AbortController();
    const cleanupContext={...context,signal:cleanupController.signal,deadline:Date.now()+(Number(policy.cleanupTimeoutSeconds)||20)*1000};
    for(const action of scenario.cleanup||[]) {
      if(result.cleanup.some(entry=>entry.status==="blocked")) break;
      try {
        await withTimeout(
          adapter.cleanup(action,scenario,cleanupContext),
          policy.cleanupTimeoutSeconds||20,
          "cleanup "+scenario.id,
          error=>cleanupController.abort(error)
        );
        result.cleanup.push({action,status:"passed"});
      } catch(error) {
        cleanupController.abort(error);
        result.cleanup.push({action,status:"failed",error:String(error?.message||error)});
        fail(new Error("Cleanup failed for "+scenario.id+": "+(error?.message||error)));
        // A timed-out or failed cleanup may still be running. Do not start
        // another cleanup action concurrently against uncertain state.
        break;
      }
    }
  }
  if(result.status!=="passed"&&policy.failOnScenarioFailure!==false) result.blocking=true;
  return result;
}