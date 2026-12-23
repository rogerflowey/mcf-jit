# Selectors, Teams, Scores reverse-index, tie-breaking order & live mutation invalidation
execute positioned 0 64 0 store result score #sel_all conf_sel if entity @e[tag=conf_ent]
execute positioned 0 64 0 store result score #sel_a conf_sel if entity @e[tag=conf_a]
execute positioned 0 64 0 store result score #sel_ab conf_sel if entity @e[tag=conf_a,tag=conf_b]
execute positioned 0 64 0 store result score #sel_notb conf_sel if entity @e[tag=conf_ent,tag=!conf_b]
execute positioned 0 64 0 store result score #sel_marker conf_sel if entity @e[tag=conf_ent,type=minecraft:marker]
execute positioned 0 64 0 store result score #sel_undead conf_sel if entity @e[tag=conf_ent,type=#minecraft:undead]
execute positioned 0 64 0 store result score #sel_score conf_sel if entity @e[tag=conf_ent,scores={conf_s=10..25}]
execute positioned 0 64 0 store result score #sel_red conf_sel if entity @e[tag=conf_ent,team=conf_red]
execute positioned 0 64 0 store result score #sel_blue conf_sel if entity @e[tag=conf_ent,team=conf_blue]
execute positioned 0 64 0 store result score #sel_noteam conf_sel if entity @e[tag=conf_ent,team=]
execute positioned 0 64 0 store result score #sel_hasteam conf_sel if entity @e[tag=conf_ent,team=!]
execute positioned 0 64 0 store result score #sel_nbt_nograv conf_sel if entity @e[tag=conf_ent,nbt={NoGravity:1b}]
execute positioned 0 64 0 store result score #sel_nbt_invuln conf_sel if entity @e[tag=conf_ent,nbt={Invulnerable:1b}]
execute positioned 0 64 0 store result score #sel_pred conf_sel if entity @e[tag=conf_ent,predicate=conf:is_tagged_stone]

# Tie-breaking order check: encode exact visitation order of equidistant markers!
scoreboard players set #ord_near conf_sel 0
scoreboard players set #ord_arb conf_sel 0
scoreboard players set #ord_far conf_sel 0
execute positioned 0 64 0 as @e[tag=conf_tie,sort=nearest] run function conf:encode_tie_near
execute positioned 0 64 0 as @e[tag=conf_tie,sort=arbitrary] run function conf:encode_tie_arb
execute positioned 0 64 0 as @e[tag=conf_tie,sort=furthest] run function conf:encode_tie_far

# Live tag & team mutation followed by immediate re-query (tests live index & cachedTeam invalidation!)
tag @e[tag=pig_se] add conf_b
team join conf_red @e[tag=pig_se]
execute positioned 0 64 0 store result score #sel_ab_after conf_sel if entity @e[tag=conf_a,tag=conf_b]
execute positioned 0 64 0 store result score #sel_red_after conf_sel if entity @e[tag=conf_ent,team=conf_red]
team leave @e[tag=pig_se]
tag @e[tag=pig_se] remove conf_b
execute positioned 0 64 0 store result score #sel_red_restored conf_sel if entity @e[tag=conf_ent,team=conf_red]
