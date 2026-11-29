package com.github.xandergos.terraindiffusionmc.mixin;

import com.github.xandergos.terraindiffusionmc.config.TerrainDiffusionConfig;
import com.github.xandergos.terraindiffusionmc.pipeline.SpawnSelector;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.storage.ServerLevelData;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Replaces vanilla's expensive spawn search (which samples the density function over a huge
 * area) with the diffusion-aware {@link SpawnSelector} result, and optionally skips the
 * startup spawn-chunk preload when {@code worldgen.skip_initial_chunk_preload=true}.
 */
@Mixin(MinecraftServer.class)
public class MinecraftServerMixin {
    private static final Logger LOG = LoggerFactory.getLogger(MinecraftServerMixin.class);

    @Inject(method = "setInitialSpawn", at = @At("HEAD"), cancellable = true)
    private static void overrideWorldSpawn(ServerLevel level, ServerLevelData levelData,
                                           boolean spawnBonusChest, boolean debugWorld, CallbackInfo ci) {
        if (!level.dimension().equals(Level.OVERWORLD)) {
            return;
        }

        BlockPos spawnPos = SpawnSelector.findSpawnBlockPos();
        levelData.setSpawn(spawnPos, 0f);
        // Cancel the rest of vanilla setInitialSpawn: its ClimateSampler.findSpawnPosition()
        // and 11x11 PlayerRespawnLogic search sample the density function over a huge area,
        // which (with this mod's density function) triggers tens of thousands of diffusion
        // tile generations before the server becomes joinable. Our spawn is already set, and
        // the join-time spawn area is generated on demand.
        ci.cancel();
    }

    /**
     * When {@code worldgen.skip_initial_chunk_preload} is enabled, report the spawn chunk area
     * as already generated so the prepareLevels wait loop is skipped. Everything after the
     * loop (forced-chunk reinstate, listener stop, mob-spawning flags) still runs normally,
     * so the server stays consistent and join-time preparation handles the rest.
     */
    @Redirect(method = "prepareLevels", at = @At(value = "INVOKE", target = "Lnet/minecraft/server/level/ServerChunkCache;getTickingGenerated()I"))
    private int terrainDiffusionMc$skipInitialChunkPreload(ServerChunkCache chunkCache) {
        if (TerrainDiffusionConfig.skipInitialChunkPreload()) {
            LOG.info("Skipping initial chunk preload (worldgen.skip_initial_chunk_preload=true): "
                    + "server starts immediately, terrain generates on demand");
            return Integer.MAX_VALUE;
        }
        return chunkCache.getTickingGenerated();
    }
}
