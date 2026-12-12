package googcompanion.seam;

import googcompanion.GoogCompanion;

import java.lang.reflect.Method;
import java.lang.reflect.Proxy;

/**
 * Binds to Demonica's shadow-pass API without compiling against it.
 *
 * <p>The hook is {@code net.coderbot.iris.shadows.ShadowRenderCallbacks.register(IrisShadowRenderCallback)}.
 * Both the holder and the interface belong to Demonica, so they are resolved by name and the
 * callback is a {@link Proxy}: this jar builds with nothing but Minecraft and Forge, and a pack
 * without Demonica simply never reaches this class.
 *
 * <p>The callback runs with the shadow framebuffer bound, the pack's {@code shadow} program in use
 * and the {@code TERRAIN_CUTOUT} phase active, which is exactly the state in which
 * {@code PopulateShadowVoxel} writes {@code imgVoxelMask}. Vertex positions are relative to the
 * render origin, which is passed in as the camera arguments.
 */
public final class ShadowSeam {

    private static final String CALLBACKS_CLASS = "net.coderbot.iris.shadows.ShadowRenderCallbacks";
    private static final String CALLBACK_INTERFACE = "net.irisshaders.iris.api.v0.IrisShadowRenderCallback";

    private ShadowSeam() {
    }

    public static void register() throws Exception {
        Class<?> callbacks = Class.forName(CALLBACKS_CLASS);
        Class<?> callbackInterface = Class.forName(CALLBACK_INTERFACE);

        Object proxy = Proxy.newProxyInstance(
                ShadowSeam.class.getClassLoader(),
                new Class<?>[] { callbackInterface },
                (self, method, args) -> onInvoke(self, method, args));

        Method register = callbacks.getMethod("register", callbackInterface);
        register.invoke(null, proxy);
    }

    private static Object onInvoke(Object self, Method method, Object[] args) {
        switch (method.getName()) {
            case "renderShadow":
                // (Matrix4f modelView, Matrix4f projection, double cameraX, double cameraY,
                //  double cameraZ, float tickDelta) - the matrices are not needed: the shadow
                //  model-view is already loaded into fixed-function GL.
                VoxelPoints.render((Double) args[2], (Double) args[3], (Double) args[4]);
                return null;
            case "toString":
                return "GoogCompanionShadowSeam";
            case "hashCode":
                return System.identityHashCode(self);
            case "equals":
                return self == args[0];
            default:
                return null;
        }
    }

    static void warn(String message, Throwable t) {
        if (GoogCompanion.log() != null) {
            GoogCompanion.log().warn(message, t);
        }
    }
}
