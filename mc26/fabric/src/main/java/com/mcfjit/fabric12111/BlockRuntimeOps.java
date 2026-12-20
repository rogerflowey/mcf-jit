package com.mcfjit.fabric12111;

import com.mcfjit.ir.model.BlockMatcher;
import com.mcfjit.ir.model.CompiledPath;
import com.mcfjit.ir.model.DoubleRange;
import com.mcfjit.ir.model.ResourceId;
import com.mcfjit.jit.abi.JitExecState;
import com.mcfjit.runtime.BoundedReadCache;
import net.minecraft.commands.arguments.blocks.BlockPredicateArgument;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.SectionPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.FullChunkStatus;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.TagKey;
import net.minecraft.util.Mth;
import net.minecraft.util.RandomSource;
import net.minecraft.world.Container;
import net.minecraft.world.Stopwatch;
import net.minecraft.world.Stopwatches;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.inventory.SlotRange;
import net.minecraft.world.inventory.SlotRanges;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.pattern.BlockInWorld;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.gamerules.GameRules;
import net.minecraft.world.level.levelgen.Heightmap;

import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Predicate;

/**
 * Domain-partitioned {@link com.mcfjit.jit.abi.BridgeDomain#BLOCK} runtime bridge for MC 26.x (ADR-4 &amp; ADR-7).
 * <p>
 * Owns block/chunk/biome/heightmap queries, 16&sup3; {@link LevelChunkSection} caching, dimension coordinate
 * scaling, world random &amp; time queries, and strictly bounded LRU identifier/matcher caches.
 */
public final class BlockRuntimeOps {

    private static final Heightmap.Types[] HEIGHTMAP_BY_ORD = {
            Heightmap.Types.WORLD_SURFACE,
            Heightmap.Types.MOTION_BLOCKING,
            Heightmap.Types.MOTION_BLOCKING_NO_LEAVES,
            Heightmap.Types.OCEAN_FLOOR
    };

    private static final ThreadLocal<BlockPos.MutableBlockPos> TL_MUTABLE_POS =
            ThreadLocal.withInitial(BlockPos.MutableBlockPos::new);

    // Strictly bounded LRU caches (ADR-7: zero unbounded ConcurrentHashMap!)
    private static final BoundedReadCache<ResourceId, Identifier> IDENTIFIER_CACHE = new BoundedReadCache<>(4096);
    private static final BoundedReadCache<String, Optional<Identifier>> STRING_ID_CACHE = new BoundedReadCache<>(4096);
    private static final BoundedReadCache<BlockMatcher, ResolvedBlockMatcher> BLOCK_MATCHER_CACHE = new BoundedReadCache<>(1024);
    private static final BoundedReadCache<String, ResolvedBlockMatcher> DYNAMIC_BLOCK_MATCHER_CACHE = new BoundedReadCache<>(1024);
    private static final BoundedReadCache<String, Optional<TagKey<Biome>>> BIOME_TAG_CACHE = new BoundedReadCache<>(512);
    private static final BoundedReadCache<String, Optional<ResourceKey<Biome>>> BIOME_KEY_CACHE = new BoundedReadCache<>(512);

    private record ResolvedBlockMatcher(Block block, TagKey<Block> tag, Map<String, String> stateProps) {}

    private BlockRuntimeOps() {}

    public static void clearCaches() {
        IDENTIFIER_CACHE.clear();
        STRING_ID_CACHE.clear();
        BLOCK_MATCHER_CACHE.clear();
        DYNAMIC_BLOCK_MATCHER_CACHE.clear();
        BIOME_TAG_CACHE.clear();
        BIOME_KEY_CACHE.clear();
        TL_MUTABLE_POS.remove();
    }

    // ---- Shared Identifier & Level Resolution Helpers ----

    static Identifier toIdentifier(ResourceId id) {
        return IDENTIFIER_CACHE.computeIfAbsent(id, k -> Identifier.fromNamespaceAndPath(k.namespace(), k.path()));
    }

    static Identifier parseIdentifierCached(String raw) {
        if (raw == null || raw.isEmpty()) return null;
        return STRING_ID_CACHE.computeIfAbsent(raw, s -> Optional.ofNullable(Identifier.tryParse(s))).orElse(null);
    }

    static ServerLevel resolveLevelForDim(ServerLevel fallback, String dim) {
        if (fallback == null || dim == null || dim.isEmpty()) return fallback;
        if (dim.equals(fallback.dimension().identifier().toString())) return fallback;
        MinecraftServer server = fallback.getServer();
        if (server == null) return fallback;
        Identifier dimId = parseIdentifierCached(dim);
        if (dimId == null) return fallback;
        ServerLevel target = server.getLevel(ResourceKey.create(Registries.DIMENSION, dimId));
        return target != null ? target : fallback;
    }

    static boolean isPosLoaded(ServerLevel level, BlockPos pos) {
        return level.isInWorldBounds(pos) && level.hasChunkAt(pos);
    }

    /**
     * Intra-{@link LevelChunkSection} 16&sup3; block state cache in {@link JitExecState}.
     * Preserves exact Vanilla {@code Level.isLoaded} horizontal/vertical bounds and unloaded-chunk checks.
     * Returns {@code null} when out of bounds or chunk is unloaded.
     */
    static BlockState getBlockStateCached(JitExecState state, ServerLevel level, int bx, int by, int bz) {
        if (bx < -30000000 || bx >= 30000000 || bz < -30000000 || bz >= 30000000 || level.isOutsideBuildHeight(by)) {
            return null;
        }
        int secX = bx >> 4;
        int secY = by >> 4;
        int secZ = bz >> 4;
        if (state != null && state.cachedChunkLevel == level
                && state.cachedSecX == secX && state.cachedSecY == secY && state.cachedSecZ == secZ) {
            LevelChunkSection sec = (LevelChunkSection) state.cachedChunkSection;
            return sec.hasOnlyAir() ? Blocks.AIR.defaultBlockState() : sec.getBlockState(bx & 15, by & 15, bz & 15);
        }
        var chunkSource = level.getChunkSource();
        if (chunkSource == null) return null;
        LevelChunk chunk = chunkSource.getChunkNow(secX, secZ);
        if (chunk == null) return null;
        //? if <26.4 {
        //if (level.isDebug()) {
        //    BlockPos.MutableBlockPos pos = TL_MUTABLE_POS.get();
        //    pos.set(bx, by, bz);
        //    return chunk.getBlockState(pos);
        //}
        //? }
        int secIdx = chunk.getSectionIndex(by);
        LevelChunkSection[] sections = chunk.getSections();
        if (secIdx < 0 || secIdx >= sections.length) {
            return Blocks.AIR.defaultBlockState();
        }
        LevelChunkSection sec = sections[secIdx];
        if (state != null) {
            state.cachedChunkLevel = level;
            state.cachedSecX = secX;
            state.cachedSecY = secY;
            state.cachedSecZ = secZ;
            state.cachedChunkSection = sec;
        }
        return sec.hasOnlyAir() ? Blocks.AIR.defaultBlockState() : sec.getBlockState(bx & 15, by & 15, bz & 15);
    }

    private static ResolvedBlockMatcher resolveBlockMatcher(BlockMatcher bm) {
        return BLOCK_MATCHER_CACHE.computeIfAbsent(bm, BlockRuntimeOps::buildResolvedBlockMatcher);
    }

    private static ResolvedBlockMatcher buildResolvedBlockMatcher(BlockMatcher m) {
        Identifier id = toIdentifier(m.blockId());
        if (m.isTag()) {
            return new ResolvedBlockMatcher(null, TagKey.create(Registries.BLOCK, id), m.stateProps());
        }
        Block b = BuiltInRegistries.BLOCK.getOptional(id).orElse(null);
        return new ResolvedBlockMatcher(b, null, m.stateProps());
    }

    private static ResolvedBlockMatcher resolveDynamicBlockMatcher(String raw) {
        return DYNAMIC_BLOCK_MATCHER_CACHE.computeIfAbsent(raw, s -> {
            try {
                return buildResolvedBlockMatcher(BlockMatcher.parse(s.trim()));
            } catch (Exception e) {
                return new ResolvedBlockMatcher(null, null, Map.of());
            }
        });
    }

    private static boolean matchesResolvedBlock(BlockState blockState, ResolvedBlockMatcher rbm) {
        if (rbm.tag != null) {
            if (!blockState.is(rbm.tag)) return false;
        } else {
            if (rbm.block == null || !blockState.is(rbm.block)) return false;
        }
        if (!rbm.stateProps.isEmpty()) {
            for (var e : rbm.stateProps.entrySet()) {
                Property<?> prop = blockState.getBlock().getStateDefinition().getProperty(e.getKey());
                if (prop == null) return false;
                Optional<?> parsed = prop.getValue(e.getValue());
                if (parsed.isEmpty() || !Objects.equals(blockState.getValue(prop), parsed.get())) {
                    return false;
                }
            }
        }
        return true;
    }

    // ---- BridgeDomain.BLOCK Public Static ABI Methods ----

    public static boolean checkBlock(JitExecState state, ServerLevel level, double x, double y, double z, Object blockMatcherObj) {
        BlockState bs = getBlockStateCached(state, level, Mth.floor(x), Mth.floor(y), Mth.floor(z));
        if (bs == null) return false;
        return matchesResolvedBlock(bs, resolveBlockMatcher((BlockMatcher) blockMatcherObj));
    }

    public static boolean checkBlockDynamic(JitExecState state, ServerLevel level, double x, double y, double z, String rawMatcher) {
        if (rawMatcher == null || rawMatcher.isEmpty()) return false;
        BlockState bs = getBlockStateCached(state, level, Mth.floor(x), Mth.floor(y), Mth.floor(z));
        if (bs == null) return false;
        return matchesResolvedBlock(bs, resolveDynamicBlockMatcher(rawMatcher));
    }

    public static int checkBlockItems(
            ServerLevel level,
            double bx, double by, double bz,
            String slotSpec,
            String itemPredRaw
    ) {
        SlotRange slotRange = SlotRanges.nameToIds(slotSpec);
        if (slotRange == null) return -1;
        Predicate<ItemStack> pred = EntityRuntimeOps.resolveItemPredicate(level, itemPredRaw);
        if (pred == null) return -1;

        BlockPos pos = BlockPos.containing(bx, by, bz);
        if (!isPosLoaded(level, pos)) return -1;
        BlockEntity be = level.getBlockEntity(pos);
        if (!(be instanceof Container container)) return -1;

        int total = 0;
        var slotIds = slotRange.slots();
        for (int i = 0; i < slotIds.size(); i++) {
            int idx = slotIds.getInt(i);
            if (idx >= 0 && idx < container.getContainerSize()) {
                ItemStack stack = container.getItem(idx);
                if (!stack.isEmpty() && pred.test(stack)) {
                    total += stack.getCount();
                }
            }
        }
        return total;
    }

    public static boolean isChunkLoaded(ServerLevel level, double x, double y, double z) {
        int cx = SectionPos.blockToSectionCoord(Mth.floor(x));
        int cz = SectionPos.blockToSectionCoord(Mth.floor(z));
        LevelChunk chunk = level.getChunkSource().getChunkNow(cx, cz);
        return chunk != null
                && chunk.getFullStatus() == FullChunkStatus.ENTITY_TICKING
                && level.areEntitiesLoaded(ChunkPos.pack(cx, cz));
    }

    public static boolean isPosLoaded(ServerLevel level, double x, double y, double z) {
        BlockPos.MutableBlockPos pos = TL_MUTABLE_POS.get();
        pos.set(Mth.floor(x), Mth.floor(y), Mth.floor(z));
        return isPosLoaded(level, pos);
    }

    public static int matchesBlockPredicate(ServerLevel level, double x, double y, double z, Object predObj) {
        if (level == null || !(predObj instanceof BlockPredicateArgument.Result pred)) return -1;
        BlockPos pos = BlockPos.containing(x, y, z);
        if (!isPosLoaded(level, pos)) return -1;
        return pred.test(new BlockInWorld(level, pos, false)) ? 1 : 0;
    }

    public static int checkStopwatch(ServerLevel level, Object idObj, Object rangeObj) {
        if (level == null || !(idObj instanceof ResourceId id) || !(rangeObj instanceof DoubleRange range)) {
            return -1;
        }
        MinecraftServer server = level.getServer();
        if (server == null) return -1;
        Stopwatch sw = server.getStopwatches().get(toIdentifier(id));
        if (sw == null) return -1;
        return range.matches(sw.elapsedSeconds(Stopwatches.currentTime())) ? 1 : 0;
    }

    public static boolean hasChunk(ServerLevel level, double x, double z) {
        return level.hasChunk(SectionPos.blockToSectionCoord(Mth.floor(x)),
                SectionPos.blockToSectionCoord(Mth.floor(z)));
    }

    public static double getHeightmapY(ServerLevel level, int typeOrd, double x, double z) {
        Heightmap.Types type = (typeOrd >= 0 && typeOrd < HEIGHTMAP_BY_ORD.length)
                ? HEIGHTMAP_BY_ORD[typeOrd]
                : Heightmap.Types.WORLD_SURFACE;
        return level.getHeight(type, Mth.floor(x), Mth.floor(z));
    }

    public static boolean checkBiome(ServerLevel level, double x, double y, double z, Object biomeObj) {
        BlockPos pos = BlockPos.containing(x, y, z);
        if (!level.isLoaded(pos)) return false;
        String spec = String.valueOf(biomeObj);
        Holder<Biome> holder = level.getBiome(pos);
        if (spec.startsWith("#")) {
            TagKey<Biome> tag = BIOME_TAG_CACHE.computeIfAbsent(spec, s -> {
                Identifier id = parseIdentifierCached(s.substring(1));
                return id == null ? Optional.empty() : Optional.of(TagKey.create(Registries.BIOME, id));
            }).orElse(null);
            return tag != null && holder.is(tag);
        }
        ResourceKey<Biome> key = BIOME_KEY_CACHE.computeIfAbsent(spec, s -> {
            Identifier id = parseIdentifierCached(s);
            return id == null ? Optional.empty() : Optional.of(ResourceKey.create(Registries.BIOME, id));
        }).orElse(null);
        return key != null && holder.is(key);
    }

    public static int checkBlocksRegion(
            ServerLevel level,
            double sx1, double sy1, double sz1,
            double sx2, double sy2, double sz2,
            double dx, double dy, double dz,
            boolean masked
    ) {
        int x1 = Mth.floor(sx1), y1 = Mth.floor(sy1), z1 = Mth.floor(sz1);
        int x2 = Mth.floor(sx2), y2 = Mth.floor(sy2), z2 = Mth.floor(sz2);
        int minX = Math.min(x1, x2), maxX = Math.max(x1, x2);
        int minY = Math.min(y1, y2), maxY = Math.max(y1, y2);
        int minZ = Math.min(z1, z2), maxZ = Math.max(z1, z2);
        int ox = Mth.floor(dx), oy = Mth.floor(dy), oz = Mth.floor(dz);
        int spanX = maxX - minX + 1, spanY = maxY - minY + 1, spanZ = maxZ - minZ + 1;
        long vol = (long) spanX * (long) spanY * (long) spanZ;
        int maxVol = level.getGameRules().get(GameRules.MAX_BLOCK_MODIFICATIONS);
        if (vol > maxVol) return -1;

        BlockPos srcMin = new BlockPos(minX, minY, minZ);
        BlockPos srcMax = new BlockPos(maxX, maxY, maxZ);
        BlockPos dstMin = new BlockPos(ox, oy, oz);
        if (!isPosLoaded(level, srcMin) || !isPosLoaded(level, srcMax)
                || !isPosLoaded(level, dstMin)
                || !level.hasChunksAt(srcMin, srcMax)) {
            return -1;
        }
        if (!masked && !level.hasChunksAt(ox, oz, ox + spanX - 1, oz + spanZ - 1)) {
            return -1;
        }

        BlockPos.MutableBlockPos sPos = new BlockPos.MutableBlockPos();
        BlockPos.MutableBlockPos dPos = new BlockPos.MutableBlockPos();
        int matched = 0;
        for (int z = 0; z < spanZ; z++) {
            for (int y = 0; y < spanY; y++) {
                for (int x = 0; x < spanX; x++) {
                    sPos.set(minX + x, minY + y, minZ + z);
                    dPos.set(ox + x, oy + y, oz + z);
                    BlockState sState = level.getBlockState(sPos);
                    if (masked && sState.isAir()) continue;
                    if (masked && !level.hasChunkAt(dPos)) return -1;
                    BlockState dState = level.getBlockState(dPos);
                    if (!sState.equals(dState)) return 0;
                    BlockEntity sBe = level.getBlockEntity(sPos);
                    BlockEntity dBe = level.getBlockEntity(dPos);
                    if (sBe != null || dBe != null) {
                        if (sBe == null || dBe == null) return 0;
                        CompoundTag sTag = sBe.saveCustomOnly(level.registryAccess());
                        CompoundTag dTag = dBe.saveCustomOnly(level.registryAccess());
                        if (!sTag.equals(dTag)) return 0;
                    }
                    matched++;
                }
            }
        }
        return matched;
    }

    public static int blockDataExists(ServerLevel level, double x, double y, double z, Object pathObj) {
        BlockPos pos = BlockPos.containing(x, y, z);
        if (!isPosLoaded(level, pos)) return -1;
        BlockEntity be = level.getBlockEntity(pos);
        if (be == null) return -1;
        CompoundTag tag = be.saveWithFullMetadata(level.registryAccess());
        CompiledPath path = (CompiledPath) pathObj;
        return (path == null || path.isEmpty()) ? 1 : NbtRuntimeOps.countMcTagPath(tag, path);
    }

    public static double dimensionCoordScale(ServerLevel level, String fromDim, String toDim) {
        if (fromDim == null || toDim == null || fromDim.equals(toDim) || level == null) {
            return 1.0;
        }
        ServerLevel fromLevel = resolveLevelForDim(level, fromDim);
        ServerLevel toLevel = resolveLevelForDim(level, toDim);
        if (fromLevel == null || toLevel == null || fromLevel == toLevel) {
            return 1.0;
        }
        return DimensionType.getTeleportationScale(fromLevel.dimensionType(), toLevel.dimensionType());
    }

    public static void worldRandom(
            JitExecState state, ServerLevel level, Entity exec,
            int min, int max, boolean hasMin, boolean hasMax, String seqId, boolean isRoll
    ) {
        int lo = hasMin ? min : Integer.MIN_VALUE;
        int hi = hasMax ? max : Integer.MAX_VALUE;
        long span = (long) hi - (long) lo;
        if (span <= 0L || span >= 2147483647L) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        RandomSource rng;
        if (seqId != null && !seqId.isEmpty()) {
            Identifier id = parseIdentifierCached(seqId);
            if (id == null) {
                state.lastSuccess = false;
                state.lastResult = 0;
                return;
            }
            rng = level.getServer().getRandomSequence(id);
        } else {
            rng = level.getRandom();
        }
        int rolled = Mth.randomBetweenInclusive(rng, lo, hi);
        if (isRoll) {
            Component name = exec != null ? exec.getDisplayName() : Component.literal("Server");
            level.getServer().getPlayerList().broadcastSystemMessage(
                    Component.translatable("commands.random.roll", name, rolled, lo, hi), false);
        }
        state.lastSuccess = true;
        state.lastResult = rolled;
    }

    public static void worldTimeQuery(JitExecState state, ServerLevel level, int queryKind) {
        int val = switch (queryKind) {
            case 0 -> (int) (level.getOverworldClockTime() % 24000L);
            case 1 -> (int) (level.getGameTime() % 2147483647L);
            case 2 -> (int) ((level.getOverworldClockTime() / 24000L) % 2147483647L);
            default -> 0;
        };
        state.lastSuccess = true;
        state.lastResult = val;
    }
}
