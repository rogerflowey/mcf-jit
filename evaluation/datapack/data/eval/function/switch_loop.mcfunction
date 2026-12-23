function eval:switch_128
scoreboard players add #sw_k eval_s 13
scoreboard players operation #sw_k eval_s %= #mod128 eval_s
scoreboard players remove #sw_i eval_s 1
execute if score #sw_i eval_s matches 1.. run function eval:switch_loop
