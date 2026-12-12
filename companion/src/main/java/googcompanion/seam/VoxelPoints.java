package googcompanion.seam;

import googcompanion.GoogCompanion;
import googcompanion.ProxyConfig;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.item.ItemStack;
import net.minecraft.util.ResourceLocation;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;

import java.nio.FloatBuffer;
import java.nio.IntBuffer;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * Submits floodfill voxels from inside the shadow pass.
 *
 * <p>The voxel is written in the pack's <b>vertex</b> shader ({@code PopulateShadowVoxel}), before
 * rasterisation and before any alpha test, so one GL point per voxel is enough: no fragments, no
 * depth, no colour, nothing visible. The id travels in the {@code mc_Entity} attribute exactly as
 * a terrain vertex would carry it; {@code at_midBlock} is zeroed so the emission path and the
 * sub-voxel offset stay inert.
 *
 * <p>The points are submitted as vertex arrays rather than immediate mode. {@code mc_Entity} is a
 * generic attribute, and {@code glVertexAttrib} is an illegal call between {@code glBegin} and
 * {@code glEnd}: the attribute silently kept its default of 0, so every point carried no block id
 * and no marker could ever appear. Arrays also let one draw carry the whole frame's points.
 */
public final class VoxelPoints {

    /** Hard cap per frame; a machine base with every lamp in range must not turn this into a stall. */
    private static final int MAX_PER_FRAME = 4096;

    private static final int PROBE_ID = 247;
    private static final int PROBE_COUNT = 8;

    // A rejected draw is the one failure that is invisible from both sides: the shader simply never
    // runs, so report it once rather than per frame.
    private static boolean loggedDrawError;

    private static FloatBuffer positionBuffer;
    private static FloatBuffer idBuffer;

    private VoxelPoints() {
    }

    public static void render(double cameraX, double cameraY, double cameraZ) {
        ProxyConfig config = GoogCompanion.config();
        if (config == null || !config.enabled) {
            return;
        }

        Minecraft mc = Minecraft.getMinecraft();
        EntityPlayer player = mc.player;
        if (player == null) {
            return;
        }

        int program = GL11.glGetInteger(GL20.GL_CURRENT_PROGRAM);
        if (program == 0) {
            return;
        }

        int entityLocation = GL20.glGetAttribLocation(program, "mc_Entity");
        if (entityLocation < 0) {
            // The pack's shadow program does not use block ids; nothing to submit.
            return;
        }
        int midBlockLocation = GL20.glGetAttribLocation(program, "at_midBlock");


        FloatBuffer positions = positions();
        FloatBuffer ids = ids();

        final FloatBuffer outPositions = positions;
        final FloatBuffer outIds = ids;

        if (config.probe) {
            for (int i = 0; i < PROBE_COUNT; i++) {
                vertex(outPositions, outIds, PROBE_ID,
                        player.posX + (i - PROBE_COUNT / 2) + 0.5D, player.posY + 1.0D,
                        player.posZ + 3.5D, cameraX, cameraY, cameraZ);
            }
        } else {
            final Map<Integer, Set<Long>> seen = new HashMap<Integer, Set<Long>>();
            BlockIndex.forEach(new BlockIndex.Sink() {
                @Override
                public void voxel(int x, int y, int z, int id, int spacing) {
                    if (outIds.position() >= MAX_PER_FRAME) {
                        return;
                    }
                    // Thin out dense sources (Torchmaster scatters dozens per lantern): one
                    // submitted voxel per spacing-cell, or the volume clips and turns red.
                    int cx = Math.floorDiv(x, spacing);
                    int cy = Math.floorDiv(y, spacing);
                    int cz = Math.floorDiv(z, spacing);
                    long cell = ((long) (cx & 0x1FFFFF)) | ((long) (cy & 0x1FFFFF) << 21)
                            | ((long) (cz & 0x1FFFFF) << 42);
                    Set<Long> seenForId = seen.get(id);
                    if (seenForId == null) {
                        seenForId = new HashSet<Long>();
                        seen.put(id, seenForId);
                    }
                    if (!seenForId.add(cell)) {
                        return;
                    }
                    vertex(outPositions, outIds, id, x + 0.5D, y + 0.5D, z + 0.5D,
                            cameraX, cameraY, cameraZ);
                }
            }, MAX_PER_FRAME);
        }

        submitHeldLamp(outPositions, outIds, player, cameraX, cameraY, cameraZ);

        int count = ids.position();
        if (count > 0) {
            positions.flip();
            ids.flip();
            draw(entityLocation, midBlockLocation, positions, ids, count);
        }

    }

    private static void draw(int entityAttrib, int midBlockAttrib,
                             FloatBuffer positions, FloatBuffer ids, int count) {
        int previousArrayBuffer = GL11.glGetInteger(GL15.GL_ARRAY_BUFFER_BINDING);
        int previousVertexArray = GL11.glGetInteger(GL30.GL_VERTEX_ARRAY_BINDING);
        boolean entityArrayWasEnabled = isArrayEnabled(entityAttrib);
        boolean midBlockArrayWasEnabled = midBlockAttrib >= 0 && isArrayEnabled(midBlockAttrib);
        boolean vertexArrayWasEnabled = GL11.glGetBoolean(GL11.GL_VERTEX_ARRAY);
        boolean depthMask = GL11.glGetBoolean(GL11.GL_DEPTH_WRITEMASK);

        try {
            // Client-side arrays need no buffer object and no vertex array object bound; the pack
            // draws its own geometry with both, and a bound one makes these pointers illegal.
            GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, 0);
            GL30.glBindVertexArray(0);

            GlStateManager.depthMask(false);
            GlStateManager.colorMask(false, false, false, false);
            GL11.glPointSize(1.0F);

            GL11.glEnableClientState(GL11.GL_VERTEX_ARRAY);
            GL11.glVertexPointer(3, 0, positions);

            GL20.glEnableVertexAttribArray(entityAttrib);
            // LWJGL's client-buffer overload infers the element type from the buffer itself.
            GL20.glVertexAttribPointer(entityAttrib, 1, false, 0, ids);

            if (midBlockAttrib >= 0) {
                GL20.glDisableVertexAttribArray(midBlockAttrib);
                GL20.glVertexAttrib4f(midBlockAttrib, 0.0F, 0.0F, 0.0F, 0.0F);
            }

            // Clear anything the game left pending, so the check below reports our draw only.
            while (GL11.glGetError() != GL11.GL_NO_ERROR) {
                // drain
            }
            GL11.glDrawArrays(GL11.GL_POINTS, 0, count);

            int error = GL11.glGetError();
            if (error != GL11.GL_NO_ERROR && !loggedDrawError) {
                loggedDrawError = true;
                GoogCompanion.warn("Floodfill voxel draw of " + count + " points reported GL error " + error, null);
            }
        } catch (Throwable t) {
            ShadowSeam.warn("Floodfill voxel submission failed", t);
        } finally {
            GlStateManager.colorMask(true, true, true, true);
            GlStateManager.depthMask(depthMask);

            if (!vertexArrayWasEnabled) {
                GL11.glDisableClientState(GL11.GL_VERTEX_ARRAY);
            }
            if (!entityArrayWasEnabled) {
                GL20.glDisableVertexAttribArray(entityAttrib);
            }
            if (midBlockAttrib >= 0 && midBlockArrayWasEnabled) {
                GL20.glEnableVertexAttribArray(midBlockAttrib);
            }

            GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, previousArrayBuffer);
            if (previousVertexArray != 0) {
                GL30.glBindVertexArray(previousVertexArray);
            }
        }
    }

    /**
     * A ProjectRed lamp held in either hand lights the world in its own dye.
     *
     * <p>The pack cannot do this through {@code heldItemId}: every lamp is one item and the dye is
     * metadata, while {@code item.properties} keys on the registry name alone, so all sixteen dyes
     * would collapse to one id. The companion already reads the dye, so it submits the same marker
     * the placed lamp uses.
     */
    private static void submitHeldLamp(FloatBuffer positions, FloatBuffer ids, EntityPlayer player,
                                       double cameraX, double cameraY, double cameraZ) {
        ItemStack[] hands = { player.getHeldItemMainhand(), player.getHeldItemOffhand() };
        for (ItemStack stack : hands) {
            if (stack == null || stack.isEmpty()) {
                continue;
            }
            ResourceLocation name = stack.getItem().getRegistryName();
            if (name == null || !"projectred-illumination:lamp".equals(name.toString())) {
                continue;
            }
            if (ids.position() >= MAX_PER_FRAME) {
                return;
            }
            int dye = stack.getMetadata() & 15;
            vertex(positions, ids, 901 + dye,
                    player.posX, player.posY + 1.2D, player.posZ,
                    cameraX, cameraY, cameraZ);
            return;
        }
    }

    private static void vertex(FloatBuffer positions, FloatBuffer ids, int id,
                               double x, double y, double z,
                               double cameraX, double cameraY, double cameraZ) {
        positions.put((float) (x - cameraX)).put((float) (y - cameraY)).put((float) (z - cameraZ));
        ids.put((float) id);
    }

    private static FloatBuffer positions() {
        if (positionBuffer == null) {
            positionBuffer = BufferUtils.createFloatBuffer(MAX_PER_FRAME * 3);
        }
        positionBuffer.clear();
        return positionBuffer;
    }

    private static FloatBuffer ids() {
        if (idBuffer == null) {
            idBuffer = BufferUtils.createFloatBuffer(MAX_PER_FRAME);
        }
        idBuffer.clear();
        return idBuffer;
    }

    private static boolean isArrayEnabled(int location) {
        try {
            IntBuffer state = BufferUtils.createIntBuffer(1);
            GL20.glGetVertexAttrib(location, GL20.GL_VERTEX_ATTRIB_ARRAY_ENABLED, state);
            return state.get(0) != 0;
        } catch (Throwable t) {
            // Treat an unknown state as enabled: leaving the array disabled is the safe failure.
            return true;
        }
    }
}
