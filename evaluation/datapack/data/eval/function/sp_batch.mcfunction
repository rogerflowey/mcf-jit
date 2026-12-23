data modify storage eval:st root.nested.x set value 42
execute store result score #sp1 eval_s run data get storage eval:st root.nested.x
data merge storage eval:st {root:{a:7,b:9}}
execute store result score #sp2 eval_s run data get storage eval:st root.a
execute as @e[tag=eval_pred_ent] at @s if predicate eval:hot_pred run scoreboard players add #sp_acc eval_s 3
scoreboard players operation #sp_acc eval_s += #sp1 eval_s
scoreboard players operation #sp_acc eval_s += #sp2 eval_s
