package com.mcfjit.turbo.advancement;

import net.minecraft.advancements.AdvancementHolder;
import net.minecraft.advancements.triggers.SimpleCriterionTrigger;
import net.minecraft.server.PlayerAdvancements;
//? if <26.3 {
//import net.minecraft.advancements.triggers.CriterionTrigger;
//? }

import java.util.Objects;

/**
 * Unified immutable, player-independent listener entry across MC 26.1.x
 * ({@code CriterionTrigger.Listener<T>}) and MC 26.3+
 * ({@code (T trigger, PlayerAdvancements.TriggerInstanceKey key)}).
 */
public final class TriggerEntry<T extends SimpleCriterionTrigger.SimpleInstance> {

    //? if >=26.3 {
    private final T trigger;
    private final PlayerAdvancements.TriggerInstanceKey key;

    public TriggerEntry(T trigger, PlayerAdvancements.TriggerInstanceKey key) {
        this.trigger = Objects.requireNonNull(trigger, "trigger");
        this.key = Objects.requireNonNull(key, "key");
    }

    public T trigger() {
        return trigger;
    }

    public PlayerAdvancements.TriggerInstanceKey key() {
        return key;
    }

    public AdvancementHolder advancement() {
        return key.advancement();
    }

    public String criterion() {
        return key.criterion();
    }

    public void run(PlayerAdvancements playerAdvancements) {
        playerAdvancements.award(key.advancement(), key.criterion());
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof TriggerEntry<?> other)) return false;
        return key.equals(other.key) && trigger.equals(other.trigger);
    }

    @Override
    public int hashCode() {
        return 31 * key.hashCode() + trigger.hashCode();
    }
    //? } else {
    //private final CriterionTrigger.Listener<T> delegate;
    //
    //public TriggerEntry(CriterionTrigger.Listener<T> delegate) {
    //    this.delegate = Objects.requireNonNull(delegate, "delegate");
    //}
    //
    //public T trigger() {
    //    return delegate.trigger();
    //}
    //
    //public CriterionTrigger.Listener<T> delegate() {
    //    return delegate;
    //}
    //
    //public AdvancementHolder advancement() {
    //    return delegate.advancement();
    //}
    //
    //public String criterion() {
    //    return delegate.criterion();
    //}
    //
    //public void run(PlayerAdvancements playerAdvancements) {
    //    delegate.run(playerAdvancements);
    //}
    //
    //@Override
    //public boolean equals(Object o) {
    //    if (this == o) return true;
    //    if (!(o instanceof TriggerEntry<?> other)) return false;
    //    return delegate.equals(other.delegate);
    //}
    //
    //@Override
    //public int hashCode() {
    //    return delegate.hashCode();
    //}
    //? }
}
