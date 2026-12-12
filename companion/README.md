# Goog Companion

Client-side helper for the Suspicious Speculars setup, shipped by `suspicious-launcher`. It carries
the fixes that cannot live in the pack or in Susy-Core.

Status: **block index in, project paused 2026-11-21**. The proxy scans the registered blocks around
the player and submits them; the entity index (trains) and the goog rarity are still to come. Nothing
here is pushed: the source exists only in this dev tree and the built jar only in the `0.2.0.2`
instance. Resume notes are in `Agents-extension.md` (Current focus) and the project knowledge plan.

## Why it exists

GregTech gives a bloom-on borderless lamp `SOLID` geometry only when `Mods.Optifine.isModLoaded()` is
true (`BloomEffectUtil.getEffectiveBloomLayer`), and SussyPatches rewrites that check to a real
OptiFine with a loaded shader pack. Under Demonica it is always false, so the lamp stays in the BLOOM
layer, GT's bloom pass draws it, and the shadow pass never sees it - and the shadow vertex shaders are
the only place floodfill voxels are written. The same holds for coils and for Torchmaster's invisible
lights: a light the shadow pass never draws cannot emit. This mod supplies the missing light without
touching the pack shader, Susy-Core or Demonica.

## What it does

1. **Floodfill proxy** (`seam/`). Registers a callback on Demonica's shadow pass
   (`net.irisshaders.iris.api.v0.IrisShadowRenderCallback` through
   `net.coderbot.iris.shadows.ShadowRenderCallbacks`, both resolved by name) and submits one GL
   point per voxel with the id in the `mc_Entity` attribute.

   The voxel is written by the pack's **vertex** shader, before rasterisation and before any alpha
   test, so a point is enough: no fragments, no depth, no colour, nothing visible. The only effect
   is an entry in `imgVoxelMask`, i.e. floodfill light or occlusion.

   `BlockIndex` caches the registered blocks per chunk section, scanning `sectionsPerTick` sections
   per client tick within `radius`, so a new or extinguished light shows up within a few seconds.

   Defaults: `torchmaster:invisible_light` submits the reserved **marker id 900** - no emission, no
   occlusion, the composite is meant to read the vanilla lightmap in that cell. It is the only rule
   that needs the shader side, so against a release shader (no marker branch) it must stay disabled:
   an unknown id writes a voxel whose block data is empty, which blocks light instead of passing it.
   The sixteen `gregtech:borderless_*_lamp` blocks (filtered on `light=true`, mapped to the candle
   ids they already use in `block.properties`) and the coils are ordinary LPV emitters:
   `gregtech:wire_coil` while GregTech reports it active, plus the six decorative
   `susy:*_coil_active[_inverted]` blocks following their `powered` state, one source per 2-block
   cell.

   Coils are the reason `activeOnly` exists: GregTech keeps the ACTIVE flag in an *unlisted*
   property, so it is read through `VariantActiveBlock.isBlockActive` by reflection, not from the
   blockstate.

2. **Goog rarity** (planned). `susy:goog` reported as a custom `IRarity` named `Legendary`,
   colour `GOLD`, through a one-method mixin on `Item#getRarity`. The block is resolved by registry
   name at runtime, so no Susy-Core dependency and no breakage when Susy-Core updates.

## Config

`config/googcompanion.json`, written with the defaults on first run:

| Key | Meaning |
|---|---|
| `enabled` | master switch |
| `radius` | blocks around the player to scan |
| `sectionsPerTick` | sections scanned per tick (one section = 4096 block reads) |
| `probe` | submit eight fixed points in front of the player instead of the index |
| `blocks[]` | `name`, `id`, and an optional `state` map that must match (e.g. `light: true`) |

## Why a point per voxel

`PopulateShadowVoxel` runs in the shadow vertex shaders (`shadow.vsh`, `shadow_entities.vsh`) and
calls `SetVoxelBlock` with `floor(playerPos)`. The fragment stage is irrelevant, the alpha test is
irrelevant, and geometry outside the cell is skipped by the clamp. So the cheapest submission is a
single vertex per voxel.

## Building

1.12.2 + ForgeGradle 2.3 predates Gradle 9. Use Gradle 4.10.3 with Zulu 8:

```bat
set JAVA_HOME=C:\Program Files\Zulu\zulu-8
%USERPROFILE%\.gradle\wrapper\dists\gradle-4.10.3-bin\<hash>\gradle-4.10.3\bin\gradle.bat build
```

The jar lands in `build/libs/goog-companion-<base>-<n>.jar`. `build.base` and `build.number` drive
the version and are not tracked.

## Dependencies

None at compile time. Demonica is required at runtime for the proxy and is detected by mod id; the
pack's shadow program must expose `mc_Entity`, otherwise the submission is skipped.

## Relationship to the pack

Ids come from the shader's `block.properties` and lights from `setup.csh`; this mod only submits
positions. Retuning a light's colour or range therefore never needs a mod rebuild.

The mod logo is the goog block texture from Susy-Core (`assets/gregtech/textures/blocks/goog.png`).
