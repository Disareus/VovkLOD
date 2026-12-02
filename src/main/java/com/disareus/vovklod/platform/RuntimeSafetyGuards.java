package com.disareus.vovklod.platform;

import com.disareus.vovklod.platform.iris.IrisCompatBridge;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * Enforces runtime scope constraints: local singleplayer Overworld only, plus optional Iris shader suspension
 * when Iris compatibility mode is disabled in config.
 */
public final class RuntimeSafetyGuards {
    private final BooleanSupplier isLocalServer;
    private final BooleanSupplier isIrisLoaded;
    private final BooleanSupplier irisShaderActiveSupplier;
    private final Consumer<String> oneTimeWarningSink;

    private final AtomicBoolean irisNoticeShown = new AtomicBoolean(false);
    private final AtomicBoolean multiplayerNoticeShown = new AtomicBoolean(false);
    private volatile boolean renderingSuspendedByIris;
    private volatile boolean renderingSuspendedByConfig;

    public RuntimeSafetyGuards(
            BooleanSupplier isLocalServer,
            BooleanSupplier isIrisLoaded,
            BooleanSupplier irisShaderActiveSupplier,
            Consumer<String> oneTimeWarningSink) {
        this.isLocalServer = Objects.requireNonNull(isLocalServer, "isLocalServer");
        this.isIrisLoaded = Objects.requireNonNull(isIrisLoaded, "isIrisLoaded");
        this.irisShaderActiveSupplier = Objects.requireNonNull(irisShaderActiveSupplier, "irisShaderActiveSupplier");
        this.oneTimeWarningSink = Objects.requireNonNull(oneTimeWarningSink, "oneTimeWarningSink");
    }

    public static boolean queryIrisShaderActive() {
        return IrisCompatBridge.isShaderPackInUse();
    }

    public boolean isIrisShaderActive() {
        return isIrisLoaded.getAsBoolean() && irisShaderActiveSupplier.getAsBoolean();
    }

    public boolean isOverworldSingleplayerAllowed(boolean isOverworld) {
        if (!isLocalServer.getAsBoolean()) {
            if (multiplayerNoticeShown.compareAndSet(false, true)) {
                oneTimeWarningSink.accept("vovklod.notice.multiplayer_disabled");
            }
            return false;
        }
        return isOverworld;
    }

    public boolean isCaptureAllowed(boolean isOverworld, boolean configEnableCapture) {
        // Capture remains decoupled from Iris shader-pack rendering suspension
        return configEnableCapture && isOverworldSingleplayerAllowed(isOverworld);
    }

    /**
     * Legacy overload assuming Iris compatibility mode is disabled (suspends rendering when an Iris shaderpack is active).
     */
    public boolean evaluateRenderingAllowed(
            boolean isOverworld,
            boolean configEnableRendering,
            Runnable onVramPurgeNeeded) {
        return evaluateRenderingAllowed(isOverworld, configEnableRendering, false, onVramPurgeNeeded);
    }

    /**
     * Evaluates rendering eligibility and notifies {@code onVramPurgeNeeded} when transitioning into a suspended state
     * so VRAM and tile readiness recover cleanly once Iris compat or {@code enableRendering} re-enables.
     */
    public boolean evaluateRenderingAllowed(
            boolean isOverworld,
            boolean configEnableRendering,
            boolean allowIrisCompat,
            Runnable onVramPurgeNeeded) {
        if (!isOverworldSingleplayerAllowed(isOverworld)) {
            return false;
        }

        boolean irisActive = isIrisShaderActive();
        if (irisActive && !allowIrisCompat) {
            if (!renderingSuspendedByIris) {
                renderingSuspendedByIris = true;
                if (onVramPurgeNeeded != null) {
                    onVramPurgeNeeded.run();
                }
                if (irisNoticeShown.compareAndSet(false, true)) {
                    oneTimeWarningSink.accept("vovklod.notice.iris_disabled");
                }
            }
            return false;
        } else {
            renderingSuspendedByIris = false;
        }

        if (!configEnableRendering) {
            if (!renderingSuspendedByConfig) {
                renderingSuspendedByConfig = true;
                if (onVramPurgeNeeded != null) {
                    onVramPurgeNeeded.run();
                }
            }
            return false;
        } else {
            renderingSuspendedByConfig = false;
        }

        return true;
    }

    public void resetSessionNotices() {
        irisNoticeShown.set(false);
        multiplayerNoticeShown.set(false);
        renderingSuspendedByIris = false;
        renderingSuspendedByConfig = false;
    }

    public boolean isIrisSuspended() {
        return renderingSuspendedByIris;
    }
}
