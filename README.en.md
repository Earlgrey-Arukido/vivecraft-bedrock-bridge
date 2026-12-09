# VivecraftBedrockBridge

[日本語](README.md) | English

**A Paper plugin that lets Bedrock Edition players see the movements of Vivecraft (Java VR) players.**

Normally, a Vivecraft player's head, arm and leg movements are only visible to other Vivecraft players. Bedrock players joining through Geyser just see a regular player model.
This plugin reads VR player poses from the developer metadata provided by the Vivecraft Spigot Extension (VSE), applies them to a following armor stand (a "mannequin"), and uses the Geyser official pack (GeyserIntegratedPack) and its custom armor stand pose support to deliver those movements to Bedrock players.

See [docs/PROJECT.md](docs/PROJECT.md) for the background, research notes and development phases (currently in Japanese only).

## Requirements

- Paper server (Minecraft 1.21 or later; the development server runs 26.3)
- [Vivecraft Spigot Extension](https://modrinth.com/project/o8TGTrsR) (VSE)
- For Bedrock support: Geyser + Floodgate + GeyserIntegratedPack

## How it works

1. Read the metadata VSE attaches to each VR player (`head.pos`, `righthand.pos`, `lefthand.pos`, and with full body tracking also `waist`, `*foot`, etc.)
2. Spawn an armor stand (mannequin) that follows the VR player
3. Compute pose angles for each body part from the head orientation and the joint-to-hand/foot directions (a simple IK approximation for arms and legs) and apply them to the mannequin
4. Bedrock clients receive the armor stand poses through GeyserIntegratedPack, so the mannequin moves just like the VR player

Note on precision: angles sent to Bedrock are rounded to whole degrees by Geyser (roughly 1 cm steps at the hand).

## Commands

- `/vivebridge status` — show VR players and mannequins
- `/vivebridge reload` — reload the config (permission: `vivebridge.admin`, OP by default)

## Configuration (config.yml)

- `update-interval-ticks` — pose update interval (default: 2)
- `debug-pose-log` — periodically log pose coordinates (default: false)
- `mannequin-name-suffix` — suffix for the mannequin's name tag (default: ` (VR)`)

## Building

```
./gradlew jar
```

Put the output `build/libs/VivecraftBedrockBridge.jar` into your server's `plugins/` folder.

## Status

- v0.7.0: The leg motion layer (Stage 3 S3-2). The thigh/shin properties — always 0 until now — are finally driven. Tracking is detected per player: if VSE metadata exposes both feet (and both knees), the player is FBT and real data wins (the real knee passes through a plausibility gate like the arm's M3 gate); head+hands-only (3-point) players get procedural legs generated from their movement state — walk/run (phase driven by distance traveled, amplitude by speed), swimming (flutter kick), airborne (legs trail), riding (seated), and idle (subtle weight shift instead of a statue stance). The detected mode is shown honestly in `/vivebridge status` and ikdebug: if VSE exposes no leg data, the label says "3-point (procedural legs)". Mode switches use hysteresis (0.3 s up / 0.5 s down) plus a 0.25 s crossfade so feet never pop. Physical crouching is detected from eye-height drop and lowers the whole mannequin, so the leg IK bends the knees naturally. The leg IK is a two-bone solver matched to the pack geometry (0.375 m thigh/shin); the knee always leads forward and folds backward. Design note: the Stage 3 plan's Q2 (compute gait in Molang on the Bedrock side) is superseded — the 29 registered properties have no gait channel, so gait is computed server-side into angles. Verification: harness 326/326 checks pass (all 201 prior checks kept, plus the new 125-check leg Series L; two real bugs found and fixed along the way — a direction-smoothing flip bug and a straight-leg reach margin). Deployed and startup-verified (visual check pending the user's next VR session: walk / run / swim / crouch / jump / idle)
- v0.6.7: A design-pivot release implementing the user's principle: "this project exists to SHOW movement — set a numerical limit (a dead zone) the arm may not enter, and prioritize looks over positional accuracy." The close-pose correction is no longer an optimizer negotiating penetration against a displacement budget (the v0.6.5/v0.6.6 lexicographic solver is retired); it is a CLAMP against a hard keep-out shell — the armor-grown torso box expanded by `keepout-shell-margin` (new config key, default 0.02 m, tunes the in-game "float" feel). When the raw pose overlaps the shell, the pose is projected onto the surface until the overlap is gone (no displacement budget), then pulled back toward the raw pose without ever re-entering — so a pressed hand rests on the surface and slides along it, and the elbow is likewise kept out. Kept from v0.6.6: the M3 elbow plausibility gate, twist-inclusive judging, and the bit-identical open-pose path. Two proximity-trigger blind spots (M3-signature elbow-behind presses, and presses inside the front slab beside the box) are backstopped by direct overlap measurement under those signatures only; natural graze poses keep the model's built-in flush contact untouched. Verification (stateful x30 replays, twist-inclusive exact SAT vs the real box): penetration 0.0000 on every fixture — REC1/REC2, opposite chest, attention, deep press (v0.6.6: 0.04-0.15) — attention-rise transit capsule 0.170 -> 0.0217, and a new press-and-slide series stays at 0.0000 at every step while the hand glides along the surface. Cost, stated honestly: deep presses now move the hand target 0.28-0.68 m (the fat forearm prism crossing an armored chest; the rendered wrist moves less) — the deliberate trade the user's principle asks for. Harness: 201/201 checks pass (displacement-cap checks re-based to runaway guards with justification comments; shell-rest checks and Series H added). Deployed and startup-verified (visual re-test pending)
- v0.6.6: Diagnosis-driven fix round after the v0.6.5 field test ("none of it is fixed"). The user's decision — for deep folded poses, zero penetration wins and the hand may float up to ~0.10 m — is baked into the acceptance criteria. Diagnosis found three mechanisms: (M3) REC1's right-arm VSE elbow input sat 0.245 m behind the shoulder plane while the hand was in front, and was adopted unconditionally — this was the real identity of "the whole arm goes to my back"; (M2) collision judgment used the twist-free frame while rendering applies twist (REC2 flipped clear → penetrating); (M1) the close correction demanded 0.29–0.30 m of hand displacement. Fixes: an elbow plausibility gate (hand in front + elbow behind the back plane → reject, fall back to pole IK; REC1 right rejected, REC1/REC2 left kept), all judging on the single rendered frame (converged twist + settled frame; hand segment radius unified to 0.10 m), direction-space polish of genuine elbow/target pairs with lexicographic selection (penetration first, then least displacement), a hard 0.10 m target-space displacement cap, a never-worse-than-raw final guard, and a top-back crossing trigger. Honest note: under the 0.10 m cap, ~0 penetration is geometrically impossible for the deep press poses (floors: opposite chest ≈ 0.108 m, REC1 right ≈ 0.150 m, attention ≈ 0.082 m) — v0.6.5's lower numbers were bought with 0.26–0.36 m of hand travel. The solver now sits at/near the floors with displacement in budget on every fixture. Harness re-based to stateful ×30 replay, twist-inclusive, displacement-capped: 174/174 checks pass. Deployed and startup-verified (visual re-test pending)
- v0.6.5: Rebuilt close-pose correction after the v0.6.4 field test (chest/shoulder touch penetration and attention elbow burial remained; hand twist was already fixed and is untouched). Target placement was verified correct by hand-recomputing capture 2; the real cause was the v0.6.4 strict mode itself running away (solved hand 0.556 m from the raw target, elbow lifted above the shoulder). New close-pose path (front press + side rise): solves the rendered bone segments, judges with exact SAT on the frame the pose will actually wear, budgets displacement from the origin (wrist 0.28 m / elbow 0.26 m, enforced by bisection), pushes an in-box elbow out through allowed faces only, and never changes the fold/pole side. Non-close poses are bit-identical to v0.6.4. 162/162 harness checks pass; deployed and startup-verified (visual check pending)
- v0.6.4: Fixes from real `ikdebug` captures of the v0.6.3 field test. (1) The 90° hand-twist offset: VSE's metadata `.rot` always returns the HEAD quaternion for every body part (verified in captures and bytecode), so the twist was being computed from the head. Per-part orientation is now read via reflection (`VivePlayer.getBodyPartOrientation`) and the twist target is the device +X axis (knuckle line = elbow hinge axis), VRChat-style; calibration replay reads 0.00° neutral / +50.00° pronation / −80.00° supination. (2) Chest/shoulder/attention penetration: the solver's capsule stop-criterion under-measured the square-prism forearm (exact OBB SAT of v0.6.3's outputs: 0.077–0.103 m). Poses whose hand target presses within 0.07 m of the torso front now solve against a surface criterion (captures recompute to 0.000–0.014 m); all other poses keep v0.6.3 behavior bit-for-bit. 125/125 harness checks pass; deployed and startup-verified (visual check pending)
- v0.3.1: Fixes from Mina's (Claude) code review (arm-pose math near horizontal, mannequin visibility gap at spawn, tick counter, Floodgate retry, reload interval, lagging body yaw)
- v0.3.0: Phase 3 per-viewer visibility now also applies in VR mode, shoulder/hip origins moved to head.pos / waist, added `show-mannequin-to-java` toggle for Java-side visual checks
- v0.2.0: Demo mode (synthetic poses to verify Bedrock rendering without VR) + early Phase 3 per-viewer visibility (demo mode only)
- v0.1.1: Fixed mannequins remaining after a player leaves VR mode; mannequins are now non-collidable
- v0.1.0: Phase 1 (reading poses from VSE metadata) + first version of Phase 2 (mannequin following with head/arm/leg poses)
- Live testing (checking poses in VR and on Bedrock) is still to come
- See [CHANGELOG.md](CHANGELOG.md) for details

## Test Server

A public test server for this plugin is running (expect restarts and changes without notice).

- Address: `vivecraft-view-for-bedrock.go.tryaltare.ai`
- Java Edition: join with the address only (Paper / Minecraft 26.3)
- Bedrock Edition: address + port `25073` (via Geyser + Floodgate, no Java account needed)
- The server is located in Stockholm, so ping from Japan is on the higher side

## Authors

Arukido (Earlgrey-Arukido) + ALTERNA
