package com.kxinha.claudecompanion.neoforge;

import java.nio.file.Path;
import java.util.List;

import com.kxinha.claudecompanion.ClaudeCompanion;
import com.kxinha.claudecompanion.Platform;

import net.neoforged.bus.api.EventPriority;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.ModList;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.loading.FMLLoader;
import net.neoforged.fml.loading.FMLPaths;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.RegisterCommandsEvent;
import net.neoforged.neoforge.event.ServerChatEvent;
import net.neoforged.neoforge.event.server.ServerStartedEvent;
import net.neoforged.neoforge.event.server.ServerStoppingEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;

/** NeoForge entry point for Minecraft 26.1.2. */
@Mod(ClaudeCompanion.MOD_ID)
public final class ClaudeCompanionNeoForge {
    public ClaudeCompanionNeoForge(IEventBus modBus, ModContainer container) {
        ClaudeCompanion.init(new NeoForgePlatform());
        NeoForge.EVENT_BUS.addListener((ServerStartedEvent e) -> ClaudeCompanion.serverStarted(e.getServer()));
        NeoForge.EVENT_BUS.addListener((ServerStoppingEvent e) -> ClaudeCompanion.serverStopping());
        // Placement registry: logs/wood placed by players or the bot are construction, kept with the world.
        NeoForge.EVENT_BUS.addListener((net.neoforged.neoforge.event.level.BlockEvent.EntityPlaceEvent e) -> {
            if (e.getLevel() instanceof net.minecraft.world.level.Level l) com.kxinha.claudecompanion.bot.Construcoes26.evento(l, e.getPos(), e.getPlacedBlock());
        });
        // Lowest priority and only if not cancelled (a claim may forbid the break): the entry leaves only with the block.
        NeoForge.EVENT_BUS.addListener(EventPriority.LOWEST, (net.neoforged.neoforge.event.level.block.BreakBlockEvent e) -> {
            if (!e.isCanceled() && e.getLevel() instanceof net.minecraft.world.level.Level l) com.kxinha.claudecompanion.bot.Construcoes26.quebrado(l, e.getPos());
        });
        NeoForge.EVENT_BUS.addListener((net.neoforged.neoforge.event.level.LevelEvent.Save e) -> com.kxinha.claudecompanion.bot.Construcoes26.salvar());
        NeoForge.EVENT_BUS.addListener((ServerTickEvent.Post e) -> ClaudeCompanion.serverTick(e.getServer()));
        // Before the drops: the organizer notes the companion's backpack so a task's progress survives the death.
        NeoForge.EVENT_BUS.addListener((net.neoforged.neoforge.event.entity.living.LivingDeathEvent e) -> {
            if (e.getEntity() instanceof net.minecraft.server.level.ServerPlayer sp) com.kxinha.claudecompanion.bot.BotManager.beforeDeath(sp);
        });
        NeoForge.EVENT_BUS.addListener(EventPriority.HIGHEST, (ServerChatEvent e) -> {
            if (ClaudeCompanion.onChat(e.getPlayer(), e.getRawText())) e.setCanceled(true);
        });
        NeoForge.EVENT_BUS.addListener((RegisterCommandsEvent e) -> ClaudeCompanion.registerCommands(e.getDispatcher()));
    }

    private static final class NeoForgePlatform implements Platform {
        @Override
        public String loaderName() {
            try {
                return "NeoForge " + FMLLoader.getCurrent().getVersionInfo().neoForgeVersion();
            } catch (Throwable t) {
                return "NeoForge";
            }
        }

        @Override
        public String modVersion() {
            return ModList.get().getModContainerById(ClaudeCompanion.MOD_ID)
                    .map(c -> c.getModInfo().getVersion().toString()).orElse("?");
        }

        @Override
        public Path modJar() {
            try {
                return ModList.get().getModContainerById(ClaudeCompanion.MOD_ID)
                        .map(c -> c.getModInfo().getOwningFile().getFile().getFilePath()).orElse(null);
            } catch (RuntimeException e) {
                return null;
            }
        }

        @Override
        public Path configDir() {
            return FMLPaths.CONFIGDIR.get();
        }

        @Override
        public List<ModInfo> mods() {
            return ModList.get().getMods().stream()
                    .map(m -> new ModInfo(m.getModId(), m.getDisplayName(), m.getVersion().toString()))
                    .toList();
        }
    }
}
