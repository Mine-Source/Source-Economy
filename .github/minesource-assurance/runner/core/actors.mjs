export function syntheticUsername(id) {
  const normalized = String(id ?? "").toLowerCase().replace(/[^a-z0-9]/g, "").slice(0, 13);
  if (!normalized) throw new Error("Synthetic actor ID must contain at least one ASCII letter or digit.");
  const username = "MSQ" + normalized;
  if (username.length < 3 || username.length > 16 || !/^[A-Za-z0-9_]+$/.test(username))
    throw new Error("Synthetic Minecraft username is invalid: " + username);
  return username;
}
