package com.disareus.vovklod.platform.iris;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.Method;

/**
 * Zero-dependency {@link MethodHandle} bridge to Iris Shaders ({@code net.irisshaders.iris.api.v0.IrisApi}).
 * Never references Iris classes directly so VovKLod runs identically with or without Iris installed,
 * while avoiding per-frame reflection overhead and primitive boxing.
 */
public final class IrisCompatBridge {
    private IrisCompatBridge() {
    }

    public static boolean isApiAvailable() {
        return Holder.API_INSTANCE != null && Holder.IS_SHADER_PACK_IN_USE != null;
    }

    public static boolean isShaderPackInUse() {
        MethodHandle mh = Holder.IS_SHADER_PACK_IN_USE;
        if (mh == null) {
            return false;
        }
        try {
            return (boolean) mh.invokeExact();
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static boolean isRenderingShadowPass() {
        MethodHandle mh = Holder.IS_RENDERING_SHADOW_PASS;
        if (mh == null) {
            return false;
        }
        try {
            return (boolean) mh.invokeExact();
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Returns the active Iris shaderpack's sun path rotation angle in degrees, or {@code 0.0f} if unavailable.
     */
    public static float getSunPathRotation() {
        MethodHandle mh = Holder.GET_SUN_PATH_ROTATION;
        if (mh == null) {
            return 0.0f;
        }
        try {
            return (float) mh.invokeExact();
        } catch (Throwable ignored) {
            return 0.0f;
        }
    }

    public static String getCurrentPackName() {
        MethodHandle mh = Holder.GET_CURRENT_PACK_NAME;
        if (mh == null) {
            return "";
        }
        try {
            Object name = mh.invoke();
            return name != null ? name.toString() : "";
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static final class Holder {
        private static final Object API_INSTANCE;
        private static final MethodHandle IS_SHADER_PACK_IN_USE;
        private static final MethodHandle IS_RENDERING_SHADOW_PASS;
        private static final MethodHandle GET_SUN_PATH_ROTATION;
        private static final MethodHandle GET_CURRENT_PACK_NAME;

        static {
            MethodHandles.Lookup lookup = MethodHandles.publicLookup();
            Object apiInstance = null;
            MethodHandle isPackInUse = null;
            MethodHandle isShadow = null;
            MethodHandle sunRot = null;
            MethodHandle packName = null;
            try {
                Class<?> apiClass = Class.forName("net.irisshaders.iris.api.v0.IrisApi");
                Method getInst = apiClass.getMethod("getInstance");
                apiInstance = getInst.invoke(null);
                if (apiInstance != null) {
                    isPackInUse = bindZeroArgBoolean(lookup, apiClass, apiInstance, "isShaderPackInUse");
                    isShadow = bindZeroArgBoolean(lookup, apiClass, apiInstance, "isRenderingShadowPass");
                    sunRot = bindZeroArgFloat(lookup, apiClass, apiInstance, "getSunPathRotation");
                }
            } catch (Throwable ignored) {
                // Iris not installed or incompatible API version
            }
            try {
                Class<?> irisClass = Class.forName("net.irisshaders.iris.Iris");
                Method m = irisClass.getMethod("getCurrentPackName");
                packName = lookup.unreflect(m);
            } catch (Throwable ignored) {
            }
            API_INSTANCE = apiInstance;
            IS_SHADER_PACK_IN_USE = isPackInUse;
            IS_RENDERING_SHADOW_PASS = isShadow;
            GET_SUN_PATH_ROTATION = sunRot;
            GET_CURRENT_PACK_NAME = packName;
        }

        private static MethodHandle bindZeroArgBoolean(
                MethodHandles.Lookup lookup, Class<?> apiClass, Object instance, String name) {
            try {
                Method m = apiClass.getMethod(name);
                MethodHandle mh = lookup.unreflect(m).bindTo(instance);
                return mh.asType(java.lang.invoke.MethodType.methodType(boolean.class));
            } catch (Throwable ignored) {
                return null;
            }
        }

        private static MethodHandle bindZeroArgFloat(
                MethodHandles.Lookup lookup, Class<?> apiClass, Object instance, String name) {
            try {
                Method m = apiClass.getMethod(name);
                MethodHandle mh = lookup.unreflect(m).bindTo(instance);
                return mh.asType(java.lang.invoke.MethodType.methodType(float.class));
            } catch (Throwable ignored) {
                return null;
            }
        }
    }
}
