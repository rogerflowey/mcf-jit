function eval:init_common
fill -14 64 -14 14 67 14 minecraft:air
setblock 0 65 12 minecraft:stone
setblock -12 65 0 minecraft:stone
setblock 0 65 -12 minecraft:stone
setblock 12 65 0 minecraft:stone
scoreboard players set #ray_steps eval_s 0
scoreboard players set #ck_raycast eval_ck 0
