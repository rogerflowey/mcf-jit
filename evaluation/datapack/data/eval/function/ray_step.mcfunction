scoreboard players add #ray_steps eval_s 1
execute unless block ~ ~ ~ minecraft:air run return 1
scoreboard players remove #ray_rem eval_s 1
execute if score #ray_rem eval_s matches 1.. positioned ^ ^ ^0.25 run function eval:ray_step
