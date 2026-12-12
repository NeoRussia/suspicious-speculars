package googcompanion;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Config for the floodfill proxy ({@code config/googcompanion.json}).
 *
 * <p>Ids are the shader's ids from {@code block.properties}; this mod never defines a light, it
 * only says "this block position has this id". Colour, range and occlusion stay pack data, so a
 * lamp can be retuned without a mod rebuild.
 */
public final class ProxyConfig {

    /** Bumped when a default changes; older files are migrated on load. */
    private static final int CONFIG_VERSION = 16;

    public Integer version;

    /** Master switch. */
    public boolean enabled = true;
    /** Radius around the player to scan, in blocks. */
    public int radius = 32;
    /** Chunk sections scanned per client tick; one section is 4096 block reads. */
    public int sectionsPerTick = 4;
    /** Probe mode: submit eight points in front of the player instead of the index. */
    public boolean probe = false;

    public List<BlockRule> blocks = defaults();
    public List<EntityRule> entities = new ArrayList<EntityRule>();

    /** One block type and the id to submit for it. */
    public static final class BlockRule {
        public String name;
        public int id;
        /**
         * Minimum spacing between submitted voxels of this rule, in blocks. Torchmaster fills a
         * lantern's radius with dozens of invisible lights; submitting them all saturates the
         * floodfill (the value clips and the hue rotates to red), so they are thinned out.
         */
        public int spacing = 1;
        /**
         * Only submit while the block reports GregTech's unlisted ACTIVE flag (functional coils and
         * other VariantActiveBlock blocks). The flag is not part of the blockstate, so the generic
         * state filter cannot see it.
         */
        public boolean activeOnly = false;
        /**
         * Only submit while the block actually reports block light. GT lamps are on when
         * {@code inverted == powered}, which is not expressible as a property filter (a plain lamp is
         * on while unpowered, an inverted one while powered), and their light value already encodes
         * it exactly. Used for the lamps.
         */
        public boolean litOnly = false;
        /**
         * Submit the id into the six air neighbours instead of the block's own cell. Needed for
         * blocks whose own cell is owned by the terrain pass (they emit light, so the voxel write
         * for their geometry lands after this mod's markers): submitting beside them colours the
         * surrounding air without fighting that write.
         */
        public boolean airNeighbours = false;
        /** Optional state filter: every listed property must match. */
        public Map<String, String> state = new LinkedHashMap<String, String>();
        /**
         * When set, submit {@code colourBase + (metadata & 15)} instead of {@code id}. For blocks whose
         * dye lives in the metadata, so one rule covers all sixteen colours; the shader maps the
         * range to its palette. Zero keeps the fixed-id behaviour.
         */
        public int colourBase = 0;
    }

    /** One entity type and the id to submit for its hull. Not used yet. */
    public static final class EntityRule {
        public String name;
        public int id;
    }

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    /**
     * Torchmaster's invisible lights are the reason this mod exists; the GT borderless lamps are
     * the ones whose geometry only ever reaches GT's own bloom layer. The ids are the candle ids
     * those lamps are already mapped to in block.properties, so they keep their colour.
     */
    private static List<BlockRule> defaults() {
        List<BlockRule> out = new ArrayList<BlockRule>();
        // Torchmaster's invisible lights are the only way a feral lantern covers its four-chunk
        // radius. They are submitted as *markers* (id 900): the cell says "a vanilla light lives
        // here" and the deferred pass uses the vanilla lightmap there, so a dense field of hidden
        // lights cannot sum in the floodfill. Dense and free: a marker emits nothing.
        // Torchmaster's invisible lights are air with a light level and no block id, so the
        // floodfill never seeds them and they exist only as vanilla light. Submitting them as
        // an emitter makes the radius real voxel light: 208 is BLOCK_LIGHT_9, spacing 2 keeps a
        // lantern's 255 lights from summing into clip.
        BlockRule invisible = rule("torchmaster:invisible_light", 208);
        invisible.spacing = 2;
        out.add(invisible);

        // ProjectRed's lamp *block* is deliberately not mapped. Its colour lives in the tile entity
        // and its light is a real block light, so the terrain voxel pass writes that cell after this
        // mod's shadow-pass marker and the marker is lost - verified in game. The multipart parts
        // (lantern, fixture, cage, fallout, buttons) work because their container block has neither
        // an id nor a light, so nothing competes with the marker; those stay in BlockIndex.scanParts.

        // GT borderless lamps are drawn by GT's bloom layer only, so their geometry never reaches the
        // voxel pass: without these submissions they light nothing beyond their own bloom. The ids are
        // the candle ids the pack maps the same blocks to, so the colour is the pack's.

        // GT borderless lamps are NOT submitted: they already light their surroundings through their
        // own block light, and a submission only adds a second colour on top of it.

        // ProjectRed's lamp block: its dye is tile-entity data and its own cell is written by the
        // terrain pass, so the marker goes into the air around it instead.
        ProxyConfig.BlockRule prLamp = rule("projectred-illumination:lamp", 0);
        prLamp.colourBase = 901;
        prLamp.spacing = 1;
        prLamp.litOnly = true;
        prLamp.airNeighbours = true;
        out.add(prLamp);

        // Coils: the functional wire coil is active while a multiblock runs; the decorative
        // active variants follow redstone (normal is lit when unpowered, inverted when powered).
        BlockRule wire = rule("gregtech:wire_coil", 208);
        wire.spacing = 4;
        wire.activeOnly = true;
        out.add(wire);

        coil(out, "heating_coil_active", "false");
        coil(out, "heating_coil_active_inverted", "true");
        coil(out, "wire_coil_active", "false");
        coil(out, "wire_coil_active_inverted", "true");
        coil(out, "cooling_coil_active", "false");
        coil(out, "cooling_coil_active_inverted", "true");
        return out;
    }

    private static BlockRule rule(String name, int id) {
        BlockRule r = new BlockRule();
        r.name = name;
        r.id = id;
        return r;
    }

    private static void coil(List<BlockRule> out, String name, String powered) {
        BlockRule r = rule("susy:" + name, 208);
        r.spacing = 4;
        r.state.put("powered", powered);
        out.add(r);
    }

    /** Dye order of the shader's 730-745 range, which is also the candle palette order. */
    private static int lampId(String colour) {
        String[] order = { "white", "orange", "magenta", "light_blue", "yellow", "lime", "pink",
                "gray", "silver", "cyan", "purple", "blue", "brown", "green", "red", "black" };
        for (int i = 0; i < order.length; i++) {
            if (order[i].equals(colour)) {
                return 730 + i;
            }
        }
        return 730;
    }

    /**
     * Older files gain the rules added since: v1 had no spacing (Torchmaster's lights were
     * submitted unfiltered and clipped the floodfill), v2 had no coil rules.
     */
    private static void migrate(ProxyConfig config) {
        List<BlockRule> defaults = defaults();
        for (BlockRule rule : config.blocks) {
            if (rule == null || rule.name == null) {
                continue;
            }
            if ("torchmaster:invisible_light".equals(rule.name)) {
                // v13: an emitter, not a marker. The floodfill produces the radius natively instead of
                // a per-cell vanilla fallback, which is what put a square on every hidden light.
                rule.id = 208; // BLOCK_LIGHT_9
                rule.spacing = 2;
            } else if (rule.name.startsWith("gregtech:") && rule.name.endsWith("_lamp")) {
                // v10: lamps have their own ids (730-745) and are gated on POWERED. Older files
                // carried the candle ids and a `light=true` filter, which lit unpowered lamps.
                String colour = rule.name.substring("gregtech:".length());
                if (colour.startsWith("borderless_")) {
                    colour = colour.substring("borderless_".length());
                }
                colour = colour.substring(0, colour.length() - "_lamp".length());
                rule.id = lampId(colour);
                rule.litOnly = true;
                rule.state.remove("powered");
            } else if (rule.name.contains("coil") && rule.id == 247) {
                // v6: coils are large adjacent surfaces; keep their sources modest too.
                rule.id = 208; // BLOCK_LIGHT_9
                if (rule.spacing < 4) {
                    rule.spacing = 4;
                }
            }
        }
        if (config.sectionsPerTick < 4) {
            // v3 and older scanned two sections per tick (~2.5 s per full cycle); coil activation
            // has no block event to invalidate a section, so the cycle is what sets its latency.
            config.sectionsPerTick = 4;
        }
        // v12: drop the ProjectRed lamp *block* rule. Its marker cannot win against the terrain
        // write for that cell, so it only produced a submission that never landed.
        for (int i = config.blocks.size() - 1; i >= 0; i--) {
            BlockRule r = config.blocks.get(i);
            if (r != null && "projectred-illumination:lamp".equals(r.name)) {
                config.blocks.remove(i);
            }
        }
        // v11: the shader maps GT lamps itself (ids 730-745, emitting metas only), so a mod rule for
        // them is redundant and could light an unlit lamp. Remove any that older files carry.
        for (int i = config.blocks.size() - 1; i >= 0; i--) {
            BlockRule r = config.blocks.get(i);
            if (r != null && r.name != null && r.name.startsWith("gregtech:")
                    && r.name.endsWith("_lamp")) {
                config.blocks.remove(i);
            }
        }
        // v15: borderless lamp rules are wrong - the lamps light themselves. Remove any that a file
        // carries from v14.
        for (int i = config.blocks.size() - 1; i >= 0; i--) {
            BlockRule r = config.blocks.get(i);
            if (r != null && r.name != null && r.name.startsWith("gregtech:borderless_")) {
                config.blocks.remove(i);
            }
        }
        for (BlockRule def : defaults) {
            BlockRule existing = null;
            for (BlockRule rule : config.blocks) {
                if (rule != null && def.name.equals(rule.name)) {
                    existing = rule;
                    break;
                }
            }
            if (existing == null) {
                config.blocks.add(def);
            } else if (def.spacing > 1 && existing.spacing < 2) {
                existing.spacing = def.spacing;
            }
        }
    }

    public static ProxyConfig load(File file) {
        if (file.isFile()) {
            try {
                String json = new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
                ProxyConfig loaded = GSON.fromJson(json, ProxyConfig.class);
                if (loaded != null) {
                    if (loaded.blocks == null) {
                        loaded.blocks = defaults();
                    }
                    if (loaded.entities == null) {
                        loaded.entities = new ArrayList<EntityRule>();
                    }
                    int fileVersion = loaded.version == null ? 0 : loaded.version;
                    if (fileVersion < CONFIG_VERSION) {
                        migrate(loaded);
                        save(file, loaded);
                    }
                    return loaded;
                }
            } catch (Throwable t) {
                GoogCompanion.warn("Could not read " + file + "; using defaults.", t);
            }
        }

        ProxyConfig fresh = new ProxyConfig();
        try {
            save(file, fresh);
        } catch (Throwable t) {
            GoogCompanion.warn("Could not write " + file + ".", t);
        }
        return fresh;
    }

    public void save(File file) {
        try {
            save(file, this);
        } catch (Throwable t) {
            GoogCompanion.warn("Could not write " + file + ".", t);
        }
    }

    private static void save(File file, ProxyConfig config) throws IOException {
        config.version = CONFIG_VERSION;
        File parent = file.getParentFile();
        if (parent != null) {
            parent.mkdirs();
        }
        Files.write(file.toPath(), GSON.toJson(config).getBytes(StandardCharsets.UTF_8));
    }

}
