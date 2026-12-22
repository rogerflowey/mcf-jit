package com.mcfjit.fabric12111;

import com.mcfjit.jit.abi.JitExecState;
import org.jetbrains.annotations.Nullable;

/**
 * Duck interface injected onto {@link net.minecraft.world.scores.Scoreboard} for Stage 3B
 * Shadow Spill Frame sentinel attachment (single-threaded server-thread access, zero locks).
 */
public interface ShadowSpillScoreboardAccess {
    @Nullable
    JitExecState mcfjit$getActiveSpillState();

    void mcfjit$setActiveSpillState(@Nullable JitExecState state);
}
