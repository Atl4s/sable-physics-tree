package dev.atl4s.sablephysicstree;

import dev.ryanhcode.sable.api.SubLevelAssemblyHelper;
import dev.ryanhcode.sable.api.physics.handle.RigidBodyHandle;
import dev.ryanhcode.sable.api.sublevel.ServerSubLevelContainer;
import dev.ryanhcode.sable.api.sublevel.SubLevelContainer;
import dev.ryanhcode.sable.companion.math.BoundingBox3i;
import dev.ryanhcode.sable.companion.math.BoundingBox3ic;
import dev.ryanhcode.sable.sublevel.ServerSubLevel;
import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.event.level.BlockEvent;
import org.joml.Vector3d;

public final class TreeFellingPhysicsHandler {
    private static final int MAX_LOGS = 256;
    private static final int MAX_LEAVES = 768;
    private static final int LEAF_SEARCH_RADIUS = 4;
    private static final int ATTACHMENT_CLEANUP_RADIUS = 1;
    private static final int MIN_LOGS = 2;
    private static final int MIN_LEAVES = 0;
    private static final double INITIAL_FALL_POINT_IMPULSE = 0.65;
    private static final Vector3d WORLD_FALL_DIRECTION = new Vector3d();
    private static final Vector3d WORLD_TOP_IMPULSE = new Vector3d();
    private static final Vector3d LOCAL_TOP_IMPULSE = new Vector3d();
    private static final Vector3d LOCAL_TOP_POINT = new Vector3d();

    private TreeFellingPhysicsHandler() {
    }

    public static void onBlockBreak(BlockEvent.BreakEvent event) {
        if (!(event.getLevel() instanceof ServerLevel level)) {
            return;
        }

        BlockPos cutPos = event.getPos();
        if (!isLog(event.getState())) {
            return;
        }

        if (!(SubLevelContainer.getContainer(level) instanceof ServerSubLevelContainer container)) {
            return;
        }

        Set<BlockPos> logs = collectUpperLogs(level, cutPos, event.getState());
        if (logs.size() < MIN_LOGS) {
            return;
        }

        BoundingBox3i bounds = BoundingBox3i.from(logs);
        if (bounds == null) {
            return;
        }

        Set<BlockPos> leaves = collectLeaves(level, logs, bounds);
        if (leaves.size() < MIN_LEAVES) {
            return;
        }

        BlockPos anchor = chooseAnchor(logs, cutPos);

        // Assemble trunk + leaves together so the canopy is part of the physics object.
        // assembleBlocks moves all blocks out of the world (sets them to AIR) automatically.
        Set<BlockPos> allBlocks = new HashSet<>(logs);
        allBlocks.addAll(leaves);
        BoundingBox3i allBounds = BoundingBox3i.from(allBlocks);
        BoundingBox3i cleanupBounds = new BoundingBox3i(allBounds)
            .expand(ATTACHMENT_CLEANUP_RADIUS, ATTACHMENT_CLEANUP_RADIUS, ATTACHMENT_CLEANUP_RADIUS);

        ServerSubLevel subLevel = SubLevelAssemblyHelper.assembleBlocks(level, anchor, allBlocks, allBounds);
        if (subLevel == null || subLevel.isRemoved()) {
            return;
        }

        event.setCanceled(true);
        removeCutBlock(level, cutPos, event.getState(), event.getPlayer());
        cleanupUnsupportedAttachments(level, cleanupBounds);
        LeafDecayHandler.scheduleDecay(subLevel, anchor, leaves);
        applyInitialFallImpulse(container, subLevel, cutPos, event.getPlayer());
    }

    private static void removeCutBlock(ServerLevel level, BlockPos pos, BlockState state, Player player) {
        BlockEntity blockEntity = level.getBlockEntity(pos);
        ItemStack tool = player != null ? player.getMainHandItem() : ItemStack.EMPTY;
        boolean creative = player instanceof ServerPlayer serverPlayer && serverPlayer.isCreative();

        level.levelEvent(player, 2001, pos, Block.getId(state));
        level.setBlock(pos, Blocks.AIR.defaultBlockState(), 3);

        if (!creative) {
            Block.dropResources(state, level, pos, blockEntity, player, tool);
            if (player instanceof ServerPlayer serverPlayer && !tool.isEmpty()) {
                tool.mineBlock(level, state, pos, serverPlayer);
            }
        }
    }

    private static Set<BlockPos> collectUpperLogs(ServerLevel level, BlockPos cutPos, BlockState referenceState) {
        Set<BlockPos> logs = new HashSet<>();
        ArrayDeque<BlockPos> queue = new ArrayDeque<>();
        int minY = cutPos.getY() + 1;

        for (int x = -1; x <= 1; x++) {
            for (int z = -1; z <= 1; z++) {
                for (int y = 1; y <= 2; y++) {
                    BlockPos seed = cutPos.offset(x, y, z);
                    BlockState seedState = level.getBlockState(seed);
                    if (canConnectTreeLog(cutPos, referenceState, seed, seedState, referenceState)) {
                        queue.add(seed.immutable());
                    }
                }
            }
        }

        while (!queue.isEmpty() && logs.size() <= MAX_LOGS) {
            BlockPos pos = queue.removeFirst();
            if (pos.getY() < minY || !logs.add(pos)) {
                continue;
            }

            for (int x = -1; x <= 1; x++) {
                for (int y = -1; y <= 1; y++) {
                    for (int z = -1; z <= 1; z++) {
                        if (x == 0 && y == 0 && z == 0) {
                            continue;
                        }

                        BlockPos next = pos.offset(x, y, z);
                        BlockState currentState = level.getBlockState(pos);
                        BlockState nextState = level.getBlockState(next);
                        if (next.getY() >= minY
                            && !logs.contains(next)
                            && canConnectTreeLog(pos, currentState, next, nextState, referenceState)) {
                            queue.add(next.immutable());
                        }
                    }
                }
            }
        }

        if (logs.size() > MAX_LOGS) {
            logs.clear();
        }

        return logs;
    }

    private static Set<BlockPos> collectLeaves(ServerLevel level, Set<BlockPos> logs, BoundingBox3ic logBounds) {
        Set<BlockPos> leaves = new HashSet<>();
        BoundingBox3i searchBounds = new BoundingBox3i(logBounds).expand(LEAF_SEARCH_RADIUS, LEAF_SEARCH_RADIUS, LEAF_SEARCH_RADIUS);

        for (int x = searchBounds.minX(); x <= searchBounds.maxX() && leaves.size() <= MAX_LEAVES; x++) {
            for (int y = searchBounds.minY(); y <= searchBounds.maxY() && leaves.size() <= MAX_LEAVES; y++) {
                for (int z = searchBounds.minZ(); z <= searchBounds.maxZ() && leaves.size() <= MAX_LEAVES; z++) {
                    BlockPos pos = new BlockPos(x, y, z);
                    if (isLeaf(level.getBlockState(pos)) && isNearAnyLog(pos, logs)) {
                        leaves.add(pos);
                    }
                }
            }
        }

        if (leaves.size() > MAX_LEAVES) {
            leaves.clear();
        }

        return leaves;
    }

    private static void cleanupUnsupportedAttachments(ServerLevel level, BoundingBox3ic bounds) {
        for (int x = bounds.minX(); x <= bounds.maxX(); x++) {
            for (int y = bounds.minY(); y <= bounds.maxY(); y++) {
                for (int z = bounds.minZ(); z <= bounds.maxZ(); z++) {
                    BlockPos pos = new BlockPos(x, y, z);
                    BlockState state = level.getBlockState(pos);
                    if (!state.isAir() && !isLog(state) && !isLeaf(state) && !state.canSurvive(level, pos)) {
                        level.setBlock(pos, Blocks.AIR.defaultBlockState(), 3);
                    }
                }
            }
        }
    }

    private static BlockPos chooseAnchor(Set<BlockPos> logs, BlockPos cutPos) {
        BlockPos anchor = null;
        for (BlockPos log : logs) {
            if (anchor == null
                || log.getY() < anchor.getY()
                || log.getY() == anchor.getY() && log.distSqr(cutPos) < anchor.distSqr(cutPos)) {
                anchor = log;
            }
        }

        return anchor != null ? anchor : cutPos.above();
    }

    private static void applyInitialFallImpulse(ServerSubLevelContainer container, ServerSubLevel subLevel, BlockPos cutPos, Player player) {
        BoundingBox3ic localBounds = subLevel.getPlot().getBoundingBox();
        if (localBounds == null || localBounds.volume() <= 0) {
            return;
        }

        Vec3 cutCenter = cutPos.getCenter();
        if (player != null) {
            WORLD_FALL_DIRECTION.set(player.getX() - cutCenter.x, 0.0, player.getZ() - cutCenter.z);
        } else {
            WORLD_FALL_DIRECTION.set(1.0, 0.0, 0.0);
        }

        if (WORLD_FALL_DIRECTION.lengthSquared() < 1.0E-6 && player != null) {
            Vec3 look = player.getLookAngle();
            WORLD_FALL_DIRECTION.set(-look.x, 0.0, -look.z);
        }

        if (WORLD_FALL_DIRECTION.lengthSquared() < 1.0E-6) {
            WORLD_FALL_DIRECTION.set(1.0, 0.0, 0.0);
        }

        WORLD_FALL_DIRECTION.normalize();
        double centerX = (localBounds.minX() + localBounds.maxX() + 1.0) * 0.5;
        double centerZ = (localBounds.minZ() + localBounds.maxZ() + 1.0) * 0.5;
        LOCAL_TOP_POINT.set(centerX, localBounds.maxY() + 0.5, centerZ);

        double mass = subLevel.getMassTracker().getMass();
        WORLD_TOP_IMPULSE.set(WORLD_FALL_DIRECTION).mul(mass * INITIAL_FALL_POINT_IMPULSE);
        subLevel.logicalPose().orientation().transformInverse(WORLD_TOP_IMPULSE, LOCAL_TOP_IMPULSE);

        RigidBodyHandle handle = container.physicsSystem().getPhysicsHandle(subLevel);
        handle.applyImpulseAtPoint(LOCAL_TOP_POINT, LOCAL_TOP_IMPULSE);
    }

    private static boolean isInside(BoundingBox3ic bounds, BlockPos pos) {
        return pos.getX() >= bounds.minX()
            && pos.getY() >= bounds.minY()
            && pos.getZ() >= bounds.minZ()
            && pos.getX() <= bounds.maxX()
            && pos.getY() <= bounds.maxY()
            && pos.getZ() <= bounds.maxZ();
    }

    private static boolean isNearAnyLog(BlockPos pos, Set<BlockPos> logs) {
        for (BlockPos log : logs) {
            if (Math.abs(pos.getX() - log.getX()) <= LEAF_SEARCH_RADIUS
                && Math.abs(pos.getY() - log.getY()) <= LEAF_SEARCH_RADIUS
                && Math.abs(pos.getZ() - log.getZ()) <= LEAF_SEARCH_RADIUS
                && pos.distSqr(log) <= LEAF_SEARCH_RADIUS * LEAF_SEARCH_RADIUS) {
                return true;
            }
        }

        return false;
    }

    private static boolean isLog(BlockState state) {
        return state.is(BlockTags.LOGS);
    }

    private static boolean canConnectTreeLog(BlockPos fromPos, BlockState fromState, BlockPos toPos, BlockState toState, BlockState referenceState) {
        if (!isSameLogType(toState, referenceState)) {
            return false;
        }

        String fromBranch = branchDirectionName(fromState);
        String toBranch = branchDirectionName(toState);
        if (!isNaturalBranch(fromBranch) && !isNaturalBranch(toBranch)) {
            return true;
        }

        return branchConnects(toBranch, fromPos, toPos) || branchConnects(fromBranch, toPos, fromPos);
    }

    private static String branchDirectionName(BlockState state) {
        for (Property<?> property : state.getProperties()) {
            if ("branch_direction".equals(property.getName())) {
                return propertyValueName(state, property);
            }
        }

        return null;
    }

    private static <T extends Comparable<T>> String propertyValueName(BlockState state, Property<T> property) {
        return property.getName(state.getValue(property));
    }

    private static boolean isNaturalBranch(String branch) {
        return branch != null && !"none".equals(branch);
    }

    private static boolean branchConnects(String branch, BlockPos root, BlockPos branchPos) {
        if (!isNaturalBranch(branch)) {
            return false;
        }

        int dx = branch.contains("east") ? 1 : branch.contains("west") ? -1 : 0;
        int dy = branch.startsWith("up") ? 1 : branch.startsWith("down") || branch.startsWith("trunk") ? -1 : 0;
        int dz = branch.contains("south") ? 1 : branch.contains("north") ? -1 : 0;

        if (branch.startsWith("trunk")) {
            return branchPos.offset(dx, 0, 0).equals(root)
                || branchPos.offset(0, dy, 0).equals(root)
                || branchPos.offset(0, 0, dz).equals(root);
        }

        return branchPos.offset(dx, dy, dz).equals(root);
    }

    private static boolean isSameLogType(BlockState state, BlockState referenceState) {
        if (!isLog(state)) {
            return false;
        }

        String stateFamily = woodFamilyKey(state.getBlock().builtInRegistryHolder().key().location());
        String referenceFamily = woodFamilyKey(referenceState.getBlock().builtInRegistryHolder().key().location());
        if (stateFamily == null || referenceFamily == null || !stateFamily.equals(referenceFamily)) {
            return false;
        }

        for (Property<?> property : referenceState.getProperties()) {
            if (state.hasProperty(property) && isTreeTypeProperty(property.getName()) && !hasSamePropertyValue(state, referenceState, property)) {
                return false;
            }
        }

        return true;
    }

    private static String woodFamilyKey(ResourceLocation id) {
        if (id == null) {
            return null;
        }

        String path = id.getPath();
        String[] parts = path.split("/");
        String name = parts.length == 0 ? path : parts[parts.length - 1];

        name = stripPrefix(name, "stripped_");
        name = stripSuffix(name, "_log");
        name = stripSuffix(name, "_wood");
        name = stripSuffix(name, "_stem");
        name = stripSuffix(name, "_hyphae");

        return id.getNamespace() + ":" + name;
    }

    private static String stripPrefix(String value, String prefix) {
        return value.startsWith(prefix) ? value.substring(prefix.length()) : value;
    }

    private static String stripSuffix(String value, String suffix) {
        return value.endsWith(suffix) ? value.substring(0, value.length() - suffix.length()) : value;
    }

    private static boolean isTreeTypeProperty(String name) {
        return name.contains("wood") || name.contains("tree") || name.contains("species") || name.contains("variant");
    }

    private static <T extends Comparable<T>> boolean hasSamePropertyValue(BlockState state, BlockState referenceState, Property<T> property) {
        return state.getValue(property).equals(referenceState.getValue(property));
    }

    private static boolean isLeaf(BlockState state) {
        return state.is(BlockTags.LEAVES);
    }

}
