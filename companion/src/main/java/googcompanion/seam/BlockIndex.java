package googcompanion.seam;

import googcompanion.GoogCompanion;
import googcompanion.ProxyConfig;
import net.minecraft.block.Block;
import net.minecraft.block.properties.IProperty;
import net.minecraft.block.state.IBlockState;
import net.minecraft.client.Minecraft;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import net.minecraftforge.event.world.BlockEvent;
import net.minecraftforge.event.world.WorldEvent;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;
import net.minecraftforge.fml.common.gameevent.TickEvent;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/**
 * Finds the registered blocks near the player and caches them per chunk section.
 *
 * <p>The block rules are resolved lazily rather than at preInit: mods register their blocks during
 * their own preInit, and this mod's runs first ("googcompanion" sorts before "gregtech" and
 * "torchmaster"), so a preInit lookup finds nothing. Resolution therefore happens on world load,
 * with a few retries on the client tick if that is ever too early.
 *
 * <p>A full scan of the volume around the player is 4096 block reads per section, so it is spread
 * over ticks: every tick scans {@code sectionsPerTick} sections, round-robin, and a section's list
 * is reused until its turn comes again.
 */
public final class BlockIndex {

    public interface Sink {
        void voxel(int x, int y, int z, int id, int spacing);
    }

    private static final Map<Long, List<int[]>> CACHE = new HashMap<Long, List<int[]>>();
    /** Sections whose contents changed since the last scan, visited before the round-robin. */
    private static final Map<Long, int[]> DIRTY = new HashMap<Long, int[]>();
    private static final Map<Block, ProxyConfig.BlockRule> RULES = new HashMap<Block, ProxyConfig.BlockRule>();

    private static boolean resolved;
    private static int attempts;

    private static Method gtIsBlockActive;
    private static Method partList;
    private static boolean partsUnavailable;
    private static boolean partColourLogged;
    private static boolean partsLogged;
    private static boolean blockColourLogged;
    private static boolean gtActiveLookupFailed;

    private static Object irisApi;
    private static Method isShaderPackInUse;
    private static boolean irisApiMissing;

    private static World world;
    private static List<int[]> volume = Collections.emptyList();
    private static long volumeKey = Long.MIN_VALUE;
    private static int cursor;

    public BlockIndex() {
    }

    @SubscribeEvent
    public void onWorldLoad(WorldEvent.Load event) {
        ensureRules(GoogCompanion.config());
        DIRTY.clear();
    }

    @SubscribeEvent
    public void onBlockPlaced(BlockEvent.PlaceEvent event) {
        markDirty(event.getPos());
    }

    @SubscribeEvent
    public void onBlockBroken(BlockEvent.BreakEvent event) {
        markDirty(event.getPos());
    }

    @SubscribeEvent
    public void onNeighborNotify(BlockEvent.NeighborNotifyEvent event) {
        markDirty(event.getPos());
    }

    private static void markDirty(net.minecraft.util.math.BlockPos pos) {
        if (pos == null || world == null) {
            return;
        }
        int sx = pos.getX() >> 4;
        int sy = pos.getY() >> 4;
        int sz = pos.getZ() >> 4;
        DIRTY.put(sectionKey(sx, sy, sz), new int[] { sx, sy, sz });
    }

    /** Resolves the configured names once, when the block registry is certainly populated. */
    public static void ensureRules(ProxyConfig config) {
        if (resolved || config == null) {
            return;
        }

        int found = rebuildRules(config);
        if (found > 0) {
            resolved = true;
            GoogCompanion.info("Resolved {} of {} block rules.", found, config.blocks.size());
        } else if (++attempts >= 3) {
            // Stop retrying, but say so: an empty table means the seam submits nothing.
            resolved = true;
            GoogCompanion.warn("No block rules resolved; check the names in googcompanion.json.", null);
        }
    }

    private static int rebuildRules(ProxyConfig config) {
        RULES.clear();
        CACHE.clear();

        int found = 0;
        List<String> unknown = new ArrayList<String>();
        for (ProxyConfig.BlockRule rule : config.blocks) {
            if (rule == null || rule.name == null) {
                continue;
            }
            Block block = Block.getBlockFromName(rule.name);
            if (block == null) {
                unknown.add(rule.name);
                continue;
            }
            RULES.put(block, rule);
            found++;
        }

        if (found > 0 && !unknown.isEmpty()) {
            GoogCompanion.warn("Unknown block names: " + String.join(", ", unknown), null);
        }
        return found;
    }

    @SubscribeEvent
    public void onClientTick(TickEvent.ClientTickEvent event) {
        if (event.phase != TickEvent.Phase.END) {
            return;
        }

        Minecraft mc = Minecraft.getMinecraft();
        World current = mc.world;
        if (current == null) {
            world = null;
            CACHE.clear();
            volume = Collections.emptyList();
            volumeKey = Long.MIN_VALUE;
            return;
        }

        ProxyConfig config = GoogCompanion.config();
        ensureRules(config);
        if (config == null || !config.enabled || mc.player == null || RULES.isEmpty()) {
            return;
        }

        // Nothing to submit when no pack is drawing the shadow pass: skip the scan entirely.
        if (!shadersInUse()) {
            return;
        }

        if (current != world) {
            world = current;
            CACHE.clear();
            volumeKey = Long.MIN_VALUE;
        }

        rebuildVolume(mc.player.posX, mc.player.posY, mc.player.posZ, config.radius);
        if (volume.isEmpty()) {
            return;
        }

        int budget = Math.max(1, config.sectionsPerTick);
        int used = 0;

        // Sections touched by a placement or update first: a light appears on the next tick
        // instead of waiting for its round-robin turn.
        if (!DIRTY.isEmpty()) {

            // Snapshot and clear before scanning: scanning calls getLightFromNeighbors, which can

            // force a relight, which fires NeighborNotifyEvent and calls markDirty on this same map.

            // Iterating it directly threw ConcurrentModificationException the moment a fluid was

            // poured. Anything marked during the scan is picked up on the next tick.

            List<int[]> pending = new ArrayList<int[]>(DIRTY.values());

            DIRTY.clear();

            for (int[] section : pending) {

                if (used >= budget) {

                    break;

                }

                scanSection(world, section);

                used++;

            }

        }

        for (; used < budget; used++) {
            cursor = (cursor + 1) % volume.size();
            scanSection(world, volume.get(cursor));
        }
    }

    /** Whether an Iris-family pack is drawing; scans are pointless without one. */
    private static boolean shadersInUse() {
        if (irisApiMissing) {
            return true;
        }
        if (irisApi == null) {
            try {
                Class<?> api = Class.forName("net.irisshaders.iris.api.v0.IrisApi");
                irisApi = api.getMethod("getInstance").invoke(null);
                isShaderPackInUse = api.getMethod("isShaderPackInUse");
            } catch (Throwable t) {
                irisApiMissing = true;
                return true;
            }
        }
        try {
            return (Boolean) isShaderPackInUse.invoke(irisApi);
        } catch (Throwable t) {
            return true;
        }
    }

    private static void rebuildVolume(double x, double y, double z, int radius) {
        int minSx = ((int) Math.floor(x) - radius) >> 4;
        int maxSx = ((int) Math.floor(x) + radius) >> 4;
        int minSy = Math.max(0, ((int) Math.floor(y) - radius) >> 4);
        int maxSy = Math.min(15, ((int) Math.floor(y) + radius) >> 4);
        int minSz = ((int) Math.floor(z) - radius) >> 4;
        int maxSz = ((int) Math.floor(z) + radius) >> 4;

        long key = ((long) minSx << 44) ^ ((long) maxSx << 34) ^ ((long) minSy << 30)
                ^ ((long) maxSy << 25) ^ ((long) minSz << 12) ^ (long) maxSz;
        if (key == volumeKey) {
            return;
        }
        volumeKey = key;

        List<int[]> out = new ArrayList<int[]>();
        for (int sx = minSx; sx <= maxSx; sx++) {
            for (int sz = minSz; sz <= maxSz; sz++) {
                for (int sy = minSy; sy <= maxSy; sy++) {
                    out.add(new int[] { sx, sy, sz });
                }
            }
        }
        volume = out;
        cursor = 0;
    }

    private static void scanSection(World world, int[] section) {
        long key = sectionKey(section[0], section[1], section[2]);
        List<int[]> found = new ArrayList<int[]>();

        int baseX = section[0] << 4;
        int baseY = section[1] << 4;
        int baseZ = section[2] << 4;
        BlockPos.PooledMutableBlockPos pos = BlockPos.PooledMutableBlockPos.retain();

        try {
            for (int y = 0; y < 16; y++) {
                for (int z = 0; z < 16; z++) {
                    for (int x = 0; x < 16; x++) {
                        pos.setPos(baseX + x, baseY + y, baseZ + z);
                        IBlockState state = world.getBlockState(pos);
                        ProxyConfig.BlockRule rule = RULES.get(state.getBlock());
                        if (rule == null) {
                            // Only containers hold parts. Calling scanParts for every block put a getTileEntity
                            // lookup on each of a section's 4096 positions, which made the round-robin crawl and the
                            // markers flicker.
                            if (isMultipartBlock(state.getBlock())) {
                                scanParts(world, pos, found);
                            }
                            continue;
                        }
                        if (!matchesState(state, rule)) {
                            continue;
                        }
                        if (rule.activeOnly && !isGregTechActive(state.getBlock(), pos)) {
                            continue;
                        }
                        // The block's own emission, not the light at the position: getLightFromNeighbors includes
                        // light arriving from neighbours, so a lamp beside a lit one always passed.
                        if (rule.litOnly && state.getLightValue(world, pos) <= 0) {
                            continue;
                        }
                        int id = rule.id;
                        if (rule.colourBase > 0) {
                            Object te = world.getTileEntity(pos);
                            int colour = colourOf(te);
                            String raw = "-";
                            if (te != null) {
                                try {
                                    Object v = te.getClass().getMethod("getColor").invoke(te);
                                    raw = String.valueOf(v) + " (" + v.getClass().getSimpleName() + ")";
                                } catch (Throwable ignored) {
                                }
                            }
                            if (colour < 0) {
                                colour = state.getBlock().getMetaFromState(state) & 15;
                            }
                            if (!blockColourLogged) {
                                blockColourLogged = true;
                                GoogCompanion.info("colour rule {} raw {} -> colour {} -> id {}",
                                        rule.name, raw, colour, rule.colourBase + colour);
                            }
                            id = rule.colourBase + colour;
                        }
                        if (rule.airNeighbours) {
                            // The block's own cell is written by the terrain pass; seed the air around it.
                            int[][] dirs = { { 1, 0, 0 }, { -1, 0, 0 }, { 0, 0, 1 }, { 0, 0, -1 }, { 0, 1, 0 }, { 0, -1, 0 } };
                            for (int[] d : dirs) {
                                BlockPos n = pos.add(d[0], d[1], d[2]);
                                if (world.isAirBlock(n)) {
                                    found.add(new int[] { n.getX(), n.getY(), n.getZ(), id, 1 });
                                }
                            }
                        } else {
                            found.add(new int[] { pos.getX(), pos.getY(), pos.getZ(), id,
                                    Math.max(1, rule.spacing) });
                        }
                    }
                }
            }
        } finally {
            pos.release();
        }

        CACHE.put(key, found);
    }

    /**
     * GregTech keeps the ACTIVE flag outside the blockstate (an unlisted property), so the generic
     * state filter cannot read it. The static lookup is the same one the renderer uses.
     */
    private static boolean isGregTechActive(Block block, BlockPos pos) {
        if (gtActiveLookupFailed) {
            return true;
        }
        if (gtIsBlockActive == null) {
            try {
                Class<?> variantActive = Class.forName("gregtech.api.block.VariantActiveBlock");
                gtIsBlockActive = variantActive.getMethod("isBlockActive", int.class, BlockPos.class);
            } catch (Throwable t) {
                gtActiveLookupFailed = true;
                GoogCompanion.warn("GregTech active flag is unavailable; activeOnly rules stay on.", t);
                return true;
            }
        }
        try {
            return (Boolean) gtIsBlockActive.invoke(null, Block.getIdFromBlock(block), pos);
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * ProjectRed illumination's lanterns, fixtures, cage lamps, fallout lamps and buttons are Forge
     * Multipart parts, not blocks: they have no blockstate of their own, so a block rule can never
     * match them. Their dye is in the part NBT (colorMeta on the buttons, meta on the rest), and the
     * block light at the position says whether the part emits - an unlit part reports none, so
     * nothing is submitted for it.
     *
     * <p>Reflection keeps CodeChickenLib off the compile classpath; a failure disables the pass
     * instead of breaking the seam.
     */
    private static java.util.Set<Block> multipartHosts;

    /**
     * Which blocks can hold parts is a property of the multipart library, not of this list: CCL
     * registers its own container block and PR's parts live inside it. Resolving that from the
     * registry once is both cheaper and less brittle than matching one hard-coded class name, and
     * the count is logged so a silent "no hosts" cannot look like "no parts placed".
     */
    private static boolean isMultipartBlock(Block block) {
        if (multipartHosts == null) {
            multipartHosts = new java.util.HashSet<Block>();
            for (Block candidate : Block.REGISTRY) {
                if (candidate.getClass().getName().toLowerCase().contains("multipart")) {
                    multipartHosts.add(candidate);
                }
            }
            GoogCompanion.info("Multipart host blocks resolved: {} {}", multipartHosts.size(), multipartHosts);
        }
        return multipartHosts.contains(block);
    }

    private static void scanParts(World world, BlockPos pos, List<int[]> found) {
        if (partsUnavailable) {
            return;
        }
        try {
            net.minecraft.tileentity.TileEntity te = world.getTileEntity(pos);
            if (te == null || !te.getClass().getName().contains("Multipart")) {
                return;
            }
            if (partList == null) {
                for (String name : new String[] { "getPartList", "jPartList", "partList" }) {
                    try {
                        partList = te.getClass().getMethod(name);
                        break;
                    } catch (NoSuchMethodException ignored) {
                        // try the next name
                    }
                }
                if (partList == null) {
                    partsUnavailable = true;
                    GoogCompanion.warn("Multipart part list is unavailable; part rules stay off.", null);
                    return;
                }
            }

            Object raw = partList.invoke(te);
            java.util.List<?> parts = asList(raw);
            if (parts == null) {
                partsUnavailable = true;
                GoogCompanion.warn("Multipart part list has an unknown shape (" + raw + "); part rules stay off.", null);
                return;
            }

            if (!partsLogged) {
                partsLogged = true;
                StringBuilder report = new StringBuilder();
                for (Object part : parts) {
                    if (part != null) {
                        report.append(' ').append(part.getClass().getName());
                    }
                }
                GoogCompanion.info("Multipart tile {} in {} part(s):{}", te.getClass().getName(), parts.size(), report);
            }

            for (Object part : parts) {
                if (part == null) {
                    continue;
                }
                try {
                String type = String.valueOf(part.getClass().getMethod("getType").invoke(part));
                if (!type.startsWith("projectred-illumination:")) {
                    continue;
                }
                // The part's own light value, not the light at the position: an inverted part is lit
                // while unpowered and an off part beside a lit one reports zero here, where
                // getLightFromNeighbors would have said yes. Reading the part also avoids forcing
                // a relight just to scan.
                int partLight = lightOf(part);
                if (partLight <= 0) {
                    continue;
                }
                int colour = colourOf(part);
                if (colour < 0) {
                    // CCL parts serialise through save(NBTTagCompound); writeToNBT is the older name.
                    net.minecraft.nbt.NBTTagCompound tag = new net.minecraft.nbt.NBTTagCompound();
                    java.lang.reflect.Method writer = null;
                    for (String name : new String[] { "save", "writeToNBT" }) {
                        try {
                            writer = part.getClass().getMethod(name, net.minecraft.nbt.NBTTagCompound.class);
                            break;
                        } catch (NoSuchMethodException ignored) {
                        }
                    }
                    if (writer != null) {
                        writer.invoke(part, tag);
                        colour = tag.hasKey("colorMeta") ? tag.getByte("colorMeta") & 15
                                : tag.hasKey("meta") ? tag.getByte("meta") & 15 : 0;
                    } else {
                        colour = 0;
                    }
                }
                // Buttons are a small fixture and get their own ids (917-932), which the pack gives
                // a third of the lamp range; a button should not light a room like a lantern.
                int baseId = type.contains("button") ? 917 : 901;
                if (!partColourLogged) {
                    partColourLogged = true;
                    GoogCompanion.info("ProjectRed part {} -> colour {} -> id {}", type, colour, baseId + colour);
                }
                found.add(new int[] { pos.getX(), pos.getY(), pos.getZ(), baseId + colour, 1 });
                break;
                } catch (Throwable ignored) {
                    // One unreadable part must not disable the pass for every other part.
                }
            }
        } catch (Throwable t) {
            partsUnavailable = true;
            GoogCompanion.warn("Multipart scan disabled after a failure.", t);
        }
    }

    /** CCL hands the part list back as an array or a collection depending on version. */
    private static java.util.List<?> asList(Object raw) {
        if (raw instanceof Object[]) {
            return java.util.Arrays.asList((Object[]) raw);
        }
        if (raw instanceof java.util.List) {
            return (java.util.List<?>) raw;
        }
        if (raw instanceof scala.collection.Seq) {
            java.util.List<Object> out = new java.util.ArrayList<Object>();
            scala.collection.Iterator<?> it = ((scala.collection.Seq<?>) raw).iterator();
            while (it.hasNext()) {
                out.add(it.next());
            }
            return out;
        }
        return null;
    }

    /**
     * Reads a ProjectRed dye index from a tile entity or a multipart part. The colour is object
     * state ({@code getColor()} returns an {@code EnumDyeColor} whose ordinal is the dye order),
     * not metadata - the lamp's metadata is always 0, which is why a meta-only read painted every
     * lamp white. Returns -1 when the object does not carry one.
     */
    /** A part's own emission (LightMicroblock.getLightValue), 0 when it is off or unreadable. */
    private static int lightOf(Object part) {
        try {
            Object value = part.getClass().getMethod("getLightValue").invoke(part);
            if (value instanceof Number) {
                return ((Number) value).intValue();
            }
        } catch (Throwable ignored) {
            // not a light part; treat as dark
        }
        return 0;
    }

    private static int colourOf(Object target) {
        if (target == null) {
            return -1;
        }
        try {
            Object value = target.getClass().getMethod("getColor").invoke(target);
            if (value instanceof Enum) {
                return ((Enum<?>) value).ordinal() & 15;
            }
            if (value instanceof Integer) {
                return (Integer) value & 15;
            }
        } catch (Throwable ignored) {
            // not a coloured part
        }
        return -1;
    }

    private static boolean matchesState(IBlockState state, ProxyConfig.BlockRule rule) {
        if (rule.state == null || rule.state.isEmpty()) {
            return true;
        }
        for (Map.Entry<String, String> required : rule.state.entrySet()) {
            boolean matched = false;
            for (IProperty<?> property : state.getPropertyKeys()) {
                if (!property.getName().equals(required.getKey())) {
                    continue;
                }
                Object value = state.getValue(property);
                matched = String.valueOf(value).equalsIgnoreCase(required.getValue());
                break;
            }
            if (!matched) {
                return false;
            }
        }
        return true;
    }

    private static long sectionKey(int sx, int sy, int sz) {
        return ((long) (sx & 0x3FFFFF) << 42) | ((long) (sz & 0x3FFFFF) << 20) | (long) (sy & 0xFFFFF);
    }

    /** Visits the cached voxels, stopping at {@code max}. */
    public static void forEach(Sink sink, int max) {
        int submitted = 0;
        for (List<int[]> section : CACHE.values()) {
            for (int[] voxel : section) {
                sink.voxel(voxel[0], voxel[1], voxel[2], voxel[3], voxel[4]);
                if (++submitted >= max) {
                    return;
                }
            }
        }
    }
}
