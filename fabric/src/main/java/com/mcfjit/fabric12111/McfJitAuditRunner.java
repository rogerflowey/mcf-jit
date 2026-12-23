package com.mcfjit.fabric12111;

import com.mcfjit.ir.model.SelectorPlan;
import com.mcfjit.jit.abi.JitExecState;
import com.mcfjit.runtime.HolderBucketIndex;
import com.mcfjit.turbo.entity.ServerLevelEntityIndex;
import com.mojang.brigadier.StringReader;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.arguments.selector.EntitySelector;
import net.minecraft.commands.arguments.selector.EntitySelectorParser;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.ServerScoreboard;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.scores.Objective;
import net.minecraft.world.scores.PlayerScoreEntry;
import net.minecraft.world.scores.PlayerTeam;

import java.util.*;

/**
 * Live in-server MCF-JIT runtime invariant &amp; parity auditor executed by {@code /mcfjit audit}
 * and automated headless conformance suites.
 * <p>
 * Verifies:
 * <ol>
 *   <li>Zero compile failures and zero strict-verify ({@code -Dmcfjit.verify=true}) violations.</li>
 *   <li>Stage 3B Shadow Spill Frame stack cleanliness ({@code activeSpillState == null}).</li>
 *   <li>1-to-1 consistency of {@link HolderBucketIndex} reverse indexes for EVERY live
 *       {@link Objective} and {@link PlayerTeam} against {@link ServerScoreboard}.</li>
 *   <li>Entity {@link CachedScoreEntity} cached {@code PlayerTeam} and {@code TrackablePlayerScores}
 *       consistency across every live entity in every loaded {@link ServerLevel}.</li>
 *   <li>{@link SelectorRuntimeOps} compiled selector fast-path parity (element identity &amp; ordering)
 *       against Vanilla {@link EntitySelector#findEntities} across score/team/tag/type/sort queries.</li>
 * </ol>
 */
public final class McfJitAuditRunner {

    public record AuditReport(
            int objectivesAudited,
            int teamsAudited,
            int entitiesAudited,
            int selectorsAudited,
            long compileFailures,
            long verifyFailures,
            List<String> violations
    ) {
        public boolean isClean() {
            return violations.isEmpty();
        }

        public String format() {
            StringBuilder sb = new StringBuilder();
            sb.append(String.format(
                    Locale.ROOT,
                    "[mcf-jit audit] %s | objectives=%d | teams=%d | entities=%d | selectors=%d | compileFailures=%d | verifyFailures=%d | violations=%d",
                    isClean() ? "PASS" : "FAIL",
                    objectivesAudited, teamsAudited, entitiesAudited, selectorsAudited,
                    compileFailures, verifyFailures, violations.size()));
            int shown = Math.min(20, violations.size());
            for (int i = 0; i < shown; i++) {
                sb.append("\n  - ").append(violations.get(i));
            }
            if (violations.size() > shown) {
                sb.append("\n  ... and ").append(violations.size() - shown).append(" more");
            }
            return sb.toString();
        }
    }

    private McfJitAuditRunner() {}

    public static AuditReport run(MinecraftServer server, CommandSourceStack source) {
        List<String> violations = new ArrayList<>();
        ServerJitManager mgr = ServerJitManager.getOrCreate(server);

        long compileFailures = mgr.compileFailures();
        long verifyFailures = mgr.verifyFailureCount();
        if (verifyFailures > 0L) {
            violations.add("ServerJitManager recorded verifyFailures=" + verifyFailures);
        }
        if (compileFailures > 0L) {
            violations.add("ServerJitManager recorded compileFailures=" + compileFailures);
        }

        ServerScoreboard sb = server.getScoreboard();

        // 1. Shadow Spill Frame cleanliness at command/tick boundary
        if (sb instanceof ShadowSpillScoreboardAccess spillAcc) {
            JitExecState active = spillAcc.mcfjit$getActiveSpillState();
            if (active != null && active.spillDepth > 0) {
                violations.add("ShadowSpill leaked activeSpillState with spillDepth=" + active.spillDepth);
            }
        }

        // 2. HolderBucketIndex reverse-index audit vs ServerScoreboard
        int objectivesAudited = 0;
        int teamsAudited = 0;
        List<String> sampleObjectives = new ArrayList<>();
        List<String> sampleTeams = new ArrayList<>();

        if (sb instanceof TrackableScoreboard tsb) {
            for (Objective obj : sb.getObjectives()) {
                objectivesAudited++;
                if (sampleObjectives.size() < 4) sampleObjectives.add(obj.getName());
                HolderBucketIndex bucket = tsb.mcfjit$getObjectiveHolderIndex(obj);
                if (bucket == null) continue;

                Collection<PlayerScoreEntry> entries = sb.listPlayerScores(obj);
                int expectedUuidCount = 0;
                int expectedNonUuidCount = 0;
                for (PlayerScoreEntry entry : entries) {
                    String owner = entry.owner();
                    UUID u = HolderBucketIndex.tryParseUuid(owner);
                    if (u != null) {
                        expectedUuidCount++;
                        if (!bucket.containsEntityUuid(u)) {
                            violations.add("HolderBucketIndex[obj:" + obj.getName() + "] missing UUID holder " + owner);
                        }
                    } else {
                        expectedNonUuidCount++;
                        if (!bucket.containsNonUuid(owner)) {
                            violations.add("HolderBucketIndex[obj:" + obj.getName() + "] missing non-UUID holder " + owner);
                        }
                    }
                }
                if (bucket.entityUuidCount() != expectedUuidCount || bucket.nonUuidCount() != expectedNonUuidCount) {
                    violations.add("HolderBucketIndex[obj:" + obj.getName() + "] size mismatch: actual=(uuid="
                            + bucket.entityUuidCount() + ",nonUuid=" + bucket.nonUuidCount()
                            + ") expected=(uuid=" + expectedUuidCount + ",nonUuid=" + expectedNonUuidCount + ")");
                }
            }

            for (PlayerTeam team : sb.getPlayerTeams()) {
                teamsAudited++;
                if (sampleTeams.size() < 4) sampleTeams.add(team.getName());
                HolderBucketIndex bucket = tsb.mcfjit$getTeamMemberIndex(team);
                if (bucket == null) continue;

                Collection<String> members = team.getPlayers();
                int expectedUuidCount = 0;
                int expectedNonUuidCount = 0;
                for (String member : members) {
                    UUID u = HolderBucketIndex.tryParseUuid(member);
                    if (u != null) {
                        expectedUuidCount++;
                        if (!bucket.containsEntityUuid(u)) {
                            violations.add("HolderBucketIndex[team:" + team.getName() + "] missing UUID member " + member);
                        }
                    } else {
                        expectedNonUuidCount++;
                        if (!bucket.containsNonUuid(member)) {
                            violations.add("HolderBucketIndex[team:" + team.getName() + "] missing non-UUID member " + member);
                        }
                    }
                }
                if (bucket.entityUuidCount() != expectedUuidCount || bucket.nonUuidCount() != expectedNonUuidCount) {
                    violations.add("HolderBucketIndex[team:" + team.getName() + "] size mismatch: actual=(uuid="
                            + bucket.entityUuidCount() + ",nonUuid=" + bucket.nonUuidCount()
                            + ") expected=(uuid=" + expectedUuidCount + ",nonUuid=" + expectedNonUuidCount + ")");
                }
            }
        }

        // 3. Entity CachedScoreEntity cache parity across all loaded levels
        int entitiesAudited = 0;
        long liveTeamGen = (sb instanceof TrackableScoreboard tsb) ? tsb.mcfjit$getTeamGeneration() : 0L;
        for (ServerLevel level : server.getAllLevels()) {
            for (Entity e : level.getAllEntities()) {
                entitiesAudited++;
                if (e instanceof CachedScoreEntity ce) {
                    if (liveTeamGen != 0L
                            && ce.mcfjit$getCachedTeamGen() == liveTeamGen
                            && !ServerLevelEntityIndex.overridesGetTeam(e.getClass())) {
                        PlayerTeam cachedTeam = ce.mcfjit$getCachedTeam();
                        PlayerTeam actualTeam = e.getTeam();
                        if (cachedTeam != actualTeam) {
                            violations.add("CachedScoreEntity[" + e.getStringUUID() + "] cachedTeam="
                                    + (cachedTeam != null ? cachedTeam.getName() : "null")
                                    + " != actual=" + (actualTeam != null ? actualTeam.getName() : "null"));
                        }
                    }
                    Object cachedScores = ce.mcfjit$getCachedScores();
                    if (cachedScores instanceof TrackablePlayerScores tps && !tps.mcfjit$isDetached()) {
                        if (sb instanceof TrackableScoreboard tsb) {
                            TrackablePlayerScores liveTps = tsb.mcfjit$lookupPlayerScores(e.getScoreboardName());
                            if (liveTps != tps) {
                                violations.add("CachedScoreEntity[" + e.getStringUUID()
                                        + "] stale non-detached TrackablePlayerScores handle");
                            }
                        }
                    }
                }
            }
        }

        // 4. SelectorRuntimeOps fast-path parity vs Vanilla EntitySelector.findEntities
        int selectorsAudited = auditSelectorRuntimeOps(source, sampleObjectives, sampleTeams, violations);

        return new AuditReport(
                objectivesAudited,
                teamsAudited,
                entitiesAudited,
                selectorsAudited,
                compileFailures,
                verifyFailures,
                List.copyOf(violations));
    }

    private static int auditSelectorRuntimeOps(
            CommandSourceStack source,
            List<String> sampleObjectives,
            List<String> sampleTeams,
            List<String> violations
    ) {
        ServerLevel level = source.getLevel();
        if (level == null) return 0;

        List<String> queries = new ArrayList<>(List.of(
                "@e",
                "@e[type=!minecraft:player,sort=nearest]",
                "@e[type=!minecraft:player,sort=furthest]",
                "@e[type=!minecraft:player,sort=arbitrary]",
                "@e[distance=..64,sort=nearest,limit=5]",
                "@e[team=]",
                "@e[team=!]"
        ));
        for (String obj : sampleObjectives) {
            queries.add("@e[scores={" + obj + "=-1000..1000}]");
            queries.add("@e[scores={" + obj + "=1..},sort=arbitrary]");
            queries.add("@e[scores={" + obj + "=1..},sort=nearest,limit=4]");
        }
        for (String team : sampleTeams) {
            queries.add("@e[team=" + team + "]");
            queries.add("@e[team=" + team + ",sort=arbitrary]");
            queries.add("@e[team=!" + team + ",sort=nearest,limit=5]");
        }

        Vec3 pos = source.getPosition();
        Entity exec = source.getEntity();
        int audited = 0;

        for (String raw : queries) {
            try {
                EntitySelector vanillaSel = new EntitySelectorParser(new StringReader(raw), true).parse();
                List<? extends Entity> expected = vanillaSel.findEntities(source);

                SelectorPlan plan = SelectorPlan.parse(raw);
                List<Entity> actual = SelectorRuntimeOps.selectEntitiesTyped(
                        level, exec, pos.x, pos.y, pos.z, plan, false);
                audited++;

                if (expected.size() != actual.size()) {
                    violations.add("SelectorRuntimeOps parity count mismatch for " + raw
                            + ": vanilla=" + expected.size() + " jit=" + actual.size());
                } else {
                    for (int i = 0; i < expected.size(); i++) {
                        if (expected.get(i) != actual.get(i)) {
                            violations.add("SelectorRuntimeOps parity order/identity mismatch for " + raw
                                    + " at index " + i + ": vanilla=" + expected.get(i).getStringUUID()
                                    + " jit=" + actual.get(i).getStringUUID());
                            break;
                        }
                    }
                }
            } catch (Exception ex) {
                violations.add("SelectorRuntimeOps audit threw on " + raw + ": " + ex);
            }
        }
        return audited;
    }
}
