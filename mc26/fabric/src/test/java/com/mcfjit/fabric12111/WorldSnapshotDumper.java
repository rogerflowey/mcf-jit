package com.mcfjit.fabric12111;

import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.*;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.ServerScoreboard;
import net.minecraft.server.bossevents.CustomBossEvent;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.border.WorldBorder;
import net.minecraft.world.scores.Objective;
import net.minecraft.world.scores.PlayerScoreEntry;
import net.minecraft.world.scores.PlayerTeam;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;

/**
 * Canonical, deterministic full-world state snapshot dumper for arbitrary datapack parity
 * verification and tick-buffered dual-server lockstep diffing (MC 26.1.2–26.4.1).
 */
final class WorldSnapshotDumper {

    private static final Set<String> EPHEMERAL_ENTITY_NBT_KEYS = Set.of(
            "UUID", "UUIDLeast", "UUIDMost"
    );

    private WorldSnapshotDumper() {
    }

    static Map<String, String> capture(MinecraftServer server) {
        int blockRadius = Integer.getInteger("mcfjit.verify.blockRadius", 16);
        return capture(server, blockRadius);
    }

    static Map<String, String> capture(MinecraftServer server, int blockRadius) {
        Map<String, String> snap = new TreeMap<>();
        ServerScoreboard sb = server.getScoreboard();

        Map<String, String> rawScoreSigByHolder = new HashMap<>();
        List<Objective> sortedObjectives = new ArrayList<>(sb.getObjectives());
        sortedObjectives.sort(Comparator.comparing(Objective::getName));
        for (Objective obj : sortedObjectives) {
            snap.put("obj:" + obj.getName(), obj.getCriteria().getName() + "|" + obj.getRenderType().getSerializedName());
            for (PlayerScoreEntry entry : sb.listPlayerScores(obj)) {
                rawScoreSigByHolder.merge(
                        entry.owner(),
                        obj.getName() + "=" + entry.value(),
                        (a, b) -> a + ";" + b
                );
            }
        }

        Map<String, String> uuidToCanonical = new HashMap<>();
        List<ServerLevel> levels = new ArrayList<>();
        for (ServerLevel lvl : server.getAllLevels()) {
            levels.add(lvl);
        }
        levels.sort(Comparator.comparing(l -> l.dimension().identifier().toString()));

        for (ServerLevel lvl : levels) {
            String dim = lvl.dimension().identifier().toString();
            List<EntityRecord> records = new ArrayList<>();
            for (Entity e : lvl.getAllEntities()) {
                if (e instanceof ServerPlayer || e.isRemoved()) continue;
                String typeId = BuiltInRegistries.ENTITY_TYPE.getKey(e.getType()).toString();
                List<String> tags = new ArrayList<>(e.entityTags());
                Collections.sort(tags);
                String team = e.getTeam() != null ? e.getTeam().getName() : "";
                String customName = e.hasCustomName() && e.getCustomName() != null
                        ? e.getCustomName().getString() : "";
                CompoundTag nbt = saveEntityNbt(lvl, e);
                String canonicalNbt = canonicalizeCompound(nbt, true);
                String desc = String.format(Locale.ROOT,
                        "type=%s|pos=(%.5f,%.5f,%.5f)|rot=(%.3f,%.3f)|tags=%s|team=%s|name=%s|nbt=%s",
                        typeId, e.getX(), e.getY(), e.getZ(), e.getYRot(), e.getXRot(),
                        tags, team, customName, canonicalNbt);
                String scoreSig = rawScoreSigByHolder.getOrDefault(e.getStringUUID(), "");
                records.add(new EntityRecord(e.getStringUUID(), typeId, desc, scoreSig));
            }
            records.sort(Comparator.comparing((EntityRecord r) -> r.desc).thenComparing(r -> r.scoreSig));
            snap.put("ent_count:" + dim, Integer.toString(records.size()));
            for (int i = 0; i < records.size(); i++) {
                EntityRecord r = records.get(i);
                String canonId = "@ent:" + dim + "#" + i + ":" + r.typeId;
                uuidToCanonical.put(r.uuid, canonId);
                snap.put("ent:" + dim + "#" + i, r.desc);
            }
        }

        List<ServerPlayer> players = new ArrayList<>(server.getPlayerList().getPlayers());
        players.sort(Comparator.comparing(ServerPlayer::getScoreboardName));
        snap.put("player_count", Integer.toString(players.size()));
        for (ServerPlayer p : players) {
            String pName = p.getScoreboardName();
            String dim = p.level().dimension().identifier().toString();
            int selSlot = p.getInventory().getSelectedSlot();
            StringBuilder inv = new StringBuilder();
            for (int s = 0; s < p.getInventory().getContainerSize(); s++) {
                ItemStack st = p.getInventory().getItem(s);
                if (!st.isEmpty()) {
                    if (!inv.isEmpty()) inv.append(',');
                    inv.append(s).append(':')
                            .append(BuiltInRegistries.ITEM.getKey(st.getItem()))
                            .append('x').append(st.getCount());
                }
            }
            List<String> effs = new ArrayList<>();
            for (MobEffectInstance inst : p.getActiveEffects()) {
                effs.add(inst.getDescriptionId() + ":" + inst.getAmplifier() + ":" + inst.getDuration());
            }
            Collections.sort(effs);
            List<String> tags = new ArrayList<>(p.entityTags());
            Collections.sort(tags);
            String team = p.getTeam() != null ? p.getTeam().getName() : "";
            snap.put("player:" + pName, String.format(Locale.ROOT,
                    "dim=%s|pos=(%.5f,%.5f,%.5f)|rot=(%.3f,%.3f)|hp=%.2f|food=%d|xp=%d/%d|sneak=%s|sprint=%s|slot=%d|tags=%s|team=%s|eff=%s|inv=[%s]",
                    dim, p.getX(), p.getY(), p.getZ(), p.getYRot(), p.getXRot(),
                    p.getHealth(), p.getFoodData().getFoodLevel(), p.experienceLevel, p.totalExperience,
                    p.isShiftKeyDown(), p.isSprinting(), selSlot, tags, team, effs, inv));
        }

        for (Objective obj : sortedObjectives) {
            for (PlayerScoreEntry entry : sb.listPlayerScores(obj)) {
                String holder = uuidToCanonical.getOrDefault(entry.owner(), entry.owner());
                snap.put("score:" + obj.getName() + ":" + holder, Integer.toString(entry.value()));
            }
        }

        List<PlayerTeam> teams = new ArrayList<>(sb.getPlayerTeams());
        teams.sort(Comparator.comparing(PlayerTeam::getName));
        for (PlayerTeam team : teams) {
            List<String> members = new ArrayList<>();
            for (String m : team.getPlayers()) {
                members.add(uuidToCanonical.getOrDefault(m, m));
            }
            Collections.sort(members);
            snap.put("team:" + team.getName(),
                    team.getColor() + "|ff=" + team.isAllowFriendlyFire()
                            + "|col=" + team.getCollisionRule().name()
                            + "|members=" + members);
        }

        List<Identifier> storageKeys = server.getCommandStorage().keys()
                .sorted(Comparator.comparing(Object::toString))
                .toList();
        for (Identifier id : storageKeys) {
            CompoundTag tag = server.getCommandStorage().get(id);
            snap.put("storage:" + id, canonicalizeCompound(tag, false));
        }

        List<CustomBossEvent> bossbars = new ArrayList<>(server.getCustomBossEvents().getEvents());
        bossbars.sort(Comparator.comparing(b -> b.customId().toString()));
        for (CustomBossEvent b : bossbars) {
            snap.put("bossbar:" + b.customId(),
                    b.value() + "/" + b.max() + "|vis=" + b.isVisible()
                            + "|col=" + b.getColor().getName()
                            + "|ov=" + b.getOverlay().getName()
                            + "|name=" + b.getName().getString());
        }

        List<String> timerIds = new ArrayList<>(
                server.getScheduledEvents().getEventsIds());
        Collections.sort(timerIds);
        snap.put("timers", timerIds.toString());

        if (blockRadius > 0) {
            ServerLevel ow = server.overworld();
            int minY = ow.getMinY();
            int[][] yBands = (minY < 50)
                    ? new int[][]{{minY, minY + 6}, {60, 68}}
                    : new int[][]{{minY, minY + 12}};
            BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
            for (int[] band : yBands) {
                for (int x = -blockRadius; x <= blockRadius; x++) {
                    for (int z = -blockRadius; z <= blockRadius; z++) {
                        if (!ow.hasChunk(x >> 4, z >> 4)) continue;
                        for (int y = band[0]; y <= band[1]; y++) {
                            pos.set(x, y, z);
                            BlockState bs = ow.getBlockState(pos);
                            if (bs.isAir()) continue;
                            String stateStr = bs.toString();
                            if (y == minY && stateStr.equals("Block{minecraft:bedrock}")) continue;
                            if ((y == minY + 1 || y == minY + 2) && stateStr.equals("Block{minecraft:dirt}")) continue;
                            if (y == minY + 3 && stateStr.startsWith("Block{minecraft:grass_block}")) continue;
                            String beStr = "";
                            if (bs.hasBlockEntity()) {
                                BlockEntity be = ow.getBlockEntity(pos);
                                if (be != null) {
                                    CompoundTag beTag = be.saveWithFullMetadata(ow.registryAccess());
                                    beStr = "|be=" + canonicalizeCompound(beTag, false);
                                }
                            }
                            snap.put("block:" + x + "," + y + "," + z, stateStr + beStr);
                        }
                    }
                }
            }
        }

        ServerLevel ow = server.overworld();
        WorldBorder wb = ow.getWorldBorder();
        snap.put("world:border", String.format(Locale.ROOT, "%.3f,%.3f,%.3f",
                wb.getCenterX(), wb.getCenterZ(), wb.getSize()));
        snap.put("world:weather", ow.isRaining() + "," + ow.isThundering());

        return snap;
    }

    static String digest(Map<String, String> snapshot) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            for (Map.Entry<String, String> e : snapshot.entrySet()) {
                md.update(e.getKey().getBytes(StandardCharsets.UTF_8));
                md.update((byte) '=');
                md.update(e.getValue().getBytes(StandardCharsets.UTF_8));
                md.update((byte) '\n');
            }
            byte[] b = md.digest();
            StringBuilder hex = new StringBuilder(16);
            for (int i = 0; i < 8; i++) {
                hex.append(String.format("%02x", b[i]));
            }
            return hex.toString();
        } catch (Exception e) {
            return "err";
        }
    }

    static CompoundTag saveEntityNbt(ServerLevel level, Entity e) {
        net.minecraft.world.level.storage.TagValueOutput out =
                net.minecraft.world.level.storage.TagValueOutput.createWithContext(
                        net.minecraft.util.ProblemReporter.DISCARDING, level.registryAccess());
        e.saveWithoutId(out);
        return out.buildResult();
    }

    static String canonicalizeCompound(CompoundTag tag, boolean stripEntityUuid) {
        if (tag == null) return "{}";
        List<String> keys = new ArrayList<>(tag.keySet());
        Collections.sort(keys);
        StringBuilder sb = new StringBuilder();
        sb.append('{');
        boolean first = true;
        for (String k : keys) {
            if (stripEntityUuid && EPHEMERAL_ENTITY_NBT_KEYS.contains(k)) continue;
            Tag v = tag.get(k);
            if (v == null) continue;
            if (!first) sb.append(',');
            first = false;
            sb.append(jsonQuote(k)).append(':').append(canonicalizeTag(v, stripEntityUuid));
        }
        sb.append('}');
        return sb.toString();
    }

    private static String canonicalizeTag(Tag t, boolean stripEntityUuid) {
        if (t instanceof CompoundTag ct) {
            return canonicalizeCompound(ct, stripEntityUuid);
        }
        if (t instanceof ListTag lt) {
            StringBuilder sb = new StringBuilder();
            sb.append('[');
            for (int i = 0; i < lt.size(); i++) {
                if (i > 0) sb.append(',');
                sb.append(canonicalizeTag(lt.get(i), stripEntityUuid));
            }
            sb.append(']');
            return sb.toString();
        }
        return t.toString();
    }

    static String toJsonDocument(Map<String, Object> meta, Map<String, String> snapshot) {
        StringBuilder sb = new StringBuilder(Math.max(4096, snapshot.size() * 96));
        sb.append("{\n");
        sb.append("  \"meta\": {\n");
        int mi = 0;
        for (Map.Entry<String, Object> e : meta.entrySet()) {
            if (mi++ > 0) sb.append(",\n");
            sb.append("    ").append(jsonQuote(e.getKey())).append(": ").append(jsonValue(e.getValue()));
        }
        sb.append("\n  },\n");
        sb.append("  \"digest\": ").append(jsonQuote(digest(snapshot))).append(",\n");
        sb.append("  \"keyCount\": ").append(snapshot.size()).append(",\n");
        sb.append("  \"state\": {\n");
        int si = 0;
        for (Map.Entry<String, String> e : snapshot.entrySet()) {
            if (si++ > 0) sb.append(",\n");
            sb.append("    ").append(jsonQuote(e.getKey())).append(": ").append(jsonQuote(e.getValue()));
        }
        sb.append("\n  }\n}\n");
        return sb.toString();
    }

    static String jsonValue(Object v) {
        if (v == null) return "null";
        if (v instanceof Boolean || v instanceof Number) return v.toString();
        if (v instanceof Collection<?> col) {
            StringBuilder sb = new StringBuilder("[");
            int i = 0;
            for (Object item : col) {
                if (i++ > 0) sb.append(", ");
                sb.append(jsonValue(item));
            }
            return sb.append(']').toString();
        }
        return jsonQuote(v.toString());
    }

    static String jsonQuote(String s) {
        if (s == null) return "null";
        StringBuilder sb = new StringBuilder(s.length() + 4);
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) sb.append(String.format("\\u%04x", (int) c));
                    else sb.append(c);
                }
            }
        }
        sb.append('"');
        return sb.toString();
    }

    private record EntityRecord(String uuid, String typeId, String desc, String scoreSig) {
    }
}
