package dev.atl4s.sablephysicstree;

import dev.ryanhcode.sable.Sable;
import dev.ryanhcode.sable.api.sublevel.ServerSubLevelContainer;
import dev.ryanhcode.sable.api.sublevel.SubLevelContainer;
import dev.ryanhcode.sable.companion.math.BoundingBox3ic;
import dev.ryanhcode.sable.sublevel.ServerSubLevel;
import dev.ryanhcode.sable.sublevel.SubLevel;
import dev.ryanhcode.sable.sublevel.plot.PlotChunkHolder;
import dev.ryanhcode.sable.sublevel.plot.ServerLevelPlot;
import dev.ryanhcode.sable.sublevel.plot.SubLevelPlayerChunkSender;
import dev.ryanhcode.sable.sublevel.plot.heat.SubLevelHeatMapManager;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.LongArrayTag;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.neoforged.neoforge.event.tick.LevelTickEvent;
import org.slf4j.LoggerFactory;

public final class LeafDecayHandler {
    private static final String TAG_LEAVES = "tfc_trees_leaves";
    private static final String TAG_TREE_DECAY = "tfc_trees_decay_object";

    // 10 leaves per second — fast enough to be visible, slow enough to look natural
    private static final int DECAY_INTERVAL_TICKS = 20;
    private static final int DECAY_WAVE_SIZE = 10;
    private static final int FINAL_SWEEP_DELAY_TICKS = 5;
    private static final int FINAL_SWEEP_VERIFY_DELAY_TICKS = 10;
    private static final int MAX_FINAL_SWEEP_PASSES = 4;
    private static final Random RANDOM = new Random();
    private static final List<PendingSplitDecay> PENDING_SPLITS = new ArrayList<>();
    private static final List<PendingFinalSweep> PENDING_FINAL_SWEEPS = new ArrayList<>();

    private LeafDecayHandler() {}

    static void registerSplitListener() {
        SubLevelHeatMapManager.addSplitListener(LeafDecayHandler::onSubLevelSplit);
    }

    static void scheduleDecay(ServerSubLevel subLevel, BlockPos anchor, Set<BlockPos> leaves) {
        if (leaves.isEmpty()) return;

        // Store offsets from anchor; at decay time: localPos = plotCenter + offset
        long[] offsets = new long[leaves.size()];
        int i = 0;
        for (BlockPos lp : leaves) {
            offsets[i++] = BlockPos.asLong(
                lp.getX() - anchor.getX(),
                lp.getY() - anchor.getY(),
                lp.getZ() - anchor.getZ()
            );
        }

        appendDecay(subLevel, orderLeavesForDecay(offsets));
    }

    public static void onLevelTick(LevelTickEvent.Post event) {
        if (!(event.getLevel() instanceof ServerLevel level)) return;
        if (!(SubLevelContainer.getContainer(level) instanceof ServerSubLevelContainer container)) return;

        adoptPendingSplits(container);
        processPendingFinalSweeps(container, level.getGameTime());
        scheduleMissingFinalSweeps(container);

        long gameTime = level.getGameTime();
        if (gameTime % DECAY_INTERVAL_TICKS != 0) return;

        // Copy the list so concurrent modifications by Sable's physics thread don't
        // cause ConcurrentModificationException and abort decay mid-loop.
        for (ServerSubLevel subLevel : new ArrayList<>(container.getAllSubLevels())) {
            if (subLevel.isRemoved()) continue;
            CompoundTag userData = subLevel.getUserDataTag();
            if (userData == null || !userData.contains(TAG_LEAVES)) continue;
            try {
                tickDecay(subLevel, userData);
            } catch (Exception e) {
                LoggerFactory.getLogger("sable_physics_tree")
                    .error("Leaf decay failed for SubLevel {}", subLevel, e);
            }
        }
    }

    private static void tickDecay(ServerSubLevel subLevel, CompoundTag userData) {
        long[] offsets = userData.getLongArray(TAG_LEAVES);
        if (offsets.length == 0) {
            scheduleFinalSweep(subLevel);
            userData.remove(TAG_LEAVES);
            return;
        }

        ServerLevelPlot plot = subLevel.getPlot();
        BlockPos plotCenter = plot.getCenterBlock();
        BlockState air = Blocks.AIR.defaultBlockState();

        int count = Math.min(DECAY_WAVE_SIZE, offsets.length);
        Map<ChunkPos, LevelChunk> modifiedChunks = new HashMap<>();

        for (int i = offsets.length - count; i < offsets.length; i++) {
            BlockPos offset = BlockPos.of(offsets[i]);
            BlockPos localPos = plotCenter.offset(offset);
            // plot.getChunk() expects LOCAL chunk coords (relative to plot's chunk min)
            ChunkPos localChunk = plot.toLocal(new ChunkPos(localPos));
            LevelChunk chunk = plot.getChunk(localChunk);
            if (chunk != null && !chunk.getBlockState(localPos).isAir()) {
                chunk.setBlockState(localPos, air, false);
                modifiedChunks.put(localChunk, chunk);
            }
        }

        if (!modifiedChunks.isEmpty()) {
            Consumer<Packet<? super ClientGamePacketListener>> sink =
                p -> subLevel.playerSink().sendPacket(p);
            for (LevelChunk chunk : modifiedChunks.values()) {
                SubLevelPlayerChunkSender.sendChunk(sink, plot.getLightEngine(), chunk);
            }
        }

        long[] remaining = new long[offsets.length - count];
        System.arraycopy(offsets, 0, remaining, 0, remaining.length);
        if (remaining.length == 0) {
            scheduleFinalSweep(subLevel);
            userData.remove(TAG_LEAVES);
        } else {
            userData.put(TAG_LEAVES, new LongArrayTag(remaining));
        }
    }

    private static void scheduleFinalSweep(ServerSubLevel subLevel) {
        UUID subLevelId = subLevel.getUniqueId();
        for (PendingFinalSweep sweep : PENDING_FINAL_SWEEPS) {
            if (sweep.subLevelId().equals(subLevelId)) return;
        }
        PENDING_FINAL_SWEEPS.add(new PendingFinalSweep(
            subLevelId,
            subLevel.getLevel().getGameTime() + FINAL_SWEEP_DELAY_TICKS,
            0
        ));
    }

    private static void scheduleMissingFinalSweeps(ServerSubLevelContainer container) {
        for (ServerSubLevel subLevel : new ArrayList<>(container.getAllSubLevels())) {
            if (subLevel.isRemoved()) continue;
            CompoundTag userData = subLevel.getUserDataTag();
            if (userData != null
                && userData.getBoolean(TAG_TREE_DECAY)
                && !userData.contains(TAG_LEAVES)) {
                scheduleFinalSweep(subLevel);
            }
        }
    }

    private static void processPendingFinalSweeps(ServerSubLevelContainer container, long gameTime) {
        if (PENDING_FINAL_SWEEPS.isEmpty()) return;

        List<ServerSubLevel> subLevels = new ArrayList<>(container.getAllSubLevels());
        List<PendingFinalSweep> rescheduled = new ArrayList<>();
        Iterator<PendingFinalSweep> pending = PENDING_FINAL_SWEEPS.iterator();
        while (pending.hasNext()) {
            PendingFinalSweep sweep = pending.next();
            if (sweep.dueGameTime() > gameTime) continue;

            ServerSubLevel target = findSubLevel(subLevels, sweep.subLevelId());
            if (target != null && !target.isRemoved()) {
                int removed = removeRemainingLeaves(target);
                if (removed > 0 && sweep.pass() + 1 < MAX_FINAL_SWEEP_PASSES) {
                    pending.remove();
                    rescheduled.add(new PendingFinalSweep(
                        sweep.subLevelId(),
                        gameTime + FINAL_SWEEP_VERIFY_DELAY_TICKS,
                        sweep.pass() + 1
                    ));
                    continue;
                }
                if (removed == 0 || sweep.pass() + 1 >= MAX_FINAL_SWEEP_PASSES) {
                    clearDecayMarker(target);
                }
            }
            pending.remove();
        }

        PENDING_FINAL_SWEEPS.addAll(rescheduled);
    }

    private static void clearDecayMarker(ServerSubLevel subLevel) {
        CompoundTag userData = subLevel.getUserDataTag();
        if (userData == null) return;
        userData.remove(TAG_LEAVES);
        userData.remove(TAG_TREE_DECAY);
        if (userData.isEmpty()) {
            subLevel.setUserDataTag(new CompoundTag());
        }
    }

    private static ServerSubLevel findSubLevel(List<ServerSubLevel> subLevels, UUID subLevelId) {
        for (ServerSubLevel subLevel : subLevels) {
            if (subLevelId.equals(subLevel.getUniqueId())) {
                return subLevel;
            }
        }

        return null;
    }

    private static int removeRemainingLeaves(ServerSubLevel subLevel) {
        return removeRemainingLeavesExcept(subLevel, null);
    }

    private static int removeRemainingLeavesExcept(ServerSubLevel subLevel, Set<Long> excludedBlocks) {
        ServerLevelPlot plot = subLevel.getPlot();
        BlockState air = Blocks.AIR.defaultBlockState();
        Map<ChunkPos, LevelChunk> scannedChunks = new HashMap<>();
        Map<ChunkPos, LevelChunk> modifiedChunks = new HashMap<>();
        int removed = 0;

        for (PlotChunkHolder holder : plot.getLoadedChunks()) {
            LevelChunk chunk = holder.getChunk();
            if (chunk == null) continue;

            ChunkPos chunkPos = chunk.getPos();
            ChunkPos localChunk = plot.toLocal(chunkPos);
            scannedChunks.put(localChunk, chunk);
            LevelChunkSection[] sections = chunk.getSections();

            for (int sectionIndex = 0; sectionIndex < sections.length; sectionIndex++) {
                LevelChunkSection section = sections[sectionIndex];
                if (section == null || section.hasOnlyAir()) continue;

                int minY = chunk.getSectionYFromSectionIndex(sectionIndex) << 4;
                for (int x = 0; x < 16; x++) {
                    for (int y = 0; y < 16; y++) {
                        for (int z = 0; z < 16; z++) {
                            BlockState state = section.getBlockState(x, y, z);
                            if (!state.is(BlockTags.LEAVES)) continue;

                            BlockPos pos = new BlockPos(
                                chunkPos.getMinBlockX() + x,
                                minY + y,
                                chunkPos.getMinBlockZ() + z
                            );
                            if (excludedBlocks != null && excludedBlocks.contains(pos.asLong())) continue;

                            chunk.setBlockState(pos, air, false);
                            modifiedChunks.put(localChunk, chunk);
                            removed++;
                        }
                    }
                }
            }
        }

        Map<ChunkPos, LevelChunk> chunksToSend = modifiedChunks.isEmpty() ? scannedChunks : modifiedChunks;
        if (!chunksToSend.isEmpty()) {
            Consumer<Packet<? super ClientGamePacketListener>> sink =
                p -> subLevel.playerSink().sendPacket(p);
            for (LevelChunk chunk : chunksToSend.values()) {
                SubLevelPlayerChunkSender.sendChunk(sink, plot.getLightEngine(), chunk);
            }
        }

        return removed;
    }

    private static void onSubLevelSplit(Level level, BoundingBox3ic bounds, Collection<BlockPos> blocks) {
        if (blocks.isEmpty()) return;

        if (level instanceof ServerLevel serverLevel
            && SubLevelContainer.getContainer(serverLevel) instanceof ServerSubLevelContainer container) {
            adoptPendingSplits(container);
        }

        BlockPos anchor = blocks.iterator().next();
        SubLevel containing = Sable.HELPER.getContaining(level, anchor);
        if (!(containing instanceof ServerSubLevel parent)) return;

        adoptPendingSplit(parent);

        CompoundTag userData = parent.getUserDataTag();
        if (userData == null || (!userData.contains(TAG_LEAVES) && !userData.getBoolean(TAG_TREE_DECAY))) return;

        long[] offsets = userData.getLongArray(TAG_LEAVES);

        Set<Long> splitBlocks = new java.util.HashSet<>();
        for (BlockPos block : blocks) {
            splitBlocks.add(block.asLong());
        }

        BlockPos parentCenter = parent.getPlot().getCenterBlock();
        List<Long> remaining = new ArrayList<>(offsets.length);
        List<Long> splitLeaves = new ArrayList<>();
        for (long packedOffset : offsets) {
            BlockPos oldOffset = BlockPos.of(packedOffset);
            BlockPos oldLocalPos = parentCenter.offset(oldOffset);
            if (splitBlocks.contains(oldLocalPos.asLong())) {
                splitLeaves.add(BlockPos.asLong(
                    oldLocalPos.getX() - anchor.getX(),
                    oldLocalPos.getY() - anchor.getY(),
                    oldLocalPos.getZ() - anchor.getZ()
                ));
            } else {
                remaining.add(packedOffset);
            }
        }

        if (splitLeaves.isEmpty()) {
            splitLeaves.addAll(collectLeafOffsets(parent.getPlot(), anchor, blocks));
        }

        if (splitLeaves.isEmpty()) return;

        if (offsets.length > 0 && remaining.isEmpty()) {
            scheduleFinalSweep(parent);
        }
        if (offsets.length > 0) {
            putDecayOffsets(parent, toLongArray(remaining));
        }
        PENDING_SPLITS.add(new PendingSplitDecay(parent.getUniqueId(), orderLeavesForDecay(toLongArray(splitLeaves))));
    }

    private static List<Long> collectLeafOffsets(ServerLevelPlot plot, BlockPos anchor, Collection<BlockPos> blocks) {
        List<Long> leaves = new ArrayList<>();
        for (BlockPos block : blocks) {
            BlockState state = getBlockState(plot, block);
            if (state != null && state.is(BlockTags.LEAVES)) {
                leaves.add(BlockPos.asLong(
                    block.getX() - anchor.getX(),
                    block.getY() - anchor.getY(),
                    block.getZ() - anchor.getZ()
                ));
            }
        }

        return leaves;
    }

    private static void adoptPendingSplits(ServerSubLevelContainer container) {
        if (PENDING_SPLITS.isEmpty()) return;

        List<ServerSubLevel> subLevels = new ArrayList<>(container.getAllSubLevels());
        Iterator<PendingSplitDecay> pending = PENDING_SPLITS.iterator();
        while (pending.hasNext()) {
            PendingSplitDecay split = pending.next();
            ServerSubLevel target = findSplitTarget(subLevels, split);
            if (target != null) {
                appendDecay(target, split.offsets());
                pending.remove();
            }
        }
    }

    private static void adoptPendingSplit(ServerSubLevel subLevel) {
        if (PENDING_SPLITS.isEmpty() || subLevel.isRemoved()) return;

        Iterator<PendingSplitDecay> pending = PENDING_SPLITS.iterator();
        while (pending.hasNext()) {
            PendingSplitDecay split = pending.next();
            if (!split.parentId().equals(subLevel.getUniqueId()) && containsPendingLeaf(subLevel, split.offsets())) {
                appendDecay(subLevel, split.offsets());
                pending.remove();
            }
        }
    }

    private static ServerSubLevel findSplitTarget(List<ServerSubLevel> subLevels, PendingSplitDecay split) {
        ServerSubLevel fallback = null;
        for (ServerSubLevel subLevel : subLevels) {
            if (subLevel.isRemoved() || split.parentId().equals(subLevel.getUniqueId())) {
                continue;
            }

            UUID splitFrom = subLevel.getSplitFromSubLevel();
            if (splitFrom != null && !split.parentId().equals(splitFrom)) {
                continue;
            }

            if (containsPendingLeaf(subLevel, split.offsets())) {
                if (split.parentId().equals(splitFrom)) {
                    return subLevel;
                }
                fallback = subLevel;
            }
        }

        return fallback;
    }

    private static boolean containsPendingLeaf(ServerSubLevel subLevel, long[] offsets) {
        ServerLevelPlot plot = subLevel.getPlot();
        BlockPos plotCenter = plot.getCenterBlock();
        for (long packedOffset : offsets) {
            BlockPos offset = BlockPos.of(packedOffset);
            BlockPos localPos = plotCenter.offset(offset);
            BlockState state = getBlockState(plot, localPos);
            if (state != null && state.is(BlockTags.LEAVES)) {
                return true;
            }
        }

        return false;
    }

    private static BlockState getBlockState(ServerLevelPlot plot, BlockPos localPos) {
        ChunkPos localChunk = plot.toLocal(new ChunkPos(localPos));
        LevelChunk chunk = plot.getChunk(localChunk);
        return chunk != null ? chunk.getBlockState(localPos) : null;
    }

    private static void appendDecay(ServerSubLevel subLevel, long[] offsets) {
        if (offsets.length == 0) return;

        CompoundTag tag = subLevel.getUserDataTag();
        if (tag == null) {
            tag = new CompoundTag();
            subLevel.setUserDataTag(tag);
        }

        tag.putBoolean(TAG_TREE_DECAY, true);
        long[] existing = tag.getLongArray(TAG_LEAVES);
        long[] combined = new long[existing.length + offsets.length];
        System.arraycopy(existing, 0, combined, 0, existing.length);
        System.arraycopy(offsets, 0, combined, existing.length, offsets.length);
        tag.put(TAG_LEAVES, new LongArrayTag(combined));
    }

    private static void putDecayOffsets(ServerSubLevel subLevel, long[] offsets) {
        CompoundTag tag = subLevel.getUserDataTag();
        if (tag == null) {
            tag = new CompoundTag();
            subLevel.setUserDataTag(tag);
        }

        tag.putBoolean(TAG_TREE_DECAY, true);
        if (offsets.length == 0) {
            tag.remove(TAG_LEAVES);
        } else {
            tag.put(TAG_LEAVES, new LongArrayTag(offsets));
        }
    }

    private static long[] toLongArray(List<Long> values) {
        long[] result = new long[values.size()];
        for (int i = 0; i < values.size(); i++) {
            result[i] = values.get(i);
        }

        return result;
    }

    private static long[] orderLeavesForDecay(long[] offsets) {
        Set<Long> leaves = new java.util.HashSet<>();
        Map<Long, Integer> randomOrder = new HashMap<>();
        for (long offset : offsets) {
            leaves.add(offset);
            randomOrder.put(offset, RANDOM.nextInt());
        }

        Long[] ordered = new Long[offsets.length];
        for (int i = 0; i < offsets.length; i++) {
            ordered[i] = offsets[i];
        }

        java.util.Arrays.sort(ordered, (a, b) -> {
            int neighborCompare = Integer.compare(countLeafNeighbors(leaves, BlockPos.of(b)), countLeafNeighbors(leaves, BlockPos.of(a)));
            if (neighborCompare != 0) return neighborCompare;
            return Integer.compare(randomOrder.get(a), randomOrder.get(b));
        });

        long[] result = new long[offsets.length];
        for (int i = 0; i < ordered.length; i++) {
            result[i] = ordered[i];
        }

        return result;
    }

    private static int countLeafNeighbors(Set<Long> leaves, BlockPos offset) {
        int count = 0;
        for (int x = -1; x <= 1; x++) {
            for (int y = -1; y <= 1; y++) {
                for (int z = -1; z <= 1; z++) {
                    if (x == 0 && y == 0 && z == 0) continue;
                    if (leaves.contains(BlockPos.asLong(
                        offset.getX() + x,
                        offset.getY() + y,
                        offset.getZ() + z
                    ))) {
                        count++;
                    }
                }
            }
        }

        return count;
    }

    private record PendingSplitDecay(UUID parentId, long[] offsets) {}
    private record PendingFinalSweep(UUID subLevelId, long dueGameTime, int pass) {}
}
