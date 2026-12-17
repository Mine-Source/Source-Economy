import crypto from "node:crypto";

const QUOTE = String.fromCharCode(39);
const BASE_CORPUS = [
  "", " ", "\t", "-1", "-0", "0", "1", "2147483647", "2147483648",
  "-2147483648", "-2147483649", "9223372036854775807", "NaN", "Infinity", "-Infinity",
  "1e309", "0x10", "1.5", "../", "../../", "../../../etc/passwd",
  "x" + QUOTE + " OR " + QUOTE + "1" + QUOTE + "=" + QUOTE + "1", "DROP TABLE users", "null", "undefined", "§4red",
  "😀", "ｅｘａｍｐｌｅ", "[[[[[[]]]]]]", "{{{{{{}}}}}}", "%s%s%s%s",
  "A".repeat(220), " ".repeat(220), "../".repeat(60)
];
const ALPHABET = Array.from("abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789_-/.:;!?%$§😀").concat([QUOTE,String.fromCharCode(34),"(",")","[","]","{","}"]);

function truncateUtf16(value, maximum) {
  let output="";
  for(const character of String(value)) {
    if(output.length+character.length>maximum) break;
    output+=character;
  }
  return output;
}

export function generateFuzzInputs({iterations=32,seed="minesource-fuzz-v1",maxPayloadLength=180}={}) {
  if(!Number.isInteger(iterations)||iterations<1||iterations>1000)
    throw new Error("Fuzz iterations must be between 1 and 1000.");
  if(!Number.isInteger(maxPayloadLength)||maxPayloadLength<1||maxPayloadLength>220)
    throw new Error("Fuzz payload maximum must be between 1 and 220 characters.");
  const base=BASE_CORPUS.map(value=>truncateUtf16(value,maxPayloadLength));
  const digest=crypto.createHash("sha256").update(String(seed)).digest();
  let state=digest.readUInt32LE(0)||0x9e3779b9;
  const next=()=>{state=(Math.imul(state,1664525)+1013904223)>>>0;return state;};
  const generated=[];
  for(let i=0;i<iterations;i++){
    const length=1+(next()%maxPayloadLength);
    let value="";
    while(value.length<length) {
      const character=ALPHABET[next()%ALPHABET.length];
      if(value.length+character.length>length) continue;
      value+=character;
    }
    generated.push(value);
  }
  return [...base,...generated];
}
