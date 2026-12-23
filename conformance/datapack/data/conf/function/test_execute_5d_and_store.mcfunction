# 5D execute context: positioned, rotated, local caret ^ ^ ^, align, anchored, in dim, store result/success
scoreboard players set #ex_acc conf_res 0
execute positioned 0 64 0 if block ~ ~ ~ minecraft:stone run scoreboard players add #ex_acc conf_res 1
execute positioned 0 64 0 positioned ~1 ~ ~ if block ~ ~ ~ minecraft:gold_block run scoreboard players add #ex_acc conf_res 2
execute positioned 0 64 0 rotated 0 0 positioned ^ ^ ^1 if block ~ ~ ~ minecraft:air run scoreboard players add #ex_acc conf_res 4
execute positioned 0.9 64.9 0.9 align xyz if block ~ ~ ~ minecraft:stone run scoreboard players add #ex_acc conf_res 8
execute positioned 0 64 0 anchored eyes positioned ^ ^ ^1 if block ~ ~ ~ minecraft:air run scoreboard players add #ex_acc conf_res 16

# Bare terminal if count -> store result & store success into score & storage
execute positioned 0 64 0 store result score #ex_cnt conf_res store success score #ex_ok conf_res if entity @e[tag=conf_a]
execute positioned 0 64 0 store result storage conf:st store.cnt int 2 store success storage conf:st store.ok byte 1 if entity @e[tag=conf_tie]

# Nested as + at + store
scoreboard players set #at_sum conf_res 0
execute as @e[tag=conf_tie] at @s if block ~ ~-1 ~ minecraft:stone run scoreboard players add #at_sum conf_res 1

# Cross-dimension context preservation (in minecraft:the_nether)
execute in minecraft:the_nether positioned 0 64 0 store success score #nether_ok conf_res run scoreboard players add #ex_acc conf_res 32
