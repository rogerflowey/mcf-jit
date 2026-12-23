execute positioned 0 64 0 store result score #q1 eval_s if entity @e[tag=eval_sel,tag=rare_a]
execute positioned 0 64 0 store result score #q2 eval_s if entity @e[tag=eval_sel,tag=rare_b,type=minecraft:marker]
execute positioned 0 64 0 store result score #q3 eval_s if entity @e[tag=eval_sel,team=eval_red,tag=!rare_b]
execute positioned 0 64 0 store result score #q4 eval_s if entity @e[tag=eval_sel,type=minecraft:armor_stand,distance=..8]
execute positioned 0 64 0 as @e[tag=eval_sel,tag=rare_a,sort=nearest,limit=3] run scoreboard players add #sel_acc eval_s 1
execute positioned 0 64 0 as @e[tag=eval_sel,tag=rare_b,sort=furthest,limit=2] run scoreboard players add #sel_acc eval_s 2
scoreboard players operation #sel_acc eval_s += #q1 eval_s
scoreboard players operation #sel_acc eval_s += #q2 eval_s
scoreboard players operation #sel_acc eval_s += #q3 eval_s
scoreboard players operation #sel_acc eval_s += #q4 eval_s
