package googcompanion;

import googcompanion.seam.BlockIndex;
import googcompanion.seam.ShadowSeam;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.fml.common.Loader;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.common.event.FMLPreInitializationEvent;
import org.apache.logging.log4j.Logger;

import java.io.File;

/**
 * Goog Companion - client-side helper for the Suspicious Speculars setup.
 *
 * <p>It carries the fixes that cannot live in the pack or in Susy-Core:
 *
 * <ul>
 *   <li>a shadow-pass callback that submits floodfill voxels for geometry the terrain pass never
 *   sees (invisible light blocks, bloom-layer lamps, train hulls);</li>
 *   <li>the Legendary rarity for {@code susy:goog}.</li>
 * </ul>
 *
 * <p>Everything is soft: without Demonica the proxy does not register, and without the goog block
 * the rarity mixin simply never matches. Nothing here may crash a pack that has neither.
 */
@Mod(modid = GoogCompanion.MODID, name = GoogCompanion.NAME, version = GoogCompanion.VERSION,
        clientSideOnly = true, acceptableRemoteVersions = "*")
public final class GoogCompanion {

    public static final String MODID = "googcompanion";
    public static final String NAME = "Goog Companion";
    public static final String VERSION = "0.1.0pre";

    private static Logger log;
    private static ProxyConfig config;

    @Mod.EventHandler
    public void preInit(FMLPreInitializationEvent event) {
        log = event.getModLog();

        File configFile = new File(event.getModConfigurationDirectory(), "googcompanion.json");
        config = ProxyConfig.load(configFile);

        if (!Loader.isModLoaded("demonica")) {
            log.info("Demonica is not installed; the floodfill proxy stays inactive.");
            return;
        }

        try {
            ShadowSeam.register();
            MinecraftForge.EVENT_BUS.register(new BlockIndex());
            // Block rules resolve on world load: this mod's preInit runs before GregTech and
            // Torchmaster register their blocks.
            log.info("Floodfill proxy registered on Demonica's shadow pass; block rules resolve on world load.");
        } catch (Throwable t) {
            // An API change in Demonica, or a pack with no shadow pass, must not take the client down.
            log.warn("Demonica's shadow callback is unavailable; the floodfill proxy stays inactive.", t);
        }
    }

    public static ProxyConfig config() {
        return config;
    }

    public static Logger log() {
        return log;
    }

    public static void info(String message, Object... args) {
        if (log != null) {
            log.info(message, args);
        }
    }

    public static void warn(String message, Throwable t) {
        if (log == null) {
            return;
        }
        if (t != null) {
            log.warn(message, t);
        } else {
            log.warn(message);
        }
    }
}
