scoreboard players remove #loop_i conf_loop 1
scoreboard players set #step conf_loop 0
scoreboard players operation #step conf_loop += #loop_c1 conf_loop
scoreboard players operation #step conf_loop *= #loop_c2 conf_loop
scoreboard players operation #loop_acc conf_loop += #step conf_loop
scoreboard players operation #loop_acc conf_loop += #loop_i conf_loop
execute if score #loop_i conf_loop matches 1.. run function conf:tail_loop
