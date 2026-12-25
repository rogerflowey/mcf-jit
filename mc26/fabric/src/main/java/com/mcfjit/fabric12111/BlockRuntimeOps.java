package com.mcfjit.fabric12111;

import com.mcfjit.ir.model.BlockMatcher;
import com.mcfjit.ir.model.CompiledPath;
import com.mcfjit.ir.model.DoubleRange;
import com.mcfjit.ir.model.ResourceId;
import com.mcfjit.jit.abi.JitExecState;
import net.minecraft.commands.CommandSourceStack;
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
import net.minecraft.world.level.Level;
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
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Predicate;

/**
 * Domain-partitioned {@link com.mcfjit.jit.abi.BridgeDomain#BLOCK} runtime bridge for MC 26.x (ADR-4 &amp; ADR-7).
 * <p>
 * Owns block/chunk/biome/heightmap queries, 16&sup3; {@link LevelChunkSection} caching, dimension coordinate
 * scaling, world random &amp; time queries — all backed by server-scoped {@link ServerRuntimeCaches}.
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

    private static final int MAX_CUSTOM_DIM_CACHE = 256;
    private static final ConcurrentHashMap<ResourceKey<Level>, String> CUSTOM_DIM_IDS = new ConcurrentHashMap<>();

    private record TagPropBinding(
            Block block,
            Property<?>[] props,
            Object[] values,
            boolean impossible
    ) {}

    static final class ResolvedBlockMatcher {
        final Block block;
        final TagKey<Block> tag;
        final Property<?>[] preParsedProps;
        final Object[] preParsedValues;
        final boolean impossibleProps;
        final String[] tagPropNames;
        final String[] tagPropValues;
        volatile TagPropBinding lastTagBinding;

        ResolvedBlockMatcher(Block block, TagKey<Block> tag, Map<String, String> stateProps) {
            this.block = block;
            this.tag = tag;
            if (stateProps == null || stateProps.isEmpty()) {
                this.preParsedProps = null;
                this.preParsedValues = null;
                this.impossibleProps = false;
                this.tagPropNames = null;
                this.tagPropValues = null;
            } else if (tag == null && block != null) {
                int n = stateProps.size();
                Property<?>[] props = new Property<?>[n];
                Object[] vals = new Object[n];
                boolean impossible = false;
                int i = 0;
                var stateDef = block.getStateDefinition();
                for (Map.Entry<String, String> e : stateProps.entrySet()) {
                    Property<?> prop = stateDef.getProperty(e.getKey());
                    if (prop == null) {
                        impossible = true;
                        break;
                    }
                    Optional<?> parsed = prop.getValue(e.getValue());
                    if (parsed.isEmpty()) {
                        impossible = true;
                        break;
                    }
                    props[i] = prop;
                    vals[i] = parsed.get();
                    i++;
                }
                this.preParsedProps = impossible ? null : props;
                this.preParsedValues = impossible ? null : vals;
                this.impossibleProps = impossible;
                this.tagPropNames = null;
                this.tagPropValues = null;
            } else if (tag != null) {
                int n = stateProps.size();
                String[] names = new String[n];
                String[] vals = new String[n];
                int i = 0;
                for (Map.Entry<String, String> e : stateProps.entrySet()) {
                    names[i] = e.getKey();
                    vals[i] = e.getValue();
                    i++;
                }
                this.preParsedProps = null;
                this.preParsedValues = null;
                this.impossibleProps = false;
                this.tagPropNames = names;
                this.tagPropValues = vals;
            } else {
                this.preParsedProps = null;
                this.preParsedValues = null;
                this.impossibleProps = true;
                this.tagPropNames = null;
                this.tagPropValues = null;
            }
        }
    }

    private BlockRuntimeOps() {}

    static void clearThreadLocals() {
        TL_MUTABLE_POS.remove();
    }

    /**
     * Link-time {@link com.mcfjit.ir.model.ConstPool} mapper pre-resolving {@link BlockMatcher}
     * descriptors into {@link ResolvedBlockMatcher} instances with pre-parsed {@link Property}
     * value arrays (zero per-check map lookup, zero string parsing, zero {@link Optional}).
     */
    static Object linkConstPoolEntry(ServerRuntimeCaches caches, Object entry) {
        if (entry instanceof BlockMatcher bm) {
            return resolveBlockMatcher(caches, bm);
        }
        return entry;
    }

    static Identifier toIdentifier(ResourceId id) {
        return Identifier.fromNamespaceAndPath(id.namespace(), id.path());
    }

    /**
     * Zero-allocation canonical dimension ID lookup for {@link Level}.
     * Uses fast reference-identity checks for vanilla dimensions and a bounded cache for custom dimensions.
     */
    public static String dimensionId(Level level) {
        if (level == null) {
            return "minecraft:overworld";
        }
        return dimensionId(level.dimension());
    }

    /**
     * Zero-allocation canonical dimension ID lookup for {@link ResourceKey}.
     */
    public static String dimensionId(ResourceKey<Level> key) {
        if (key == null || key == Level.OVERWORLD) return "minecraft:overworld";
        if (key == Level.NETHER) return "minecraft:the_nether";
        if (key == Level.END) return "minecraft:the_end";
        String cached = CUSTOM_DIM_IDS.get(key);
        if (cached != null) return cached;
        String computed = key.identifier().toString();
        if (CUSTOM_DIM_IDS.size() < MAX_CUSTOM_DIM_CACHE) {
            String prev = CUSTOM_DIM_IDS.putIfAbsent(key, computed);
            return prev != null ? prev : computed;
        }
        return computed;
    }

    public static ServerLevel resolveLevel(ServerLevel currentLevel, String dimStr) {
        if (currentLevel == null || dimStr == null || dimStr.isEmpty()) return null;
        ResourceKey<Level> key;
        switch (dimStr) {
            case "minecraft:overworld", "overworld" -> key = Level.OVERWORLD;
            case "minecraft:the_nether", "the_nether" -> key = Level.NETHER;
            case "minecraft:the_end", "the_end" -> key = Level.END;
            default -> {
                Identifier dimId = ServerRuntimeCaches.forLevel(currentLevel).parseMcIdCached(dimStr);
                if (dimId == null) return null;
                key = ResourceKey.create(Registries.DIMENSION, dimId);
            }
        }
        if (key == currentLevel.dimension() || key.equals(currentLevel.dimension())) {
            return currentLevel;
        }
        MinecraftServer server = currentLevel.getServer();
        if (server == null) return null;
        return server.getLevel(key);
    }

    public static boolean levelMatchesDim(ServerLevel level, String expectedDim) {
        if (level == null || expectedDim == null) return false;
        return expectedDim.equals(dimensionId(level));
    }

    @SuppressWarnings("unchecked")
    public static ServerLevel resolveLevelDyn(ServerLevel currentLevel, Object dimObj) {
        if (currentLevel == null || dimObj == null) {
            return null;
        }
        if (dimObj instanceof ResourceKey<?> rk) {
            if (rk == currentLevel.dimension() || rk.equals(currentLevel.dimension())) {
                return currentLevel;
            }
            MinecraftServer server = currentLevel.getServer();
            return server != null ? server.getLevel((ResourceKey<Level>) rk) : null;
        }
        String dimStr = (dimObj instanceof ResourceId rid) ? rid.toString() : String.valueOf(dimObj);
        return resolveLevel(currentLevel, dimStr);
    }

    public static boolean levelMatchesDimDyn(ServerLevel level, Object expectedDimObj) {
        if (level == null || expectedDimObj == null) {
            return false;
        }
        if (expectedDimObj instanceof ResourceKey<?> rk) {
            return rk == level.dimension() || rk.equals(level.dimension());
        }
        String dimStr = (expectedDimObj instanceof ResourceId rid) ? rid.toString() : String.valueOf(expectedDimObj);
        return levelMatchesDim(level, dimStr);
    }

    static boolean isPosLoaded(ServerLevel level, BlockPos pos) {
        return level.isInWorldBounds(pos) && level.hasChunkAt(pos);
    }

    private static final AtomicLong CHUNK_UNLOAD_EPOCH = new AtomicLong(0);

    static void onChunkUnload() {
        CHUNK_UNLOAD_EPOCH.incrementAndGet();
    }

    static long chunkUnloadEpoch() {
        return CHUNK_UNLOAD_EPOCH.get();
    }

    /**
     * Intra-{@link LevelChunkSection} 16&sup3; block state cache in {@link JitExecState} (flat
     * fields, zero wrapper allocation). Preserves exact Vanilla {@code Level.isLoaded}
     * horizontal/vertical bounds, mid-tick chunk unload invalidation (P1-39), and exact air
     * subtypes ({@code cave_air}/{@code void_air}). Returns {@code null} when out of bounds or
     * chunk is unloaded.
     */
    static BlockState getBlockStateCached(JitExecState state, ServerLevel level, int bx, int by, int bz) {
        if (bx < -30000000 || bx >= 30000000 || bz < -30000000 || bz >= 30000000 || level.isOutsideBuildHeight(by)) {
            return null;
        }
        int secX = bx >> 4;
        int secY = by >> 4;
        int secZ = bz >> 4;
        long unloadEpoch = CHUNK_UNLOAD_EPOCH.get();
        if (state != null && state.cachedChunkLevel == level
                && state.cachedSecX == secX && state.cachedSecY == secY && state.cachedSecZ == secZ
                && state.cachedBlockChunk instanceof LevelChunk cachedChunk
                && state.cachedBlockChunkSection instanceof LevelChunkSection cachedSec) {
            if (state.cachedBlockUnloadEpoch == unloadEpoch
                    && cachedChunk.getFullStatus() != FullChunkStatus.INACCESSIBLE) {
                return cachedSec.getBlockState(bx & 15, by & 15, bz & 15);
            }
            state.invalidateBlockCache();
        }
        var chunkSource = level.getChunkSource();
        if (chunkSource == null) return null;
        LevelChunk chunk = chunkSource.getChunkNow(secX, secZ);
        if (chunk == null || chunk.getFullStatus() == FullChunkStatus.INACCESSIBLE) return null;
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
            state.cachedBlockChunk = chunk;
            state.cachedBlockChunkSection = sec;
            state.cachedBlockUnloadEpoch = unloadEpoch;
        }
        return sec.getBlockState(bx & 15, by & 15, bz & 15);
    }

    static ResolvedBlockMatcher resolveBlockMatcher(ServerRuntimeCaches caches, BlockMatcher bm) {
        return buildResolvedBlockMatcher(caches, bm);
    }

    private static ResolvedBlockMatcher buildResolvedBlockMatcher(ServerRuntimeCaches caches, BlockMatcher m) {
        Identifier id = caches.toMcId(m.blockId());
        if (m.isTag()) {
            return new ResolvedBlockMatcher(null, TagKey.create(Registries.BLOCK, id), m.stateProps());
        }
        Block b = BuiltInRegistries.BLOCK.getOptional(id).orElse(null);
        return new ResolvedBlockMatcher(b, null, m.stateProps());
    }

    private static ResolvedBlockMatcher resolveDynamicBlockMatcher(ServerRuntimeCaches caches, String raw) {
        ResolvedBlockMatcher cached = caches.dynamicBlockMatchers.get(raw);
        if (cached != null) return cached;
        return caches.dynamicBlockMatchers.computeIfAbsent(raw, s -> {
            try {
                return buildResolvedBlockMatcher(caches, BlockMatcher.parse(s.trim()));
            } catch (Exception e) {
                return new ResolvedBlockMatcher(null, null, Map.of());
            }
        });
    }

    static boolean matchesResolvedBlock(BlockState blockState, ResolvedBlockMatcher rbm) {
        if (rbm.tag != null) {
            if (!blockState.is(rbm.tag)) return false;
            String[] names = rbm.tagPropNames;
            if (names != null) {
                Block blk = blockState.getBlock();
                TagPropBinding binding = rbm.lastTagBinding;
                if (binding == null || binding.block != blk) {
                    binding = bindTagProperties(blk, names, rbm.tagPropValues);
                    rbm.lastTagBinding = binding;
                }
                if (binding.impossible) return false;
                Property<?>[] props = binding.props;
                Object[] expected = binding.values;
                for (int i = 0; i < props.length; i++) {
                    Object actual = blockState.getValue(props[i]);
                    if (actual != expected[i] && !expected[i].equals(actual)) {
                        return false;
                    }
                }
            }
            return true;
        }
        if (rbm.block == null || !blockState.is(rbm.block)) return false;
        if (rbm.impossibleProps) return false;
        Property<?>[] props = rbm.preParsedProps;
        if (props != null) {
            Object[] expected = rbm.preParsedValues;
            for (int i = 0; i < props.length; i++) {
                Object actual = blockState.getValue(props[i]);
                if (actual != expected[i] && !expected[i].equals(actual)) {
                    return false;
                }
            }
        }
        return true;
    }

    private static TagPropBinding bindTagProperties(Block block, String[] names, String[] valStrs) {
        var stateDef = block.getStateDefinition();
        int n = names.length;
        Property<?>[] props = new Property<?>[n];
        Object[] vals = new Object[n];
        for (int i = 0; i < n; i++) {
            Property<?> prop = stateDef.getProperty(names[i]);
            if (prop == null) {
                return new TagPropBinding(block, null, null, true);
            }
            Optional<?> parsed = prop.getValue(valStrs[i]);
            if (parsed.isEmpty()) {
                return new TagPropBinding(block, null, null, true);
            }
            props[i] = prop;
            vals[i] = parsed.get();
        }
        return new TagPropBinding(block, props, vals, false);
    }

    // ---- BridgeDomain.BLOCK Public Static ABI Methods ----

    public static boolean checkBlock(JitExecState state, ServerLevel level, double x, double y, double z, Object blockMatcherObj) {
        BlockState bs = getBlockStateCached(state, level, Mth.floor(x), Mth.floor(y), Mth.floor(z));
        if (bs == null) return false;
        ResolvedBlockMatcher rbm = (blockMatcherObj instanceof ResolvedBlockMatcher linked)
                ? linked
                : resolveBlockMatcher(ServerRuntimeCaches.forState(state, level), (BlockMatcher) blockMatcherObj);
        return matchesResolvedBlock(bs, rbm);
    }

    public static boolean checkBlockDynamic(JitExecState state, ServerLevel level, double x, double y, double z, String rawMatcher) {
        if (rawMatcher == null || rawMatcher.isEmpty()) return false;
        BlockState bs = getBlockStateCached(state, level, Mth.floor(x), Mth.floor(y), Mth.floor(z));
        if (bs == null) return false;
        ServerRuntimeCaches caches = ServerRuntimeCaches.forState(state, level);
        return matchesResolvedBlock(bs, resolveDynamicBlockMatcher(caches, rawMatcher));
    }

    public static int checkBlockItemsSlot(
            ServerLevel level,
            double bx, double by, double bz,
            Object slotObj
    ) {
        if (slotObj instanceof EntityRuntimeOps.LinkedItemCheckSlot slot) {
            int[] slotIds = slot.slotIds;
            if (slotIds == null) return -1;
            Predicate<ItemStack> pred = slot.resolvePredicate(level);
            if (pred == null) return -1;

            BlockPos.MutableBlockPos pos = TL_MUTABLE_POS.get();
            pos.set(Mth.floor(bx), Mth.floor(by), Mth.floor(bz));
            if (!isPosLoaded(level, pos)) return -1;
            BlockEntity be = level.getBlockEntity(pos);
            if (!(be instanceof Container container)) return -1;

            int containerSize = container.getContainerSize();
            int single = slot.singleSlotId;
            if (single >= 0) {
                if (single < containerSize) {
                    ItemStack stack = container.getItem(single);
                    if (!stack.isEmpty() && pred.test(stack)) {
                        return stack.getCount();
                    }
                }
                return 0;
            }
            int total = 0;
            for (int i = 0; i < slotIds.length; i++) {
                int idx = slotIds[i];
                if (idx >= 0 && idx < containerSize) {
                    ItemStack stack = container.getItem(idx);
                    if (!stack.isEmpty() && pred.test(stack)) {
                        total += stack.getCount();
                    }
                }
            }
            return total;
        }
        if (slotObj instanceof com.mcfjit.ir.model.ItemCheckSpec spec) {
            return checkBlockItems(level, bx, by, bz, spec.slotSpec(), spec.itemPred());
        }
        return -1;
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

        BlockPos.MutableBlockPos pos = TL_MUTABLE_POS.get();
        pos.set(Mth.floor(bx), Mth.floor(by), Mth.floor(bz));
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
        if (level == null) return false;
        int cx = SectionPos.blockToSectionCoord(Mth.floor(x));
        int cz = SectionPos.blockToSectionCoord(Mth.floor(z));
        LevelChunk chunk = level.getChunkSource().getChunkNow(cx, cz);
        return chunk != null
                && chunk.getFullStatus() == FullChunkStatus.ENTITY_TICKING
                && level.areEntitiesLoaded(ChunkPos.pack(cx, cz));
    }

    public static boolean isPosLoaded(ServerLevel level, double x, double y, double z) {
        if (level == null) return false;
        BlockPos.MutableBlockPos pos = TL_MUTABLE_POS.get();
        pos.set(Mth.floor(x), Mth.floor(y), Mth.floor(z));
        return isPosLoaded(level, pos);
    }

    public static int matchesBlockPredicate(
            JitExecState state, ServerLevel level, double x, double y, double z, Object predObj
    ) {
        if (level == null || !(predObj instanceof BlockPredicateArgument.Result pred)) return -1;
        if (level.getChunkSource() != null) {
            ServerRuntimeCaches caches = ServerRuntimeCaches.forState(state, level);
            Optional<ResolvedBlockMatcher> opt = caches.blockPredicateMatchers.get(pred);
            if (opt == null) {
                BlockMatcher bm = Mc26ArgUnpacker.unpackBlockPredicateResult(pred);
                opt = (bm != null) ? Optional.of(resolveBlockMatcher(caches, bm)) : Optional.empty();
                caches.blockPredicateMatchers.put(pred, opt);
            }
            if (opt.isPresent()) {
                BlockState bs = getBlockStateCached(state, level, Mth.floor(x), Mth.floor(y), Mth.floor(z));
                if (bs == null) return -1;
                return matchesResolvedBlock(bs, opt.get()) ? 1 : 0;
            }
        }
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
        Stopwatch sw = server.getStopwatches().get(ServerRuntimeCaches.forLevel(level).toMcId(id));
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
        BlockPos.MutableBlockPos pos = TL_MUTABLE_POS.get();
        pos.set(Mth.floor(x), Mth.floor(y), Mth.floor(z));
        if (!level.isLoaded(pos)) return false;
        String spec = String.valueOf(biomeObj);
        Holder<Biome> holder = level.getBiome(pos);
        ServerRuntimeCaches caches = ServerRuntimeCaches.forLevel(level);
        if (spec.startsWith("#")) {
            Optional<TagKey<Biome>> tagOpt = caches.biomeTags.get(spec);
            if (tagOpt == null) {
                tagOpt = caches.biomeTags.computeIfAbsent(spec, s -> {
                    Identifier id = caches.parseMcIdCached(s.substring(1));
                    return id == null ? Optional.empty() : Optional.of(TagKey.create(Registries.BIOME, id));
                });
            }
            return tagOpt != null && tagOpt.isPresent() && holder.is(tagOpt.get());
        }
        Optional<ResourceKey<Biome>> keyOpt = caches.biomeKeys.get(spec);
        if (keyOpt == null) {
            keyOpt = caches.biomeKeys.computeIfAbsent(spec, s -> {
                Identifier id = caches.parseMcIdCached(s);
                return id == null ? Optional.empty() : Optional.of(ResourceKey.create(Registries.BIOME, id));
            });
        }
        return keyOpt != null && keyOpt.isPresent() && holder.is(keyOpt.get());
    }

    /**
     * Vanilla {@code ExecuteCommand.checkRegions} parity (P1-35):
     * <ul>
     *   <li>{@code >= 0}: matched block count ({@code 0} = all-{@code minecraft:air} {@code masked} match)</li>
     *   <li>{@code -1}: mismatch (block states, block entity presence/components/custom NBT differ)</li>
     *   <li>{@code -2}: error (unloaded chunk or volume {@code > 32768})</li>
     * </ul>
     */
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
        // Vanilla ExecuteCommand.checkRegions uses a hardcoded 32768 limit (NOT MAX_BLOCK_MODIFICATIONS)!
        if (vol > 32768L) return -2;

        BlockPos srcMin = new BlockPos(minX, minY, minZ);
        BlockPos srcMax = new BlockPos(maxX, maxY, maxZ);
        BlockPos dstMin = new BlockPos(ox, oy, oz);
        BlockPos dstMax = new BlockPos(ox + spanX - 1, oy + spanY - 1, oz + spanZ - 1);
        if (!isPosLoaded(level, srcMin) || !isPosLoaded(level, srcMax)
                || !isPosLoaded(level, dstMin) || !isPosLoaded(level, dstMax)
                || !level.hasChunksAt(srcMin, srcMax)
                || !level.hasChunksAt(dstMin, dstMax)) {
            return -2;
        }

        var chunkSource = level.getChunkSource();
        //? if <26.4 {
        //boolean useSections = chunkSource != null && !level.isDebug();
        //? } else {
        boolean useSections = chunkSource != null;
        //? }
        BlockPos.MutableBlockPos sPos = new BlockPos.MutableBlockPos();
        BlockPos.MutableBlockPos dPos = new BlockPos.MutableBlockPos();
        int matched = 0;
        for (int z0 = 0; z0 < spanZ; ) {
            int scz = (minZ + z0) >> 4;
            int dcz = (oz + z0) >> 4;
            int zEnd = Math.min(spanZ, Math.min(((scz + 1) << 4) - minZ, ((dcz + 1) << 4) - oz));
            for (int x0 = 0; x0 < spanX; ) {
                int scx = (minX + x0) >> 4;
                int dcx = (ox + x0) >> 4;
                int xEnd = Math.min(spanX, Math.min(((scx + 1) << 4) - minX, ((dcx + 1) << 4) - ox));
                LevelChunk sChunk = useSections ? chunkSource.getChunkNow(scx, scz) : null;
                LevelChunk dChunk = null;
                boolean dChunkLoaded = false;
                LevelChunkSection sSec = null, dSec = null;
                int sSecY = Integer.MIN_VALUE, dSecY = Integer.MIN_VALUE;
                for (int y = 0; y < spanY; y++) {
                    int sy = minY + y;
                    int dyCoord = oy + y;
                    int ssy = sy >> 4;
                    if (sChunk != null && ssy != sSecY) {
                        int secIdx = sChunk.getSectionIndex(sy);
                        LevelChunkSection[] sections = sChunk.getSections();
                        sSec = (secIdx >= 0 && secIdx < sections.length) ? sections[secIdx] : null;
                        sSecY = ssy;
                    }
                    int dsy = dyCoord >> 4;
                    if (dChunk != null && dsy != dSecY) {
                        int secIdx = dChunk.getSectionIndex(dyCoord);
                        LevelChunkSection[] sections = dChunk.getSections();
                        dSec = (secIdx >= 0 && secIdx < sections.length) ? sections[secIdx] : null;
                        dSecY = dsy;
                    }
                    for (int z = z0; z < zEnd; z++) {
                        int sz = minZ + z;
                        int dzCoord = oz + z;
                        for (int x = x0; x < xEnd; x++) {
                            int sx = minX + x;
                            int dxCoord = ox + x;
                            BlockState sState;
                            if (sSec != null) {
                                // Never shortcut via hasOnlyAir() — cave_air/void_air are NOT Blocks.AIR!
                                sState = sSec.getBlockState(sx & 15, sy & 15, sz & 15);
                            } else {
                                sPos.set(sx, sy, sz);
                                sState = level.getBlockState(sPos);
                            }
                            // Vanilla ExecuteCommand.checkRegions checks exact Blocks.AIR (NOT isAir()!)
                            if (masked && sState.is(Blocks.AIR)) continue;
                            BlockState dState;
                            if (useSections) {
                                if (!dChunkLoaded) {
                                    dChunk = (dcx == scx && dcz == scz) ? sChunk : chunkSource.getChunkNow(dcx, dcz);
                                    dChunkLoaded = true;
                                    if (dChunk != null) {
                                        int secIdx = dChunk.getSectionIndex(dyCoord);
                                        LevelChunkSection[] sections = dChunk.getSections();
                                        dSec = (secIdx >= 0 && secIdx < sections.length) ? sections[secIdx] : null;
                                        dSecY = dsy;
                                    }
                                }
                                if (dSec != null) {
                                    dState = dSec.getBlockState(dxCoord & 15, dyCoord & 15, dzCoord & 15);
                                } else {
                                    dPos.set(dxCoord, dyCoord, dzCoord);
                                    dState = level.getBlockState(dPos);
                                }
                            } else {
                                dPos.set(dxCoord, dyCoord, dzCoord);
                                dState = level.getBlockState(dPos);
                            }
                            if (!sState.equals(dState)) return -1;
                            if (sState.hasBlockEntity()) {
                                sPos.set(sx, sy, sz);
                                dPos.set(dxCoord, dyCoord, dzCoord);
                                BlockEntity sBe = level.getBlockEntity(sPos);
                                BlockEntity dBe = level.getBlockEntity(dPos);
                                if (sBe != null || dBe != null) {
                                    if (sBe == null || dBe == null) return -1;
                                    if (!Objects.equals(sBe.components(), dBe.components())) return -1;
                                    CompoundTag sTag = sBe.saveCustomOnly(level.registryAccess());
                                    CompoundTag dTag = dBe.saveCustomOnly(level.registryAccess());
                                    if (!Objects.equals(sTag, dTag)) return -1;
                                }
                            }
                            matched++;
                        }
                    }
                }
                x0 = xEnd;
            }
            z0 = zEnd;
        }
        return matched;
    }

    public static int blockDataExists(ServerLevel level, double x, double y, double z, Object pathObj) {
        BlockPos.MutableBlockPos pos = TL_MUTABLE_POS.get();
        pos.set(Mth.floor(x), Mth.floor(y), Mth.floor(z));
        if (!isPosLoaded(level, pos)) return -1;
        BlockEntity be = level.getBlockEntity(pos);
        if (be == null) return -1;
        CompiledPath path = (CompiledPath) pathObj;
        if (path == null || path.isEmpty()) return 1;
        Integer fast = NbtRuntimeOps.tryFastBlockDataExists(be, path);
        if (fast != null) return fast;
        java.util.Set<String> keys = path.hasDynamicSegments() ? null : NbtRuntimeOps.extractTopLevelKeysForMatch(path);
        CompoundTag tag = com.mcfjit.turbo.nbt.EntityNbtFilterBridge.saveBlockEntityFilteredKeys(
                be, level.registryAccess(), keys);
        return NbtRuntimeOps.countMcTagPath(level, tag, path);
    }

    public static double dimensionCoordScale(ServerLevel fromLevel, ServerLevel toLevel) {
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
            Identifier id = ServerRuntimeCaches.forState(state, level).parseMcIdCached(seqId);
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
            Component name = exec != null
                    ? exec.getDisplayName()
                    : (state != null && state.baseSource instanceof CommandSourceStack css
                            ? css.getDisplayName()
                            : Component.literal("Server"));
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
