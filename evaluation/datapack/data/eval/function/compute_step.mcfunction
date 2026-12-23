scoreboard players operation #x eval_s *= #three eval_s
scoreboard players add #x eval_s 17
scoreboard players operation #q eval_s = #x eval_s
scoreboard players operation #q eval_s /= #seven eval_s
scoreboard players operation #r eval_s = #x eval_s
scoreboard players operation #r eval_s %= #seven eval_s
execute if score #r eval_s matches 0..2 run scoreboard players add #acc eval_s 5
execute if score #r eval_s matches 3..6 run scoreboard players remove #acc eval_s 2
scoreboard players operation #x eval_s %= #mod128 eval_s
scoreboard players remove #i eval_s 1
execute if score #i eval_s matches 1.. run function eval:compute_step
