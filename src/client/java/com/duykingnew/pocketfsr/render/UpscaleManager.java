/*
 * Pocket FSR
 * Copyright (c) 2026 duykingnew-afk
 *
 * The idea of drawing the world into a smaller render target and upscaling it before the GUI is
 * drawn follows the approach of the "Super Resolution" mod (GPL-3.0, by 187J3X1-114514).
 * The upscaling shaders are ports of AMD FidelityFX Super Resolution 1.0 (MIT, see LICENSE-FSR.txt).
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 */

package com.duykingnew.pocketfsr.render;

import com.duykingnew.pocketfsr.config.PocketFsrConfig;
import com.duykingnew.pocketfsr.mixin.MinecraftAccessor;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.pipeline.TextureTarget;
import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.shaders.Uniform;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.BufferUploader;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.Tesselator;
import com.mojang.blaze3d.vertex.VertexFormat;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.GraphicsStatus;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.ShaderInstance;
import net.minecraft.client.renderer.texture.TextureAtlas;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL33;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.function.Consumer;

/**
 * Renders the 3D world at a reduced resolution and upscales it to the window.
 *
 * <p>Frame flow (all on the render thread):
 * <ol>
 *   <li>{@link #beginWorld()} runs at the start of {@code GameRenderer.renderLevel}. The game's "main render
 *   target" is swapped for a smaller one, so the sky, terrain, entities, particles and the hand are all drawn
 *   at the reduced resolution.</li>
 *   <li>{@link #endWorld()} runs when {@code renderLevel} returns. The real target is put back, and the small
 *   picture is upscaled onto it (FSR 1.0 EASU, optionally followed by RCAS, or a plain bilinear stretch).</li>
 *   <li>The game then draws the GUI (hotbar, chat, menus...) on the real target at full resolution, so the
 *   interface stays sharp.</li>
 * </ol>
 */
public final class UpscaleManager {
    private static final Logger LOGGER = LoggerFactory.getLogger("PocketFSR");
    private static final boolean IRIS_PRESENT = FabricLoader.getInstance().isModLoaded("iris");

    /** The reduced resolution target the world is drawn into. */
    private static RenderTarget lowTarget;
    /** Full resolution scratch target between EASU and RCAS. */
    private static RenderTarget midTarget;
    /** The game's real main target, kept here while {@link #lowTarget} stands in for it. */
    private static RenderTarget screenTarget;
    private static boolean active;
    private static boolean failed;
    /**
     * True from the start of an upscaled world frame until the next world frame decides otherwise, so it also
     * covers {@code LevelRenderer.doEntityOutline}, which the game runs just after {@code renderLevel}.
     */
    private static boolean outlinesSuppressed;
    private static int lowFilter = -1;
    /** Number of 3D world frames started so far (used by the CI smoke test to wait for fresh frames). */
    private static long worldFrames;

    private static final int GL_TEXTURE_LOD_BIAS = 0x8501;
    private static final int GL_TEXTURE_BINDING_2D = 0x8069;
    /** The bias is written again this often (in world frames): a resource reload resets it to 0 behind our back. */
    private static final long BIAS_REFRESH_FRAMES = 30;
    /** The mip bias this mod last wrote to the block atlas, and which texture and frame that was. */
    private static float appliedBias;
    private static int appliedBiasTexture = -1;
    private static long appliedBiasFrame;
    /** Set when the driver refused the bias: the option then stays off until the game is restarted. */
    private static boolean biasUnsupported;
    /** Test hook: re-apply the GL state before every pass (see {@link #freshState()}). Set by the CI smoke test. */
    public static volatile boolean debugFreshState;
    /** Test hook: texture filter of the low resolution picture ({@code GL_NEAREST}/{@code GL_LINEAR}), -1 = by mode. */
    public static volatile int debugLowFilter = -1;
    /** Test hooks: get the low resolution picture, and the EASU result, of each upscaled frame (CI smoke test). */
    private static volatile Consumer<RenderTarget> debugLowHook;
    private static volatile Consumer<RenderTarget> debugMidHook;

    private UpscaleManager() {
    }

    /**
     * Why upscaling cannot run right now, as a translation key, or {@code null} if nothing blocks it.
     * Used by the settings screen to explain itself.
     */
    public static String blockedKey() {
        if (failed) {
            return "pocketfsr.status.failed";
        }
        if (IRIS_PRESENT && !PocketFsrConfig.get().allowWithIris) {
            return "pocketfsr.status.iris";
        }
        if (!FsrShaders.ready()) {
            return "pocketfsr.status.shaders";
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc.options != null && mc.options.graphicsMode().get() == GraphicsStatus.FABULOUS) {
            return "pocketfsr.status.fabulous";
        }
        return null;
    }

    /** True when the Iris shader mod is loaded. */
    public static boolean irisPresent() {
        return IRIS_PRESENT;
    }

    public static long worldFrames() {
        return worldFrames;
    }

    /** Test hook, see {@link #debugLowHook}; pass {@code null} twice to stop. */
    public static void debugCapture(Consumer<RenderTarget> low, Consumer<RenderTarget> mid) {
        debugLowHook = low;
        debugMidHook = mid;
    }

    public static boolean isActive() {
        return active;
    }

    /** True while {@code target} is standing in for the game's main render target during an upscaled frame. */
    public static boolean isLowTarget(RenderTarget target) {
        return active && target == lowTarget;
    }

    /**
     * Glowing-entity outlines are drawn into a second, window-sized target by the game. That cannot line up with
     * the smaller world target, so they are switched off for upscaled frames (see {@code LevelRendererMixin}).
     */
    public static boolean outlinesSuppressed() {
        return outlinesSuppressed;
    }

    /** Called at the start of {@code GameRenderer.renderLevel}. */
    public static void beginWorld() {
        worldFrames++;
        if (active) {
            return; // nested call: the outer one owns the swap
        }
        outlinesSuppressed = false;
        if (failed) {
            return;
        }
        try {
            PocketFsrConfig cfg = PocketFsrConfig.get();
            Minecraft mc = Minecraft.getInstance();
            if (!cfg.enabled || mc.level == null || blockedKey() != null) {
                releaseTextureBias();
                return;
            }
            RenderTarget main = mc.getMainRenderTarget();
            int sw = main.width;
            int sh = main.height;
            if (sw < 64 || sh < 64) {
                return;
            }
            int rw = Math.min(sw, Math.max(32, Math.round(sw * cfg.scale)));
            int rh = Math.min(sh, Math.max(32, Math.round(sh * cfg.scale)));
            if (rw >= sw && rh >= sh) {
                releaseTextureBias();
                return; // 100%: nothing to upscale
            }
            RenderTarget low = ensureLowTarget(rw, rh);
            syncTextureBias(textureBias(Math.min(rw / (float) sw, rh / (float) sh), cfg.textureDetail));
            screenTarget = main;
            ((MinecraftAccessor) mc).pocketfsr$setMainRenderTarget(low);
            low.bindWrite(true);
            active = true;
            outlinesSuppressed = true;
        } catch (Throwable t) {
            fail(t);
        }
    }

    /** Called when {@code GameRenderer.renderLevel} returns. */
    public static void endWorld() {
        if (!active) {
            return;
        }
        active = false;
        RenderTarget screen = screenTarget;
        screenTarget = null;
        if (screen == null) {
            return;
        }
        try {
            Minecraft mc = Minecraft.getInstance();
            ((MinecraftAccessor) mc).pocketfsr$setMainRenderTarget(screen);
            screen.bindWrite(true);
            present(lowTarget, screen);
        } catch (Throwable t) {
            try {
                ((MinecraftAccessor) Minecraft.getInstance()).pocketfsr$setMainRenderTarget(screen);
                screen.bindWrite(true);
            } catch (Throwable ignored) {
                // nothing more we can do
            }
            fail(t);
        } finally {
            restoreDefaultState();
        }
    }

    /**
     * The mip bias for the block atlas at a render scale. AMD advises minus log2 of the upscale ratio for FSR (-1 at
     * 50%, -2 at 25%): the game picks the mip level from how many texels fall on one pixel of the small picture, so
     * without it every texture comes out one or two levels blurrier than at full resolution. {@code detail} takes
     * between none and all of that. The result is rounded to quarter levels so that the automatic mode, which changes
     * the scale in small steps, does not write a new value every time.
     */
    public static float textureBias(float scale, float detail) {
        if (!(detail > 0.0F) || !(scale < 0.999F) || !(scale > 0.0F)) {
            return 0.0F;
        }
        double bias = Math.log(scale) / Math.log(2.0) * Math.min(1.0F, detail);
        return Math.round(Math.max(-2.0, bias) * 4.0) / 4.0F;
    }

    /** True unless the driver refused the mip bias (then the texture detail option does nothing). */
    public static boolean textureBiasSupported() {
        return !biasUnsupported;
    }

    /** The mip bias this mod last wrote to the block atlas (0 when it has none to undo). Used by the CI test. */
    public static float textureBiasApplied() {
        return appliedBias;
    }

    /** Puts the block atlas back to the normal mip bias, if this mod had changed it. */
    private static void releaseTextureBias() {
        syncTextureBias(0.0F);
    }

    /**
     * Makes the block atlas use {@code wanted} as its mip bias ({@code GL_TEXTURE_LOD_BIAS}, a parameter of the texture
     * itself, so Sodium and Iris pick it up too). Only writes when the value changed, the atlas texture changed, or every
     * {@link #BIAS_REFRESH_FRAMES} frames. The GUI is drawn with the same bias, which changes nothing there: it only
     * ever shows textures at their full size, where the base level is used whatever the bias. Some drivers (the
     * translation layers phones use) may not know the parameter: a GL error then switches the option off for good.
     */
    private static void syncTextureBias(float wanted) {
        if (biasUnsupported || (wanted == 0.0F && appliedBias == 0.0F)) {
            return; // nothing to write, nothing to undo
        }
        try {
            int id = Minecraft.getInstance().getTextureManager().getTexture(TextureAtlas.LOCATION_BLOCKS).getId();
            boolean due = wanted != appliedBias;
            if (wanted != 0.0F) {
                due |= id != appliedBiasTexture || worldFrames - appliedBiasFrame >= BIAS_REFRESH_FRAMES;
            }
            if (!due) {
                return;
            }
            // The previous binding is read back and put back as it was, so the cache of GlStateManager stays right.
            int previous = GL11.glGetInteger(GL_TEXTURE_BINDING_2D);
            for (int i = 0; i < 8 && GL11.glGetError() != GL11.GL_NO_ERROR; i++) {
                // drop an error somebody else left, so that one found below is ours
            }
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, id);
            GL11.glTexParameterf(GL11.GL_TEXTURE_2D, GL_TEXTURE_LOD_BIAS, wanted);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, previous);
            int error = GL11.glGetError();
            if (error != GL11.GL_NO_ERROR) {
                biasUnsupported = true;
                appliedBias = 0.0F;
                LOGGER.warn("The driver does not accept a texture LOD bias (GL error 0x{}); the texture detail option is off", Integer.toHexString(error));
                return;
            }
            appliedBias = wanted;
            appliedBiasTexture = id;
            appliedBiasFrame = worldFrames;
        } catch (Throwable t) {
            biasUnsupported = true;
            LOGGER.warn("Could not set the texture LOD bias; the texture detail option is off", t);
        }
    }

    private static RenderTarget ensureLowTarget(int w, int h) {
        if (lowTarget == null) {
            lowTarget = new WorldTarget(w, h, true, Minecraft.ON_OSX);
            lowTarget.setClearColor(0.0F, 0.0F, 0.0F, 0.0F);
            lowFilter = -1;
        } else if (lowTarget.width != w || lowTarget.height != h) {
            lowTarget.resize(w, h, Minecraft.ON_OSX);
            lowFilter = -1;
        }
        return lowTarget;
    }

    private static RenderTarget ensureMidTarget(int w, int h) {
        if (midTarget == null) {
            midTarget = new TextureTarget(w, h, false, Minecraft.ON_OSX);
            midTarget.setClearColor(0.0F, 0.0F, 0.0F, 0.0F);
            midTarget.setFilterMode(GL11.GL_NEAREST);
        } else if (midTarget.width != w || midTarget.height != h) {
            midTarget.resize(w, h, Minecraft.ON_OSX);
            midTarget.setFilterMode(GL11.GL_NEAREST);
        }
        return midTarget;
    }

    private static void setLowFilter(RenderTarget low, int filter) {
        if (lowFilter != filter) {
            low.setFilterMode(filter);
            lowFilter = filter;
        }
    }

    private static void present(RenderTarget low, RenderTarget screen) {
        PocketFsrConfig cfg = PocketFsrConfig.get();
        int sw = screen.width;
        int sh = screen.height;

        RenderSystem.disableBlend();
        RenderSystem.disableDepthTest();
        RenderSystem.depthMask(false);
        RenderSystem.disableCull();
        RenderSystem.colorMask(true, true, true, false);

        Consumer<RenderTarget> lowHook = debugLowHook;
        if (lowHook != null) {
            lowHook.accept(low);
        }
        int filterOverride = debugLowFilter;
        if (cfg.mode == PocketFsrConfig.Mode.FSR1) {
            setLowFilter(low, filterOverride >= 0 ? filterOverride : GL11.GL_NEAREST);
            if (cfg.sharpness > 0.01F) {
                RenderTarget mid = ensureMidTarget(sw, sh);
                mid.bindWrite(true);
                drawEasu(low, sw, sh);
                Consumer<RenderTarget> midHook = debugMidHook;
                if (midHook != null) {
                    midHook.accept(mid);
                }
                screen.bindWrite(true);
                drawRcas(mid, cfg.sharpness);
            } else {
                drawEasu(low, sw, sh);
            }
        } else {
            setLowFilter(low, filterOverride >= 0 ? filterOverride : GL11.GL_LINEAR);
            drawBlit(low, sw, sh);
        }
    }

    private static void drawEasu(RenderTarget low, int sw, int sh) {
        if (debugFreshState) {
            freshState();
        }
        ShaderInstance shader = FsrShaders.easu();
        shader.setSampler("InSampler", low.getColorTextureId());
        set2(shader, "InSize", low.width, low.height);
        set2(shader, "OutSize", sw, sh);
        drawFullscreen(shader);
    }

    private static void drawRcas(RenderTarget source, float sharpness) {
        // RCAS works in "stops" of attenuation: 0 = sharpest, 2 = off. Our 0..1 slider maps onto 2..0.
        float stops = (1.0F - sharpness) * 2.0F;
        if (debugFreshState) {
            freshState();
        }
        ShaderInstance shader = FsrShaders.rcas();
        shader.setSampler("InSampler", source.getColorTextureId());
        Uniform sharp = shader.getUniform("Sharpness");
        if (sharp != null) {
            sharp.set((float) Math.pow(2.0, -stops));
        }
        drawFullscreen(shader);
    }

    private static void drawBlit(RenderTarget low, int sw, int sh) {
        if (debugFreshState) {
            freshState();
        }
        ShaderInstance shader = FsrShaders.blit();
        shader.setSampler("InSampler", low.getColorTextureId());
        set2(shader, "OutSize", sw, sh);
        drawFullscreen(shader);
    }

    private static void set2(ShaderInstance shader, String name, float x, float y) {
        Uniform uniform = shader.getUniform(name);
        if (uniform != null) {
            uniform.set(x, y);
        }
    }

    /** Draws one quad that covers the whole bound framebuffer (the vertices are already in clip space). */
    private static void drawFullscreen(ShaderInstance shader) {
        RenderSystem.setShader(() -> shader);
        BufferBuilder builder = Tesselator.getInstance().begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION);
        builder.addVertex(-1.0F, -1.0F, 0.0F);
        builder.addVertex(1.0F, -1.0F, 0.0F);
        builder.addVertex(1.0F, 1.0F, 0.0F);
        builder.addVertex(-1.0F, 1.0F, 0.0F);
        BufferUploader.drawWithShader(builder.buildOrThrow());
    }

    /**
     * Makes the real GL state match what the next pass needs, whatever the cached state of {@code GlStateManager}
     * believes: mods that call GL directly (shader loaders) can leave the two different, and then a plain
     * {@code bindTexture} or {@code disableBlend} is skipped as "already done". Every toggle below goes through
     * {@code GlStateManager}, so its cache stays right too.
     */
    private static void freshState() {
        RenderSystem.activeTexture(GL13.GL_TEXTURE0);
        RenderSystem.bindTexture(0);
        GL33.glBindSampler(0, 0);
        RenderSystem.enableBlend();
        RenderSystem.disableBlend();
        RenderSystem.enableDepthTest();
        RenderSystem.disableDepthTest();
        RenderSystem.enableCull();
        RenderSystem.disableCull();
        GlStateManager._enableScissorTest();
        GlStateManager._disableScissorTest();
        RenderSystem.colorMask(false, false, false, false);
        RenderSystem.colorMask(true, true, true, false);
    }

    /** Puts the GL state back to what the game expects while it moves on to draw the GUI. */
    private static void restoreDefaultState() {
        RenderSystem.colorMask(true, true, true, true);
        RenderSystem.depthMask(true);
        RenderSystem.enableDepthTest();
        RenderSystem.enableCull();
        RenderSystem.disableBlend();
    }

    private static void fail(Throwable t) {
        failed = true;
        active = false;
        outlinesSuppressed = false;
        LOGGER.error("Pocket FSR hit an error and switched itself off until the game is restarted", t);
        releaseTextureBias();
        RenderTarget screen = screenTarget;
        screenTarget = null;
        if (screen != null) {
            try {
                ((MinecraftAccessor) Minecraft.getInstance()).pocketfsr$setMainRenderTarget(screen);
                screen.bindWrite(true);
            } catch (Throwable ignored) {
                // nothing more we can do
            }
        }
    }
}
