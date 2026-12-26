# Entity NBT selective reads, root-filtered paths, no-path data get, scale=1 vs unscaled, storage ops, predicates!
execute as @e[tag=m_east,limit=1] store result score #nbt_pos_x conf_nbt run data get entity @s Pos[0] 10
execute as @e[tag=m_east,limit=1] store result score #nbt_nograv conf_nbt run data get entity @s NoGravity
execute as @e[tag=m_east,limit=1] store result score #nbt_nopath conf_nbt run data get entity @s
execute as @e[tag=vil_nw,limit=1] store result score #nbt_vil_lvl conf_nbt run data get entity @s VillagerData.level
execute as @e[tag=disp_1,limit=1] store result score #nbt_disp_interp conf_nbt run data get entity @s interpolation_duration
execute as @e[tag=m_east,limit=1] store result score #nbt_root_ok conf_nbt if data entity @s {NoGravity:1b}
execute as @e[tag=m_east,limit=1] store result score #nbt_root_miss conf_nbt if data entity @s {NoGravity:0b}
execute as @e[tag=m_east,limit=1] store result score #nbt_root_pos conf_nbt run data get entity @s {NoGravity:1b}.Pos[0] 10

# Entity NBT writes & read-back (including selective write preserving unmodified CustomName on MC 1.20.4-1.21.11)
execute as @e[tag=disp_1,limit=1] run data modify entity @s interpolation_duration set value 9
execute as @e[tag=disp_1,limit=1] store result score #nbt_disp_after conf_nbt run data get entity @s interpolation_duration
execute as @e[tag=vil_nw,limit=1] run data modify entity @s Offers.Recipes set value []
execute as @e[tag=vil_nw,limit=1] run data merge entity @s {NoAI:1b,Invulnerable:1b}
execute as @e[tag=vil_nw,limit=1] store result score #nbt_vil_has_name conf_nbt if data entity @s CustomName

# Storage NBT operations (set, append, prepend, insert, remove, get with scale)
data modify storage conf:st nbt.list set value [10,20]
data modify storage conf:st nbt.list append value 30
data modify storage conf:st nbt.list prepend value 5
data modify storage conf:st nbt.list insert 2 value 15
data modify storage conf:st nbt.copy set from storage conf:st root.a
execute store result score #st_len conf_nbt run data get storage conf:st nbt.list
execute store result score #st_elem2 conf_nbt run data get storage conf:st nbt.list[2]
execute store result score #st_copy conf_nbt run data get storage conf:st nbt.copy 3

# Predicates: native, reference, inverted, entity_scores, location_check, cyclic reference (must fold FALSE!)
scoreboard players set #p_combo conf_pred 0
execute positioned 0 64 0 as @e[tag=m_east,limit=1] if predicate conf:combo run scoreboard players set #p_combo conf_pred 1
scoreboard players set #p_cyc conf_pred 0
execute positioned 0 64 0 if predicate conf:cyc_a run scoreboard players set #p_cyc conf_pred 1
scoreboard players set #p_nether conf_pred 0
execute in minecraft:the_nether positioned 0 64 0 as @e[tag=m_east,limit=1] if predicate conf:combo run scoreboard players set #p_nether conf_pred 1
