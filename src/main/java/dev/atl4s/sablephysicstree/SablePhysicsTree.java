package dev.atl4s.sablephysicstree;

import net.neoforged.bus.api.EventPriority;
import net.neoforged.fml.common.Mod;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.level.BlockEvent;
import net.neoforged.neoforge.event.tick.LevelTickEvent;

@Mod(SablePhysicsTree.MOD_ID)
public final class SablePhysicsTree {
    public static final String MOD_ID = "sable_physics_tree";

    public SablePhysicsTree() {
        LeafDecayHandler.registerSplitListener();
        NeoForge.EVENT_BUS.addListener(EventPriority.HIGHEST, BlockEvent.BreakEvent.class, TreeFellingPhysicsHandler::onBlockBreak);
        NeoForge.EVENT_BUS.addListener(LevelTickEvent.Post.class, LeafDecayHandler::onLevelTick);
    }
}
