# Adapter contract

Each adapter lives in Universe and implements the core scenario interface. Plugin repositories may supply declarative fixtures and at most a narrow domain adapter; they must not fork the engine.

## Required adapter behavior

- Declare supported platform, Minecraft, Java, client/protocol and dependency versions.
- Implement prepare, execute, observe/assert and cleanup with bounded timeouts.
- Return structured observations, never rely on console text alone when a protocol-level assertion exists.
- Separate server console, player chat, action bar/title/boss bar, RCON and plugin audit log channels.
- Preserve actor identity and permission snapshots; revalidate permission after state changes.
- Ensure cleanup is idempotent and report cleanup failure as blocking.
- Use a unique temp workspace, ports, world/data directory, random credentials and process group per run.
- Never connect to an external server, use production credentials, or run destructive actions outside throwaway fixtures.

## Minecraft adapters

Paper, Spigot and Purpur are selectable Bukkit runtime targets. Each plugin declares exactly the platforms it supports and requires in its manifest; the runner executes every required target and never invents compatibility. The same built JAR/hash is used across the declared matrix. A missing target must never be silently substituted by another server implementation.

A Minecraft adapter must be able to:
- start and stop a pinned server build; verify checksum and startup readiness;
- install the exact artifact and declared dependencies;
- execute player actions with synthetic clients, and console actions through a separate console transport;
- inspect command/alias/permission registrations and exercise every declared feature;
- open GUI trees, inspect actual slots, classify decorative elements, click all declared action types with safe fixtures, verify state and messages, and replay paths from clean state;
- create deterministic worlds/blocks/entities/items and reset or snapshot them between scenarios;
- simulate latency, disconnect, reconnect, tab completion, movement and multiple roles;
- capture logs/metrics, profile hot paths, verify no remaining tasks/entities/files/processes and teardown.

## Domain adapters

Economic, teleport, chat, minigame, cosmetic, staff and anticheat behaviors are not inferred from labels or guessed from the plugin name. Each feature needs domain-specific fixtures and observable postconditions. An adapter with no scenario proving the actual side effect is not functional coverage.

## Test the tester

Every adapter must have self-tests for normal operation, malformed inputs, timeouts, disconnects, server crashes, stale GUI state, actor mismatch, cleanup failure and corrupted evidence. Runner errors must be distinguishable from plugin defects. Known false positives get regression fixtures, not suppressed limits.
